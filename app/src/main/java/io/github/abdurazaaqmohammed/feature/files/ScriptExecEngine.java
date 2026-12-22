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
 * 脚本执行引擎：三种通道（伪终端 / 管道 / 原生 su）× ROOT。
 *
 * <ul>
 *   <li><b>伪终端</b>：libmp_pty.so 在真 tty 上启动脚本，isatty、颜色、
 *       交互式 read 都正常；stdout/stderr 合并在 tty 上。</li>
 *       它的 main() 作为中继进程，脚本的父进程是辅助进程而不是应用本身；
 *       部署或拉起失败时自动退回管道模式并给出提示。</li>
 *   <li><b>管道</b>：普通 Process，stdout/stderr 分流读取。</li>
 *   <li><b>原生 su</b>：原生启动器 libmp_exec.so 在 C 里做环境/chdir/
 *       嗅探/组 argv 并 execve 目标，不启动 sh 包装、不生成 shell
 *       子进程；ROOT 时经 su 全局命名空间以 exec 方式拉起启动器，
 *       未勾 ROOT 时以应用 uid 直接跑启动器。stdin/stdout/stderr
 *       管道回传（输入行缓冲与管道模式一致）。</li>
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

        private Running(Context context, ScriptExecOptions options) {
            this.context = context;
            this.options = options;
        }

        /** 阻塞等待结束，返回退出码。必须在后台线程调用。 */
        int awaitExit() {
            int exit = 1;
            try {
                if (ptyFd >= 0) {
                    exit = PtyNative.waitPid(pid);
                } else if (process != null) {
                    exit = process.waitFor();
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

        /** 停止脚本：先按进程树 TERM，稍后 KILL 兜底。 */
        public void stop() {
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

        /** 向进程 stdin 写数据：伪终端写 master fd，管道写 process stdin。 */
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
    public static Running start(Context context, File script,
                                ScriptExecOptions options, Listener listener)
            throws IOException {
        Running running = new Running(context, options);
        String cwd = script.getParent();
        String shellCommand = buildShellCommand(
                script.getAbsolutePath(), cwd, options.arguments, options.useRoot);

        switch (options.mode) {
            case NATIVE_SU:
                if (startNativeSu(context, script, options, cwd, running, listener)) {
                    return running;
                }
                listener.onNotice("[native] launcher unavailable, falling back to pipe mode\n");
                startPipe(context, options, shellCommand, cwd, running, listener);
                return running;
            case PTY:
                if (startPty(context, options, shellCommand, cwd, running, listener)) {
                    return running;
                }
                listener.onNotice("[pty] unavailable, falling back to pipe mode\n");
                startPipe(context, options, shellCommand, cwd, running, listener);
                return running;
            case PIPE:
            default:
                startPipe(context, options, shellCommand, cwd, running, listener);
                return running;
        }
    }

    // ------------------------------------------------------------ modes

    private static boolean startPty(Context context, ScriptExecOptions options,
                                    String shellCommand, String cwd,
                                    Running running, Listener listener) {
        if (!PtyNative.isAvailable()) return false;
        List<String> argv = wrapForRoot(context, options,
                Arrays.asList("sh", "-c", shellCommand));
        int[] pidOut = new int[1];
        int fd = PtyNative.create(argv.toArray(new String[0]), cwd, pidOut);
        if (fd < 0) return false;
        running.ptyFd = fd;
        running.pid = pidOut[0];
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

    private static void startPipe(Context context, ScriptExecOptions options,
                                  String shellCommand, String cwd,
                                  Running running, Listener listener) throws IOException {
        List<String> argv = new ArrayList<>();
        argv.addAll(wrapForRoot(context, options,
                Arrays.asList("sh", "-c", shellCommand)));
        startProcess(argv, cwd, running, listener);
    }

    /**
     * 原生 su 模式：直接 exec 原生启动器 libmp_exec.so（jniLibs 随 APK
     * 分发，legacy packaging 解压到 nativeLibraryDir，该目录可 exec）。
     * ROOT 时 wrapForRoot 以 su -c 'exec <启动器> ...' 拉起，exec 后
     * shell 被启动器替换、不留作父进程；启动器再 execve 目标，进程树
     * MP → su → 启动器 →(execve) 目标，无 shell 子进程层。
     * 启动器缺失返回 false，由调用方回退管道模式。
     */
    private static boolean startNativeSu(Context context, File script,
                                         ScriptExecOptions options, String cwd,
                                         Running running, Listener listener) {
        String launcher = nativeLauncherPath(context);
        if (launcher == null) return false;
        List<String> argv = wrapForRoot(context, options, buildNativeArgv(
                launcher, script.getAbsolutePath(),
                splitShellWords(options.arguments), options.useRoot));
        try {
            startProcess(argv, cwd, running, listener);
            return true;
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
                                        List<String> args, boolean useRoot) {
        List<String> argv = new ArrayList<>();
        argv.add(launcher);
        if (useRoot) argv.add("--root");
        argv.add("--");
        argv.add(scriptPath);
        if (args != null) argv.addAll(args);
        return argv;
    }

    private static void startProcess(List<String> argv, String cwd,
                                     Running running, Listener listener)
            throws IOException {
        ProcessBuilder pb = new ProcessBuilder(argv);
        if (cwd != null) {
            File dir = new File(cwd);
            if (dir.isDirectory()) pb.directory(dir);
        }
        Process p = pb.start();
        running.process = p;
        // stdin 保持可写：终端键盘栏/软键盘输入经 writeInput 写入
        pump(p.getInputStream(), listener, false);
        pump(p.getErrorStream(), listener, true);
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
        if (!options.useRoot) return argv;
        StringBuilder cmd = new StringBuilder("exec");
        for (String a : argv) {
            cmd.append(' ').append(ShellQuote.escapeShellArg(a));
        }
        return globalSuArgv(context, cmd.toString());
    }

    enum SuMode { MOUNT_MASTER, DASH_M, NSENTER, PLAIN }

    private static volatile SuMode cachedSuMode;
    private static volatile String cachedSuBinary;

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
     * 探测 su 支持哪种全局命名空间方式：逐个试 id -u，输出 0 才算支持，
     * 结果按 su 路径缓存、进程内只探一次。
     */
    static synchronized SuMode probeSuMode(String su) {
        if (cachedSuMode != null && su.equals(cachedSuBinary)) {
            return cachedSuMode;
        }
        SuMode result = SuMode.PLAIN;
        for (SuMode mode : new SuMode[]{
                SuMode.MOUNT_MASTER, SuMode.DASH_M, SuMode.NSENTER}) {
            if (probeOne(su, mode)) {
                result = mode;
                break;
            }
        }
        cachedSuMode = result;
        cachedSuBinary = su;
        return result;
    }

    private static boolean probeOne(String su, SuMode mode) {
        try {
            Process process = new ProcessBuilder(buildSuArgv(su, mode, "id -u"))
                    .redirectErrorStream(true).start();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try {
                    byte[] buf = new byte[1024];
                    int n;
                    while ((n = process.getInputStream().read(buf)) != -1) {
                        bos.write(buf, 0, n);
                    }
                } catch (Exception ignored) {
                }
            }, "mp-su-probe");
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroy();
                return false;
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
        return buildShellCommand(scriptPath, cwd, "");
    }

    /**
     * 同上，另带启动参数：参数先按 shell 词法拆分、逐个安全引用后
     * 用 {@code set --} 放进位置参数，ELF 与 sh 两种 exec 都以
     * {@code "$@"} 原样转发；参数为空时命令与无参数版完全一致。
     */
    static String buildShellCommand(String scriptPath, String cwd, String arguments) {
        return buildShellCommand(scriptPath, cwd, arguments, false);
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
                                    String arguments, boolean useRoot) {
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
        List<String> args = splitShellWords(arguments);
        if (!args.isEmpty()) {
            sb.append("set --");
            for (String arg : args) {
                sb.append(' ').append(ShellQuote.escapeShellArg(arg));
            }
            sb.append("; ");
        }
        String forward = args.isEmpty() ? "" : " \"$@\"";
        sb.append("case \"$SCRIPT\" in */*) RUN=\"$SCRIPT\";; ")
                .append("*) RUN=\"./$SCRIPT\";; esac; ");
        // 有些 .sh 实际是 ELF 二进制（如驱动加载器），用 sh 解释会满屏乱码报错；
        // 先嗅探文件头：ELF 直接 exec；带 shebang 且解释器可用也直接 exec
        // （内核按 shebang 拉起）；其余才交给 /system/bin/sh。
        sb.append("magic=$(head -c 4 \"$SCRIPT\" 2>/dev/null); ");
        sb.append("prefix=$(head -c 2 \"$SCRIPT\" 2>/dev/null); ");
        sb.append("if [ \"$magic\" = \"$(printf '\\177ELF')\" ]; then ");
        sb.append("chmod 755 \"$SCRIPT\" 2>/dev/null; exec \"$RUN\"")
                .append(forward).append("; ");
        sb.append("elif [ \"$prefix\" = \"#!\" ]; then ");
        sb.append("interp=$(head -n 1 \"$SCRIPT\" 2>/dev/null | cut -c 3- ")
                .append("| sed 's/^ *//;s/ .*//'); ");
        sb.append("if [ -n \"$interp\" ] && [ -x \"$interp\" ]; then ");
        sb.append("chmod 755 \"$SCRIPT\" 2>/dev/null; exec \"$RUN\"")
                .append(forward).append("; ");
        sb.append("else exec /system/bin/sh \"$SCRIPT\"").append(forward)
                .append("; fi; ");
        sb.append("else exec /system/bin/sh \"$SCRIPT\"").append(forward)
                .append("; fi");
        return sb.toString();
    }

    /**
     * 把启动参数原文按 POSIX shell 词法拆成 argv：空白分隔，单引号内
     * 全字面，双引号内 {@code \" \\ \$ \`} 转义，反斜杠转义下一字符。
     * 引号未闭合时宽容地把剩余内容当作该参数（不报错、不丢字）。
     * 纯函数，便于单测。
     */
    static List<String> splitShellWords(String input) {
        List<String> words = new ArrayList<>();
        if (input == null) return words;
        StringBuilder cur = new StringBuilder();
        boolean inWord = false;
        int i = 0;
        int n = input.length();
        while (i < n) {
            char c = input.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                if (inWord) {
                    words.add(cur.toString());
                    cur.setLength(0);
                    inWord = false;
                }
                i++;
            } else if (c == '\'') {
                inWord = true;
                i++;
                while (i < n && input.charAt(i) != '\'') {
                    cur.append(input.charAt(i));
                    i++;
                }
                if (i < n) i++; // 跳过闭合单引号
            } else if (c == '"') {
                inWord = true;
                i++;
                while (i < n && input.charAt(i) != '"') {
                    char d = input.charAt(i);
                    if (d == '\\' && i + 1 < n) {
                        char next = input.charAt(i + 1);
                        if (next == '"' || next == '\\' || next == '$'
                                || next == '`' || next == '\n') {
                            if (next != '\n') cur.append(next);
                            i += 2;
                            continue;
                        }
                    }
                    cur.append(d);
                    i++;
                }
                if (i < n) i++; // 跳过闭合双引号
            } else if (c == '\\') {
                inWord = true;
                if (i + 1 < n) {
                    char next = input.charAt(i + 1);
                    if (next != '\n') cur.append(next);
                    i += 2;
                } else {
                    cur.append('\\');
                    i++;
                }
            } else {
                inWord = true;
                cur.append(c);
                i++;
            }
        }
        if (inWord) words.add(cur.toString());
        return words;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /** 按进程树杀：先 TERM 整棵，短暂等待后 KILL 兜底。纯函数便于单测。 */
    static String killTreeCommand(int pid) {
        return "kill_tree(){ p=\"$1\"; [ -d \"/proc/$p\" ] || return; "
                + "for c in $(cat \"/proc/$p/task/$p/children\" 2>/dev/null); do "
                + "kill_tree \"$c\"; done; kill -TERM \"$p\" 2>/dev/null; }; "
                + "kill_tree " + pid + "; sleep 0.3; "
                + "kill -KILL -" + pid + " 2>/dev/null; kill -KILL " + pid
                + " 2>/dev/null; true";
    }

    private static void killTree(Context context, boolean asRoot, int pid) {
        Thread t = new Thread(() -> {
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
                Process p = new ProcessBuilder(argv).redirectErrorStream(true).start();
                readAll(p.getInputStream());
                p.waitFor();
            } catch (Exception ignored) {
            }
        }, "script-kill-tree");
        t.setDaemon(true);
        t.start();
    }
}
