package io.github.abdurazaaqmohammed.feature.files;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import io.github.abdurazaaqmohammed.privilege.api.PrivilegeManager;
import io.github.abdurazaaqmohammed.util.misc.MpTestLog;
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
        /** pid 的 /proc starttime（启动时记录）：停止时核对身份，
         *  脚本已退出且 pid 被复用时不误杀无关进程树。0 = 未知。 */
        private volatile long pidStartTime;
        /** 杀树序列只启动一次：重复 stop() 不并发起多个杀树脚本，
         *  也不提前 destroy 绕过快照。 */
        private final java.util.concurrent.atomic.AtomicBoolean
                killSequenced = new java.util.concurrent.atomic.AtomicBoolean();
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
            MpTestLog.log("exec", "exit code=" + exit
                    + " mode=" + actualMode + " pid=" + pid);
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

        /**
         * 停止脚本。顺序关键：先冻结根进程，再快照并冻结后代，
         * 杀树脚本跑完后才 destroy 直系进程。冻结是尽力而为，
         * root 后代以应用 uid 可能停不动，快照也不是原子的。
         * 旧版 killTree 起线程后立刻 destroy，根进程可能在
         * 杀树脚本记录 pgid 或快照后代之前就死掉。
         * 后代随后被 init 收养，杀树就漏掉它们。
         * destroy 延后在杀树线程里做，不阻塞 UI；awaitExit 的
         * 6 秒宽限兜底强杀不变。关对话框不调用本方法，
         * 后台运行设定不受影响。
         */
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
            if (targetPid <= 0) {
                destroyDirect();
                return;
            }
            if (!killSequenced.compareAndSet(false, true)) {
                // 杀树序列已在跑：不重复起脚本，也不提前 destroy
                // 绕过快照；destroy 由序列结束时执行。
                return;
            }
            // 身份核对：记录过 starttime 且现已对不上，说明脚本
            // 早已退出、pid 被无关进程复用，整棵都不杀。
            long expectedStart = pidStartTime;
            if (expectedStart <= 0) {
                // 启动时没记录到根身份：现场读到的 starttime
                // 无法证明 pid 没被复用，不快照、不冻结、
                // 不按 pid 杀树，只走自有子进程句柄收尾。
                destroyDirect();
                return;
            }
            long nowStart = procStartTime(targetPid);
            if (nowStart > 0 && nowStart != expectedStart) {
                destroyDirect();
                return;
            }
            // 先冻结根进程，再快照后代并逐个冻结，最后再快照
            // 一遍补冻结新出现的后代。根先停住可缩小它退出或
            // 再 fork 的窗口，但不是原子操作：核对身份与发信号
            // 之间仍有竞态，root 后代以应用 uid 也停不动，
            // 两遍快照之间新 fork 又立刻 setsid 的后代仍可能
            // 逃逸。延后 destroy 只是降低 reparent 逃逸概率。
            // 无论杀树成功、失败还是超时，回调都先解冻全部
            // 快照进程，再 destroy 直系进程，不把进程晾在冻结态。
            List<String> snapshot = new ArrayList<>();
            try {
                snapshot.add(targetPid + ":" + expectedStart);
                freezeTree(snapshot);
                for (String entry : snapshotTree(targetPid)) {
                    mergeSnapshotEntry(snapshot, entry);
                }
                freezeTree(snapshot);
                for (String entry : snapshotTree(targetPid)) {
                    if (mergeSnapshotEntry(snapshot, entry)) {
                        freezeTree(java.util.Collections
                                .singletonList(entry));
                    }
                }
                int pgid = procPgid(targetPid);
                String knownSpec = String.join(",", snapshot);
                killTree(context, options.useRoot, targetPid, expectedStart,
                        pgid, knownSpec, () -> {
                            thawTree(snapshot);
                            destroyDirect();
                        });
            } catch (Exception e) {
                thawTree(snapshot);
                destroyDirect();
            }
        }

        /**
         * 杀直系进程并解冻：杀树序列结束（成功/失败/超时）后调用。
         * SIGCONT 先行，冻结中的进程才能收到 TERM；destroy 对
         * 已退出进程是空操作。
         */
        private void destroyDirect() {
            if (pid > 0 && PtyNative.isAvailable()) {
                // 身份对不上（pid 已复用）时不按 pid 发信号；
                // process.destroy() 走自有子进程句柄，不受此限。
                long expectedStart = pidStartTime;
                long nowStart = expectedStart > 0 ? procStartTime(pid) : 0;
                // 身份未知（启动时没记录到）或读不到当前
                // starttime 时不按 pid 发信号，防 pid 复用误伤；
                // 只走下方自有子进程句柄。
                if (identityVerified(expectedStart, nowStart)) {
                    PtyNative.killPid(pid, 18); // SIGCONT 解冻
                    if (ptyFd >= 0) PtyNative.killPid(pid, 15); // SIGTERM
                }
            }
            Process p = process;
            if (p != null) {
                try {
                    p.destroy();
                } catch (Exception ignored) {
                }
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

    /**
     * True when the file must exec directly: ELF, or a shebang script
     * whose interpreter is not a shell. Shell scripts run through
     * their interpreter, which only reads the file, so a noexec
     * location does not block them. Keep this in step with the
     * shell-side check in buildShellCommand and mp_exec.c.
     */
    static boolean isDirectExecTarget(File file) {
        byte[] head = new byte[256];
        int n;
        try (InputStream in = new FileInputStream(file)) {
            n = in.read(head);
        } catch (Exception ignored) {
            return false;
        }
        if (n >= 4 && head[0] == 0x7F && head[1] == 'E'
                && head[2] == 'L' && head[3] == 'F') {
            return true;
        }
        if (n < 2 || head[0] != '#' || head[1] != '!') return false;
        String line = new String(head, 2, n - 2, StandardCharsets.UTF_8);
        int eol = line.indexOf('\n');
        if (eol >= 0) line = line.substring(0, eol);
        String[] tokens = line.trim().split("\\s+");
        if (tokens.length == 0 || tokens[0].isEmpty()) return false;
        if (isShellInterpreter(tokens[0])) return false;
        return !(baseName(tokens[0]).equals("env") && tokens.length > 1
                && isShellInterpreter(tokens[1]));
    }

    private static String baseName(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static boolean isShellInterpreter(String path) {
        switch (baseName(path)) {
            case "sh":
            case "bash":
            case "mksh":
            case "ash":
            case "dash":
            case "ksh":
            case "zsh":
                return true;
            default:
                return false;
        }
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
        MpTestLog.log("exec", "start script=" + script.getAbsolutePath()
                + " mode=" + options.mode + " root=" + options.useRoot);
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
                MpTestLog.log("exec", "fallback native->pty");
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
                MpTestLog.log("exec", "fallback pty->native");
                listener.onNotice("[pty] 伪终端不可用，已改用原生 su\n");
                return running;
            }
        }
        MpTestLog.log("exec", "start failed both channels");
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
            running.pidStartTime = procStartTime(pidOut[0]);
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
            try {
                java.lang.reflect.Field pidField =
                        p.getClass().getDeclaredField("pid");
                pidField.setAccessible(true);
                running.pid = pidField.getInt(p);
                running.pidStartTime = procStartTime(running.pid);
            } catch (Exception ignored) {
            }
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
     * dirname $0 即当前目录）；ELF 与非 shell shebang 脚本直接 exec，
     * shell shebang 与普通脚本交给解释器读取（noexec 位置也能跑，
     * 无 Root 不受外部存储执行限制）；环境做终端式整理——补 HOME/TMPDIR/LANG/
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
        // 先嗅探文件头：ELF 直接 exec；shell shebang 交给解释器读取脚本
        // （只需读权限，外部存储 noexec 也能跑，无 Root 不受影响）；
        // 非 shell shebang 且解释器可用才直接 exec；其余交给 /system/bin/sh。
        sb.append("magic=$(head -c 4 \"$SCRIPT\" 2>/dev/null); ");
        sb.append("prefix=$(head -c 2 \"$SCRIPT\" 2>/dev/null); ");
        sb.append("if [ \"$magic\" = \"$(printf '\\177ELF')\" ]; then ");
        sb.append("chmod 755 \"$SCRIPT\" 2>/dev/null; exec \"$RUN\"")
                .append("; ");
        sb.append("elif [ \"$prefix\" = \"#!\" ]; then ");
        sb.append("interp=$(head -n 1 \"$SCRIPT\" 2>/dev/null | cut -c 3- ")
                .append("| tr -d '\\r' ")
                .append("| sed 's/^[[:space:]]*//;s/[[:space:]].*//'); ");
        sb.append("interp_arg=$(head -n 1 \"$SCRIPT\" 2>/dev/null | cut -c 3- ")
                .append("| tr -d '\\r' ")
                .append("| sed 's/^[[:space:]]*[^[:space:]]*[[:space:]]*//")
                .append(";s/[[:space:]].*//'); ");
        sb.append("case \"${interp##*/}\" in ");
        sb.append("sh|bash|mksh|ash|dash|ksh|zsh) ");
        sb.append("if [ -x \"$interp\" ]; then ");
        sb.append("if [ -n \"$interp_arg\" ]; then ")
                .append("exec \"$interp\" \"$interp_arg\" \"$RUN\"; ");
        sb.append("else exec \"$interp\" \"$RUN\"; fi; ");
        sb.append("else exec /system/bin/sh \"$RUN\"; fi;; ");
        sb.append("env) case \"${interp_arg##*/}\" in ");
        sb.append("sh|bash|mksh|ash|dash|ksh|zsh) ");
        sb.append("if [ -x \"$interp\" ]; then ")
                .append("exec \"$interp\" \"$interp_arg\" \"$RUN\"; ");
        sb.append("else exec /system/bin/sh \"$RUN\"; fi;; ");
        sb.append("esac;; ");
        sb.append("esac; ");
        // 非 shell 解释器缺失时明确报错，不回退 sh 误执行脚本内容
        sb.append("if [ -n \"$interp\" ] && [ -x \"$interp\" ]; then ");
        sb.append("chmod 755 \"$SCRIPT\" 2>/dev/null; exec \"$RUN\"")
                .append("; ");
        sb.append("else echo \"解释器不可用: $interp\" >&2; exit 127")
                .append("; fi; ");
        sb.append("else exec /system/bin/sh \"$RUN\"")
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

    /** 最多读 maxBytes 字节就停，防 fork 炸弹下 children 文件
     *  数万 pid 全量读入再切分卡住调用方。 */
    private static byte[] readCapped(InputStream in, int maxBytes)
            throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while (bos.size() < maxBytes
                && (n = in.read(buf, 0,
                        Math.min(buf.length, maxBytes - bos.size()))) != -1) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /**
     * 解析 /proc/&lt;pid&gt;/stat，返回 {pgrp, starttime}，失败 null。
     * comm 可能含空格和括号，从最后一个 ')' 之后切分：
     * 其后第 1 个字段是 state（总第 3），pgrp 总第 5，
     * starttime 总第 22。纯函数便于单测。
     */
    static long[] parseProcStat(String stat) {
        if (stat == null) return null;
        int close = stat.lastIndexOf(')');
        if (close < 0 || close + 2 >= stat.length()) return null;
        String[] f = stat.substring(close + 2).trim().split("\\s+");
        if (f.length < 20) return null;
        try {
            return new long[]{Long.parseLong(f[2]), Long.parseLong(f[19])};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long[] readProcStat(int pid) {
        if (pid <= 0) return null;
        try (InputStream in = new FileInputStream("/proc/" + pid + "/stat")) {
            return parseProcStat(new String(readAll(in), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    /** /proc starttime，读不到返回 0（未知，不做身份判定）。 */
    static long procStartTime(int pid) {
        long[] s = readProcStat(pid);
        return s == null ? 0 : s[1];
    }

    /** /proc pgrp，读不到返回 -1。 */
    static int procPgid(int pid) {
        long[] s = readProcStat(pid);
        return s == null ? -1 : (int) s[0];
    }

    /**
     * 同步快照整棵后代（children 文件 BFS，上限 1024 防 UI 卡顿），
     * 每项 "pid:starttime"。必须在 destroy 根进程之前调用：
     * 根一死后代被收养，children 链就断了。读不到的分支跳过，
     * 杀树脚本在 su 下会再快照一遍补齐。
     */
    static List<String> snapshotTree(int rootPid) {
        List<String> out = new ArrayList<>();
        HashSet<Integer> seen = new HashSet<>();
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        // 队列与输出同限 1024：fork 炸弹下 children 可有数万
        // pid，只限输出仍会把数万 pid 排进队列，同步快照卡 UI。
        // seen 在入队时就记，同一 pid 不重复入队。
        if (rootPid > 0 && seen.add(rootPid)) queue.add(rootPid);
        while (!queue.isEmpty() && out.size() < 1024) {
            int p = queue.poll();
            out.add(p + ":" + procStartTime(p));
            if (queue.size() >= 1024) continue;
            try (InputStream in = new FileInputStream(
                    "/proc/" + p + "/task/" + p + "/children")) {
                // 4096 个 pid token 上限对应约 32KB，读入先封顶
                // 64KB，超出的 token 本来也会被上限丢弃。
                String text = new String(readCapped(in, 64 * 1024),
                        StandardCharsets.UTF_8);
                int tokens = 0;
                for (String tok : text.trim().split("\\s+")) {
                    if (tok.isEmpty()) continue;
                    if (++tokens > 4096 || queue.size() >= 1024) break;
                    try {
                        int child = Integer.parseInt(tok);
                        if (child > 0 && seen.add(child)) queue.add(child);
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /**
     * 把一项并入快照，按 pid 去重，优先保留非零 starttime。
     * 同一 pid 的 "pid:0" 与 "pid:真实值" 不能共存：0 表示
     * 身份未知，若与真实值并存，杀树时 pid 复用后 0 项会
     * 绕过身份核对误杀无关进程。返回快照是否变化。
     */
    static boolean mergeSnapshotEntry(List<String> snapshot, String entry) {
        long[] parsed = parseSnapshotEntry(entry);
        if (parsed == null) return false;
        for (int i = 0; i < snapshot.size(); i++) {
            long[] old = parseSnapshotEntry(snapshot.get(i));
            if (old == null || old[0] != parsed[0]) continue;
            if (old[1] <= 0 && parsed[1] > 0) {
                snapshot.set(i, entry);
                return true;
            }
            return false;
        }
        snapshot.add(entry);
        return true;
    }

    /**
     * 解析快照项 "pid:starttime"，返回 {pid, starttime}。
     * 格式不对返回 null。纯函数便于单测。
     */
    static long[] parseSnapshotEntry(String entry) {
        if (entry == null) return null;
        int colon = entry.indexOf(':');
        if (colon <= 0) return null;
        try {
            long pid = Long.parseLong(entry.substring(0, colon));
            long start = Long.parseLong(entry.substring(colon + 1));
            return pid > 0 ? new long[]{pid, start} : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 身份是否核实：记录的 starttime 必须大于 0，
     * 且与当前读到的 starttime 完全一致。
     * 未知身份不发冻结或解冻信号，防 pid 复用误伤。
     */
    static boolean identityVerified(long recordedStart, long currentStart) {
        return recordedStart > 0 && currentStart == recordedStart;
    }

    /** 对快照内身份核实的进程发信号，逐个发信号前复核。 */
    private static void signalSnapshot(List<String> snapshot, int signal) {
        if (!PtyNative.isAvailable()) return;
        for (String entry : snapshot) {
            long[] parsed = parseSnapshotEntry(entry);
            if (parsed == null) continue;
            int p = (int) parsed[0];
            // 核对与发信号之间仍有极小竞态窗口，无法完全消除；
            // 核对至少挡住快照后 pid 已被复用的情况。
            if (identityVerified(parsed[1], procStartTime(p))) {
                PtyNative.killPid(p, signal);
            }
        }
    }

    /**
     * SIGSTOP 冻结快照内进程，尽力而为。每个进程冻结前
     * 复核 starttime，身份未知或对不上就不冻结。
     * root 后代以应用 uid 可能停不动。
     */
    private static void freezeTree(List<String> snapshot) {
        signalSnapshot(snapshot, 19); // SIGSTOP
    }

    /**
     * SIGCONT 解冻快照内全部进程。每个进程解冻前复核
     * starttime。杀树每条退出路径都必须调用本方法，
     * 包括脚本失败、超时和身份核对退出。
     */
    private static void thawTree(List<String> snapshot) {
        signalSnapshot(snapshot, 18); // SIGCONT
    }

    static String killTreeCommand(int pid) {
        return killTreeCommand(pid, 0, -1, "");
    }

    /**
     * 按进程树杀。调用方（stop）已先同步快照+冻结并延后 destroy，
     * 本脚本再在 su/sh 下复核：先核根进程 starttime 身份
     * （pid 已复用则整棵不杀），记录 pgid、合并调用方快照与
     * 现场 collect 的后代（每项带 starttime，动手前逐个核对，
     * 防 pid 复用误杀），TERM 组+个体后 SIGCONT 解冻，
     * 之后多轮重快照 KILL 并复查残留。纯函数便于单测。
     *
     * @param expectedStart 根进程 starttime，0 = 身份未知，
     *                      不组杀、不按 pid 杀根，只杀身份核实的个体
     * @param knownPgid     调用方冻结前记录的 pgid，-1 = 现场查
     * @param knownSpec     调用方快照 "pid:starttime,..."，可空
     */
    static String killTreeCommand(int pid, long expectedStart,
                                  int knownPgid, String knownSpec) {
        String extra = knownSpec == null ? "" : knownSpec.replace(',', ' ');
        return "collect(){ p=\"$1\"; [ -d \"/proc/$p\" ] || return; "
                + "echo \"$p\"; "
                + "for c in $(cat \"/proc/$p/task/$p/children\" 2>/dev/null); do "
                + "collect \"$c\"; done; }; "
                + "st_of(){ sed 's/.*) //' \"/proc/$1/stat\" 2>/dev/null "
                + "| cut -d' ' -f20; }; "
                // 身份核对：starttime 必须非空非零且完全对上才
                // 动手。空/0 是身份未知，绝不放行：pid:0 与
                // pid:真实值并存时，pid 复用后 0 项会误杀无关
                // 进程。根身份未知（expectedStart=0）时组杀与
                // 最终按 pid KILL 同样不执行，只杀 known 中
                // 身份核实的个体；直系进程由 destroyDirect 的
                // 自有子进程句柄收尾。
                + "same(){ [ -n \"$2\" ] && [ \"$2\" != \"0\" ] "
                + "&& [ \"$(st_of \"$1\")\" = \"$2\" ]; }; "
                // known 按 pid 去重，优先非零 starttime，并丢弃
                // 身份未知（空/0）的项，防止 0 项与真实值并存
                // 绕过核对，也防止多轮展开让 known 无限膨胀。
                + "dedupe(){ printf '%s\\n' $known | awk -F: '"
                + "{p=$1;s=$2;if(!(p in best)"
                + "||((best[p]==\"\"||best[p]==\"0\")&&s!=\"\"&&s!=\"0\"))"
                + "best[p]=s}END{for(p in best)"
                + "if(best[p]!=\"\"&&best[p]!=\"0\")"
                + "printf \"%s:%s \",p,best[p]}'; }; "
                + "alive(){ [ -d \"/proc/$1\" ] || return 1; "
                + "st=$(sed 's/.*) //' \"/proc/$1/stat\" 2>/dev/null "
                + "| cut -d' ' -f1); [ \"$st\" != \"Z\" ]; }; "
                // 解冻全部已知进程：逐个核 starttime，身份未知
                // 或对不上不发信号。每条退出路径都要先解冻，
                // 不能把调用方冻结的后代晾在 SIGSTOP 状态。
                + "thaw(){ for e in $known; do p=${e%%:*}; s=${e#*:}; "
                + "if [ -n \"$s\" ] && [ \"$s\" != \"0\" ] "
                + "&& [ \"$(st_of \"$p\")\" = \"$s\" ]; then "
                + "kill -CONT \"$p\" 2>/dev/null; fi; done; }; "
                + "known=\"" + extra + "\"; "
                // 0) 根身份核对：pid 已复用则整棵不杀，
                //    但退出前先解冻调用方快照内的进程
                + "if [ \"" + expectedStart + "\" != \"0\" ] "
                + "&& [ -d \"/proc/" + pid + "\" ] "
                + "&& [ \"$(st_of " + pid + ")\" != \"" + expectedStart + "\" ]; "
                + "then thaw; exit 0; fi; "
                // 1) pgid：优先用调用方冻结前记录的，现场查兜底；
                //    合并调用方快照与现场后代，统一成 pid:starttime
                + "pgid=" + (knownPgid > 0 ? String.valueOf(knownPgid)
                        : "$(ps -o pgid= -p " + pid
                                + " 2>/dev/null | tr -d ' ')") + "; "
                + "for p in $(collect " + pid + "); do "
                + "known=\"$known $p:$(st_of \"$p\")\"; done; "
                + "known=$(dedupe); "
                // 2) TERM：核实是组长才组杀（抓已 reparent 的同组
                //    后代），个体 TERM 前核身份，覆盖 setsid 后代；
                //    随后 SIGCONT 解冻，让冻结进程收到 TERM
                + "if [ \"$pgid\" = \"" + pid + "\" ] "
                + "&& same " + pid + " " + expectedStart + "; then "
                + "kill -TERM -" + pid + " 2>/dev/null; fi; "
                + "for e in $known; do p=${e%%:*}; s=${e#*:}; "
                + "if same \"$p\" \"$s\"; then kill -TERM \"$p\" 2>/dev/null; fi; "
                + "done; "
                + "thaw; "
                + "sleep 0.3; "
                // 3) 多轮：从所有已知 pid 重新展开后代（新 fork），
                //    KILL 前逐个核身份，复查残留
                + "round=0; while [ $round -lt 4 ]; do "
                + "round=$((round+1)); "
                + "expanded=\"\"; for e in $known; do p=${e%%:*}; "
                + "for c in $(collect \"$p\"); do "
                + "expanded=\"$expanded $c:$(st_of \"$c\")\"; done; done; "
                + "known=\"$known $expanded\"; known=$(dedupe); "
                + "survivors=\"\"; for e in $known; do p=${e%%:*}; s=${e#*:}; "
                + "if alive \"$p\" && same \"$p\" \"$s\"; then "
                + "survivors=\"$survivors $e\"; fi; done; "
                + "if [ -z \"$survivors\" ]; then break; fi; "
                + "if [ \"$pgid\" = \"" + pid + "\" ] "
                + "&& same " + pid + " " + expectedStart + "; then "
                + "kill -KILL -" + pid + " 2>/dev/null; fi; "
                + "for e in $survivors; do p=${e%%:*}; "
                + "kill -KILL \"$p\" 2>/dev/null; done; "
                + "sleep 0.2; done; "
                + "if same " + pid + " " + expectedStart + "; then "
                + "kill -KILL " + pid + " 2>/dev/null; fi; true";
    }

    /**
     * 异步跑杀树脚本；无论成功、失败还是 5 秒超时，结束时都执行
     * {@code after}（destroy 直系进程+解冻）。destroy 必须等
     * 本脚本完成，否则根进程先死、后代逃逸（见 stop 注释）。
     */
    private static void killTree(Context context, boolean asRoot, int pid,
                                 long expectedStart, int pgid,
                                 String knownSpec, Runnable after) {
        if (expectedStart <= 0) {
            // 根身份未知不按 pid 杀树（见 stop），直接收尾。
            if (after != null) after.run();
            return;
        }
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
                    argv = Arrays.asList(su, "-c", killTreeCommand(
                            pid, expectedStart, pgid, knownSpec));
                } else {
                    argv = Arrays.asList("sh", "-c", killTreeCommand(
                            pid, expectedStart, pgid, knownSpec));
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
            } finally {
                // 快照/杀树已结束（或失败超时）：这时才 destroy
                // 直系进程并解冻，顺序不倒置
                if (after != null) {
                    try {
                        after.run();
                    } catch (Exception ignored) {
                    }
                }
            }
        }, "script-kill-tree");
        // 线程起不来时也不能把冻结的进程晾着：直接走 destroy
        t.setDaemon(true);
        try {
            t.start();
        } catch (Exception e) {
            if (after != null) {
                try {
                    after.run();
                } catch (Exception ignored) {
                }
            }
        }
    }

}
