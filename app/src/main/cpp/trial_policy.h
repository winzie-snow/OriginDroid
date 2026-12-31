// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <string>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

// An isolated one-class policy for the disposable registry test. These
// identifiers belong to the private driver and trial files only.
namespace origin_policy {
constexpr char reader[] = "u:r:origindroid_reader:s0";
constexpr char service[] = "u:object_r:service_manager_service:s0";
enum class Action { deny, add, list, find };

inline Action decide(const std::string& manager, const std::string& query) {
    if (manager.empty() || manager == reader || manager == service) return Action::deny;
    // Exactly one class (1). Android service_manager has add, find and
    // list in that order. The last field is a hexadecimal permission mask.
    if (query == manager + " " + service + " 1 1") return Action::add;
    if (query == std::string(reader) + " " + manager + " 1 4") return Action::list;
    if (query == std::string(reader) + " " + service + " 1 2") return Action::find;
    return Action::deny;
}

inline std::string manager_label() {
    // Relative to the new guest root. The app staged its own label here.
    int fd = open("proc/thread-self/attr/current", O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return {};
    struct stat st{};
    bool valid = fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_uid == getuid() &&
                 !(st.st_mode & 0222) && st.st_size > 0 && st.st_size <= 4096;
    char label[4096];
    ssize_t n = valid ? read(fd, label, sizeof(label)) : -1;
    close(fd);
    if (n <= 0 || n != st.st_size) return {};
    while (n && (label[n - 1] == '\0' || label[n - 1] == '\n')) --n;
    for (ssize_t i = 0; i < n; ++i) {
        if (label[i] < '!' || label[i] > '~') return {};
    }
    std::string value(label, static_cast<size_t>(n));
    return value.compare(0, 4, "u:r:") == 0 && value != reader ? value : std::string{};
}

inline bool manager_peer(int peer, pid_t& manager) {
    ucred cred{};
    socklen_t size = sizeof(cred);
    if (getsockopt(peer, SOL_SOCKET, SO_PEERCRED, &cred, &size) || size != sizeof(cred) ||
        cred.uid != getuid() || cred.pid <= 1 || cred.pid == getpid() ||
        (manager && manager != cred.pid)) return false;
    // Only the fixed manager invocation creates this numeric entry.
    char path[64], target[32];
    std::snprintf(path, sizeof(path), "proc/%d", static_cast<int>(cred.pid));
    constexpr char expected[] = "thread-self";
    if (readlink(path, target, sizeof(target)) != sizeof(expected)-1 ||
        std::memcmp(target, expected, sizeof(expected)-1)) return false;
    manager = cred.pid;
    return true;
}

inline int answer(int peer, pid_t& pid, const std::string& manager) {
    if (!manager_peer(peer, pid)) return 54;
    timeval limit{1, 0};
    if (setsockopt(peer, SOL_SOCKET, SO_RCVTIMEO, &limit, sizeof(limit))) return 55;
    char packet[8192];
    ssize_t n = recv(peer, packet, sizeof(packet), MSG_TRUNC);
    if (n <= 0 || static_cast<size_t>(n) >= sizeof(packet)) return 55;
    auto action = decide(manager, std::string(packet, static_cast<size_t>(n)));
    const char* name = "DENIED";
    unsigned bit = 0;
    switch (action) {
        case Action::add:  name = "ADD";  bit = 1; break;
        case Action::list: name = "LIST"; bit = 4; break;
        case Action::find: name = "FIND"; bit = 2; break;
        case Action::deny: break;
    }
    // allowed, decided, auditallow, auditdeny, seqno, flags. No permissive
    // bit and no grant for a different permission, target or caller.
    char result[64];
    int size = std::snprintf(result, sizeof(result), "%x ffffffff 0 ffffffff 1 0", bit);
    std::printf("OD23_AV %d %s\n", static_cast<int>(pid), name);
    std::fflush(stdout);
    if (send(peer, result, size, MSG_NOSIGNAL) != size) return 56;
    return bit ? 0 : 57;
}

inline int run() {
    const auto manager = manager_label();
    if (manager.empty()) return 51;
    const int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0) return 52;
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    std::strcpy(addr.sun_path, "sys/fs/selinux/access");
    if (bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) || listen(fd, 4)) return 52;
    std::puts("OD23_POLICY");
    std::fflush(stdout);
    pid_t pid = 0;
    for (unsigned i = 0; i < 24; ++i) {
        pollfd event{fd, POLLIN, 0};
        if (poll(&event, 1, 120000) != 1 || !(event.revents & POLLIN)) return 53;
        int peer = accept4(fd, nullptr, nullptr, SOCK_CLOEXEC);
        if (peer < 0) return 54;
        int error = answer(peer, pid, manager);
        close(peer);
        if (error) return error;
    }
    return 58;
}
} // namespace origin_policy
