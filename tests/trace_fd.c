// SPDX-License-Identifier: GPL-3.0-only
// Real Linux descriptors and /proc, synthetic dispatch results. No guest runs.
#include <assert.h>
#include <errno.h>
#include <stdio.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <unistd.h>
#include <asm/unistd.h>
#include <linux/filter.h>
#include "filter_build.h"
#include "origin_trace.h"
#include "origin_fd.h"
#include "usercopy.h"

struct tawcroot_bind tawcroot_binds[TAWCROOT_MAX_BINDS];
size_t tawcroot_n_binds = 1;
char tawcroot_guest_exe_path[4096] = "/system/bin/app_process64";
int tawcroot_reserved_fds[TAWCROOT_MAX_RESERVED_FDS];
size_t tawcroot_n_reserved_fds;
static int deny_proc, filters;
static tawcroot_handler_fn memfd_fn;

#ifdef ORIGIN_FIXTURE_COPY
// Test-program-only fixture adapter for Linux sandboxes without the engine's
// self-copy syscall. CI links upstream usercopy.c and requires its probe.
long tawc_copy_from_guest(void *dst, size_t n, const void *src)
{
    memcpy(dst, src, n);
    return 0;
}
long tawc_copy_string_from_guest(char *dst, size_t cap, const char *src)
{
    return tawc_str_copy(dst, cap, src);
}
#endif

long tawcroot_raw_syscall(long nr, long a, long b, long c, long d, long e, long f)
{
    if (deny_proc && (nr == TAWC_SYS_readlinkat ||
        (nr == TAWC_SYS_openat && a == AT_FDCWD))) return TAWC_EACCES;
    long result = syscall(nr, a, b, c, d, e, f);
    return result < 0 ? -errno : result;
}

void tawcroot_dispatch_install_lazy(int nr, tawcroot_handler_fn fn)
{
    if (nr == TAWC_SYS_memfd_create) memfd_fn = fn;
}

long tawcroot_install_lazy_filter(const int *nrs, size_t count)
{
    struct sock_filter buf[64];
    assert(tawcroot_build_filter(buf, 64, nrs, count, 12345, 0, AUDIT_ARCH_X86_64) > 0);
    ++filters;
    return 0; // No filters installed on the test host.
}

long tawcroot_host_path_to_guest_abs(const char *host, size_t n, char *out, size_t cap)
{
    assert(n == strlen(host));
    return tawc_str_copy(out, cap, "/system/test");
}

static void event(long nr, long a, long b, long d, long rv)
{
    tawcroot_syscall_args args = { .nr = nr, .a = a, .b = b, .d = d };
    origin_trace_result(&args, rv);
}

static int transfer(int fd, int pair[2])
{
    char control[CMSG_SPACE(sizeof(int))] = {0}, ch = 'x';
    struct iovec iov = { &ch, 1 };
    struct msghdr m = { .msg_iov = &iov, .msg_iovlen = 1, .msg_control = control,
                        .msg_controllen = sizeof control };
    struct cmsghdr *c = CMSG_FIRSTHDR(&m);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(c), &fd, sizeof fd);
    assert(sendmsg(pair[0], &m, 0) == 1);
    memset(control, 0, sizeof control);
    assert(recvmsg(pair[1], &m, MSG_CMSG_CLOEXEC) == 1);
    event(TAWC_SYS_recvmsg, pair[1], (long)&m, 0, 1);
    int received;
    memcpy(&received, CMSG_DATA(CMSG_FIRSTHDR(&m)), sizeof received);
    return received;
}

int main(int argc, char **argv)
{
    assert(argc == 2);
#ifndef ORIGIN_FIXTURE_COPY
    long probe = tawc_usercopy_init();
    if (probe) fprintf(stderr, "Self copy unavailable (%ld). For local fixtures use --fixture-copy.\n", probe);
    assert(probe == 0);
#endif
    int root = (int)tawc_openat(AT_FDCWD, argv[1], O_DIRECTORY | O_RDONLY, 0);
    assert(root >= 0);
    tawcroot_binds[0].active = 1;
    tawcroot_binds[0].src_fd = root;
    strcpy(tawcroot_binds[0].dst, "run/user/1000");
    int old = (int)tawc_openat(root, "old", O_CREAT | O_RDONLY, 0600);
    assert(old > 2);
    const char *args[] = { "app_process64", "--zygote", "--start-system-server" };
    const char *primary = "/sys/kernel/tracing/trace_marker";
    const char *fallback = "/sys/kernel/debug/tracing/trace_marker";
    const int writer = O_WRONLY | O_CLOEXEC;
    origin_trace_register();
    origin_trace_start(2, args);
    assert(origin_trace_marker_open(primary, writer) == 0);
    assert(origin_trace_marker_open(fallback, writer) == 0);
    event(TAWC_SYS_fstat, old, 0, 0, TAWC_EACCES);
    assert(filters == 0 && tawc_openat(root, "origin-fd.log", O_RDONLY, 0) == TAWC_ENOENT);
    origin_trace_start(3, args);
    assert(filters == 1);
    // Android 13's atrace probe has a primary and fallback path. Neither
    // should introduce a descriptor into the table inspected before fork.
    int next = dup(old);
    assert(next > old && close(next) == 0);
    for (int i = 0; i < 3; ++i) {
        assert(origin_trace_marker_open(primary, writer) == TAWC_ENOENT);
        assert(origin_trace_marker_open(fallback, writer) == TAWC_ENOENT);
    }
    assert(tawc_fcntl(next, F_GETFD, 0) == TAWC_EBADF);
    assert(origin_trace_marker_open(primary, O_RDONLY) == 0);
    assert(origin_trace_marker_open(primary, O_RDWR) == 0);
    assert(origin_trace_marker_open(primary, writer | O_CREAT) == 0);
    assert(origin_trace_marker_open(fallback, writer | O_PATH) == 0);
    assert(origin_trace_marker_open("/sys/kernel/tracing/trace_marker_raw", writer) == 0);
    assert(origin_trace_marker_open("trace_marker", writer) == 0);
    assert(origin_trace_marker_open("/sys/kernel/debug/tracing/tracing_on", writer) == 0);
    assert(origin_trace_marker_open("/dev/null", writer) == 0);
    event(TAWC_SYS_fstat, old, 0, 0, TAWC_EACCES);
    assert(tawc_close(old) == 0);
    event(TAWC_SYS_close, old, 0, 0, 0);
    event(TAWC_SYS_fstat, old, 0, 0, TAWC_EBADF);
    int fd = (int)tawc_openat(root, "host file", O_CREAT | O_RDONLY | O_CLOEXEC, 0600);
    assert(fd == old);
    tawcroot_syscall_args open = { .nr = TAWC_SYS_openat, .a = root, .b = (long)"guest file" };
    origin_trace_route(&open, fd, root, "host file");
    origin_trace_result(&open, fd);
    event(TAWC_SYS_fstat, fd, 0, 0, TAWC_EACCES);
    int copy = dup(fd);
    assert(copy > fd);
    event(TAWC_SYS_dup, fd, 0, 0, copy);
    event(TAWC_SYS_fstatat, copy, (long)"", AT_EMPTY_PATH, TAWC_EACCES);
    int pair[2];
    assert(socketpair(AF_UNIX, SOCK_DGRAM, 0, pair) == 0);
    event(__NR_socketpair, AF_UNIX, SOCK_DGRAM, (long)pair, 0);
    event(TAWC_SYS_fstat, pair[0], 0, 0, TAWC_EACCES);
    int received = transfer(fd, pair);
    assert(received > 0 && tawc_fcntl(received, F_GETFD, 0) == FD_CLOEXEC);
    event(TAWC_SYS_fstat, received, 0, 0, TAWC_EACCES);
    origin_trace_received(received, pair[1]);
    deny_proc = 1;
    event(TAWC_SYS_fstat, received, 0, 0, TAWC_EACCES);
    deny_proc = 0;
    tawcroot_syscall_args mem = { .nr = TAWC_SYS_memfd_create, .a = (long)"sample", .b = MFD_CLOEXEC };
    assert(memfd_fn);
    int anon = (int)memfd_fn(&mem, NULL);
    assert(anon >= 0);
    origin_trace_result(&mem, anon);
    event(TAWC_SYS_fstat, anon, 0, 0, TAWC_EACCES);
    // A missed replacement must be labelled unknown even if getfd still works.
    assert(dup2(anon, fd) == fd);
    event(TAWC_SYS_fstat, fd, 0, 0, TAWC_EACCES);
    pid_t child = fork();
    assert(child >= 0);
    if (child == 0) {
        assert(origin_trace_marker_open(primary, writer) == 0);
        assert(origin_trace_marker_open(fallback, writer) == 0);
        event(TAWC_SYS_fstat, fd, 0, 0, TAWC_EFAULT);
        _exit(0);
    }
    int status;
    assert(waitpid(child, &status, 0) == child && status == 0);
    int log = (int)tawc_openat(root, "origin-fd.log", O_RDONLY, 0);
    char data[32768] = {0};
    long n = tawc_read(log, data, sizeof data - 1);
    assert(n > 0 && n < (long)sizeof data - 1);
    const char *first = strstr(data, "origin-trace pid=");
    assert(first && strstr(first, "action=unavailable path=/sys/kernel/tracing/trace_marker result=-2\n"));
    const char *second = strstr(first + 1, "origin-trace pid=");
    assert(second && strstr(second, "action=unavailable path=/sys/kernel/debug/tracing/trace_marker result=-2\n"));
    assert(!strstr(second + 1, "origin-trace pid="));
    assert(strstr(data, "source=inherited") && strstr(data, "result=-9 source=unknown"));
    assert(strstr(data, "errno=13 getfd=1 result=-13 source=openat"));
    assert(strstr(data, "requestHex=67756573742066696c65") && strstr(data, "686f73742066696c65"));
    assert(strstr(data, " routeHex=2f") && strstr(data, " openedHex=2f") && strstr(data, " linkHex=2f"));
    assert(strstr(data, "guestHex=2f73797374656d2f74657374") && strstr(data, "infoHex=706f733a"));
    assert(strstr(data, "action=fstatat") && strstr(data, "source=dup creator=openat"));
    assert(strstr(data, "source=socketpair") && strstr(data, "source=scm_rights"));
    assert(strstr(data, "source=binder_rights") && strstr(data, "link_rc=-13 info_rc=-13"));
    assert(strstr(data, "source=memfd_create") && strstr(data, "match=0 "));
    assert(!strstr(data, "errno=14 ") && !strstr(data, "guest file"));
    for (int i = 0; i < 8; ++i)
        assert(tawc_close((int[]){root,fd,copy,pair[0],pair[1],received,anon,log}[i]) == 0);
    puts("Trace passed for both marker paths, primary PID scope, fd reuse, SCM_RIGHTS and proc errors.");
    return 0;
}
