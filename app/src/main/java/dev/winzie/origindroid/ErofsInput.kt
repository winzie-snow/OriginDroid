// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

/** JVM/NDK use the same decoder. Nothing persists beyond a call. */
internal class ErofsInput(private val source: ImageBlocks) {
    companion object { init { System.loadLibrary("origin_erofs") } }

    // Synchronous callback via JNI. This retains RawImage's bounds, cancellation
    // and overall I/O ceiling. No path, file descriptor or network interface.
    fun readPhysical(at: Long, n: Int): ByteArray = source.read(at, n).array()

    private external fun decode(bytes: Long, nid: Long, size: Long, at: Long, dst: ByteArray): Int

    fun read(file: DiskNode, at: Long, n: Int): ByteArray {
        layout(file.regular && n in 1..262144 && at in 0..file.size - n, "Invalid EROFS request")
        val result = ByteArray(n)
        val status = decode(source.size, file.id, file.size, at, result)
        layout(status == 0, "EROFS decode error $status")
        return result
    }
}
