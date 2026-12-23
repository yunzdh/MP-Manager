package io.github.abdurazaaqmohammed.feature.files;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import io.github.abdurazaaqmohammed.privilege.api.PrivilegeManager;
import io.github.abdurazaaqmohammed.util.text.ShellQuote;

/**
 * 脚本执行引擎：两种通道（伪终端 / 原生 su）× ROOT。管道模式已删除。
 *
 * <ul>
 *   <li><b>伪终端</b>：libmp_pty.so 在真 tty 上启动脚本，isatty、颜色、
 *       交互式 read 都正常；stdout/stderr 合并在 tty 上。</li>
 *       它的 main() 作为中继进程，脚本的父进程是辅助进程而不是应用本身；
 *       部署或拉起失败时自动改用原生 su 并给出提示。</li>
 *   <li><b>原生 su</b>：原生启动器 libmp_exec.so 在 C 里做环境/chdir/
 *       嗅探/组 argv 并 execve 目标，不启动 sh 包装、不生成 shell
 *       子进程；ROOT 时经 su 全局命名空间以 exec 方式拉起启动器，
 *       未勾 ROOT 时以应用 uid 直接跑启动器。stdin/stdout/stderr
 *       管道回传（输入按行缓冲，回车整行提交）。启动器缺失时自动改用伪终端。</li>
 * </ul>
 *
 * ROOT：每次经 su 以全局挂载命名空间启动（--mount-master / -M /
 * nsenter 探测回退，见 wrapForRoot），脚本能读 /data/adb 下文件。
 * PATH 带上 KernelSU/APatch/Magisk 的目录。
 */
public final class ScriptExecEngine {

    /** root/普通执行都注入的 PATH，覆盖主流 root 方案的 bin 目录。 */
    static final String EXEC_PATH =
            "/data/adb/ksu/bin:/data/adb/ap/bin:/system/bin:/system/xbin:/sbin"
                    + ":/data/adb/magisk:/product/bin:/apex/com.android.runtime/bin";

    public interface Listener {
        void onStdout(String text);

        void onStderr(String text);

        /** 模式回退等提示信息（黄色显示）。 */
        void onNotice(String text);
    }

    /** 一次正在运行的脚本执行。 */
    public static final class Running {
        private final ScriptExecOptions options;
        private final Context context;
        private volatile Process process;
        private volatile int ptyFd = -1;
        private volatile int pid = -1;
        private volatile boolean stopped;
        /** 启动前取消（ROOT 探测期间点停止）：exec 前检查，取消后绝不启动。 */
        private volatile boolean cancelled;
        /**
         * 启动临界区锁：exec（create/pb.start）与赋值 pid/process 在锁内
         * 完成，cancel() 也在锁内先置标志。于是取消要么发生在 exec 前
         * （启动放弃），要么发生在赋值后（cancel 随即 stop 杀掉），
         * 不存在进程已拉起但句柄还看不见 pid 的窗口。
         */
        final Object launchLock = new Object();
        private volatile long stopAtMs;
        /** 实际使用的通道（发生回退时与所选模式不同）。 */
        volatile ScriptExecOptions.Mode actualMode;

        private Running(Context context, ScriptExecOptions options) {
            this.context = context;
            this.options = options;
            this.actualMode = options.mode;
        }

        /** 实际使用的通道。 */
        public ScriptExecOptions.Mode actualMode() {
            return actualMode;
        }

        /**
         * 阻塞等待结束，返回退出码。必须在后台线程调用。
         * 正常运行一直等；用户停止后给杀树留宽限，超时强杀直系子进程
         * 并有界返回，绝不永久挂住（后代 setsid/忽略 TERM 也一样）。
         */
        int awaitExit() {
            int exit = 1;
            try {
                if (ptyFd >= 0) {
                    exit = awaitPtyExit();
                } else if (process != null) {
                    exit = awaitProcessExit();
                }
            } catch (Exception ignored) {
            } finally {
                if (ptyFd >= 0) {
                    PtyNative.closeFd(ptyFd);
                    ptyFd = -1;
                }
            }
            return exit;
        }

        private int awaitPtyExit() {
            while (true) {
                int r = PtyNative.waitPidTimeout(pid, 500);
                if (r != -999) return r;
                if (stopped && System.currentTimeMillis() - stopAtMs > 6000) {
                    // 杀树没杀掉：强杀直系子进程，再有界等一次
                    PtyNative.killPid(pid, 9);
                    int r2 = PtyNative.waitPidTimeout(pid, 2000);
                    return r2 == -999 ? 137 : r2;
                }
            }
        }

        private int awaitProcessExit() throws InterruptedException {
            while (true) {
                if (process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    return process.exitValue();
                }
                if (stopped && System.currentTimeMillis() - stopAtMs > 6000) {
                    process.destroyForcibly();
                    if (process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                        return process.exitValue();
                    }
                    return 137;
                }
            }
        }

        /** 启动前取消：探测/组装阶段点停止时调用，exec 前会检查。 */
        public void cancel() {
            synchronized (launchLock) {
                cancelled = true;
            }
            stop();
        }

        boolean isCancelled() {
            return cancelled;
        }

        /** 停止脚本：先按进程树 TERM，稍后 KILL 兜底。 */
        public void stop() {
            if (!stopped) stopAtMs = System.currentTimeMillis();
            stopped = true;
            int targetPid = pid;
            if (targetPid <= 0 && process != null) {
                // Android's Process has no pid() in the SDK stub; ProcessImpl
                // keeps it in a private "pid" field.
                try {
                    java.lang.reflect.Field pidField =
                            process.getClass().getDeclaredField("pid");
                    pidField.setAccessible(true);
                    targetPid = pidField.getInt(process);
                } catch (Exception ignored) {
                }
            }
            if (targetPid > 0) {
                killTree(context, options.useRoot, targetPid);
            }
            Process p = process;
            if (p != null) {
                try {
                    p.destroy();
                } catch (Exception ignored) {
                }
            }
            if (ptyFd >= 0 && pid > 0 && PtyNative.isAvailable()) {
                PtyNative.killPid(pid, 15); // SIGTERM
            }
        }

        public boolean isStopped() {
            return stopped;
        }

        /** 向进程 stdin 写数据：伪终端写 master fd，原生 su 写 process stdin。 */
        public void writeInput(String data) {
            if (data == null || data.isEmpty()) return;
            byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
            try {
                if (ptyFd >= 0 && PtyNative.isAvailable()) {
                    PtyNative.writeFd(ptyFd, bytes, bytes.length);
                } else if (process != null) {
                    OutputStream out = process.getOutputStream();
                    synchronized (out) {
                        out.write(bytes);
                        out.flush();
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** 脚本实际执行类型：ELF 二进制直接 exec，普通脚本交给 sh。 */
    public enum ExecType { ELF, SHELL }

    /** 读文件头 4 字节嗅探 ELF 魔数，与 buildShellCommand 的判断一致。 */
    public static ExecType detectExecType(File script) {
        byte[] magic = new byte[4];
        try (InputStream in = new FileInputStream(script)) {
            int n = in.read(magic);
            if (n == 4 && magic[0] == 0x7F && magic[1] == 'E'
                    && magic[2] == 'L' && magic[3] == 'F') {
                return ExecType.ELF;
            }
        } catch (Exception ignored) {
        }
        return ExecType.SHELL;
    }

    private ScriptExecEngine() {
    }

    /**
     * 启动脚本。输出通过 listener 异步回调（调用方负责切 UI 线程）。
     * 返回的 Running 用 awaitExit() 在后台线程等退出码。
     */
    /** 预先创建句柄：启动（ROOT 探测）完成前也能 cancel()。 */
    public static Running createHandle(Context context, ScriptExecOptions options) {
        return new Running(context, options);
    }

    public static Running start(Context context, File script,
                                ScriptExecOptions options, Listener listener)
            throws IOException {
        return start(createHandle(context, options), script, listener);
    }

    public static Running start(Running running, File script, Listener listener)
            throws IOException {
        Context context = running.context;
        ScriptExecOptions options = running.options;
        if (running.isCancelled()) {
            throw new IOException("已取消，脚本未执行");
        }
        String cwd = script.getParent();
        String shellCommand = buildShellCommand(
                script.getAbsolutePath(), cwd, options.useRoot);

        if (options.mode == ScriptExecOptions.Mode.NATIVE_SU) {
            if (startNativeSu(context, script, options, cwd, running, listener)) {
                return running;
            }
            if (running.isCancelled()) throw new IOException("已取消，脚本未执行");
            if (startPty(context, options, shellCommand, cwd, running, listener)) {
                running.actualMode = ScriptExecOptions.Mode.PTY;
                listener.onNotice("[native] 原生启动器不可用，已改用伪终端\n");
                return running;
            }
        } else {
            if (startPty(context, options, shellCommand, cwd, running, listener)) {
                return running;
            }
            if (running.isCancelled()) throw new IOException("已取消，脚本未执行");
            if (startNativeSu(context, script, options, cwd, running, listener)) {
                running.actualMode = ScriptExecOptions.Mode.NATIVE_SU;
                listener.onNotice("[pty] 伪终端不可用，已改用原生 su\n");
                return running;
            }
        }
        throw new IOException("伪终端和原生 su 都无法启动，脚本未执行");
    }

    // ------------------------------------------------------------ modes

    private static boolean startPty(Context context, ScriptExecOptions options,
                                    String shellCommand, String cwd,
                                    Running running, Listener listener) {
        if (!PtyNative.isAvailable()) return false;
        List<String> argv = wrapForRoot(context, options,
                Arrays.asList("sh", "-c", shellCommand), running);
        int fd;
        synchronized (running.launchLock) {
            if (running.isCancelled()) return false;
            int[] pidOut = new int[1];
            fd = PtyNative.create(argv.toArray(new String[0]), cwd, pidOut);
            if (fd < 0) return false;
            running.ptyFd = fd;
            running.pid = pidOut[0];
        }
        Thread reader = new Thread(() -> {
            byte[] buf = new byte[8192];
            while (true) {
                int n = PtyNative.readFd(fd, buf);
                if (n <= 0) break;
                listener.onStdout(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
        }, "script-pty-reader");
        reader.setDaemon(true);
        reader.start();
        return true;
    }

    /**
     * 原生 su 模式：直接 exec 原生启动器 libmp_exec.so（jniLibs 随 APK
     * 分发，legacy packaging 解压到 nativeLibraryDir，该目录可 exec）。
     * ROOT 时 wrapForRoot 以 su -c 'exec <启动器> ...' 拉起，exec 后
     * shell 被启动器替换、不留作父进程；启动器再 execve 目标，进程树
     * MP → su → 启动器 →(execve) 目标，无 shell 子进程层。
     * 启动器缺失返回 false，由调用方改用伪终端。
     */
    private static boolean startNativeSu(Context context, File script,
                                         ScriptExecOptions options, String cwd,
                                         Running running, Listener listener) {
        String launcher = nativeLauncherPath(context);
        if (launcher == null) return false;
        List<String> argv = wrapForRoot(context, options, buildNativeArgv(
                launcher, script.getAbsolutePath(), options.useRoot), running);
        try {
            return startProcess(argv, cwd, running, listener);
        } catch (IOException e) {
            return false;
        }
    }

    /** 原生启动器路径；不存在返回 null。 */
    static String nativeLauncherPath(Context context) {
        try {
            File f = new File(context.getApplicationInfo().nativeLibraryDir,
                    "libmp_exec.so");
            return f.isFile() ? f.getAbsolutePath() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 组装原生启动器 argv：{@code <launcher> [--root] -- <script> [args...]}。
     * 参数已拆为 argv 数组原样转发，不经 shell 拆分/引用。纯函数，便于单测。
     */
    static List<String> buildNativeArgv(String launcher, String scriptPath,
                                        boolean useRoot) {
        List<String> argv = new ArrayList<>();
        argv.add(launcher);
        if (useRoot) argv.add("--root");
        argv.add("--");
        argv.add(scriptPath);
        return argv;
    }

    /** @return false 表示启动前已被取消，进程根本没拉起。 */
    private static boolean startProcess(List<String> argv, String cwd,
                                        Running running, Listener listener)
            throws IOException {
        ProcessBuilder pb = new ProcessBuilder(argv);
        if (cwd != null) {
            File dir = new File(cwd);
            if (dir.isDirectory()) pb.directory(dir);
        }
        Process p;
        synchronized (running.launchLock) {
            if (running.isCancelled()) return false;
            p = pb.start();
            running.process = p;
        }
        // stdin 保持可写：终端键盘栏/软键盘输入经 writeInput 写入
        pump(p.getInputStream(), listener, false);
        pump(p.getErrorStream(), listener, true);
        return true;
    }

    private static void pump(InputStream in, Listener listener, boolean stderr) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[8192];
            try {
                int n;
                while ((n = in.read(buf)) != -1) {
                    String text = new String(buf, 0, n, StandardCharsets.UTF_8);
                    if (stderr) listener.onStderr(text);
                    else listener.onStdout(text);
                }
            } catch (IOException ignored) {
            }
        }, stderr ? "script-stderr" : "script-stdout");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------ helpers

    /**
     * ROOT：把命令包进 su，并以全局挂载命名空间启动
     * （--mount-master / -M / nsenter 探测，都不行普通 su -c），
     * 脚本能读 /data/adb 下文件。每次执行现拉 su，无常驻守护进程。
     */
    static List<String> wrapForRoot(Context context, ScriptExecOptions options,
                                    List<String> argv) {
        return wrapForRoot(context, options, argv, null);
    }

    static List<String> wrapForRoot(Context context, ScriptExecOptions options,
                                    List<String> argv, Running running) {
        if (!options.useRoot) return argv;
        StringBuilder cmd = new StringBuilder("exec");
        for (String a : argv) {
            cmd.append(' ').append(ShellQuote.escapeShellArg(a));
        }
        String su = suBinary(context);
        return new ArrayList<>(buildSuArgv(su, probeSuMode(su, running),
                cmd.toString()));
    }

    enum SuMode { MOUNT_MASTER, DASH_M, NSENTER, PLAIN }

    private static volatile SuMode cachedSuMode;
    private static volatile String cachedSuBinary;
    private static volatile long cachedSuModeAt;
    /** A PLAIN result (often just "grant not given yet") expires and re-probes. */
    private static final long PLAIN_SU_MODE_TTL_MS = 60_000L;

    static String suBinary(Context context) {
        try {
            return PrivilegeManager.Root.suBinary(context);
        } catch (Exception e) {
            return "su";
        }
    }

    /** 按 su 方式组装 argv（纯函数，便于单测）。 */
    static List<String> buildSuArgv(String su, SuMode mode, String shellCommand) {
        switch (mode) {
            case MOUNT_MASTER:
                return Arrays.asList(su, "--mount-master", "-c", shellCommand);
            case DASH_M:
                return Arrays.asList(su, "-M", "-c", shellCommand);
            case NSENTER:
                return Arrays.asList(su, "-c",
                        "exec nsenter --mount=/proc/1/ns/mnt -- /system/bin/sh -c "
                                + ShellQuote.escapeShellArg(shellCommand));
            case PLAIN:
            default:
                return Arrays.asList(su, "-c", shellCommand);
        }
    }

    /**
     * 探测 su 支持哪种全局命名空间方式：逐个试 id -u，输出 0 才算支持。
     * 成功方式按 su 路径长期缓存；PLAIN（多半是当时还没授权）只缓存
     * {@link #PLAIN_SU_MODE_TTL_MS}，之后重新探测，授权后能恢复全局命名空间。
     */
    static synchronized SuMode probeSuMode(String su) {
        return probeSuMode(su, null);
    }

    static synchronized SuMode probeSuMode(String su, Running running) {
        if (cachedSuMode != null && su.equals(cachedSuBinary)
                && (cachedSuMode != SuMode.PLAIN
                        || System.currentTimeMillis() - cachedSuModeAt < PLAIN_SU_MODE_TTL_MS)) {
            return cachedSuMode;
        }
        SuMode result = SuMode.PLAIN;
        for (SuMode mode : new SuMode[]{
                SuMode.MOUNT_MASTER, SuMode.DASH_M, SuMode.NSENTER}) {
            if (running != null && running.isCancelled()) {
                // 取消时不缓存探测结论，下次重新探
                return SuMode.PLAIN;
            }
            if (probeOne(su, mode, running)) {
                result = mode;
                break;
            }
        }
        if (running == null || !running.isCancelled()) {
            cachedSuMode = result;
            cachedSuBinary = su;
            cachedSuModeAt = System.currentTimeMillis();
        }
        return result;
    }

    private static boolean probeOne(String su, SuMode mode, Running running) {
        try {
            Process process = new ProcessBuilder(buildSuArgv(su, mode, "id -u"))
                    .redirectErrorStream(true).start();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try {
                    byte[] buf = new byte[1024];
                    int n;
                    while ((n = process.getInputStream().read(buf)) != -1) {
                        if (bos.size() < 4096) {
                            bos.write(buf, 0, Math.min(n, 4096 - bos.size()));
                        }
                    }
                } catch (Exception ignored) {
                }
            }, "mp-su-probe");
            reader.setDaemon(true);
            reader.start();
            long deadline = System.currentTimeMillis() + 20_000;
            while (!process.waitFor(200, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (running != null && running.isCancelled()) {
                    process.destroy();
                    return false;
                }
                if (System.currentTimeMillis() >= deadline) {
                    process.destroy();
                    return false;
                }
            }
            reader.join(1000);
            return "0".equals(bos.toString("UTF-8").trim());
        } catch (Exception e) {
            return false;
        }
    }

    /** 组装全局命名空间 su argv。 */
    static List<String> globalSuArgv(Context context, String shellCommand) {
        String su = suBinary(context);
        return new ArrayList<>(buildSuArgv(su, probeSuMode(su), shellCommand));
    }

    /**
     * 组装最终交给 sh -c 的命令：注入 PATH、切到脚本目录。
     * 纯函数，便于单测。
     */
    static String buildShellCommand(String scriptPath, String cwd) {
        return buildShellCommand(scriptPath, cwd, false);
    }

    /**
     * 执行上下文对齐常见 root 终端/守护进程式启动（借鉴 Loki 的执行模板）：
     * 切到脚本目录后以 {@code ./文件名} 形式 exec（argv[0]/$0 为相对形式，
     * dirname $0 即当前目录）；ELF 与带可用 shebang 的脚本直接 exec，
     * 其余交给 /system/bin/sh；环境做终端式整理——补 HOME/TMPDIR/LANG/
     * LC_ALL/TERM 默认值，清掉应用进程继承的 LD_PRELOAD/LD_LIBRARY_PATH，
     * ROOT 时 HOME/TMPDIR/USER 按 root shell 习惯设置，避免程序自校验时
     * 读到应用沙箱的环境。cd 失败时回退绝对路径执行。
     */
    static String buildShellCommand(String scriptPath, String cwd,
                                    boolean useRoot) {
        StringBuilder sb = new StringBuilder();
        sb.append("export PATH=").append(EXEC_PATH).append(":$PATH; ");
        if (useRoot) {
            sb.append("export HOME=/data/local/tmp; ");
            sb.append("export TMPDIR=/data/local/tmp; ");
            sb.append("export USER=root; export LOGNAME=root; ");
        } else {
            sb.append("export HOME=${HOME:-/data/local/tmp}; ");
            sb.append("export TMPDIR=${TMPDIR:-/data/local/tmp}; ");
        }
        sb.append("export LANG=${LANG:-C.UTF-8}; ");
        sb.append("export LC_ALL=${LC_ALL:-C.UTF-8}; ");
        sb.append("export TERM=${TERM:-xterm-256color}; ");
        sb.append("unset LD_PRELOAD; unset LD_LIBRARY_PATH; ");
        String quoted = ShellQuote.escapeShellArg(scriptPath);
        String name = scriptPath;
        int slash = scriptPath.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < scriptPath.length()) {
            name = scriptPath.substring(slash + 1);
        }
        if (cwd != null && !cwd.isEmpty() && !name.equals(scriptPath)) {
            sb.append("if cd ").append(ShellQuote.escapeShellArg(cwd))
                    .append(" 2>/dev/null; then SCRIPT=")
                    .append(ShellQuote.escapeShellArg(name))
                    .append("; else SCRIPT=").append(quoted).append("; fi; ");
        } else {
            sb.append("SCRIPT=").append(quoted).append("; ");
        }
        sb.append("case \"$SCRIPT\" in */*) RUN=\"$SCRIPT\";; ")
                .append("*) RUN=\"./$SCRIPT\";; esac; ");
        // 有些 .sh 实际是 ELF 二进制（如驱动加载器），用 sh 解释会满屏乱码报错；
        // 先嗅探文件头：ELF 直接 exec；带 shebang 且解释器可用也直接 exec
        // （内核按 shebang 拉起）；其余才交给 /system/bin/sh。
        sb.append("magic=$(head -c 4 \"$SCRIPT\" 2>/dev/null); ");
        sb.append("prefix=$(head -c 2 \"$SCRIPT\" 2>/dev/null); ");
        sb.append("if [ \"$magic\" = \"$(printf '\\177ELF')\" ]; then ");
        sb.append("chmod 755 \"$SCRIPT\" 2>/dev/null; exec \"$RUN\"")
                .append("; ");
        sb.append("elif [ \"$prefix\" = \"#!\" ]; then ");
        sb.append("interp=$(head -n 1 \"$SCRIPT\" 2>/dev/null | cut -c 3- ")
                .append("| sed 's/^ *//;s/ .*//'); ");
        sb.append("if [ -n \"$interp\" ] && [ -x \"$interp\" ]; then ");
        sb.append("chmod 755 \"$SCRIPT\" 2>/dev/null; exec \"$RUN\"")
                .append("; ");
        sb.append("else exec /system/bin/sh \"$SCRIPT\"")
                .append("; fi; ");
        sb.append("else exec /system/bin/sh \"$SCRIPT\"")
                .append("; fi");
        return sb.toString();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /**
     * 按进程树杀：先记录 pgid 并快照整棵后代（children 文件递归），
     * 再 TERM（组杀只在核实 pgid == pid 时做，避免误杀无关进程组），
     * 之后多轮重快照 KILL 并复查残留。纯函数便于单测。
     */
    static String killTreeCommand(int pid) {
        // 顺序关键：pgid 必须在杀任何进程之前记录。旧版先 TERM/KILL
        // 根进程再查 pgid，根已死查不到，组杀永远不执行，同组后代
        // （已 reparent 的）全部存活。现在先记 pgid+快照后代，
        // TERM 组+个体，之后多轮重快照（抓新 fork/setsid 的已知
        // 后代再展开）KILL 并复查残留，直到已知 pid 全部消失
        // （僵尸视为已死）或轮次用完。
        return "collect(){ p=\"$1\"; [ -d \"/proc/$p\" ] || return; "
                + "echo \"$p\"; "
                + "for c in $(cat \"/proc/$p/task/$p/children\" 2>/dev/null); do "
                + "collect \"$c\"; done; }; "
                + "alive(){ [ -d \"/proc/$1\" ] || return 1; "
                + "st=$(sed 's/.*) //' \"/proc/$1/stat\" 2>/dev/null "
                + "| cut -d' ' -f1); [ \"$st\" != \"Z\" ]; }; "
                // 1) 先记录 pgid 与整棵后代，再动手
                + "pgid=$(ps -o pgid= -p " + pid + " 2>/dev/null | tr -d ' '); "
                + "known=$(collect " + pid + "); "
                // 2) TERM：核实是组长才组杀（抓已 reparent 的同组后代），
                //    个体 TERM 覆盖 setsid 逃出组的已知后代
                + "if [ \"$pgid\" = \"" + pid + "\" ]; then "
                + "kill -TERM -" + pid + " 2>/dev/null; fi; "
                + "for p in $known; do kill -TERM \"$p\" 2>/dev/null; done; "
                + "sleep 0.3; "
                // 3) 多轮：从所有已知 pid 重新展开后代（新 fork），
                //    KILL 组+幸存个体，复查残留
                + "round=0; while [ $round -lt 4 ]; do "
                + "round=$((round+1)); "
                + "expanded=\"\"; for p in $known; do "
                + "expanded=\"$expanded $(collect \"$p\")\"; done; "
                + "known=\"$known $expanded\"; "
                + "survivors=\"\"; for p in $known; do "
                + "if alive \"$p\"; then survivors=\"$survivors $p\"; fi; done; "
                + "if [ -z \"$survivors\" ]; then break; fi; "
                + "if [ \"$pgid\" = \"" + pid + "\" ]; then "
                + "kill -KILL -" + pid + " 2>/dev/null; fi; "
                + "for p in $survivors; do kill -KILL \"$p\" 2>/dev/null; done; "
                + "sleep 0.2; done; "
                + "kill -KILL " + pid + " 2>/dev/null; true";
    }

    private static void killTree(Context context, boolean asRoot, int pid) {
        Thread t = new Thread(() -> {
            Process p = null;
            try {
                List<String> argv;
                if (asRoot) {
                    String su = "su";
                    try {
                        su = PrivilegeManager.Root.suBinary(context);
                    } catch (Exception ignored) {
                    }
                    argv = Arrays.asList(su, "-c", killTreeCommand(pid));
                } else {
                    argv = Arrays.asList("sh", "-c", killTreeCommand(pid));
                }
                p = new ProcessBuilder(argv).redirectErrorStream(true).start();
                // 并发排空，避免输出堵管道；整体 5 秒超时，su 授权撤销/
                // 挂住时杀掉杀进程本身，不无限等
                Process proc = p;
                Thread drain = new Thread(() -> {
                    try {
                        byte[] buf = new byte[4096];
                        while (proc.getInputStream().read(buf) != -1) {
                            // discard
                        }
                    } catch (Exception ignored) {
                    }
                }, "script-kill-drain");
                drain.setDaemon(true);
                drain.start();
                if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                }
            } catch (Exception ignored) {
                if (p != null) {
                    try {
                        p.destroyForcibly();
                    } catch (Exception ignored2) {
                    }
                }
            }
        }, "script-kill-tree");
        t.setDaemon(true);
        t.start();
    }

}
