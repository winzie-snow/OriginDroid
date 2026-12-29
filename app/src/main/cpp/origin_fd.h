// SPDX-License-Identifier: GPL-3.0-only
// OriginDroid 2026-12-29. Included only by the staged tawcroot handlers.
// Use raw guest-runtime helpers, no libc, heap, blocking locks or host logs.
#pragma once
#include "dirent_filter.h"
#include "errno_neg.h"
#include "fdtab.h"
#include "io.h"
#include "path.h"
#include "raw_sys.h"
#include "tawc_string.h"
#include "tawc_uapi.h"

static inline int origin_app_process(void)
{
    return tawc_streq(tawcroot_guest_exe_path, "/system/bin/app_process64") ||
           tawc_streq(tawcroot_guest_exe_path, "/system/bin/app_process");
}

// Record numbers only. The run directory is the engine's existing private
// guest bind. Never retain a new descriptor across the guest's fd scan.
static inline void origin_fd_note(const char *event, int fd, long first,
                                  long flags, long result)
{
    static unsigned int budget;
    if (__atomic_load_n(&budget, __ATOMIC_RELAXED) >= 24 ||
        __atomic_fetch_add(&budget, 1, __ATOMIC_RELAXED) >= 24) return;
    int dir = -1;
    for (size_t i = 0; i < tawcroot_n_binds; ++i) {
        const struct tawcroot_bind *b = &tawcroot_binds[i];
        if (b->active && !b->read_only && !b->leaf[0] && tawc_streq(b->dst, "run/user/1000")) {
            dir = b->src_fd;
            break;
        }
    }
    if (dir < 0) return;
    char line[192];
    size_t pos = 0;
    tawc_str_append(line, sizeof line, &pos, "origin-fd pid=");
    tawc_str_append_dec(line, sizeof line, &pos, tawc_getpid());
    tawc_str_append(line, sizeof line, &pos, " action=");
    tawc_str_append(line, sizeof line, &pos, event);
    tawc_str_append(line, sizeof line, &pos, " fd=");
    tawc_str_append_dec(line, sizeof line, &pos, fd);
    tawc_str_append(line, sizeof line, &pos, " errno=");
    tawc_str_append_dec(line, sizeof line, &pos, first < 0 ? -first : 0);
    tawc_str_append(line, sizeof line, &pos, " getfd=");
    tawc_str_append_dec(line, sizeof line, &pos, flags);
    tawc_str_append(line, sizeof line, &pos, " result=");
    tawc_str_append_dec(line, sizeof line, &pos, result);
    tawc_str_append(line, sizeof line, &pos, "\n");
    long file = tawc_openat(dir, "origin-fd.log",
        O_CREAT | O_APPEND | O_WRONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK, 0600);
    if (file >= 0) {
        (void)tawc_write((int)file, line, pos);
        (void)tawc_close((int)file);
    }
}

// The normal fstat path, ownership decoration and reserved-fd checks stay
// in tawcroot. Only a live descriptor with a compatibility/transient error
// may try the equivalent kernel operation once. Never synthesize metadata.
static inline long origin_stat_error(int fd, struct stat *out, long rv, int from_at)
{
    if (fd < 0 || rv >= 0 || !origin_app_process() || tawcroot_fd_is_reserved(fd)) return rv;
    long flags = tawc_fcntl(fd, F_GETFD, 0);
    long result = rv;
    if (flags >= 0 && (rv == TAWC_EINVAL || rv == TAWC_ENOSYS ||
                       rv == TAWC_EOPNOTSUPP || rv == TAWC_EAGAIN || rv == TAWC_ENOENT)) {
        long retry = from_at
            ? TAWC_RAW(TAWC_SYS_fstat, fd, (long)out, 0, 0, 0, 0)
            : TAWC_RAW(TAWC_SYS_fstatat, fd, (long)"", (long)out, AT_EMPTY_PATH, 0, 0);
        if (retry == 0) result = 0;
    }
    origin_fd_note(from_at ? "fstatat" : "fstat", fd, rv, flags, result);
    return result;
}

static inline int origin_own_fd_dir(const char *path, long length)
{
    if (!origin_app_process() || length < 10 || length > 32) return 0;
    if (length == 13 && !memcmp(path, "/proc/self/fd", 13)) return 1;
    char own[40];
    size_t n = 0;
    tawc_str_append(own, sizeof own, &n, "/proc/");
    tawc_str_append_dec(own, sizeof own, &n, tawc_getpid());
    tawc_str_append(own, sizeof own, &n, "/fd");
    return (long)n == length && !memcmp(path, own, n);
}

// Linux dirent64 names begin at byte 19. Check the snapshot against the
// caller's own live table after upstream's reserved-fd compaction. An entry
// must be confirmed gone by both kernel operations before it can be dropped.
// Do not special-case a particular descriptor or hide an inaccessible one.
static inline long origin_live_entries(void *buffer, long bytes)
{
    unsigned char *p = buffer;
    long used = 0;
    for (long pos = 0; pos < bytes;) {
        if (bytes - pos < 20) return used == pos ? bytes : used;
        unsigned short size;
        memcpy(&size, p + pos + 16, 2);
        if (size < 20 || size > bytes - pos) return used == pos ? bytes : used;
        const char *name = (const char *)(p + pos + 19);
        char digits[11];
        int i = 0, fd = -1, gone = 0;
        while (i < size - 19 && i < 10 && name[i] >= '0' && name[i] <= '9') {
            digits[i] = name[i];
            ++i;
        }
        digits[i] = 0;
        if (i < size - 19 && !name[i] &&
            tawcroot_dirent_filter_dname_to_fd(digits, &fd) && fd > 2 &&
            !tawcroot_fd_is_reserved(fd) && tawc_fcntl(fd, F_GETFD, 0) == TAWC_EBADF) {
            struct stat check;
            long status = TAWC_RAW(TAWC_SYS_fstat, fd, (long)&check, 0, 0, 0, 0);
            gone = status == TAWC_EBADF;
            if (gone) origin_fd_note("stale", fd, status, TAWC_EBADF, status);
        }
        if (!gone) {
            if (used != pos) memmove(p + used, p + pos, size);
            used += size;
        }
        pos += size;
    }
    return used;
}
