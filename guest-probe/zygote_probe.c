// SPDX-License-Identifier: GPL-3.0-only
// Guest-only supervisor for a single ARM64 Zygote. The loader gives
// this process virtual PID 1. There is no Android init or command client.
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define PROGRAM "/system/bin/app_process64"

static int listening(int fd) {
    int value = -1;
    socklen_t n = sizeof(value);
    if (getsockopt(fd, SOL_SOCKET, SO_ACCEPTCONN, &value, &n) || n != sizeof(value)) return -1;
    return value;
}

// LocalServerSocket(FileDescriptor) calls listen itself. Remove the name
// before starting Android so no process can connect to the inherited socket.
// The bound name is still available through getsockname to guest libcutils.
static int endpoint(const char *name, const char *key) {
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    int n = snprintf(addr.sun_path, sizeof(addr.sun_path), "/dev/socket/%s", name);
    if (n <= 0 || (size_t)n >= sizeof(addr.sun_path) || getenv(key)) return -1;
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 3) return -1;
    if (bind(fd, (struct sockaddr *)&addr, offsetof(struct sockaddr_un, sun_path) + n + 1) ||
        unlink(addr.sun_path) || listening(fd) != 0 || fcntl(fd, F_GETFD) != 0) return -1;
    char value[16];
    snprintf(value, sizeof(value), "%d", fd);
    if (setenv(key, value, 0)) return -1;
    return fd;
}

static long long millis(void) {
    struct timespec t;
    if (clock_gettime(CLOCK_MONOTONIC, &t)) return -1;
    return (long long)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static pid_t observe(pid_t pid, int *status, int flags) {
    pid_t result;
    do { result = waitpid(pid, status, flags); } while (result < 0 && errno == EINTR);
    return result;
}

static int early(int status) {
    if (WIFSIGNALED(status)) printf("OD31_SIGNAL %d\n", WTERMSIG(status));
    if (WIFEXITED(status)) printf("OD31_EXIT %d\n", WEXITSTATUS(status));
    return 65;
}

// Only signal the direct, unreaped child. In particular never use a PID
// supplied by a peer, a process group, or a name from the guest image.
static int finish(pid_t pid, int reason) {
    int status;
    if (kill(pid, SIGKILL) && errno != ESRCH) return 68;
    if (observe(pid, &status, 0) != pid) return 68;
    if (!WIFSIGNALED(status) || WTERMSIG(status) != SIGKILL) return early(status);
    if (!reason) puts("OD31_REAPED");
    return reason;
}

// Arm these after staging and the framework tool have finished. Neither
// the supervisor nor the manager reads the files during this observation.
struct inputs {
    int fd, classes, resources, read_list, closed_list, opened_apk;
};

static int monitor(struct inputs *in) {
    in->fd = inotify_init1(IN_CLOEXEC | IN_NONBLOCK);
    if (in->fd < 0) return -1;
    in->classes = inotify_add_watch(in->fd, "/system/etc/preloaded-classes",
                                    IN_DONT_FOLLOW | IN_ACCESS | IN_CLOSE_NOWRITE);
    in->resources = inotify_add_watch(in->fd, "/system/framework/framework-res.apk",
                                      IN_DONT_FOLLOW | IN_OPEN);
    return in->classes < 0 || in->resources < 0 || in->classes == in->resources ? -1 : 0;
}

static int collect(struct inputs *in) {
    // Individual file watches never carry a filename. Bound work per poll.
    struct inotify_event event;
    for (int i = 0; i < 32; ++i) {
        ssize_t n = read(in->fd, &event, sizeof(event));
        if (n < 0 && errno == EAGAIN) return 0;
        if (n < 0 && errno == EINTR) continue;
        if (n != (ssize_t)sizeof(event) || event.len ||
            (event.mask & (IN_Q_OVERFLOW | IN_IGNORED | IN_UNMOUNT))) return -1;
        if (event.wd == in->classes) {
            if (event.mask & IN_ACCESS) in->read_list = 1;
            if ((event.mask & IN_CLOSE_NOWRITE) && in->read_list && !in->closed_list) {
                in->closed_list = 1;
                puts("OD35_CLASSES");
            }
        } else if (event.wd == in->resources && (event.mask & IN_OPEN)) {
            in->opened_apk = 1;
        }
    }
    return 0;
}

static int watch(pid_t pid, int primary, int pool, struct inputs *in) {
    long long start = millis(), both = -1;
    int saw_primary = 0;
    for (;;) {
        int status;
        pid_t result = observe(pid, &status, WNOHANG);
        if (result == pid) return early(status);
        if (result < 0) return 68;
        long long now = millis();
        if (start < 0 || now < start || now - start >= (in ? 100000 : 75000)) return finish(pid, 67);
        // The guest enables the primary socket first. Read the pool first
        // so a transition between the two reads cannot reverse that order.
        int b = listening(pool);
        int a = listening(primary);
        if ((a != 0 && a != 1) || (b != 0 && b != 1) || (b && !a) ||
            (saw_primary && !a) || (both >= 0 && !b)) return finish(pid, 66);
        if (in && !saw_primary && collect(in)) return finish(pid, 69);
        if (a && !saw_primary) {
            if (in) {
                if (!in->closed_list) return finish(pid, 70);
                if (!in->opened_apk) return finish(pid, 71);
                puts("OD35_RESOURCES");
            }
            saw_primary = 1;
            puts("OD31_PRIMARY");
        }
        if (a && b && both < 0) {
            both = now;
            puts("OD31_POOL");
        }
        if (both >= 0 && now - both >= 1000) {
            puts("OD31_STABLE");
            return finish(pid, 0);
        }
        struct timespec tick = {.tv_nsec = 25000000};
        nanosleep(&tick, NULL);
    }
}

int main(int argc, char **argv) {
    // The only alternate mode omits the lazy flag. No caller argument is
    // forwarded to app_process64, and neither mode requests system_server.
    const int eager = argc == 2 && !strcmp(argv[1], "--eager-preload");
    if ((argc != 1 && !eager) || getpid() != 1 || getppid() != 0 || getuid() || geteuid() || getgid() || getegid())
        return 60;
    const char *cp = getenv("BOOTCLASSPATH");
    if (!cp || !*cp || strlen(cp) >= 16384 || getenv("CLASSPATH") || getenv("EMULATED_STORAGE_TARGET"))
        return 61;
    static char classes[16420], locations[16420];
    snprintf(classes, sizeof(classes), "-Xbootclasspath:%s", cp);
    snprintf(locations, sizeof(locations), "-Xbootclasspath-locations:%s", cp);
    setvbuf(stdout, NULL, _IOLBF, 0);
    umask(077);
    int primary = endpoint("zygote", "ANDROID_SOCKET_zygote");
    if (primary < 0) return 62;
    int pool = endpoint("usap_pool_primary", "ANDROID_SOCKET_usap_pool_primary");
    if (pool < 0) return 63;
    puts("OD31_BOUND");
    struct inputs in = {0};
    if (eager) {
        if (monitor(&in)) return 69;
        puts("OD35_EAGER");
    }
    if (signal(SIGCHLD, SIG_DFL) == SIG_ERR) return 64;
    pid_t pid = fork();
    if (pid < 0) return 64;
    if (!pid) {
        if (eager) close(in.fd);
        // Only the supervisor may write evidence to stdout. The production
        // loader ties the child lifetime to its virtual init across exec.
        if (dup2(STDERR_FILENO, STDOUT_FILENO) < 0 || getppid() != 1) _exit(125);
        char *const args[] = {PROGRAM, "-Xzygote", classes, locations,
            "-Ximage:/system/non-existent/boot.art", "-Xnoimage-dex2oat",
            "-Djava.io.tmpdir=/data/local/tmp", "/system/bin", "--zygote",
            "--socket-name=zygote", eager ? NULL : "--enable-lazy-preload", NULL};
        execv(PROGRAM, args);
        _exit(errno == EACCES ? 126 : 127);
    }
    if (pid == 1) return 64;
    puts("OD31_CHILD");
    return watch(pid, primary, pool, eager ? &in : NULL);
}
