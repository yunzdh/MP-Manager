/*
 * mp_pty: script execution helper for MP-Manager.
 *
 * Two roles in one shared library:
 *  1. JNI bridge (PtyNative) - spawn a command on a real pseudo-terminal
 *     (伪终端 mode) and relay its output.
 *  2. main() - when the .so is deployed to app storage and launched through
 *     the system linker (pipeso mode), it acts as a small relay process:
 *     forks the command with pipes, forwards stdin/stdout/stderr and exits
 *     with the command's exit code. The script's parent is this helper,
 *     not the app process.
 *
 * Written from scratch for MP-Manager (GPL-3.0, same as the project).
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

/* ------------------------------------------------------------------ */
/* helpers                                                             */
/* ------------------------------------------------------------------ */

static int exit_code_of(int status) {
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 1;
}


/* Close every fd >= first so the script does not inherit the app's
 * sockets, databases and other terminals. close_range(2) when the
 * kernel has it, /proc/self/fd scan otherwise. */
static void close_fds_from(int first) {
#ifdef SYS_close_range
    if (syscall(SYS_close_range, (unsigned) first, ~0U, 0) == 0) return;
#endif
    /* Fallback: scan /proc/self/fd (the dir fd itself is closed last). */
    int dir = open("/proc/self/fd", O_RDONLY | O_DIRECTORY);
    if (dir >= 0) {
        char buf[4096];
        ssize_t n;
        while ((n = syscall(SYS_getdents64, dir, buf, sizeof(buf))) > 0) {
            ssize_t off = 0;
            while (off < n) {
                /* struct linux_dirent64: ino(8) off(8) reclen(2) type(1) name */
                unsigned short reclen;
                memcpy(&reclen, buf + off + 16, sizeof(reclen));
                const char *name = buf + off + 19;
                if (name[0] >= '0' && name[0] <= '9') {
                    int fd = atoi(name);
                    if (fd >= first && fd != dir) close(fd);
                }
                off += reclen;
            }
        }
        close(dir);
        return;
    }
    long max = sysconf(_SC_OPEN_MAX);
    if (max < 0 || max > 65536) max = 65536;
    for (long fd = first; fd < max; fd++) close((int) fd);
}

/* Close every fd > STDERR except the keep[] list (relay parent). */
static void close_fds_except(const int *keep, int keepCount) {
    int dir = open("/proc/self/fd", O_RDONLY | O_DIRECTORY);
    if (dir < 0) return;
    char buf[4096];
    ssize_t n;
    while ((n = syscall(SYS_getdents64, dir, buf, sizeof(buf))) > 0) {
        ssize_t off = 0;
        while (off < n) {
            unsigned short reclen;
            memcpy(&reclen, buf + off + 16, sizeof(reclen));
            const char *name = buf + off + 19;
            if (name[0] >= '0' && name[0] <= '9') {
                int fd = atoi(name);
                int kept = (fd == dir);
                for (int k = 0; k < keepCount; k++) {
                    if (fd == keep[k]) kept = 1;
                }
                if (fd > STDERR_FILENO && !kept) close(fd);
            }
            off += reclen;
        }
    }
    close(dir);
}

static int set_nonblock(int fd) {
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0) return -1;
    return fcntl(fd, F_SETFL, flags | O_NONBLOCK);
}

/* ------------------------------------------------------------------ */
/* JNI: pseudo-terminal                                                */
/* ------------------------------------------------------------------ */

JNIEXPORT jint JNICALL
Java_io_github_abdurazaaqmohammed_feature_files_PtyNative_create(
        JNIEnv *env, jclass clazz, jobjectArray argv, jstring cwd,
        jintArray pidOut) {
    (void) clazz;
    int argc = (*env)->GetArrayLength(env, argv);
    if (argc <= 0) return -1;
    char **args = calloc((size_t) argc + 1, sizeof(char *));
    if (!args) return -1;
    for (int i = 0; i < argc; i++) {
        jstring s = (*env)->GetObjectArrayElement(env, argv, i);
        const char *utf = s ? (*env)->GetStringUTFChars(env, s, NULL) : NULL;
        args[i] = utf ? strdup(utf) : strdup("");
        if (utf) (*env)->ReleaseStringUTFChars(env, s, utf);
        if (s) (*env)->DeleteLocalRef(env, s);
    }
    const char *cwdUtf = cwd ? (*env)->GetStringUTFChars(env, cwd, NULL) : NULL;
    char *cwdCopy = cwdUtf ? strdup(cwdUtf) : NULL;
    if (cwdUtf) (*env)->ReleaseStringUTFChars(env, cwd, cwdUtf);

    int master = posix_openpt(O_RDWR | O_NOCTTY);
    if (master < 0 || grantpt(master) != 0 || unlockpt(master) != 0) {
        if (master >= 0) close(master);
        goto fail;
    }
    char *slaveName = ptsname(master);
    if (!slaveName) {
        close(master);
        goto fail;
    }
    /* Sane window size so line wrapping / progress bars behave. */
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_col = 120;
    ws.ws_row = 40;
    ioctl(master, TIOCSWINSZ, &ws);

    pid_t pid = fork();
    if (pid < 0) {
        close(master);
        goto fail;
    }
    if (pid == 0) {
        /* child */
        close(master);
        setsid(); /* new session so the slave tty can be controlling */
        int slave = open(slaveName, O_RDWR);
        if (slave < 0) _exit(127);
        ioctl(slave, TIOCSCTTY, 0);
        /* Sane erase handling: VERASE is DEL, echo erases the character,
         * and control characters do not echo as ^X. Without this, a
         * backspace can echo as ^? and the line only grows. */
        struct termios tio;
        if (tcgetattr(slave, &tio) == 0) {
            tio.c_cc[VERASE] = 0x7f;
            tio.c_lflag |= ECHOE;
#ifdef ECHOCTL
            tio.c_lflag &= ~ECHOCTL;
#endif
#ifdef IUTF8
            tio.c_iflag |= IUTF8;
#endif
            tcsetattr(slave, TCSANOW, &tio);
        }
        dup2(slave, STDIN_FILENO);
        dup2(slave, STDOUT_FILENO);
        dup2(slave, STDERR_FILENO);
        if (slave > STDERR_FILENO) close(slave);
        close_fds_from(STDERR_FILENO + 1);
        if (cwdCopy && cwdCopy[0]) {
            if (chdir(cwdCopy) != 0) { /* keep inherited cwd */ }
        }
        setenv("TERM", "xterm-256color", 1);
        execvp(args[0], args);
        _exit(127);
    }
    /* parent */
    if (pidOut && (*env)->GetArrayLength(env, pidOut) > 0) {
        jint p = (jint) pid;
        (*env)->SetIntArrayRegion(env, pidOut, 0, 1, &p);
    }
    for (int i = 0; i < argc; i++) free(args[i]);
    free(args);
    free(cwdCopy);
    return master;

fail:
    for (int i = 0; i < argc; i++) free(args[i]);
    free(args);
    free(cwdCopy);
    return -1;
}

JNIEXPORT jint JNICALL
Java_io_github_abdurazaaqmohammed_feature_files_PtyNative_readFd(
        JNIEnv *env, jclass clazz, jint fd, jbyteArray buf) {
    (void) clazz;
    jsize cap = (*env)->GetArrayLength(env, buf);
    jbyte *bytes = (*env)->GetByteArrayElements(env, buf, NULL);
    if (!bytes) return -1;
    ssize_t n;
    do {
        n = read(fd, bytes, (size_t) cap);
    } while (n < 0 && errno == EINTR);
    (*env)->ReleaseByteArrayElements(env, buf, bytes, 0);
    return (jint) n;
}

JNIEXPORT jint JNICALL
Java_io_github_abdurazaaqmohammed_feature_files_PtyNative_writeFd(
        JNIEnv *env, jclass clazz, jint fd, jbyteArray buf, jint len) {
    (void) clazz;
    jbyte *bytes = (*env)->GetByteArrayElements(env, buf, NULL);
    if (!bytes) return -1;
    ssize_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, bytes + off, (size_t) (len - off));
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        off += n;
    }
    (*env)->ReleaseByteArrayElements(env, buf, bytes, JNI_ABORT);
    return (jint) off;
}

JNIEXPORT void JNICALL
Java_io_github_abdurazaaqmohammed_feature_files_PtyNative_closeFd(
        JNIEnv *env, jclass clazz, jint fd) {
    (void) env;
    (void) clazz;
    if (fd >= 0) close(fd);
}

JNIEXPORT jint JNICALL
Java_io_github_abdurazaaqmohammed_feature_files_PtyNative_waitPid(
        JNIEnv *env, jclass clazz, jint pid) {
    (void) env;
    (void) clazz;
    int status = 0;
    pid_t r;
    do {
        r = waitpid((pid_t) pid, &status, 0);
    } while (r < 0 && errno == EINTR);
    if (r < 0) return 1;
    return exit_code_of(status);
}

/* waitpid with a deadline: returns exit code, or -999 on timeout
 * (child still running / not reaped). Lets awaitExit give up instead
 * of hanging forever after a stop that failed to kill the tree. */
JNIEXPORT jint JNICALL
Java_io_github_abdurazaaqmohammed_feature_files_PtyNative_waitPidTimeout(
        JNIEnv *env, jclass clazz, jint pid, jint timeoutMs) {
    (void) env;
    (void) clazz;
    struct timespec start;
    clock_gettime(CLOCK_MONOTONIC, &start);
    for (;;) {
        int status = 0;
        pid_t r = waitpid((pid_t) pid, &status, WNOHANG);
        if (r == (pid_t) pid) return exit_code_of(status);
        if (r < 0 && errno != EINTR) return 1;
        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        long elapsed = (now.tv_sec - start.tv_sec) * 1000
                + (now.tv_nsec - start.tv_nsec) / 1000000;
        if (elapsed >= timeoutMs) return -999;
        struct timespec nap = {0, 50 * 1000 * 1000};
        nanosleep(&nap, NULL);
    }
}

JNIEXPORT void JNICALL
Java_io_github_abdurazaaqmohammed_feature_files_PtyNative_killPid(
        JNIEnv *env, jclass clazz, jint pid, jint signal_) {
    (void) env;
    (void) clazz;
    if (pid > 0) kill((pid_t) pid, (int) signal_);
}

/* ------------------------------------------------------------------ */
/* main(): pipeso relay                                                */
/*                                                                     */
/* Usage: libmp_pty.so [--cwd DIR] -- cmd [args...]      */
/* Relays stdin/stdout/stderr between the caller and the command and   */
/* exits with the command's exit code.                                 */
/* ------------------------------------------------------------------ */

/*
 * Non-blocking bidirectional relay. The old version did blocking
 * writes inside a single poll loop: one full pipe (e.g. the caller
 * stopped reading stdout) stalled every other direction and could
 * deadlock. Each direction now has its own buffer; we only read
 * when the buffer has room and only write when poll says POLLOUT.
 * SIGPIPE is ignored by main() so a closed downstream reports EPIPE
 * here instead of killing the relay and orphaning the child.
 *
 * Exit detection does not rely on EOF alone: the child is reaped via
 * waitpid(WNOHANG) on a poll timeout, so a grandchild holding the
 * output pipes open cannot keep the relay alive forever. After the
 * child exits we drain remaining output for a bounded grace period.
 * Returns the child's exit code.
 */
#define RELAY_BUF_SIZE 65536
#define RELAY_DRAIN_GRACE_MS 2000

struct relay_dir {
    int src;
    int dst;
    char buf[RELAY_BUF_SIZE];
    size_t head; /* first unsent byte */
    size_t tail; /* one past last buffered byte */
    int srcOpen;
    int dstOpen;
};

static long monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000L + ts.tv_nsec / 1000000L;
}

static int relay(int childStdin, int childStdout, int childStderr, pid_t childPid) {
    struct relay_dir dirs[3] = {
            {STDIN_FILENO, childStdin, {0}, 0, 0, 1, 1},
            {childStdout, STDOUT_FILENO, {0}, 0, 0, 1, 1},
            {childStderr, STDERR_FILENO, {0}, 0, 0, 1, 1},
    };
    for (int i = 0; i < 3; i++) {
        set_nonblock(dirs[i].src);
        set_nonblock(dirs[i].dst);
    }
    int childStatus = 0;
    int childExited = 0;
    long drainDeadline = 0;
    long killDeadline = 0; /* downstream gone: TERM sent, KILL after this */

    for (;;) {
        if (!childExited) {
            pid_t r = waitpid(childPid, &childStatus, WNOHANG);
            if (r == childPid || (r < 0 && errno == ECHILD)) {
                childExited = 1;
                drainDeadline = monotonic_ms() + RELAY_DRAIN_GRACE_MS;
                /* Child is gone: stop forwarding stdin to it. */
                if (dirs[0].dstOpen) {
                    close(dirs[0].dst);
                    dirs[0].dstOpen = 0;
                }
                dirs[0].srcOpen = 0;
            }
        }
        int anyOpen = 0;
        for (int i = 0; i < 3; i++) {
            if (dirs[i].srcOpen || dirs[i].head < dirs[i].tail) anyOpen = 1;
        }
        if (!anyOpen && childExited) break;
        if (childExited && monotonic_ms() >= drainDeadline) break;
        if (!childExited && killDeadline
                && monotonic_ms() >= killDeadline) {
            kill(childPid, SIGKILL);
            killDeadline = monotonic_ms() + RELAY_DRAIN_GRACE_MS;
        }

        struct pollfd fds[6];
        for (int i = 0; i < 3; i++) {
            fds[i].fd = -1;
            fds[i].events = 0;
            fds[i].revents = 0;
            fds[i + 3].fd = -1;
            fds[i + 3].events = 0;
            fds[i + 3].revents = 0;
            if (dirs[i].srcOpen && dirs[i].dstOpen
                    && dirs[i].tail < RELAY_BUF_SIZE) {
                fds[i].fd = dirs[i].src;
                fds[i].events = POLLIN;
            }
            if (dirs[i].dstOpen && dirs[i].head < dirs[i].tail) {
                fds[i + 3].fd = dirs[i].dst;
                fds[i + 3].events = POLLOUT;
            }
        }
        int r = poll(fds, 6, 200);
        if (r < 0) {
            if (errno == EINTR) continue;
            break;
        }
        for (int i = 0; i < 3; i++) {
            struct relay_dir *d = &dirs[i];
            if (fds[i].fd >= 0
                    && (fds[i].revents & (POLLIN | POLLHUP | POLLERR))) {
                if (d->head > 0) { /* compact before reading more */
                    memmove(d->buf, d->buf + d->head, d->tail - d->head);
                    d->tail -= d->head;
                    d->head = 0;
                }
                ssize_t n = read(d->src, d->buf + d->tail,
                                 RELAY_BUF_SIZE - d->tail);
                if (n > 0) {
                    d->tail += (size_t) n;
                } else if (n == 0 || (errno != EAGAIN && errno != EWOULDBLOCK
                                      && errno != EINTR)) {
                    d->srcOpen = 0;
                    if (i == 0 && d->dstOpen && d->head >= d->tail) {
                        close(d->dst); /* EOF to child stdin */
                        d->dstOpen = 0;
                    }
                }
            }
            if (fds[i + 3].fd >= 0
                    && (fds[i + 3].revents & (POLLOUT | POLLHUP | POLLERR))
                    && d->head < d->tail) {
                ssize_t n = write(d->dst, d->buf + d->head,
                                  d->tail - d->head);
                if (n > 0) {
                    d->head += (size_t) n;
                    if (d->head >= d->tail) {
                        d->head = 0;
                        d->tail = 0;
                        if (i == 0 && !d->srcOpen && d->dstOpen) {
                            close(d->dst);
                            d->dstOpen = 0;
                        }
                    }
                } else if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK
                           && errno != EINTR) {
                    /* Downstream closed (EPIPE etc.): drop this
                     * direction, keep relaying the others. */
                    d->dstOpen = 0;
                    d->srcOpen = 0;
                    d->head = 0;
                    d->tail = 0;
                    if (i != 0) {
                        /* Caller stopped reading: terminate the child
                         * instead of leaving it blocked on a full pipe
                         * (and the relay waiting forever). */
                        if (!childExited && !killDeadline) {
                            kill(childPid, SIGTERM);
                            killDeadline = monotonic_ms()
                                    + RELAY_DRAIN_GRACE_MS;
                        }
                        /* Stdin forwarding is pointless now. */
                        if (dirs[0].dstOpen) {
                            close(dirs[0].dst);
                            dirs[0].dstOpen = 0;
                        }
                        dirs[0].srcOpen = 0;
                    }
                }
            }
        }
    }
    if (!childExited) {
        int status = 0;
        pid_t r;
        do {
            r = waitpid(childPid, &status, 0);
        } while (r < 0 && errno == EINTR);
        if (r < 0) return 1;
        return exit_code_of(status);
    }
    return exit_code_of(childStatus);
}

/* Default visibility: the system linker must find main() in pipeso mode
 * even though the library is built with -fvisibility=hidden. */
__attribute__((visibility("default")))
int main(int argc, char **argv) {
    /* A closed downstream must report EPIPE, not kill the relay and
     * orphan the script process. */
    signal(SIGPIPE, SIG_IGN);
    const char *cwd = NULL;
    int i = 1;
    while (i < argc) {
        if (strcmp(argv[i], "--cwd") == 0 && i + 1 < argc) {
            cwd = argv[++i];
            i++;
        } else if (strcmp(argv[i], "--") == 0) {
            i++;
            break;
        } else {
            break;
        }
    }
    if (i >= argc) {
        fprintf(stderr, "mp_pipeso: no command\n");
        return 127;
    }

    int inPipe[2], outPipe[2], errPipe[2];
    if (pipe2(inPipe, O_CLOEXEC) != 0 || pipe2(outPipe, O_CLOEXEC) != 0
            || pipe2(errPipe, O_CLOEXEC) != 0) {
        fprintf(stderr, "mp_pipeso: pipe failed: %s\n", strerror(errno));
        return 127;
    }

    pid_t pid = fork();
    if (pid < 0) {
        fprintf(stderr, "mp_pipeso: fork failed: %s\n", strerror(errno));
        return 127;
    }
    if (pid == 0) {
        /* child: the actual script process */
        dup2(inPipe[0], STDIN_FILENO);
        dup2(outPipe[1], STDOUT_FILENO);
        dup2(errPipe[1], STDERR_FILENO);
        close(inPipe[0]); close(inPipe[1]);
        close(outPipe[0]); close(outPipe[1]);
        close(errPipe[0]); close(errPipe[1]);
        close_fds_from(STDERR_FILENO + 1);
        signal(SIGPIPE, SIG_DFL);
        if (cwd && cwd[0]) {
            if (chdir(cwd) != 0) { /* keep inherited cwd */ }
        }
        execvp(argv[i], &argv[i]);
        fprintf(stderr, "mp_pipeso: exec %s failed: %s\n", argv[i], strerror(errno));
        _exit(127);
    }

    /* parent: relay */
    close(inPipe[0]);
    close(outPipe[1]);
    close(errPipe[1]);
    /* Drop fds inherited from the app, keep only stdio + relay pipes. */
    {
        int keep[3] = {inPipe[1], outPipe[0], errPipe[0]};
        close_fds_except(keep, 3);
    }
    int code = relay(inPipe[1], outPipe[0], errPipe[0], pid);
    close(outPipe[0]);
    close(errPipe[0]);
    return code;
}
