#include <jni.h>
#include <sys/utsname.h>
#include <unistd.h>
#include <string>

// Read-only host facts. These do not establish support for a guest runtime.
// Do not try optional syscalls on the UI process: Android may terminate it.
extern "C" JNIEXPORT jstring JNICALL
Java_dev_winzie_origindroid_Probe_run(JNIEnv* env, jobject) {
    utsname kernel{};
    std::string out = "Kernel|";
    if (uname(&kernel) == 0) {
        out += std::string(kernel.release) + " (" + kernel.machine + ")";
    } else {
        out += "Unavailable";
    }
    const long page = sysconf(_SC_PAGESIZE);
    out += "\nPage size|";
    out += page > 0 ? std::to_string(page) + " bytes" : "Unavailable";
    return env->NewStringUTF(out.c_str());
}
