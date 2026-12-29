// SPDX-License-Identifier: GPL-3.0-only
// OriginDroid changes, 2026-12-29. Trace marker handling and diagnostics for the primary
// Android 13 Zygote. No stdio, allocation, retained fds or guest payloads.
#include "origin_trace.h"
#include <sys/stat.h>
#include "origin_fd.h"
#include "filter.h"
#include "usercopy.h"
#include <asm/unistd.h>

// Other guest programs use the normal dispatch table. Add the missing
// observations only on entry to Zygote. Like the base filter, these traps
// can be inherited. Pass-through handlers must be registered on re-exec.
static const int observer[] = {
    TAWC_SYS_close, TAWC_SYS_fcntl, TAWC_SYS_recvmsg, __NR_recvmmsg,
    TAWC_SYS_memfd_create, __NR_socketpair, __NR_pipe2, __NR_eventfd2,
    __NR_epoll_create1, __NR_timerfd_create, __NR_inotify_init1
};

static long forward(const tawcroot_syscall_args *a, ucontext_t *uc)
{
    (void)uc;
    return TAWC_RAW(a->nr, a->a, a->b, a->c, a->d, a->e, a->f);
}

void origin_trace_register(void)
{
    // The first four have existing engine handlers including reserved-fd checks.
    for (size_t i = 4; i < sizeof observer / sizeof *observer; ++i)
        tawcroot_dispatch_install_lazy(observer[i], forward);
}

enum { SLOTS = 256, PATH_BYTES = 4096, INFO_BYTES = 4096 };
struct entry {
    const char *source, *creator;
    int from;
    long link_rc, request_rc;
    char request[512], opened[768], route[768];
    const tawcroot_syscall_args *pending;
};
static struct entry table[SLOTS];
static long zygote, extra;
static unsigned int busy, missed, reports, denied;

static int active(void)
{
    return zygote && tawc_getpid() == zygote;
}

// A signal handler may never wait for another handler. Count gaps, and
// independently sample the link again at failure to detect changed slots.
static int claim(void)
{
    if (!__atomic_exchange_n(&busy, 1, __ATOMIC_ACQUIRE)) return 1;
    __atomic_fetch_add(&missed, 1, __ATOMIC_RELAXED);
    return 0;
}

static void release(void)
{
    __atomic_store_n(&busy, 0, __ATOMIC_RELEASE);
}

static long target(int fd, char *out, size_t cap)
{
    char path[64];
    out[0] = 0;
    long n = tawc_proc_fd_path(path, sizeof path, fd, 0);
    if (n < 0) return n;
    n = tawc_readlinkat(AT_FDCWD, path, out, cap - 1);
    if (n >= 0) out[n] = 0;
    return n;
}

// Record the kernel open arguments while the engine still has its translated
// path. This route may contain a final symlink. It is distinct from readlink's
// observed target and is useful if the target itself cannot be inspected.
void origin_trace_route(const tawcroot_syscall_args *a, int fd, int base, const char *path)
{
    if ((unsigned)fd >= SLOTS || !active() || !claim()) return;
    struct entry *e = &table[fd];
    size_t pos = 0;
    long n = 0;
    if (path[0] != '/') {
        n = target(base, e->route, sizeof e->route);
        if (n > 0 && n < (long)sizeof e->route - 1) {
            pos = (size_t)n;
            n = tawc_str_append(e->route, sizeof e->route, &pos, "/");
        } else n = -1;
    }
    if (n < 0 || tawc_str_append(e->route, sizeof e->route, &pos, path) < 0)
        e->route[0] = 0;
    e->pending = a;
    release();
}

static void remember(int fd, const char *kind, int from, const char *request, int duplicate,
                     const tawcroot_syscall_args *open_args)
{
    if ((unsigned)fd >= SLOTS || tawcroot_fd_is_reserved(fd)) return;
    struct entry *e = &table[fd];
    if (duplicate && from == fd) return;
    if (!open_args || e->pending != open_args) e->route[0] = 0;
    e->pending = 0;
    e->source = kind;
    e->from = from;
    e->creator = duplicate ? "unknown" : kind;
    e->request[0] = 0;
    e->request_rc = 0;
    e->link_rc = target(fd, e->opened, sizeof e->opened);
    if (duplicate && (unsigned)from < SLOTS && table[from].source) {
        const struct entry *prev = &table[from];
        if (prev->link_rc >= 0 && e->link_rc >= 0 && !tawc_streq(prev->opened, e->opened))
            return;
        e->creator = prev->creator;
        tawc_str_copy(e->route, sizeof e->route, prev->route);
        e->request_rc = tawc_str_copy(e->request, sizeof e->request, prev->request);
    } else if (request) {
        e->request_rc = tawc_copy_string_from_guest(e->request, sizeof e->request, request);
        if (e->request_rc < 0) e->request[0] = 0;
    }
}

void origin_trace_start(int argc, const char *const *argv)
{
    if (!origin_app_process()) return;
    int primary = 0, role = 0;
    for (int i = 0; i < argc; ++i) {
        if (tawc_streq(argv[i], "--zygote")) role = 1;
        if (tawc_streq(argv[i], "--start-system-server")) primary = 1;
    }
    if (!primary || !role) return;
    // Snapshot before guest code, with no diagnostic file open.
    for (int i = 0; i < SLOTS; ++i)
        if (tawc_fcntl(i, F_GETFD, 0) >= 0) remember(i, "inherited", -1, 0, 0, 0);
    extra = tawcroot_install_lazy_filter(observer, sizeof observer / sizeof *observer);
    zygote = tawc_getpid();
}

void origin_trace_received(int fd, int sock)
{
    if (!active() || !claim()) return;
    remember(fd, "binder_rights", sock, 0, 0, 0);
    release();
}

// Linux LP64 ancillary data. Read only headers and SCM_RIGHTS integers.
// Bound reads even if another thread edits the completed message.
static void rights(uintptr_t msg, int sock)
{
    struct { uint64_t name, namelen, iov, iovlen, control, size; } h;
    if (tawc_copy_from_guest(&h, sizeof h, (const void *)msg) < 0 ||
        !h.control || h.control > UINTPTR_MAX - 4096) return;
    if (h.size > 4096) h.size = 4096;
    struct { uint64_t len; int32_t level, type; } c;
    for (size_t off = 0; off + sizeof c <= h.size; off += (c.len + 7) & ~(size_t)7) {
        uintptr_t addr = h.control + off;
        if (tawc_copy_from_guest(&c, sizeof c, (const void *)addr) < 0 ||
            c.len < sizeof c || c.len > h.size - off) return;
        if (c.level != 1 || c.type != 1) continue; // SOL_SOCKET, SCM_RIGHTS
        for (size_t j = sizeof c; j + sizeof(int) <= c.len && j < sizeof c + 253 * 4; j += 4) {
            int fd;
            if (tawc_copy_from_guest(&fd, sizeof fd, (const void *)(addr + j)) < 0) return;
            remember(fd, "scm_rights", sock, 0, 0, 0);
        }
    }
}

// Shared scratch under claim(), never on a guest signal stack. Wire values
// are hex so paths and multi-line fdinfo cannot forge another event.
static char line[32768], link_buf[PATH_BYTES], guest[PATH_BYTES], info[INFO_BYTES];
static size_t used;
static void add(const char *s) { tawc_str_append(line, sizeof line, &used, s); }
static void number(const char *key, long value)
{
    add(key);
    tawc_str_append_dec(line, sizeof line, &used, value);
}
static void hex(const char *key, const char *s, long n)
{
    static const char digits[] = "0123456789abcdef";
    if (n <= 0 || used + 32 + 2 * (size_t)n >= sizeof line) return;
    add(key);
    for (long i = 0; i < n; ++i) {
        unsigned char v = (unsigned char)s[i];
        line[used++] = digits[v >> 4];
        line[used++] = digits[v & 15];
    }
    line[used] = 0;
}

static long read_info(int fd, long *error)
{
    char path[64];
    size_t pos = 0;
    tawc_str_append(path, sizeof path, &pos, "/proc/self/fdinfo/");
    tawc_str_append_dec(path, sizeof path, &pos, fd);
    long in = tawc_openat(AT_FDCWD, path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW, 0);
    if (in < 0) return in;
    size_t n = 0;
    while (n < sizeof info) {
        long got = tawc_read((int)in, info + n, sizeof info - n);
        if (got < 0) *error = got;
        if (got <= 0) break;
        n += (size_t)got;
    }
    tawc_close((int)in);
    return (long)n;
}

static void emit(void)
{
    for (size_t i = 0; i < tawcroot_n_binds; ++i) {
        const struct tawcroot_bind *b = &tawcroot_binds[i];
        if (!b->active || b->read_only || b->leaf[0] || !tawc_streq(b->dst, "run/user/1000"))
            continue;
        long log = tawc_openat(b->src_fd, "origin-fd.log",
            O_CREAT | O_APPEND | O_WRONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK, 0600);
        if (log >= 0) {
            (void)tawc_write((int)log, line, used);
            tawc_close((int)log);
        }
        break;
    }
}

// Android 13 libcutils tries tracefs and then the older debugfs spelling.
// The Meizu permits opening the real marker, but fstat on it fails later
// in Zygote. Expose neither optional tracing sink to the primary Zygote's
// writer. Both opens must fail before acquiring a host marker descriptor.
// libcutils then disables its tracing tags. All descriptor checks stay live.
long origin_trace_marker_open(const char *path, int flags)
{
    static unsigned int reported;
    if (!zygote || (flags & O_ACCMODE) != O_WRONLY ||
        (flags & (O_PATH | O_DIRECTORY | O_CREAT | O_EXCL | O_TRUNC))) return 0;
    unsigned int bit;
    if (tawc_streq(path, "/sys/kernel/tracing/trace_marker")) bit = 1;
    else if (tawc_streq(path, "/sys/kernel/debug/tracing/trace_marker")) bit = 2;
    else return 0;
    if (!active()) return 0;

    // Record at most one row for each spelling. A busy/unwritable log must
    // have no effect on whether the optional tracing endpoint is available.
    if (claim()) {
        if (!(reported & bit)) {
            reported |= bit;
            used = 0;
            number("origin-trace pid=", zygote);
            add(" action=unavailable path=");
            add(path);
            number(" result=", TAWC_ENOENT);
            add("\n");
            emit();
        }
        release();
    }
    return TAWC_ENOENT;
}

// A pathname socket's proc link is just socket:[inode]. Include its
// filesystem address, never a network address or abstract socket payload.
static void socket_path(int fd)
{
    struct { unsigned short family; char path[108]; } addr = {0};
    unsigned int len = sizeof addr;
    long rc = TAWC_RAW(TAWC_SYS_getsockname, fd, (long)&addr, (long)&len, 0, 0, 0);
    if (rc || addr.family != 1 || len <= 2 || addr.path[0] != '/') return;
    addr.path[sizeof addr.path - 1] = 0;
    size_t n = tawc_strlen(addr.path);
    hex(" socketHex=", addr.path, (long)n);
    long gn = tawcroot_host_path_to_guest_abs(addr.path, n, guest, sizeof guest);
    hex(" socketGuestHex=", guest, gn);
}

static void failure(const tawcroot_syscall_args *a, int fd, long rv)
{
    // Keep a separate budget for permission denials even if earlier
    // lookups produced many routine ENOENTs.
    int descriptor = a->nr == TAWC_SYS_fstat || (a->d & AT_EMPTY_PATH);
    unsigned int *count = rv == TAWC_EACCES && descriptor ? &denied : &reports;
    if (*count >= 8 || fd < 0 || tawcroot_fd_is_reserved(fd)) return;
    ++*count;
    long flags = tawc_fcntl(fd, F_GETFD, 0);
    long ln = target(fd, link_buf, sizeof link_buf);
    long error = 0, bytes = read_info(fd, &error);
    const struct entry *e = (unsigned)fd < SLOTS && table[fd].source ? &table[fd] : 0;
    long match = -1;
    if (e && e->link_rc >= 0 && e->link_rc < (long)sizeof e->opened - 1 && ln >= 0)
        match = tawc_streq(e->opened, link_buf);
    used = 0;
    number("origin-fd pid=", zygote);
    add(a->nr == TAWC_SYS_fstat ? " action=fstat" : " action=fstatat");
    number(" fd=", fd);
    number(" errno=", -rv);
    number(" getfd=", flags);
    number(" result=", rv);
    add(" source=");
    add(e && match != 0 ? e->source : "unknown");
    add(" creator=");
    add(e && match != 0 ? e->creator : "unknown");
    number(" from=", e ? e->from : -1);
    number(" extra=", extra);
    number(" missed=", __atomic_load_n(&missed, __ATOMIC_RELAXED));
    number(" match=", match);
    number(" link_rc=", ln);
    number(" info_rc=", bytes);
    number(" read_error=", error);
    number(" limited=", ln == PATH_BYTES - 1 || bytes == INFO_BYTES ||
                        (e && e->link_rc == (long)sizeof e->opened - 1));
    if (e) {
        number(" opened_rc=", e->link_rc);
        number(" request_rc=", e->request_rc);
        hex(" requestHex=", e->request, (long)tawc_strlen(e->request));
        hex(" routeHex=", e->route, (long)tawc_strlen(e->route));
        hex(" openedHex=", e->opened, e->link_rc);
    }
    hex(" linkHex=", link_buf, ln);
    hex(" infoHex=", info, bytes);
    if (ln > 0 && link_buf[0] == '/') {
        long gn = tawcroot_host_path_to_guest_abs(link_buf, (size_t)ln, guest, sizeof guest);
        hex(" guestHex=", guest, gn);
    }
    if (tawc_starts_with(link_buf, "socket:[")) socket_path(fd);
    if (a->nr == TAWC_SYS_fstatat) {
        number(" atflags=", (int)a->d);
        if (a->b) {
            long n = tawc_copy_string_from_guest(guest, 512, (const char *)a->b);
            number(" atpath_rc=", n);
            if (n > 0) hex(" atpathHex=", guest, (long)tawc_strlen(guest));
        }
    }
    add("\n");
    emit();
}

void origin_trace_result(const tawcroot_syscall_args *a, long rv)
{
    if (!zygote) return;
    int fd = (int)a->a;
    if (rv < 0) {
        if ((a->nr == TAWC_SYS_fstat || a->nr == TAWC_SYS_fstatat) &&
            fd >= 0 && active() && claim()) {
            failure(a, fd, rv);
            release();
        }
        return;
    }
    const char *kind = 0;
    const char *request = 0;
    int from = -1, dup = 0;
    switch (a->nr) {
    case TAWC_SYS_openat: kind = "openat"; from = fd; request = (const char *)a->b; break;
    case TAWC_SYS_memfd_create: kind = "memfd_create"; request = (const char *)a->a; break;
    case TAWC_SYS_socket: kind = "socket"; break;
    case TAWC_SYS_accept: kind = "accept"; from = fd; break;
    case TAWC_SYS_accept4: kind = "accept4"; from = fd; break;
    case __NR_eventfd2: kind = "eventfd2"; break;
    case __NR_epoll_create1: kind = "epoll_create1"; break;
    case __NR_timerfd_create: kind = "timerfd_create"; break;
    case __NR_inotify_init1: kind = "inotify_init1"; break;
    case TAWC_SYS_fcntl:
        if (a->b != F_DUPFD && a->b != F_DUPFD_CLOEXEC) return;
        kind = "fcntl_dup"; from = fd; dup = 1; break;
    case TAWC_SYS_dup:
    case TAWC_SYS_dup3:
        kind = a->nr == TAWC_SYS_dup ? "dup" : "dup3"; from = fd; dup = 1; break;
    case TAWC_SYS_close:
    case TAWC_SYS_close_range:
    case TAWC_SYS_recvmsg:
    case __NR_recvmmsg:
    case __NR_socketpair:
    case __NR_pipe2: break;
    default: return;
    }
    if (!active() || !claim()) return;
    if (kind) {
        remember((int)rv, kind, from, request, dup, a->nr == TAWC_SYS_openat ? a : 0);
    } else if (a->nr == TAWC_SYS_close) {
        if ((unsigned)fd < SLOTS) table[fd].source = 0;
    } else if (a->nr == TAWC_SYS_close_range) {
        if (!(a->c & 4 /* CLOSE_RANGE_CLOEXEC */))
            for (unsigned i = (unsigned)fd; i < SLOTS && i <= (unsigned)a->b; ++i)
                table[i].source = 0;
    } else if (a->nr == TAWC_SYS_recvmsg) {
        rights((uintptr_t)a->b, fd);
    } else if (a->nr == __NR_recvmmsg) {
        for (long i = 0; i < rv && i < 32; ++i) rights((uintptr_t)a->b + i * 64, fd);
    } else {
        int pair[2], socket = a->nr == __NR_socketpair;
        if (!tawc_copy_from_guest(pair, sizeof pair, (const void *)(socket ? a->d : a->a))) {
            for (int i = 0; i < 2; ++i)
                remember(pair[i], socket ? "socketpair" : "pipe2", -1, 0, 0, 0);
        }
    }
    release();
}
