/*
 * mp_exec: native script launcher for MP-Manager ("原生 su" mode).
 *
 * Replaces the shell-string assembly (buildShellCommand) for this mode:
 * no sh interpreter is started as a wrapper and no shell child process
 * is generated. This launcher, in C:
 *   1. sets up a terminal-style environment (PATH/HOME/TMPDIR/LANG/
 *      LC_ALL/TERM, USER/LOGNAME for root, clears LD_PRELOAD/
 *      LD_LIBRARY_PATH inherited from the app process),
 *   2. chdir()s into the script's directory,
 *   3. sniffs the file header (ELF magic / shebang),
 *   4. execve()s the target as ./<name> with the user's arguments
 *      forwarded verbatim (argv array, no shell splitting/quoting).
 * ELF files and scripts with a usable shebang interpreter are exec'd
 * directly; a plain shell script is exec'd as /system/bin/sh <script>
 * (the interpreter is the target process itself, not a wrapper shell).
 *
 * Usage: libmp_exec.so [--root] -- <script-abs-path> [args...]
 * Built as a PIE executable named libmp_exec.so and shipped in jniLibs
 * (legacy packaging extracts it to nativeLibraryDir, which is
 * exec-allowed), so both the app and su can exec it directly.
 *
 * Written from scratch for MP-Manager (GPL-3.0, same as the project).
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/stat.h>
#include <unistd.h>

extern char **environ;

static const char *EXEC_PATH =
        "/data/adb/ksu/bin:/data/adb/ap/bin:/system/bin:/system/xbin:/sbin"
        ":/data/adb/magisk:/product/bin:/apex/com.android.runtime/bin";

static void set_default(const char *name, const char *value) {
    const char *cur = getenv(name);
    if (!cur || !cur[0]) setenv(name, value, 1);
}

static void setup_env(int use_root) {
    const char *old_path = getenv("PATH");
    if (old_path && old_path[0]) {
        size_t len = strlen(EXEC_PATH) + 1 + strlen(old_path) + 1;
        char *path = malloc(len);
        if (path) {
            snprintf(path, len, "%s:%s", EXEC_PATH, old_path);
            setenv("PATH", path, 1);
            free(path);
        } else {
            setenv("PATH", EXEC_PATH, 1);
        }
    } else {
        setenv("PATH", EXEC_PATH, 1);
    }
    if (use_root) {
        setenv("HOME", "/data/local/tmp", 1);
        setenv("TMPDIR", "/data/local/tmp", 1);
        setenv("USER", "root", 1);
        setenv("LOGNAME", "root", 1);
    } else {
        set_default("HOME", "/data/local/tmp");
        set_default("TMPDIR", "/data/local/tmp");
    }
    set_default("LANG", "C.UTF-8");
    set_default("LC_ALL", "C.UTF-8");
    set_default("TERM", "xterm-256color");
    unsetenv("LD_PRELOAD");
    unsetenv("LD_LIBRARY_PATH");
}


/* Close every fd >= 3 before exec so the script does not inherit
 * the app's sockets, databases and other terminals (the launcher
 * itself was exec'd by the app/su and may hold inherited fds).
 * close_range(2) when available, /proc/self/fd scan otherwise. */
static void close_fds_from_3(void) {
#ifdef SYS_close_range
    if (syscall(SYS_close_range, 3U, ~0U, 0) == 0) return;
#endif
    int dir = open("/proc/self/fd", O_RDONLY | O_DIRECTORY);
    if (dir >= 0) {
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
                    if (fd >= 3 && fd != dir) close(fd);
                }
                off += reclen;
            }
        }
        close(dir);
        return;
    }
    long max = sysconf(_SC_OPEN_MAX);
    if (max < 0 || max > 65536) max = 65536;
    for (long fd = 3; fd < max; fd++) close((int) fd);
}

int main(int argc, char **argv) {
    int use_root = 0;
    int i = 1;
    while (i < argc) {
        if (strcmp(argv[i], "--root") == 0) {
            use_root = 1;
            i++;
        } else if (strcmp(argv[i], "--") == 0) {
            i++;
            break;
        } else {
            break;
        }
    }
    if (i >= argc) {
        fprintf(stderr, "mp_exec: no script given\n");
        return 127;
    }
    const char *script = argv[i];
    char **user_args = &argv[i + 1];
    int user_argc = argc - (i + 1);

    setup_env(use_root);

    /* Split script path into dir + name; chdir to dir so argv[0] can be
     * ./<name> (dirname $0 == current dir, sibling .so files found).
     * If chdir fails, fall back to executing the absolute path. */
    const char *slash = strrchr(script, '/');
    const char *name = slash ? slash + 1 : script;
    int in_dir = 0;
    if (slash && slash != script) {
        size_t dir_len = (size_t) (slash - script);
        char *dir = malloc(dir_len + 1);
        if (dir) {
            memcpy(dir, script, dir_len);
            dir[dir_len] = '\0';
            in_dir = (chdir(dir) == 0);
            free(dir);
        }
    } else if (slash == script) {
        in_dir = (chdir("/") == 0);
    }
    char run_buf[4096];
    const char *run;
    const char *script_arg; /* path handed to sh for plain scripts */
    if (in_dir) {
        snprintf(run_buf, sizeof(run_buf), "./%s", name);
        run = run_buf;
        script_arg = name;
    } else {
        run = script;
        script_arg = script;
    }

    /* Sniff header: ELF magic, or shebang with a usable interpreter. */
    int direct = 0;
    int fd = open(script_arg, O_RDONLY);
    if (fd >= 0) {
        char head[256];
        ssize_t n = read(fd, head, sizeof(head) - 1);
        close(fd);
        if (n >= 4 && (unsigned char) head[0] == 0x7F && head[1] == 'E'
                && head[2] == 'L' && head[3] == 'F') {
            direct = 1;
        } else if (n >= 2 && head[0] == '#' && head[1] == '!') {
            head[n] = '\0';
            char *p = head + 2;
            while (*p == ' ' || *p == '\t') p++;
            char *end = p;
            while (*end && *end != ' ' && *end != '\t'
                    && *end != '\n' && *end != '\r') end++;
            *end = '\0';
            if (p[0] && access(p, X_OK) == 0) direct = 1;
        }
    }

    char **exec_argv = calloc((size_t) user_argc + 3, sizeof(char *));
    if (!exec_argv) return 127;
    close_fds_from_3();
    if (direct) {
        chmod(script_arg, 0755);
        exec_argv[0] = (char *) run;
        for (int k = 0; k < user_argc; k++) exec_argv[k + 1] = user_args[k];
        exec_argv[user_argc + 1] = NULL;
        execve(run, exec_argv, environ);
    } else {
        exec_argv[0] = "/system/bin/sh";
        exec_argv[1] = (char *) script_arg;
        for (int k = 0; k < user_argc; k++) exec_argv[k + 2] = user_args[k];
        exec_argv[user_argc + 2] = NULL;
        execve("/system/bin/sh", exec_argv, environ);
    }
    fprintf(stderr, "mp_exec: exec %s failed: %s\n", run, strerror(errno));
    return 127;
}
