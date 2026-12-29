// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest

private const val LIMIT_BYTES = 16 * 1024 * 1024
private const val IMAGE_LIMIT = 24L * 1024 * 1024 * 1024

/** Positional read-only view of one stored payload.bin or a local raw payload. */
internal class OtaFile(private val file: FileChannel, private val start: Long, private val length: Long) {
    init {
        require(length >= 0 && start >= 0 && start <= file.size() - length)
    }

    fun read(at: Long, buffer: ByteBuffer) {
        require(buffer.position() == 0 && at in 0..length - buffer.remaining())
        val spot = start + at
        while (buffer.hasRemaining()) {
            if (file.read(buffer, spot + buffer.position()) <= 0) throw IOException("Short read")
        }
        buffer.flip()
    }
}

internal object OtaZstd {
    init { System.loadLibrary("ota_zstd") }
    external fun decode(src: ByteBuffer, size: Int, dst: ByteBuffer, expected: Int): Boolean
}

internal class ImageCheck(val writes: List<Write> = emptyList(), val reason: String? = null)
private class Unreadable(val reason: String) : Exception(reason)

/** Neither the preview nor the optional digest pass creates files, mounts or launches anything. */
internal class ImageReader(private val file: OtaFile, private val start: Long,
                           private val bytes: Long, private val block: Long) {
    private val input by lazy { ByteBuffer.allocateDirect(LIMIT_BYTES) }
    private val decoded by lazy { ByteBuffer.allocateDirect(LIMIT_BYTES) }
    private val zeros by lazy { ByteArray(65536) }
    private val blobHash = MessageDigest.getInstance("SHA-256")

    private fun reject(write: Write): String? = when {
        write.source -> "needs an earlier image"
        !write.contiguous || write.first < 0 -> "missing or split destination"
        write.code != 0 && write.code != 6 && write.code != 14 -> "unsupported operation #${write.code}"
        write.code == 6 -> if (write.length > 0 || write.hash != null) "unexpected data for zero fill" else null
        write.blocks > LIMIT_BYTES / block -> "decoded operation above 16 MiB"
        write.length !in 1L..LIMIT_BYTES.toLong() -> "missing or oversized data"
        write.offset > bytes - write.length -> "data outside payload"
        write.code == 0 && write.length != write.blocks * block -> "raw length differs from destination"
        else -> null
    }

    fun plan(image: ImagePlan): ImageCheck {
        fun no(reason: String) = ImageCheck(reason = reason)
        val size = image.bytes ?: return no("missing target size")
        if (size !in 1..IMAGE_LIMIT || size % block != 0L) return no("unsupported image size")
        if (image.needsBase) return no("depends on a previous image")
        if (image.writes.isEmpty()) return no("no operations")
        val writes = image.writes.sortedBy { it.first }
        var next = 0L
        for (write in writes) {
            reject(write)?.let { return no(it) }
            if (write.first != next) return no("gap or overlap at block $next")
            if (write.blocks > size / block - next) return no("write exceeds image")
            next += write.blocks
        }
        if (next != size / block) return no("incomplete block coverage")
        if (image.hash == null) return no("no target SHA-256")
        return ImageCheck(writes)
    }

    private fun load(write: Write): ByteBuffer {
        val length = write.length.toInt()
        input.clear()
        input.limit(length)
        file.read(start + write.offset, input)
        if (write.hash != null) {
            blobHash.reset()
            blobHash.update(input.duplicate())
            if (!MessageDigest.isEqual(blobHash.digest(), write.hash)) throw Unreadable("operation SHA-256 mismatch")
        }
        if (write.code == 0) return input
        val expected = (block * write.blocks).toInt()
        decoded.clear()
        decoded.limit(expected)
        if (!OtaZstd.decode(input, length, decoded, expected))
            throw Unreadable("#14 failed Zstandard frame or size check")
        return decoded
    }

    fun preview(image: ImagePlan): String {
        val first = image.writes.singleOrNull { it.first == 0L }
            ?: return "Header unavailable • no unique write at block 0"
        if (first.source) return "Header needs a previous image"
        if (first.code == 6) return "First blocks are zero-filled"
        val error = reject(first)
        if (error != null) return "Header unavailable • $error"
        if (first.blocks > (image.bytes ?: 0L) / block)
            return "Header unavailable • inconsistent image size"
        return try {
            val data = load(first)
            val header = ByteArray(minOf(4100, data.remaining()))
            data.get(header)
            val format = imageType(header) ?: "filesystem unknown"
            val codec = if (first.code == 14) "Zstandard decoded" else "raw"
            val hash = if (first.hash == null) "no operation hash" else "operation SHA-256 matches"
            "First write • $codec • $format • $hash"
        } catch (e: Unreadable) {
            "Header unavailable • ${e.reason}"
        } catch (_: IOException) {
            "Header unavailable • document read failed"
        } catch (_: LinkageError) {
            "Header unavailable • decoder not loaded"
        }
    }

    /** Hash in target order without a second image-sized allocation. Null means an exact match. */
    fun verify(image: ImagePlan, check: ImageCheck, progress: (String) -> Unit): String? {
        val target = image.hash ?: return "no target digest"
        val total = image.bytes ?: return "unknown size"
        require(check.reason == null && check.writes.isNotEmpty())
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        return try {
            for (write in check.writes) {
                val count = write.blocks * block
                progress("Checking ${image.name} · ${done * 100 / total}%")
                if (write.code == 6) {
                    var left = count
                    while (left > 0) {
                        val n = minOf(left, zeros.size.toLong()).toInt()
                        digest.update(zeros, 0, n)
                        left -= n
                        if (left % LIMIT_BYTES < n && left != 0L)
                            progress("Checking ${image.name} · ${(done + count - left) * 100 / total}%")
                    }
                } else {
                    digest.update(load(write))
                }
                done += count
            }
            if (done == total && MessageDigest.isEqual(digest.digest(), target)) null else "target image mismatch"
        } catch (e: Unreadable) {
            "${e.reason} at destination block ${done / block}"
        } catch (_: IOException) {
            "document read failed at destination block ${done / block}"
        } catch (_: LinkageError) {
            "decoder not loaded"
        }
    }
}
