// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <poll.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

// One request in a new private guest root. The client has no property area
// or ro.property_service.version yet, so Android uses its v1 wire format.
// Never connect to a socket, set a host property or handle arbitrary names.
static int trial_ready() {
    const int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return 41;
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    std::strcpy(addr.sun_path, "dev/socket/property_service");
    if (bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) || listen(fd, 1)) return 42;
    std::puts("OD22_LISTEN");
    std::fflush(stdout);
    pollfd event{fd, POLLIN, 0};
    if (poll(&event, 1, 10000) != 1 || !(event.revents & POLLIN)) return 43;
    const int peer = accept4(fd, nullptr, nullptr, SOCK_CLOEXEC);
    close(fd);
    if (peer < 0) return 44;
    ucred cred{};
    socklen_t size = sizeof(cred);
    if (getsockopt(peer, SOL_SOCKET, SO_PEERCRED, &cred, &size) || size != sizeof(cred) ||
        cred.uid != getuid() || cred.pid <= 1 || cred.pid == getpid()) return 45;
    struct Message {
        uint32_t command;
        char name[32];
        char value[92];
    } request{};
    static_assert(sizeof(Message) == 128, "Android property v1 size");
    timeval limit{1, 0};
    if (setsockopt(peer, SOL_SOCKET, SO_RCVTIMEO, &limit, sizeof(limit))) return 46;
    if (recv(peer, &request, sizeof(request), MSG_WAITALL) != sizeof(request)) return 46;
    const Message allowed{1, "servicemanager.ready", "true"};
    if (std::memcmp(&allowed, &request, sizeof(request)) != 0) return 47;
    // The parent additionally matches this kernel PID to the live manager
    // before publishing the value to subsequent, isolated guest readers.
    std::printf("OD22_SET %d %s=%s\n", static_cast<int>(cred.pid), request.name, request.value);
    close(peer);
    return 0;
}
