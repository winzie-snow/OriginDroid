// SPDX-License-Identifier: GPL-3.0-only
// Linux-only fixture for the virtual role and Unix socket transport.
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "read")) {
        struct stat st;
        assert(!stat("/dev/__properties__", &st) && st.st_uid == 0 && st.st_gid == 0);
        printf("%u\n", getuid());
        return 0;
    }
    assert(argc == 1);
    assert(getuid() == 1000 && geteuid() == 1000 && getgid() == 1000 && getegid() == 1000);
    char own[80], content[32] = {0};
    snprintf(own, sizeof(own), "/proc/%d/attr/current", getpid());
    FILE *f = fopen(own, "r");
    assert(f && fgets(content, sizeof(content), f) && !strcmp(content, "trial-label"));
    fclose(f);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un sa = {.sun_family = AF_UNIX, .sun_path = "/dev/socket/property_service"};
    assert(fd >= 0 && !connect(fd, (void *)&sa, sizeof(sa)));
    struct { unsigned cmd; char key[32], value[92]; } msg = {1, "servicemanager.ready", "true"};
    assert(send(fd, &msg, sizeof(msg), 0) == sizeof(msg));
    assert(read(fd, content, 1) == 0);
    close(fd);
    puts("virtual-identity-ok");
    return 0;
}
