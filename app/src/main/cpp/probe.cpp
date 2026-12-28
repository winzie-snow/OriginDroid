#include <jni.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/utsname.h>
#include <unistd.h>
#include <string>

// Each line: name|PASS/WARN/FAIL|detail
extern "C" JNIEXPORT jstring JNICALL
Java_dev_winzie_origindroid_Probe_run(JNIEnv* env, jobject) {
    std::string out;
    auto add = [&](const char* name, bool ok, const std::string& detail, bool required = true) {
        out += std::string(name) + "|" + (ok ? "PASS" : required ? "FAIL" : "WARN") + "|" + detail + "\n";
    };
    utsname u{};
    bool named = uname(&u) == 0;
    add("Kernel", named, named ? std::string(u.release) + " " + u.machine : "uname failed");
    long page = sysconf(_SC_PAGESIZE);
    add("Page size", page == 4096, std::to_string(page) + " bytes (guest images may assume 4096)", false);

    unsigned int trap = 0x00030000u;  // SECCOMP_RET_TRAP
    add("Seccomp trap", syscall(__NR_seccomp, 2 /* GET_ACTION_AVAIL */, 0, &trap) == 0,
        "Needed to intercept guest system calls");

    int fd = static_cast<int>(syscall(__NR_memfd_create, "probe", 1u));
    add("memfd", fd >= 0, "Anonymous shared memory");
    if (fd >= 0) close(fd);

    void* m = mmap(nullptr, page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    bool exec = m != MAP_FAILED && mprotect(m, page, PROT_READ | PROT_EXEC) == 0;
    add("Executable memory", exec, "Anonymous memory can be made executable");
    if (m != MAP_FAILED) munmap(m, page);

    int gpu = open("/dev/kgsl-3d0", O_RDWR | O_CLOEXEC);
    add("Adreno device node", gpu >= 0, "/dev/kgsl-3d0 (does not prove guest GPU acceleration)", false);
    if (gpu >= 0) close(gpu);
    return env->NewStringUTF(out.c_str());
}
