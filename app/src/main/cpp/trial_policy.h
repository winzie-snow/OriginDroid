// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <map>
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

// Framework trials alone stage the other service types from the verified
// platform mapping. Store exact negative queries, never permission bits.
using NegativeFinds = std::map<std::string, unsigned>;

inline NegativeFinds negative_finds(const std::string& data) {
    NegativeFinds result;
    const std::string prefix = "u:object_r:";
    size_t start = 0;
    while (start < data.size()) {
        const size_t end = data.find('\n', start);
        if (end == std::string::npos || end - start > 142 || result.size() >= 8192) return {};
        const std::string label = data.substr(start, end - start);
        if (label == service || label.size() <= prefix.size() + 3 ||
            label.compare(0, prefix.size(), prefix) || label.compare(label.size()-3, 3, ":s0")) return {};
        const auto type = label.substr(prefix.size(), label.size() - prefix.size() - 3);
        if (type.find_first_not_of("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_")
            != std::string::npos) return {};
        const auto query = std::string(reader) + " " + label + " 1 2";
        if (!result.emplace(query, result.size() + 1).second) return {};
        start = end + 1;
    }
    return result;
}

inline NegativeFinds framework_finds() {
    const int fd = open("framework-linkerconfig/other-services", O_RDONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return {};
    struct stat st{};
    std::string data;
    if (!fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_uid == getuid() &&
        !(st.st_mode & 0222) && st.st_size > 0 && st.st_size <= 1048576) {
        data.resize(static_cast<size_t>(st.st_size));
        if (read(fd, data.data(), data.size()) != st.st_size) data.clear();
    }
    close(fd);
    return negative_finds(data);
}

struct Registry {
    NegativeFinds negatives;
    bool added = false, listed = false, found = false;

    unsigned note(Action action, const std::string& query) {
        if (action == Action::add) added = true;
        if (added && action == Action::list) listed = true;
        if (added && action == Action::find) found = true;
        if (!listed || !found || action != Action::deny) return 0;
        auto it = negatives.find(query);
        return it == negatives.end() ? 0 : it->second;
    }
};

// A terminal denial should say which kind of request failed without
// copying a context, service name or any bytes from the packet.
inline const char* rejection(const std::string& manager, const std::string& query) {
    const bool client = query.find(std::string(reader) + " ") == 0;
    if (!client && query.find(manager + " ") != 0) return "SOURCE";
    if (query.size() >= 4) {
        const auto tail = query.substr(query.size() - 4);
        if (tail == " 1 2") return client ? "READER_FIND" : "MANAGER_FIND";
        if (tail == " 1 1") return client ? "READER_ADD" : "MANAGER_ADD";
        if (tail == " 1 4") return client ? "READER_LIST" : "MANAGER_LIST";
    }
    return "FORMAT";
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

inline int answer(int peer, pid_t& pid, const std::string& manager, Registry& registry) {
    if (!manager_peer(peer, pid)) return 54;
    timeval limit{1, 0};
    if (setsockopt(peer, SOL_SOCKET, SO_RCVTIMEO, &limit, sizeof(limit))) return 55;
    char packet[8192];
    ssize_t n = recv(peer, packet, sizeof(packet), MSG_TRUNC);
    if (n <= 0 || static_cast<size_t>(n) >= sizeof(packet)) return 55;
    const std::string query(packet, static_cast<size_t>(n));
    const auto action = decide(manager, query);
    const unsigned denied_find = registry.note(action, query);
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
    if (denied_find)
        std::printf("OD23_AV %d DENY_FIND %u\n", static_cast<int>(pid), denied_find);
    else
        std::printf("OD23_AV %d %s\n", static_cast<int>(pid), name);
    if (!bit && !denied_find) std::printf("OD29_REJECT %s\n", rejection(manager, query));
    std::fflush(stdout);
    if (send(peer, result, size, MSG_NOSIGNAL) != size) return 56;
    // A negative lookup still returns zero allowed bits. Stay available for
    // the next query only for a mapped reader find after add/list/find.
    return (bit || denied_find) ? 0 : 57;
}

inline int run() {
    const auto manager = manager_label();
    if (manager.empty()) return 51;
    Registry registry{framework_finds()};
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
        int error = answer(peer, pid, manager, registry);
        close(peer);
        if (error) return error;
    }
    return 58;
}
} // namespace origin_policy
