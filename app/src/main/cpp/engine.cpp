// SPDX-License-Identifier: GPL-3.0-only
// A single same-UID child. stdin accepts only touch, two fixed crash probes and stop.
// No shell protocol or external control socket.
#include "rootless/rootless_instance.h"
#include "trial_ready.h"
#include "trial_policy.h"
#include <chrono>
#include <csignal>
#include <cstdio>
#include <cerrno>
#include <fcntl.h>
#include <poll.h>
#include <cstring>
#include <limits.h>
#include <sys/prctl.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>

using namespace vine::rootless;
using Clock = std::chrono::steady_clock;

static bool regular(const std::string& path) {
    struct stat st{};
    return lstat(path.c_str(), &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0;
}

static int failure(const std::string& why) {
    printf("error %s\n", why.c_str());
    return 1;
}

// Use logd inside this guest. The fixed command can run before the guest
// completes boot. Never query host logcat, even if no guest logs are available.
static void log_stream(Instance& vm) {
    vm.exec_detached({"/system/bin/logcat", "-b", "crash", "-b", "main", "-b", "system",
                      "-v", "threadtime", "-f", "/run/user/1000/origin.log", "-r", "384", "-n", "2",
                      "*:W", "zygote64:V", "zygote:V", "Zygote:I", "SystemServer:I",
                      "AndroidRuntime:V", "DEBUG:V", "art:V"});
}

static void snapshot(Instance& vm, bool crash_only = false) {
    // The crash ring is independent of normal service restarts. A busy main
    // buffer can otherwise evict it from a combined last-N dump in seconds.
    const auto result = crash_only
        ? vm.exec({"/system/bin/logcat", "-d", "-b", "crash", "-t", "300", "-v", "threadtime"}, 2500)
        : vm.exec({"/system/bin/logcat", "-d", "-b", "crash", "-b", "main",
                   "-b", "system", "-t", "800", "-v", "threadtime"}, 2500);
    if (result.exit_code != 0 || result.output.empty()) {
        printf("trace Guest %s unavailable or empty (exit %d)\n",
               crash_only ? "crash buffer" : "logcat", result.exit_code);
        return;
    }
    const std::string path = vm.layout().logs + (crash_only ? "/crash.log" : "/snapshot.log");
    const int fd = open(path.c_str(), O_CREAT | O_TRUNC | O_WRONLY | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) return;
    size_t offset = 0;
    while (offset < result.output.size()) {
        ssize_t n = write(fd, result.output.data()+offset, result.output.size()-offset);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        offset += n;
    }
    close(fd);
    if (crash_only) puts("trace Sampled guest crash buffer");
}

int main(int argc, char** argv) {
    signal(SIGPIPE, SIG_IGN);
    setvbuf(stdout, nullptr, _IOLBF, 0);
    umask(022);
    if (getuid() != geteuid() || getuid() % 100000 < 10000)
        return failure("An ordinary Android app identity is required.");
    // Separate diagnostic process, with a private working directory. exec
    // preserves our PID and parent-death signal for reliable cleanup.
    if (argc == 2 && (!strcmp(argv[1], "--trial-binderd") || !strcmp(argv[1], "--trial-ready") ||
                      !strcmp(argv[1], "--trial-policy") || !strcmp(argv[1], "--trial-registry-driver"))) {
        if (getuid() % 100000 > 19999) return failure("Expected the ordinary app identity.");
        const pid_t parent = getppid();
        if (parent <= 1 || prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != parent) return 2;
        if (!strcmp(argv[1], "--trial-policy")) {
            umask(077);
            return origin_policy::run();
        }
        if (!strcmp(argv[1], "--trial-ready")) {
            umask(077);
            return trial_ready();
        }
        char path[PATH_MAX];
        const ssize_t n = readlink("/proc/self/exe", path, sizeof(path));
        if (n <= 0 || n >= static_cast<ssize_t>(sizeof(path))) return 3;
        std::string exe(path, n);
        const auto slash = exe.rfind('/');
        if (slash == std::string::npos) return 3;
        exe = exe.substr(0, slash + 1) + "libbinderd.so";
        umask(077);
        if (!strcmp(argv[1], "--trial-registry-driver"))
            execl(exe.c_str(), "libbinderd.so", "--secctx", origin_policy::reader, "binderfs",
                  static_cast<char*>(nullptr));
        else
            execl(exe.c_str(), "libbinderd.so", "binderfs", static_cast<char*>(nullptr));
        return 4;
    }
    if (argc != 3) return failure("Expected the Android 13 container paths.");
    InstanceConfig cfg;
    cfg.path = argv[1];
    cfg.id = "lineage13";
    cfg.lib_dir = argv[2];
    cfg.width = 576; cfg.height = 1280; cfg.dpi = 240;
    cfg.refresh_hz = 60; cfg.ram_mb = 3072;
    cfg.gpu = false; cfg.host_has_32bit = false;
    struct stat st{};
    if (lstat((cfg.path + "/ramdisk.img").c_str(), &st) == 0 || errno != ENOENT ||
        !regular(cfg.path + "/system.img") || !regular(cfg.path + "/vendor.img"))
        return failure("Expected two Waydroid images without a ramdisk.");
    // Prevent an overlapping process from touching the previous guest's data.
    int lock = open((cfg.path + "/session.lock").c_str(), O_RDWR|O_CREAT|O_CLOEXEC|O_NOFOLLOW, 0600);
    if (lock < 0 || flock(lock, LOCK_EX | LOCK_NB)) return failure("Container is in use.");
    Instance vm(cfg);
    const auto& layout = vm.layout();
    for (const char* name : {"/origin.log", "/origin.log.1", "/origin.log.2", "/origin-fd.log"})
        unlink((layout.run + name).c_str());
    unlink((layout.logs + "/snapshot.log").c_str());
    unlink((layout.logs + "/crash.log").c_str());
    unlink(layout.vinefb.c_str());
    std::string why;
    if (!vm.start(&why)) return failure(why);
    puts("preparing");
    bool init = false, marked = false, stream = false;
    auto retry = Clock::now();
    int probes = 0;
    bool sampled = false, input_error = false;
    std::string inbox;
    while (vm.active()) {
        vm.poll();
        if (!vm.active()) break;
        if (!init && vm.init_pid() > 0) {
            init = true;
            puts("init");
            retry = Clock::now() + std::chrono::seconds(2);
        }
        if (init && !stream && Clock::now() >= retry) {
            if (regular(layout.run + "/origin.log")) {
                stream = true;
                puts("trace Guest log stream active");
            } else {
                if (probes == 0 || probes == 2 || probes == 6) log_stream(vm);
                else snapshot(vm);
                ++probes;
                retry = Clock::now() + std::chrono::seconds(probes > 6 ? 15 : 3);
            }
        }
        if (vm.booted() && !marked) {
            marked = true;
            puts("marker");
        }
        pollfd fd{STDIN_FILENO, POLLIN, 0};
        const int n = poll(&fd, 1, 120);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 || (fd.revents & (POLLERR|POLLHUP|POLLNVAL))) break;
        if (n == 0) continue;
        char buf[8192];
        ssize_t got = read(STDIN_FILENO, buf, sizeof(buf));
        if (got < 0 && errno == EINTR) continue;
        if (got <= 0) break;
        inbox.append(buf, got);
        size_t end;
        while ((end = inbox.find('\n')) != std::string::npos) {
            const auto line = inbox.substr(0, end);
            inbox.erase(0, end + 1);
            if (line == "stop") { vm.stop(); puts("stopped"); return 0; }
            if (line == "crash" && init && !sampled) {
                sampled = true;
                snapshot(vm, true);
                snapshot(vm);
            }
            if (line.size() < 1024 && line.rfind("touch ", 0) == 0 &&
                !vm.send_input(line) && !input_error) {
                input_error = true;
                puts("trace Could not deliver touch to the guest display server");
            }
        }
        if (inbox.size() > 1024) break;
    }
    if (vm.state() == Instance::State::Error) return failure(vm.error());
    vm.stop();
    puts("stopped");
    return 0;
}
