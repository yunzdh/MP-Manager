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
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

/* ------------------------------------------------------------------ */
/* helpers                                                             */
/* ------------------------------------------------------------------ */

static int exit_code_of(int status) {
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 1;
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
    ssize_t n = write(fd, bytes, (size_t) len);
    (*env)->ReleaseByteArrayElements(env, buf, bytes, JNI_ABORT);
    return (jint) n;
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

static int relay(int childStdin, int childStdout, int childStderr) {
    struct pollfd fds[3];
    fds[0].fd = STDIN_FILENO;
    fds[0].events = POLLIN;
    fds[1].fd = childStdout;
    fds[1].events = POLLIN;
    fds[2].fd = childStderr;
    fds[2].events = POLLIN;
    int openCount = 3;
    char buf[8192];
    while (openCount > 0) {
        int r = poll(fds, 3, -1);
        if (r < 0) {
            if (errno == EINTR) continue;
            break;
        }
        for (int i = 0; i < 3; i++) {
            if (fds[i].fd < 0) continue;
            if (fds[i].revents & (POLLIN | POLLHUP | POLLERR)) {
                ssize_t n = read(fds[i].fd, buf, sizeof(buf));
                if (n > 0) {
                    int dst = (i == 0) ? childStdin
                            : (i == 1) ? STDOUT_FILENO : STDERR_FILENO;
                    ssize_t off = 0;
                    while (off < n) {
                        ssize_t w = write(dst, buf + off, (size_t) (n - off));
                        if (w <= 0) break;
                        off += w;
                    }
                } else {
                    if (i == 0 && childStdin >= 0) close(childStdin);
                    fds[i].fd = -1;
                    openCount--;
                }
            }
        }
    }
    return 0;
}

/* Default visibility: the system linker must find main() in pipeso mode
 * even though the library is built with -fvisibility=hidden. */
__attribute__((visibility("default")))
int main(int argc, char **argv) {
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
    if (pipe(inPipe) != 0 || pipe(outPipe) != 0 || pipe(errPipe) != 0) {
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
    relay(inPipe[1], outPipe[0], errPipe[0]);
    close(outPipe[0]);
    close(errPipe[0]);

    int status = 0;
    pid_t r;
    do {
        r = waitpid(pid, &status, 0);
    } while (r < 0 && errno == EINTR);
    if (r < 0) return 1;
    return exit_code_of(status);
}
