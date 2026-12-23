package io.github.abdurazaaqmohammed.feature.files;

/**
 * libmp_pty.so 的 JNI 桥：伪终端创建/读写/等待/发信号。
 */
final class PtyNative {

    private static final boolean LOADED;

    static {
        boolean ok;
        try {
            System.loadLibrary("mp_pty");
            ok = true;
        } catch (Throwable t) {
            ok = false;
        }
        LOADED = ok;
    }

    private PtyNative() {
    }

    static boolean isAvailable() {
        return LOADED;
    }

    /**
     * 在新伪终端里启动 argv，返回 master fd；pidOut[0] 写入子进程 pid。
     * 失败返回 -1。
     */
    static native int create(String[] argv, String cwd, int[] pidOut);

    /** 从 master fd 读一块数据，返回字节数，EOF/错误返回 -1。 */
    static native int readFd(int fd, byte[] buf);

    /** 向 master fd 写数据（脚本的 stdin），返回写入字节数。 */
    static native int writeFd(int fd, byte[] buf, int len);

    static native void closeFd(int fd);

    /** waitpid，返回退出码；被信号杀死返回 128+信号号。 */
    static native int waitPid(int pid);

    /** 带期限 waitpid：超时返回 -999（子进程仍在运行）。 */
    static native int waitPidTimeout(int pid, int timeoutMs);

    static native void killPid(int pid, int signal);
}
