// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest

private const val IO_BYTES = 256 * 1024
private const val MAX_WRITE = 128L * 1024 * 1024
private const val IMAGE_LIMIT = 24L * 1024 * 1024 * 1024

/** Positional read-only view of one stored payload.bin or a local raw payload. */
internal class OtaFile(private val file: FileChannel, private val start: Long, private val length: Long) {
    init { require(length >= 0 && start >= 0 && start <= file.size() - length) }

    fun read(at: Long, buffer: ByteBuffer) {
        require(buffer.position() == 0 && at in 0..length - buffer.remaining())
        val spot = start + at
        while (buffer.hasRemaining()) {
            if (file.read(buffer, spot + buffer.position()) <= 0) throw IOException("Short read")
        }
        buffer.flip()
    }
}

private object OtaZstd {
    init { System.loadLibrary("ota_zstd") }
    external fun decode(io: OperationStream, src: ByteBuffer, dst: ByteBuffer, length: Long, expected: Long): String?
}

internal class ImageCheck(val writes: List<Write> = emptyList(), val reason: String? = null)
private class Unreadable(val reason: String) : Exception(reason)

/** The same two buffers are reused across all operations and all selected images. */
private class Scratch {
    val encoded by lazy { ByteBuffer.allocateDirect(IO_BYTES) }
    val decoded by lazy { ByteBuffer.allocateDirect(IO_BYTES) }
    val zeros by lazy { ByteArray(IO_BYTES) }
}

private class OperationStream(
    private val file: OtaFile, private val origin: Long, private val scratch: Scratch,
    private val write: Write, private val expected: Long, private val digest: MessageDigest?,
    private val tick: ((Long) -> Unit)?
) {
    private val encodedHash = write.hash?.let { MessageDigest.getInstance("SHA-256") }
    private val header = if (write.first == 0L) ByteBuffer.allocate(4100) else null
    private var read = 0L
    private var produced = 0L

    // Called synchronously by ota_zstd.c and by the raw path.
    fun fill(count: Int) {
        require(count in 1..IO_BYTES && count <= write.length - read)
        val input = scratch.encoded
        input.clear()
        input.limit(count)
        file.read(origin + read, input)
        read += count
        if (encodedHash != null) {
            encodedHash.update(input.duplicate())
            if (read == write.length && !MessageDigest.isEqual(encodedHash.digest(), write.hash))
                throw Unreadable("operation SHA-256 mismatch")
        }
    }

    fun accept(count: Int) {
        require(count in 1..IO_BYTES && count <= expected - produced)
        if (produced != 0L) tick?.invoke(produced)
        val data = if (write.code == 14) scratch.decoded else scratch.encoded
        data.clear()
        data.limit(count)
        if (header != null && header.hasRemaining()) {
            val prefix = data.duplicate()
            prefix.limit(minOf(count, header.remaining()))
            header.put(prefix)
        }
        digest?.update(data)
        produced += count
    }

    // No header or digest result is published until the entire operation checks out.
    fun run(): String? {
        tick?.invoke(0L)
        when (write.code) {
            0 -> while (read < write.length) {
                val size = minOf(IO_BYTES.toLong(), write.length - read).toInt()
                fill(size)
                accept(size)
            }
            6 -> while (produced < expected) {
                if (produced != 0L) tick?.invoke(produced)
                val size = minOf(IO_BYTES.toLong(), expected - produced).toInt()
                digest?.update(scratch.zeros, 0, size)
                produced += size
            }
            14 -> {
                val failure = OtaZstd.decode(this, scratch.encoded, scratch.decoded, write.length, expected)
                if (failure != null) throw Unreadable("#14 failed Zstandard check • $failure")
            }
            else -> throw Unreadable("unsupported operation #${write.code}")
        }
        if (read != write.length || produced != expected) throw Unreadable("incomplete operation")
        if (header == null) return null
        if (write.code == 6) return "First blocks are zero-filled"
        val format = imageType(header.array().copyOf(header.position())) ?: "filesystem unknown"
        val codec = if (write.code == 14) "Zstandard decoded" else "raw"
        val hash = if (write.hash == null) "no operation hash" else "operation SHA-256 matches"
        return "First write • $codec • $format • $hash"
    }
}

/** Read only the five selected Android images. The input is never written or executed. */
internal class ImageReader(private val file: OtaFile, private val start: Long,
                           private val bytes: Long, private val block: Long) {
    private val scratch = Scratch()

    private fun reject(write: Write): String? = when {
        write.source -> "needs an earlier image"
        !write.contiguous || write.first < 0 -> "missing or split destination"
        write.code != 0 && write.code != 6 && write.code != 14 -> "unsupported operation #${write.code}"
        write.code == 6 -> if (write.length > 0 || write.hash != null) "unexpected data for zero fill" else null
        write.blocks > MAX_WRITE / block -> "decoded operation exceeds 128 MiB (${write.blocks} blocks)"
        write.length !in 1..MAX_WRITE -> "invalid encoded length (${write.length} bytes, limit 128 MiB)"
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

    // An error on one image must not suppress diagnostics for a different image.
    fun preview(image: ImagePlan): String {
        val first = image.writes.singleOrNull { it.first == 0L }
            ?: return "Header unavailable • no unique write at block 0"
        val error = reject(first)
        if (error != null) return "Header unavailable • $error"
        if (first.blocks > (image.bytes ?: 0L) / block)
            return "Header unavailable • inconsistent image size"
        if (first.code == 6) return "First blocks are zero-filled"
        return try {
            requireNotNull(OperationStream(file, start + first.offset, scratch, first,
                block * first.blocks, null, null).run())
        } catch (e: Unreadable) {
            "Header unavailable • ${e.reason}"
        } catch (_: IOException) {
            "Header unavailable • document read failed"
        } catch (_: LinkageError) {
            "Header unavailable • decoder not loaded"
        }
    }

    /** Stream in target order. A match covers all target bytes, including explicit zero fills. */
    fun verify(image: ImagePlan, check: ImageCheck, progress: (String) -> Unit, lines: MutableList<String>): Boolean {
        val target = requireNotNull(image.hash)
        val total = requireNotNull(image.bytes)
        require(check.reason == null && check.writes.isNotEmpty())
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        val result = try {
            for (write in check.writes) {
                val count = write.blocks * block
                val op = OperationStream(file, start + write.offset, scratch, write, count, digest) { pos ->
                    progress("Checking ${image.name} · ${(done + pos) * 100 / total}%")
                }
                op.run()?.let { lines += "  $it" }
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
        lines += "  SHA-256 • " + (result ?: "matches target image")
        return result == null
    }
}
