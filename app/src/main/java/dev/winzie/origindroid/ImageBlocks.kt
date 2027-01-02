// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

internal const val MAX_IMAGE = 32L shl 30
internal fun ByteBuffer.octet(at: Int) = get(at).toInt() and 255
internal fun ByteBuffer.le16(at: Int) = getShort(at).toInt() and 65535
internal fun ByteBuffer.le32(at: Int) = getInt(at).toLong() and 0xffffffffL
internal fun ByteArray.little(): ByteBuffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
internal class LayoutError(message: String) : IOException(message)
internal fun layout(ok: Boolean, reason: String) { if (!ok) throw LayoutError(reason) }

internal interface ImageBlocks {
    val size: Long
    fun read(at: Long, length: Int): ByteBuffer
}

internal class RawImage(private val input: FileChannel, moduleScan: Boolean = false, framework: Boolean = false,
                        private val tick: () -> Unit = {}) : ImageBlocks {
    override val size = input.size()
    // Extra budget for reading multiple verified boot class path modules.
    private var budget = (if (framework) 4096L else if (moduleScan) 2048L else 64L) * 1024 * 1024
    private var requests = if (framework) 1400000 else if (moduleScan) 600000 else 200000
    init { layout(size in 4..MAX_IMAGE, "Unsupported image size") }

    override fun read(at: Long, length: Int): ByteBuffer {
        tick()
        layout(length in 1..1048576 && at in 0..size - length, "Read outside image")
        budget -= length
        layout(budget >= 0 && --requests >= 0, "Metadata read limit reached")
        val data = ByteArray(length).little()
        while (data.hasRemaining())
            layout(input.read(data, at + data.position()) > 0, "Incomplete image read")
        data.flip()
        return data
    }
}

// AOSP libsparse/sparse_format.h. Map logical bytes without expanding a GSI on disk.
// Holes are zero for inspection. This map does not claim an image checksum.
internal class SparseImage(private val source: ImageBlocks) : ImageBlocks {
    private class Run(val start: Long, val end: Long, val raw: Long, val fill: ByteArray?)
    private val runs = ArrayList<Run>()
    override val size: Long
    init {
        val h = source.read(0, 28)
        layout(h.le32(0) == 0xed26ff3aL && h.le16(4) == 1, "Unknown Android sparse version")
        val block = h.le32(12)
        val count = h.le32(20)
        val header = h.le16(10)
        var src = h.le16(8).toLong()
        layout(src >= 28 && header >= 12 && block in 512..1048576 && block % 4 == 0L &&
            count in 1..131072 && h.le32(16) in 1..MAX_IMAGE / block, "Invalid sparse header")
        size = h.le32(16) * block
        var dst = 0L
        repeat(count.toInt()) {
            val c = source.read(src, 12)
            val encoded = c.le32(8)
            val length = c.le32(4) * block
            val body = src + header
            layout(encoded >= header && src <= source.size - encoded && length <= size - dst,
                "Invalid sparse range")
            val bytes = encoded - header
            when (c.le16(0)) {
                0xcac1 -> {
                    layout(length > 0 && bytes == length, "Invalid raw chunk")
                    runs.add(Run(dst, dst + length, body, null))
                }
                0xcac2 -> {
                    layout(length > 0 && bytes == 4L, "Invalid fill chunk")
                    runs.add(Run(dst, dst + length, -1, source.read(body, 4).array()))
                }
                0xcac3 -> {
                    layout(length > 0 && bytes == 0L, "Invalid sparse hole")
                    runs.add(Run(dst, dst + length, -1, null))
                }
                0xcac4 -> layout(bytes == 4L && length == 0L, "Invalid sparse checksum record")
                else -> throw LayoutError("Unknown sparse chunk")
            }
            src += encoded
            dst += length
        }
        layout(src == source.size && dst == size, "Incomplete sparse image")
    }

    override fun read(at: Long, length: Int): ByteBuffer {
        layout(length in 1..1048576 && at in 0..size - length, "Read outside sparse image")
        val bytes = ByteArray(length)
        var pos = 0
        while (pos < length) {
            val off = at + pos
            val i = runs.binarySearch { if (off < it.start) 1 else if (off >= it.end) -1 else 0 }
            layout(i >= 0, "Unmapped sparse address")
            val run = runs[i]
            val n = minOf(run.end - off, (length - pos).toLong()).toInt()
            val delta = off - run.start
            if (run.raw >= 0) source.read(run.raw + delta, n).get(bytes, pos, n)
            else run.fill?.let { f ->
                for (j in 0 until n) bytes[pos + j] = f[((delta + j) % 4).toInt()]
            }
            pos += n
        }
        return bytes.little()
    }
}
