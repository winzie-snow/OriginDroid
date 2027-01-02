// SPDX-License-Identifier: GPL-3.0-only
#include <jni.h>
#include <android/native_window_jni.h>
#include "display/display_bridge.h"

// All calls come from a single Android UI thread. DisplayBridge owns its
// rendering thread and keeps a reference to the window until close().
static vine::display::DisplayBridge screen;
static uint64_t previous_frames = 0;

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_winzie_origindroid_NativeScreen_attach(JNIEnv* env, jobject, jstring path, jobject surface) {
    screen.close();
    const char* p = env->GetStringUTFChars(path, nullptr);
    if (!p) return false;
    std::string error;
    bool ok = screen.open(p, &error);
    env->ReleaseStringUTFChars(path, p);
    if (!ok) return false;
    auto* window = ANativeWindow_fromSurface(env, surface);
    if (!window) { screen.close(); return false; }
    screen.set_surface(window);
    ANativeWindow_release(window);
    screen.set_frame_rate(60);
    previous_frames = screen.info().frames_drawn;
    return screen.start();
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_winzie_origindroid_NativeScreen_frames(JNIEnv*, jobject) {
    return static_cast<jlong>(screen.info().frames_drawn - previous_frames);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_winzie_origindroid_NativeScreen_detach(JNIEnv*, jobject) {
    screen.close();
}
