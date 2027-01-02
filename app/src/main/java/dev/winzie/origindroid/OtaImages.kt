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

    fun documentOffset(at: Long): Long {
        require(at in 0..length)
        return start + at
    }

    fun read(at: Long, buffer: ByteBuffer) {
        require(buffer.position() == 0 && at in 0..length - buffer.remaining())
        val spot = documentOffset(at)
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

/** Reuse scratch buffers across all operations and all selected images. */
private class Scratch {
    val encoded by lazy { ByteBuffer.allocateDirect(IO_BYTES) }
    val decoded by lazy { ByteBuffer.allocateDirect(IO_BYTES) }
    val recheck by lazy { ByteBuffer.allocate(64 * 1024) }
    val zeros by lazy { ByteArray(IO_BYTES) }
}

// Compare all 32 bytes. A consistent reread alone never counts as a manifest match.
private class EncodedCheck(first: ByteArray, second: ByteArray, private val expected: ByteArray?) {
    val stable = MessageDigest.isEqual(first, second)
    val matches = stable && expected != null && MessageDigest.isEqual(first, expected)

    fun report(): String = "Encoded SHA-256 • " + when {
        !stable -> "reads differ. Recheck a local copy."
        expected == null -> "reads agree, no operation hash in manifest"
        matches -> "both reads match manifest"
        else -> "both reads agree but differ from manifest"
    }
}

private class OperationStream(
    private val file: OtaFile, private val origin: Long, private val scratch: Scratch,
    private val write: Write, private val expected: Long, private val digest: MessageDigest?,
    private val tick: ((Long) -> Unit)?
) {
    private var output: FileChannel? = null
    private fun emit(data: ByteBuffer) {
        // The decoder reuses this buffer after the callback returns.
        output?.let { sink ->
            val copy = data.duplicate()
            while (copy.hasRemaining()) if (sink.write(copy) <= 0) throw IOException("Short image write")
        }
        digest?.update(data)
    }

    private val encodedHash = MessageDigest.getInstance("SHA-256")
    private var observed: ByteArray? = null
    private val header = if (write.first == 0L) ByteBuffer.allocate(4100) else null
    private var read = 0L
    private var produced = 0L

    private fun readInput(count: Int) {
        require(count in 1..IO_BYTES && count <= write.length - read)
        val input = scratch.encoded
        input.clear()
        input.limit(count)
        file.read(origin + read, input)
        read += count
        encodedHash.update(input.duplicate())
        if (read == write.length) observed = encodedHash.digest()
    }

    // Called synchronously by ota_zstd.c and by the raw path.
    fun fill(count: Int) {
        readInput(count)
        if (read == write.length && write.hash != null && !MessageDigest.isEqual(requireNotNull(observed), write.hash))
            throw Unreadable("operation SHA-256 mismatch")
    }

    // A decoder can fail before asking for the last input chunk. Finish hashing
    // that same read without feeding more bytes into the target digest.
    fun finishInput(step: () -> Unit): ByteArray {
        require(write.code == 0 || write.code == 14)
        while (read < write.length) {
            step()
            readInput(minOf(IO_BYTES.toLong(), write.length - read).toInt())
        }
        return requireNotNull(observed)
    }

    // Independently reread the complete range with a smaller heap buffer.
    fun checkInput(step: () -> Unit): EncodedCheck {
        val first = finishInput(step)
        val other = MessageDigest.getInstance("SHA-256")
        val buffer = scratch.recheck
        var pos = 0L
        while (pos < write.length) {
            step()
            buffer.clear()
            buffer.limit(minOf(buffer.capacity().toLong(), write.length - pos).toInt())
            file.read(origin + pos, buffer)
            pos += buffer.remaining()
            other.update(buffer)
        }
        return EncodedCheck(first, other.digest(), write.hash)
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
        emit(data)
        produced += count
    }

    // No header or digest result is published until the entire operation checks out.
    fun run(destination: FileChannel? = null): String? {
        output = destination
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
                emit(ByteBuffer.wrap(scratch.zeros, 0, size))
                produced += size
            }
            14 -> {
                val failure = OtaZstd.decode(this, scratch.encoded, scratch.decoded, write.length, expected)
                if (failure != null) throw Unreadable("#14 failed Zstandard check • $failure " +
                    "(received $read of ${write.length} bytes, emitted $produced)")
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

    private fun range(write: Write): String {
        val from = file.documentOffset(start + write.offset)
        return "block ${write.first} • #${write.code} • document bytes $from–${from + write.length - 1} " +
            "• ${write.length} encoded bytes • ${write.blocks * block} target bytes"
    }

    /** Isolate the reported operation. This is never a whole-image verdict. */
    fun probeVendor(plan: ImageCheck, lines: MutableList<String>, evidence: OtaEvidence) {
        // Meizu, PD2309 0.8 report. Use the destination from the manifest,
        // never a guessed operation index or a byte offset in the archive.
        val write = plan.writes.singleOrNull { it.first == 196608L }
        if (block != 4096L || plan.reason != null || write == null || write.code != 14) {
            lines += "  Vendor check • no matching #14 operation at block 196608"
            return
        }
        lines += "  Vendor check • ${range(write)}"
        fun fresh() = OperationStream(file, start + write.offset, scratch, write, block * write.blocks, null, null)
        try {
            val input = fresh().checkInput {}
            lines += "  ${input.report()}"
            if (!input.matches) {
                if (input.stable && write.hash != null) {
                    evidence.vendorMismatch = VendorMismatch(file.documentOffset(start + write.offset),
                        write.length, block * write.blocks, write.hash)
                }
                lines += "  Zstandard • skipped because the input could not be verified"
                return
            }
            // Use a new stream, including its ordinary input hash and size checks.
            val attempt = fresh()
            try {
                attempt.run()
                evidence.vendorMatched = true
                lines += "  Zstandard • exact output length for this operation only"
            } catch (e: Unreadable) {
                lines += "  Decode • ${e.reason}"
                val same = MessageDigest.isEqual(attempt.finishInput {}, requireNotNull(write.hash))
                lines += "  Decoder input • " + if (same) "matches manifest" else "changed on third read"
            }
        } catch (_: IOException) {
            lines += "  Vendor check • document read failed"
        } catch (_: LinkageError) {
            lines += "  Vendor check • decoder not loaded"
        }
    }

    /** Stream in target order. A match covers all target bytes, including explicit zero fills. */
    fun verify(image: ImagePlan, check: ImageCheck, progress: (String) -> Unit, lines: MutableList<String>,
               destination: FileChannel? = null): Boolean {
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
                try {
                    op.run(destination)?.let { lines += "  $it" }
                } catch (e: Unreadable) {
                    // Preserve the original failure even if a reread succeeds.
                    if (write.code == 14 || write.code == 0) {
                        lines += "  Failed operation • ${range(write)}"
                        try {
                            val input = op.checkInput { progress("Rechecking ${image.name} · block ${write.first}") }
                            lines += "  ${input.report()}"
                        } catch (_: IOException) {
                            lines += "  Encoded SHA-256 • document read failed"
                        }
                    }
                    throw e
                }
                done += count
            }
            if (done == total && MessageDigest.isEqual(digest.digest(), target)) null else "target image mismatch"
        } catch (e: Unreadable) {
            "${e.reason} at destination block ${done / block}"
        } catch (_: IOException) {
            if (destination == null) "document read failed at destination block ${done / block}"
            else "image I/O failed at block ${done / block}. Check free space"
        } catch (_: LinkageError) {
            "decoder not loaded"
        }
        lines += "  SHA-256 • " + (result ?: "matches target image")
        return result == null
    }
}
