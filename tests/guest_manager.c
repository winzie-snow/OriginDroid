// SPDX-License-Identifier: GPL-3.0-only
// Linux-only fixture for virtual identity, security context and socket transport.
#define main binder_test_entry
#include "../guest-probe/binder_probe.c"
#undef main
#include <assert.h>
#include <sys/socket.h>
#include <sys/un.h>

#define OWN "u:r:fixture:s0"
#define TARGET "u:object_r:service_manager_service:s0"
#define CLIENT "u:r:origindroid_reader:s0"
#define ACCESS "/sys/fs/selinux/access"

static void policy(const char *query, unsigned bit) {
    int peer = open(ACCESS, O_RDWR | O_CLOEXEC);
    assert(peer >= 0);
    size_t n = strlen(query);
    assert(write(peer, query, n) == (ssize_t)n);
    char buf[256] = {0};
    assert(read(peer, buf, sizeof(buf)-1) > 0);
    unsigned allowed, decided, audit, denied, seq, flags;
    assert(sscanf(buf, "%x %x %x %x %u %x", &allowed, &decided, &audit, &denied, &seq, &flags) == 6);
    assert(allowed == bit && decided == UINT32_MAX && !audit && denied == UINT32_MAX && seq == 1 && !flags);
    close(peer);
}

// Request the same sender context mechanism as Android's service manager.
// This is a Linux test protocol only. No Android service is impersonated.
static void receive_request(void) {
    struct flat_binder_object mgr = {.flags = FLAT_BINDER_FLAG_TXN_SECURITY_CTX};
    assert(!ioctl(fd, BINDER_SET_CONTEXT_MGR_EXT, &mgr));
    send_command(BC_ENTER_LOOPER, NULL, 0);
    puts("waiting-for-client");
    fflush(stdout);
    for (int attempt = 0; attempt < 8; ++attempt) {
        uint8_t buf[1024];
        struct binder_write_read rw = {.read_size = sizeof(buf), .read_buffer = (uintptr_t)buf};
        assert(!ioctl(fd, BINDER_WRITE_READ, &rw) && rw.read_consumed <= sizeof buf);
        for (size_t pos = 0; pos < rw.read_consumed;) {
            uint32_t op;
            assert(rw.read_consumed - pos >= 4);
            memcpy(&op, buf + pos, 4);
            pos += 4;
            if (op == BR_NOOP || op == BR_SPAWN_LOOPER) continue;
            struct binder_transaction_data_secctx tx;
            assert(op == BR_TRANSACTION_SEC_CTX && rw.read_consumed - pos >= sizeof tx);
            memcpy(&tx, buf + pos, sizeof tx);
            assert(tx.secctx >= mapping && tx.secctx - mapping <= RANGE - sizeof(CLIENT));
            assert(!memcmp((void *)tx.secctx, CLIENT, sizeof(CLIENT)));
            assert(tx.transaction_data.code == TEST_CALL && tx.transaction_data.data_size == CHALLENGE);
            uintptr_t data = tx.transaction_data.data.ptr.buffer;
            assert(data >= mapping && data - mapping <= RANGE - CHALLENGE);
            policy(CLIENT " " OWN " 1 4", 4);
            policy(CLIENT " " TARGET " 1 2", 2);
            // This service is deliberately absent. A negative decision must
            // grant no bits and still allow the next genuine manager find.
            policy(CLIENT " u:object_r:activity_service:s0 1 2", 0);
            policy(CLIENT " " TARGET " 1 2", 2);
            uint8_t reply[CHALLENGE];
            for (int i = 0; i < CHALLENGE; ++i) reply[i] = ((uint8_t*)data)[CHALLENGE - 1 - i];
            send_command(BC_FREE_BUFFER, &data, sizeof data);
            send_data(BC_REPLY, 0, reply, sizeof reply);
            assert(!receive(BR_TRANSACTION_COMPLETE, NULL, 0));
            return;
        }
    }
    assert(0);
}

int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "read")) {
        struct stat st;
        assert(!stat("/dev/__properties__", &st) && st.st_uid == 0 && st.st_gid == 0);
        assert(open(ACCESS, O_RDWR | O_CLOEXEC) < 0);
        printf("%u\n", getuid());
        return 0;
    }
    assert(argc == 1);
    assert(getuid() == 1000 && geteuid() == 1000 && getgid() == 1000 && getegid() == 1000);
    char own[80], content[32] = {0};
    snprintf(own, sizeof(own), "/proc/%d/attr/current", getpid());
    FILE *f = fopen(own, "r");
    assert(f && fgets(content, sizeof(content), f) && !strcmp(content, OWN));
    fclose(f);
    f = fopen("/sys/fs/selinux/enforce", "r");
    assert(f && fgetc(f) == '1');
    fclose(f);
    int status = open("/sys/fs/selinux/status", O_RDONLY | O_CLOEXEC);
    assert(status >= 0);
    uint32_t *words = mmap(NULL, 4096, PROT_READ, MAP_SHARED, status, 0);
    assert(words != MAP_FAILED && words[2] == 1 && words[4] == 1);
    munmap(words, 4096);
    close(status);
    assert(open(ACCESS, O_RDONLY | O_CLOEXEC) < 0);
    policy(OWN " " TARGET " 1 1", 1);
    int sock = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un sa = {.sun_family = AF_UNIX, .sun_path = "/dev/socket/property_service"};
    assert(sock >= 0 && !connect(sock, (void *)&sa, sizeof(sa)));
    struct { unsigned cmd; char key[32], value[92]; } msg = {1, "servicemanager.ready", "true"};
    assert(send(sock, &msg, sizeof(msg), 0) == sizeof(msg));
    assert(read(sock, content, 1) == 0);
    close(sock);
    connect_driver();
    receive_request();
    puts("virtual-identity-ok");
    return 0;
}
