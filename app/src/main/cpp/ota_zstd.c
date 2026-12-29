// SPDX-License-Identifier: GPL-3.0-only
#include <jni.h>
#include <stdint.h>
#include <zstd.h>

// One regular frame. Both buffers are independent direct allocations owned
// by the reader. Neither the frame nor the manifest controls allocation.
JNIEXPORT jboolean JNICALL Java_dev_winzie_origindroid_OtaZstd_decode(
        JNIEnv *env, jobject self, jobject src, jint size, jobject dst, jint expected) {
    (void)self;
    const int limit = 16 * 1024 * 1024;
    if (!src || !dst || size < 4 || size > limit || expected < 1 || expected > limit ||
        (*env)->GetDirectBufferCapacity(env, src) < size ||
        (*env)->GetDirectBufferCapacity(env, dst) < expected) return JNI_FALSE;
    const uint8_t *in = (*env)->GetDirectBufferAddress(env, src);
    void *out = (*env)->GetDirectBufferAddress(env, dst);
    if (!in || !out || in == out || in[0] != 0x28 || in[1] != 0xb5 ||
        in[2] != 0x2f || in[3] != 0xfd ||
        ZSTD_findFrameCompressedSize(in, (size_t)size) != (size_t)size) return JNI_FALSE;
    size_t written = ZSTD_decompress(out, (size_t)expected, in, (size_t)size);
    return written == (size_t)expected ? JNI_TRUE : JNI_FALSE;
}
