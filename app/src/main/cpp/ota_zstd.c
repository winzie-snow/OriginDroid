// SPDX-License-Identifier: GPL-3.0-only
#include <jni.h>
#include "ota_stream.h"

struct transfer {
    JNIEnv *env;
    jobject io;
    jmethodID fill;
    jmethodID accept;
};

static int transfer_input(void *ptr, size_t count) {
    struct transfer *t = ptr;
    (*t->env)->CallVoidMethod(t->env, t->io, t->fill, (jint)count);
    return !(*t->env)->ExceptionCheck(t->env);
}

static int transfer_output(void *ptr, size_t count) {
    struct transfer *t = ptr;
    (*t->env)->CallVoidMethod(t->env, t->io, t->accept, (jint)count);
    return !(*t->env)->ExceptionCheck(t->env);
}

// JNI calls are synchronous. No native pointers survive cancellation or an I/O error.
JNIEXPORT jstring JNICALL Java_dev_winzie_origindroid_OtaZstd_decode(
        JNIEnv *env, jobject self, jobject io, jobject src, jobject dst,
        jlong length, jlong expected) {
    (void)self;
    if (!io || !src || !dst ||
        (*env)->GetDirectBufferCapacity(env, src) != OTA_IO_CHUNK ||
        (*env)->GetDirectBufferCapacity(env, dst) != OTA_IO_CHUNK)
        return (*env)->NewStringUTF(env, "invalid decoder buffers");
    jclass type = (*env)->GetObjectClass(env, io);
    if (!type) return NULL;
    struct transfer t = { .env = env, .io = io };
    t.fill = (*env)->GetMethodID(env, type, "fill", "(I)V");
    if (!t.fill) return NULL;
    t.accept = (*env)->GetMethodID(env, type, "accept", "(I)V");
    if (!t.accept) return NULL;
    uint8_t *in = (*env)->GetDirectBufferAddress(env, src);
    uint8_t *out = (*env)->GetDirectBufferAddress(env, dst);
    const char *failure = ota_decode_frame(&t, in, out, (uint64_t)length,
        (uint64_t)expected, transfer_input, transfer_output);
    if ((*env)->ExceptionCheck(env) || !failure) return NULL;
    return (*env)->NewStringUTF(env, failure);
}
