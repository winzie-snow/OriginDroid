// SPDX-License-Identifier: GPL-3.0-only
// Standalone guest-only Binder trial. The server is a one-request test peer.
// A different, fresh driver is used for the real Android manager inquiry.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <link.h>
#include <linux/android/binder.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <android/dlext.h>
#include <sys/system_properties.h>
#endif

enum { CHALLENGE = 32, RANGE = 1024 * 1024 - 8192, TEST_CALL = 1,
       PING = 0x5f504e47, INTERFACE = 0x5f4e5446 }; // IBinder::_PNG, _NTF
static int fd;
static uintptr_t mapping;

static void connect_driver(void) {
    struct stat st;
    // No kernel Binder device. Both the private endpoint and the open
    // descriptor supplied by the userspace driver must be sockets.
    if (stat("/dev/binderfs/binder", &st) || !S_ISSOCK(st.st_mode)) exit(11);
    fd = open("/dev/binder", O_RDWR | O_CLOEXEC);
    if (fd < 0 || fstat(fd, &st) || !S_ISSOCK(st.st_mode)) exit(12);
    struct binder_version version = {0};
    if (ioctl(fd, BINDER_VERSION, &version) || version.protocol_version != 8) exit(13);
    uint32_t count = 0;
    if (ioctl(fd, BINDER_SET_MAX_THREADS, &count)) exit(14);
    void *p = mmap(NULL, RANGE, PROT_READ, MAP_PRIVATE | MAP_NORESERVE, fd, 0);
    if (p == MAP_FAILED) exit(15);
    mapping = (uintptr_t)p;
}

// A command is a packed 32-bit opcode followed immediately by its argument.
static void send_command(uint32_t op, const void *arg, size_t size) {
    uint8_t bytes[4 + sizeof(struct binder_transaction_data)];
    if (size > sizeof(bytes) - 4 || size != _IOC_SIZE(op)) exit(16);
    memcpy(bytes, &op, 4);
    if (size) memcpy(bytes + 4, arg, size);
    struct binder_write_read rw = {.write_size = 4 + size, .write_buffer = (uintptr_t)bytes};
    int rc;
    do rc = ioctl(fd, BINDER_WRITE_READ, &rw); while (rc < 0 && errno == EINTR);
    if (rc || rw.write_consumed != rw.write_size) exit(17);
}

static void send_data(uint32_t op, uint32_t code, const void *data, size_t size) {
    struct binder_transaction_data tx = {.code = code, .data_size = size};
    tx.data.ptr.buffer = (uintptr_t)data;
    send_command(op, &tx, sizeof(tx));
}

// Only plain synchronous data. No embedded objects, file descriptors or
// arbitrary calls. A missing manager is retryable during initial startup.
static int receive(uint32_t expected, uint8_t *out, size_t capacity) {
    for (unsigned pass = 0; pass < 32; ++pass) {
        uint8_t buf[1024];
        struct binder_write_read rw = {.read_size = sizeof(buf), .read_buffer = (uintptr_t)buf};
        int rc;
        do rc = ioctl(fd, BINDER_WRITE_READ, &rw); while (rc < 0 && errno == EINTR);
        if (rc || !rw.read_consumed || rw.read_consumed > sizeof(buf)) exit(18);
        for (size_t pos = 0; pos < rw.read_consumed;) {
            uint32_t op;
            if (rw.read_consumed - pos < 4) exit(19);
            memcpy(&op, buf + pos, 4);
            pos += 4;
            size_t size = _IOC_SIZE(op);
            if (size > rw.read_consumed - pos) exit(19);
            const uint8_t *arg = buf + pos;
            pos += size;
            if (op == BR_NOOP || op == BR_SPAWN_LOOPER) continue;
            if (op == BR_TRANSACTION_COMPLETE) {
                if (expected == op) return 0;
                continue;
            }
            if (op == BR_FAILED_REPLY || op == BR_DEAD_REPLY) return -1;
            struct binder_transaction_data tx;
            if (op != expected || size != sizeof(tx)) exit(20);
            memcpy(&tx, arg, size);
            if (tx.offsets_size || (tx.flags & (TF_ONE_WAY | TF_STATUS_CODE))) exit(21);
            if (op == BR_TRANSACTION && (tx.code != TEST_CALL || tx.sender_pid <= 0 ||
                    tx.sender_pid == getpid() || tx.sender_euid != geteuid())) exit(22);
            uintptr_t addr = tx.data.ptr.buffer;
            if (tx.data_size > capacity || addr < mapping || addr - mapping > RANGE - tx.data_size) exit(23);
            if (tx.data_size) memcpy(out, (void *)addr, tx.data_size);
            if (addr) send_command(BC_FREE_BUFFER, &addr, sizeof(addr));
            return (int)tx.data_size;
        }
    }
    exit(24);
}

static int peer(void) {
    int zero = 0;
    if (ioctl(fd, BINDER_SET_CONTEXT_MGR, &zero)) return 25;
    send_command(BC_ENTER_LOOPER, NULL, 0);
    puts("OD20_READY");
    fflush(stdout);
    uint8_t request[CHALLENGE], answer[CHALLENGE];
    if (receive(BR_TRANSACTION, request, sizeof(request)) != CHALLENGE) return 26;
    for (size_t i = 0; i < CHALLENGE; ++i) answer[i] = request[CHALLENGE - i - 1];
    send_data(BC_REPLY, 0, answer, sizeof(answer));
    if (receive(BR_TRANSACTION_COMPLETE, NULL, 0)) return 27;
    puts("OD20_REPLIED");
    return 0;
}

static int client(const char *nonce) {
    uint8_t reply[CHALLENGE];
    send_data(BC_TRANSACTION, TEST_CALL, nonce, CHALLENGE);
    if (receive(BR_REPLY, reply, sizeof(reply)) != CHALLENGE) return 28;
    for (size_t i = 0; i < CHALLENGE; ++i) if (reply[i] != nonce[CHALLENGE - i - 1]) return 29;
    printf("OD20_REPLY %.*s\n", CHALLENGE, (const char *)reply);
    return 0;
}

// Android String16 is length-prefixed, terminated and padded to four bytes.
static int manager_descriptor(const uint8_t *data, int length) {
    static const char name[] = "android.os.IServiceManager";
    const uint32_t n = sizeof(name) - 1;
    uint32_t actual;
    if (length != (int)((4 + 2 * sizeof(name) + 3) & ~(size_t)3)) return 0;
    memcpy(&actual, data, 4);
    if (actual != n) return 0;
    for (size_t i = 0; i <= n; ++i)
        if (data[4 + 2*i] != (uint8_t)name[i] || data[5 + 2*i]) return 0;
    return 1;
}

static int query_manager(void) {
    uint8_t reply[256];
    for (unsigned attempt = 0; attempt < 40; ++attempt) {
        send_data(BC_TRANSACTION, PING, NULL, 0);
        int n = receive(BR_REPLY, reply, sizeof(reply));
        if (n < 0) { usleep(100000); continue; }
        if (n != 0) return 31;
        puts("OD20_PONG");
        fflush(stdout);
        send_data(BC_TRANSACTION, INTERFACE, NULL, 0);
        if (!manager_descriptor(reply, receive(BR_REPLY, reply, sizeof(reply)))) return 32;
        puts("OD20_INTERFACE android.os.IServiceManager");
        return 0;
    }
    return 30;
}

// Standalone lookup only. Match HWUI's basename and flags. Never call a
// graphics function, accept a path from the caller or connect to Binder.
static int check_graphics(void) {
    static const char *const symbols[] = {
        "AHardwareBuffer_fromHardwareBuffer",
        "AHardwareBuffer_toHardwareBuffer",
        "ANativeWindow_fromSurface",
    };
    void *handle = dlopen("libandroid.so", RTLD_NOW | RTLD_NODELETE);
    if (!handle) {
        const char *error = dlerror();
        if (error) fprintf(stderr, "libandroid.so open failed: %.512s\n", error);
        return 40;
    }
    for (unsigned i = 0; i < sizeof(symbols) / sizeof(symbols[0]); ++i) {
        if (!dlsym(handle, symbols[i])) {
            fprintf(stderr, "Failed to find required symbol %s\n", symbols[i]);
            return 41 + (int)i;
        }
    }
    puts("OD28_GRAPHICS");
    return 0;
}

// Search only the plugin handle and its dependency graph. Never separately
// load a client to make a missing edge pass. Do not call any of these exports.
static const char *symbol_origin(void *handle, const char *name) {
    void *symbol = dlsym(handle, name);
    Dl_info info = {0};
    return symbol && dladdr(symbol, &info) ? info.dli_fname : NULL;
}

static int check_art_plugin(void) {
    void *handle = dlopen("libadbconnection.so", RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        const char *error = dlerror();
        if (error) fprintf(stderr, "ART plugin dlopen failed: %.512s\n", error);
        return 48;
    }
    const char *init = symbol_origin(handle, "ArtPlugin_Initialize");
    const char *deinit = symbol_origin(handle, "ArtPlugin_Deinitialize");
    if (!init || !deinit || strcmp(init, deinit)) return 49;
    const char *client = symbol_origin(handle, "adbconnection_client_new");
    if (!client || !strcmp(init, client)) return 50;
    printf("OD32_PLUGIN %s\nOD32_CLIENT %s\n", init, client);
    return 0;
}

struct jni_mapping { const char *name; char path[256]; };

static int find_jni_mapping(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size;
    struct jni_mapping *found = data;
    const char *path = info->dlpi_name;
    if (!path) return 0;
    const char *slash = strrchr(path, '/');
    if (strcmp(slash ? slash + 1 : path, found->name)) return 0;
    size_t len = strnlen(path, sizeof(found->path));
    if (found->path[0] || len == sizeof(found->path)) return 1;
    memcpy(found->path, path, len + 1);
    return 0;
}

// Load by the same fixed basename as the guest, without calling JNI_OnLoad.
// Only the Vivo probe allows the entry point to be absent. A dependency's
// symbol never counts. The app independently checks the exact staged path.
static int check_platform_jni(const char *name, const char *marker, int require_jni) {
    void *handle = dlopen(name, RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        const char *error = dlerror();
        if (error) fprintf(stderr, "%s dlopen failed: %.512s\n", name, error);
        return 51;
    }
    struct jni_mapping found = {.name = name};
    if (dl_iterate_phdr(find_jni_mapping, &found) || !found.path[0]) return 52;
    void *entry = dlsym(handle, "JNI_OnLoad");
    if (!entry && require_jni) return 53;
    if (entry) {
        Dl_info owner = {0};
        if (!dladdr(entry, &owner) || !owner.dli_fname || strcmp(owner.dli_fname, found.path)) return 53;
    }
    printf("%s %s %s\n", marker, entry ? "JNI" : "OPEN", found.path);
    return 0;
}

#ifdef __ANDROID__
// Match ART's boot-class lookup inside the guest. Check the symbol's
// defining file without calling JNI_OnLoad or starting a runtime or service.
static int check_boot_jni(const char *ns_name, const char *library, const char *origin, const char *marker) {
    void *libdl = dlopen("libdl_android.so", RTLD_NOW);
    if (!libdl) return 44;
    typedef struct android_namespace_t *(*get_ns_fn)(const char *);
    get_ns_fn get_ns = (get_ns_fn)dlsym(libdl, "android_get_exported_namespace");
    if (!get_ns) return 44;
    android_dlextinfo info = {
        .flags = ANDROID_DLEXT_USE_NAMESPACE,
        .library_namespace = get_ns(ns_name),
    };
    if (!info.library_namespace) return 45;
    void *handle = android_dlopen_ext(library, RTLD_NOW, &info);
    if (!handle) {
        const char *error = dlerror();
        if (error) fprintf(stderr, "%s dlopen failed: %.512s\n", library, error);
        return 46;
    }
    const char *owner = symbol_origin(handle, "JNI_OnLoad");
    if (!owner || strcmp(owner, origin)) return 47;
    puts(marker);
    return 0;
}
#endif

int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "check-graphics")) return check_graphics();
    if (argc == 2 && !strcmp(argv[1], "check-art-plugin")) return check_art_plugin();
    if (argc == 2 && !strcmp(argv[1], "check-vivo-runtime"))
        return check_platform_jni("libvivo_runtime.so", "OD34_VIVO", 0);
    if (argc == 2 && !strcmp(argv[1], "check-media-jni"))
        return check_platform_jni("libmedia_jni.so", "OD39_MEDIA", 1);
    if (argc == 2 && !strcmp(argv[1], "check-soundpool"))
        return check_platform_jni("libsoundpool.so", "OD40_SOUNDPOOL", 1);
    if (argc == 2 && !strcmp(argv[1], "check-audioeffect-jni"))
        return check_platform_jni("libaudioeffect_jni.so", "OD40_EFFECT", 1);
    if (argc == 2 && !strcmp(argv[1], "check-rtp-jni"))
        return check_platform_jni("librtp_jni.so", "OD40_RTP", 1);
#ifdef __ANDROID__
    if (argc == 2 && !strcmp(argv[1], "check-connectivity"))
        return check_boot_jni("com_android_tethering", "libframework-connectivity-tiramisu-jni.so",
            "/apex/com.android.tethering/lib64/libframework-connectivity-tiramisu-jni.so", "OD30_CONNECTIVITY");
    if (argc == 2 && !strcmp(argv[1], "check-statsd"))
        return check_boot_jni("com_android_os_statsd", "libstats_jni.so",
            "/apex/com.android.os.statsd/lib64/libstats_jni.so", "OD33_STATSD");
    if (argc == 2 && !strcmp(argv[1], "check-conscrypt"))
        return check_boot_jni("com_android_conscrypt", "libjavacrypto.so",
            "/apex/com.android.conscrypt/lib64/libjavacrypto.so", "OD35_CONSCRYPT");
    // Read with the staged Android libc. A sent message alone is insufficient.
    if (argc == 2 && !strcmp(argv[1], "read-ready")) {
        char value[PROP_VALUE_MAX] = {0};
        int n = __system_property_get("servicemanager.ready", value);
        if (!n) puts("OD22_UNSET");
        else if (n == 4 && !strcmp(value, "true")) printf("OD22_READ %s\n", value);
        else return 33;
        // The guest starts empty. Only the PD2309 preload profile adds this key.
        // Emit at most five decimal characters for an exact match by the caller.
        n = __system_property_get("ro.vivo.os.version", value);
        if (n) {
            if (n < 1 || n > 5 || strspn(value, "0123456789.") != (size_t)n) return 33;
            printf("OD38_VIVO_OS %s\n", value);
        }
        n = __system_property_get("dalvik.vm.heapsize", value);
        if (n) {
            if (n != 4 || value[3] != 'm' || strspn(value, "0123456789") != 3) return 33;
            printf("OD39_HEAP_PROP %s\n", value);
        }
        return 0;
    }
#endif
    if (argc == 2 && !strcmp(argv[1], "peer")) { connect_driver(); return peer(); }
    if (argc == 2 && !strcmp(argv[1], "manager")) { connect_driver(); return query_manager(); }
    if (argc == 3 && !strcmp(argv[1], "client") && strlen(argv[2]) == CHALLENGE &&
        strspn(argv[2], "0123456789abcdef") == CHALLENGE) {
        connect_driver();
        return client(argv[2]);
    }
    return 10;
}
