// SPDX-License-Identifier: GPL-3.0-only
// Linux-only listener fixture. No Android classes or guest system image.
#include <assert.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

static int inherited(const char *key, const char *path) {
    assert(getenv(key));
    int fd = atoi(getenv(key));
    assert(fd >= 3 && !fcntl(fd, F_GETFD));
    struct sockaddr_un addr = {0};
    socklen_t len = sizeof(addr);
    assert(!getsockname(fd, (struct sockaddr *)&addr, &len));
    assert(addr.sun_family == AF_UNIX && !strcmp(addr.sun_path, path));
    assert(access(path, F_OK) != 0);
    int state = -1;
    len = sizeof(state);
    assert(!getsockopt(fd, SOL_SOCKET, SO_ACCEPTCONN, &state, &len) && state == 0);
    return fd;
}

int main(int argc, char **argv) {
    assert(getpid() > 1 && getppid() == 1);
    const char *expected[] = {
        "/system/bin/app_process64", "-Xzygote", "-Xbootclasspath:/system/framework/fixture.jar",
        "-Xbootclasspath-locations:/system/framework/fixture.jar", "-Ximage:/system/non-existent/boot.art",
        "-Xnoimage-dex2oat", "-Djava.io.tmpdir=/data/local/tmp", "/system/bin", "--zygote",
        "--socket-name=zygote", "--enable-lazy-preload"
    };
    assert(argc == (int)(sizeof(expected) / sizeof(*expected)));
    for (int i = 0; i < argc; ++i) assert(!strcmp(expected[i], argv[i]));
    int a = inherited("ANDROID_SOCKET_zygote", "/dev/socket/zygote");
    int b = inherited("ANDROID_SOCKET_usap_pool_primary", "/dev/socket/usap_pool_primary");
    const char *mode = getenv("FIXTURE");
    assert(mode && a != b);
    // Even a matching string from the child cannot count as supervision.
    puts("OD31_REAPED");
    fflush(stdout);
    if (!strcmp(mode, "idle")) return 0;
    if (!strcmp(mode, "reversed")) {
        assert(!listen(b, 1));
    } else {
        assert(!listen(a, 1));
        if (!strcmp(mode, "single")) { usleep(200000); return 9; }
        assert(!listen(b, 1));
        if (!strcmp(mode, "short")) { usleep(200000); return 0; }
    }
    sleep(6);
    return 77;
}
