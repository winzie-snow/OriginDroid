// SPDX-License-Identifier: GPL-3.0-only
// Run the same helpers as the ARM64 build against real Linux descriptors.
// The initial failed stat result and concurrent close are injected explicitly.
#include <assert.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <unistd.h>
#include "origin_fd.h"

struct tawcroot_bind tawcroot_binds[TAWCROOT_MAX_BINDS];
size_t tawcroot_n_binds = 1;
char tawcroot_guest_exe_path[4096] = "/system/bin/app_process64";
int tawcroot_reserved_fds[TAWCROOT_MAX_RESERVED_FDS];
size_t tawcroot_n_reserved_fds;
static int blocked = -1;

long tawcroot_raw_syscall(long nr, long a, long b, long c, long d, long e, long f)
{
    if (nr == TAWC_SYS_fcntl && a == blocked) return TAWC_EACCES;
    long result = syscall(nr, a, b, c, d, e, f);
    return result < 0 ? -errno : result;
}

static int contains(const unsigned char *buf, long bytes, int expected)
{
    for (long off = 0; off < bytes;) {
        unsigned short n;
        memcpy(&n, buf + off + 16, 2);
        assert(n >= 20 && n <= bytes - off);
        int fd;
        if (tawcroot_dirent_filter_dname_to_fd((const char *)buf + off + 19, &fd)
            && fd == expected) return 1;
        off += n;
    }
    return 0;
}

int main(int argc, char **argv)
{
    assert(argc == 2);
    int root = (int)tawc_openat(AT_FDCWD, argv[1], O_DIRECTORY | O_RDONLY, 0);
    assert(root >= 0);
    tawcroot_binds[0].active = 1;
    tawcroot_binds[0].src_fd = root;
    strcpy(tawcroot_binds[0].dst, "run/user/1000");

    char dir[48];
    int length = snprintf(dir, sizeof dir, "/proc/%ld/fd", tawc_getpid());
    assert(origin_own_fd_dir(dir, length));
    assert(origin_own_fd_dir("/proc/self/fd", 13));
    assert(!origin_own_fd_dir("/proc/987654321/fd", 18));
    assert(!origin_own_fd_dir("/proc/self/fdinfo", 17));
    int a = (int)tawc_openat(root, "private-test-name", O_CREAT | O_RDWR, 0600);
    int b = (int)tawc_openat(root, "private-test-name", O_RDONLY | O_CLOEXEC, 0);
    int lost = (int)tawc_openat(root, "private-test-name", O_RDONLY, 0);
    assert(a > 2 && b > a && lost > b);
    int d = (int)tawc_openat(AT_FDCWD, dir, O_RDONLY | O_DIRECTORY, 0);
    unsigned char entries[8192];
    long n = tawc_getdents64(d, entries, sizeof entries);
    assert(n > 0 && contains(entries, n, lost));
    assert(tawc_close(lost) == 0);
    blocked = b; // A permission failure must never remove a live fd.
    long kept = origin_live_entries(entries, n);
    assert(kept > 0 && kept < n);
    assert(contains(entries, kept, a) && contains(entries, kept, b));
    assert(!contains(entries, kept, lost) && contains(entries, kept, d));
    assert(origin_live_entries(entries, 12) == 12);
    blocked = -1;
    struct stat expected, actual;
    assert(fstat(a, &expected) == 0);
    for (int from_at = 0; from_at < 2; ++from_at) {
        memset(&actual, 0, sizeof actual);
        assert(origin_stat_error(a, &actual, TAWC_ENOSYS, from_at) == 0);
        assert(actual.st_dev == expected.st_dev && actual.st_ino == expected.st_ino);
        assert(origin_stat_error(a, &actual, TAWC_EACCES, from_at) == TAWC_EACCES);
        assert(origin_stat_error(a, &actual, TAWC_EPERM, from_at) == TAWC_EPERM);
        assert(origin_stat_error(a, &actual, TAWC_EFAULT, from_at) == TAWC_EFAULT);
        assert(origin_stat_error(lost, &actual, TAWC_EBADF, from_at) == TAWC_EBADF);
    }
    assert(tawc_fcntl(lost, F_GETFD, 0) == TAWC_EBADF);
    assert(tawc_fcntl(b, F_GETFD, 0) == FD_CLOEXEC);
    strcpy(tawcroot_guest_exe_path, "/system/bin/init");
    assert(!origin_own_fd_dir(dir, length));
    assert(origin_stat_error(a, &actual, TAWC_ENOSYS, 0) == TAWC_ENOSYS);
    int log = (int)tawc_openat(root, "origin-fd.log", O_RDONLY, 0);
    char text[4096] = {0};
    assert(log >= 0 && tawc_read(log, text, sizeof text - 1) > 0);
    assert(strstr(text, "action=stale") && strstr(text, "errno=9 getfd=-9"));
    assert(strstr(text, "action=fstat ") && strstr(text, "action=fstatat "));
    assert(!strstr(text, "private-test-name"));
    for (int i = 0; i < 5; i++) assert(tawc_close((int[]){root,a,b,d,log}[i]) == 0);
    puts("Descriptor scan, live metadata, preserved errors and bounded diagnostics passed.");
    return 0;
}
