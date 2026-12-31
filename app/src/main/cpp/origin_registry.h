// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include "errno_neg.h"
#include "io.h"
#include "path.h"
#include "raw_sys.h"
#include "sysnr.h"

extern int origin_service_trial;

/* The fixed test manager uses the selinuxfs write/read API. A fresh
 * packet socket for each open keeps concurrent decisions separate.
 * Called only for the exact path in the private trial root after
 * translation. No mount, host policy access or permission decisions here. */
static long origin_registry_access(int flags)
{
    if ((flags & O_ACCMODE) != O_RDWR || !(flags & O_CLOEXEC) ||
        (flags & (O_CREAT | O_TRUNC | O_EXCL | O_DIRECTORY | O_PATH | O_APPEND)))
        return TAWC_EACCES;
    struct { unsigned short family; char path[108]; } addr = { .family = 1 }; /* AF_UNIX */
    const char *suffix = "/sys/fs/selinux/access";
    size_t pos = 0;
    if (!tawcroot_rootfs_host_path_len ||
        tawc_str_append(addr.path, sizeof addr.path, &pos, tawcroot_rootfs_host_path) ||
        tawc_str_append(addr.path, sizeof addr.path, &pos, suffix)) {
        pos = 0;
        if (tawc_str_append(addr.path, sizeof addr.path, &pos, "/proc/self/fd/") ||
            tawc_str_append_dec(addr.path, sizeof addr.path, &pos, tawcroot_rootfs_fd) ||
            tawc_str_append(addr.path, sizeof addr.path, &pos, suffix))
            return TAWC_ENAMETOOLONG;
    }
    long fd = TAWC_RAW(TAWC_SYS_socket, 1, 5 | O_CLOEXEC, 0, 0, 0, 0); /* SOCK_SEQPACKET */
    if (fd < 0) return fd;
    long err = TAWC_RAW(TAWC_SYS_connect, fd, (long)&addr, sizeof(addr.family) + pos + 1, 0, 0, 0);
    if (err) {
        tawc_close((int)fd);
        return err;
    }
    return fd;
}
