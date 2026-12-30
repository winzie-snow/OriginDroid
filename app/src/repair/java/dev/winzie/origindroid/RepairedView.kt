// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.NonWritableChannelException
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel

/**
 * A read-only positional view for the existing ZIP and OTA readers. Verify
 * the candidate before creating a multi-GiB file. The caller owns both inputs.
 */
internal class RepairedView(
    private val original: FileChannel, private val patch: FileChannel, spans: List<Span>
) : FileChannel() {
    private data class Region(val span: Span, val patchStart: Long)
    private val total = original.size()
    private val regions: List<Region>

    init {
        require(spans.isNotEmpty())
        var next = 0L
        var length = 0L
        regions = spans.map {
            require(it.total == total && it.start >= next)
            next = it.end + 1
            val region = Region(it, length)
            length = Math.addExact(length, it.length)
            region
        }
        if (length != patch.size()) throw RepairFailure("The replacement file has the wrong size.")
    }

    override fun read(dst: ByteBuffer, position: Long): Int {
        require(position >= 0)
        if (!dst.hasRemaining()) return 0
        if (position >= total) return -1
        val region = regions.firstOrNull { it.span.end >= position }
        val limit = dst.limit()
        try {
            val start = dst.position()
            if (region != null && region.span.start <= position) {
                val offset = position - region.span.start
                dst.limit(start + minOf(dst.remaining().toLong(), region.span.length - offset).toInt())
                return patch.read(dst, region.patchStart + offset)
            }
            val end = region?.span?.start ?: total
            dst.limit(start + minOf(dst.remaining().toLong(), end - position).toInt())
            return original.read(dst, position)
        } finally {
            dst.limit(limit)
        }
    }

    override fun size() = total
    override fun implCloseChannel() = Unit
    // Only positional reads are exposed. No mutable cursor, mapping or writes.
    override fun position() = 0L
    override fun position(newPosition: Long): FileChannel = throw UnsupportedOperationException()
    override fun read(dst: ByteBuffer): Int = throw UnsupportedOperationException()
    override fun read(dsts: Array<out ByteBuffer>, offset: Int, length: Int): Long = throw UnsupportedOperationException()
    override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
    override fun write(src: ByteBuffer, position: Long): Int = throw NonWritableChannelException()
    override fun write(srcs: Array<out ByteBuffer>, offset: Int, length: Int): Long = throw NonWritableChannelException()
    override fun truncate(size: Long): FileChannel = throw NonWritableChannelException()
    override fun force(metaData: Boolean): Unit = throw NonWritableChannelException()
    override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long = throw NonWritableChannelException()
    override fun transferTo(position: Long, count: Long, target: WritableByteChannel): Long = throw UnsupportedOperationException()
    override fun map(mode: MapMode, position: Long, size: Long): java.nio.MappedByteBuffer = throw UnsupportedOperationException()
    override fun lock(position: Long, size: Long, shared: Boolean): FileLock = throw UnsupportedOperationException()
    override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock = throw UnsupportedOperationException()
}
