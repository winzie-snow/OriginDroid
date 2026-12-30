// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

// Read only the index and selected metadata. Use positional reads on the document
// descriptor so a multi-GiB payload can precede the metadata, even on Android SAF.
// PKWARE APPNOTE 4.3.12-16 and 4.5.3. Single disk, stored or deflated entries.
private const val U32 = 0xffffffffL
private const val MAX_INDEX = 2 * 1024 * 1024
private const val MAX_META = 256 * 1024
private fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 65535
private fun ByteBuffer.u32(at: Int) = getInt(at).toLong() and U32

private fun FileChannel.block(offset: Long, length: Int): ByteBuffer {
    require(offset >= 0 && length in 0..MAX_INDEX && offset <= size() - length)
    val result = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
    while (result.hasRemaining()) require(read(result, offset + result.position()) > 0)
    result.flip()
    return result
}

private data class Directory(val offset: Long, val index: ByteBuffer, val count: Int)

private fun FileChannel.directory(): Directory {
    val length = size()
    val start = maxOf(0L, length - 65535 - 22)
    val tail = block(start, (length - start).toInt())
    val end = (tail.limit() - 22 downTo 0).first {
        tail.getInt(it) == 0x06054b50 && it + 22 + tail.u16(it + 20) == tail.limit()
    }
    require(tail.getInt(end + 4) == 0 && tail.u16(end + 8) == tail.u16(end + 10))
    var count = tail.u16(end + 10).toLong()
    var bytes = tail.u32(end + 12)
    var offset = tail.u32(end + 16)
    var upper = start + end
    if (count == 65535L || bytes == U32 || offset == U32) {
        val locator = block(upper - 20, 20)
        require(locator.getInt(0) == 0x07064b50 && locator.getInt(4) == 0 && locator.getInt(16) == 1)
        val pos = locator.getLong(8)
        require(pos in 0..upper - 76)
        val wide = block(pos, 56)
        require(wide.getInt(0) == 0x06064b50 && wide.getLong(4) == upper - 20 - pos - 12)
        require(wide.getLong(16) == 0L && wide.getLong(24) == wide.getLong(32))
        count = wide.getLong(32)
        bytes = wide.getLong(40)
        offset = wide.getLong(48)
        upper = pos
    }
    require(count in 1..4096 && bytes in 46..MAX_INDEX.toLong() && offset in 0..upper - bytes)
    return Directory(offset, block(offset, bytes.toInt()), count.toInt())
}

private data class Member(
    val name: String, val method: Int, val crc: Long, val size: Long, val compressed: Long, val offset: Long
)

private const val METADATA = "META-INF/com/android/metadata"

private fun Directory.members(): Map<String, Member> {
    val files = mutableMapOf<String, Member>()
    val buf = index
    repeat(count) {
        val pos = buf.position()
        require(buf.getInt(pos) == 0x02014b50 && buf.u16(pos + 34) == 0)
        val length = buf.u16(pos + 28)
        require(length in 1..4096)
        val name = String(buf.array(), pos + 46, length, Charsets.UTF_8)
        val extra = pos + 46 + length
        val stop = extra + buf.u16(pos + 30)
        buf.position(stop + buf.u16(pos + 32))
        if (name.substringAfterLast('/') !in setOf("payload.bin", "system.img", "vendor.img", "manifest.json") && !name.endsWith(METADATA) &&
            !name.endsWith("$METADATA.pb")) return@repeat
        require(buf.u16(pos + 8) and 1 == 0 && name !in files)
        var size = buf.u32(pos + 24)
        var compressed = buf.u32(pos + 20)
        var local = buf.u32(pos + 42)
        if (size == U32 || compressed == U32 || local == U32) {
            var p = extra
            while (p + 4 <= stop && buf.u16(p) != 1) p += 4 + buf.u16(p + 2)
            require(p + 4 <= stop)
            val limit = p + 4 + buf.u16(p + 2)
            require(limit <= stop)
            p += 4
            // Only fields with sentinel values are present, in this order.
            fun expand(value: Long): Long {
                if (value != U32) return value
                require(p + 8 <= limit)
                val result = buf.getLong(p)
                p += 8
                return result
            }
            size = expand(size)
            compressed = expand(compressed)
            local = expand(local)
        }
        require(size >= 0 && compressed >= 0 && local in 0..offset - 30)
        files[name] = Member(name, buf.u16(pos + 10), buf.u32(pos + 16), size, compressed, local)
    }
    return files
}

/** Limit compressed input independently of the decoded manifest or text length. */
private class Window(private val file: FileChannel, var next: Long, val end: Long) : InputStream() {
    private val one = ByteArray(1)
    override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (next >= end) return -1
        val n = file.read(ByteBuffer.wrap(b, off, minOf(end - next, len.toLong()).toInt()), next)
        require(n > 0)
        next += n
        return n
    }
}

private fun <T> FileChannel.readMember(entry: Member, upper: Long, cap: Int, parse: (InputStream) -> T): T {
    val header = block(entry.offset, 30)
    require(header.getInt(0) == 0x04034b50 && header.u16(6) and 1 == 0 && header.u16(8) == entry.method)
    val name = entry.name.toByteArray()
    val begin = entry.offset + 30
    require(header.u16(26) == name.size && block(begin, name.size).array().contentEquals(name))
    val data = begin + name.size + header.u16(28)
    require(data >= 0 && data <= upper - entry.compressed)
    val input = Window(this, data, data + minOf(entry.compressed, cap.toLong()))
    if (entry.method == 0) {
        require(entry.size == entry.compressed)
        return parse(input)
    }
    require(entry.method == 8)
    val inflater = Inflater(true)
    try {
        return InflaterInputStream(input, inflater, 16 * 1024).use(parse)
    } finally {
        inflater.end()
    }
}

internal fun inspectSeekable(file: FileChannel, progress: ((String) -> Unit)? = null): Inspection? {
    if (file.size() < 24) return null
    val magic = file.block(0, 4).getInt(0)
    if (magic == 0x55417243) {
        return inspectPayload(Window(file, 0L, file.size()), file.size(), emptyMap(), false,
            OtaFile(file, 0L, file.size()), progress)
    }
    if (magic != 0x04034b50) return null
    val dir = file.directory()
    val members = dir.members()
    val candidates = members.values.filter { it.name.substringAfterLast('/') == "payload.bin" }
    if (candidates.isEmpty()) {
        if (members.keys.any { it.substringAfterLast('/') in setOf("vendor.img", "manifest.json") }) return null
        val system = members.values.singleOrNull { it.name.substringAfterLast('/') == "system.img" }
            ?: return null
        if (system.size !in 2048..MAX_IMAGE) return null
        return Inspection(GSI_ZIP, true, listOf("Contains system.img. Only the original Android 15 QPR2 ARM64 AOSP ZIP ending in 61d23231.zip can pass the native test. Its hash has not been checked yet."))
    }
    if (candidates.size != 1) return Inspection("ZIP package", false, listOf("Multiple payloads. Target unknown."))
    val payload = candidates.single()
    val key = payload.name.removeSuffix("payload.bin") + METADATA
    fun readMeta(entry: Member): ByteArray {
        require(entry.size in 1..MAX_META.toLong() && entry.compressed <= MAX_META + 8192)
        return file.readMember(entry, dir.offset, MAX_META + 8192) { input ->
            val data = ByteArray(entry.size.toInt())
            DataInputStream(input).readFully(data)
            require(input.read() == -1 && CRC32().apply { update(data) }.value == entry.crc)
            data
        }
    }
    val warnings = mutableListOf<String>()
    val meta = mutableMapOf<String, String>()
    for (suffix in listOf(".pb", "")) {
        val entry = members[key + suffix] ?: continue
        try {
            val bytes = readMeta(entry)
            val fields = if (suffix.isEmpty()) textMetadata(bytes) else binaryMetadata(bytes)
            for ((k, v) in fields) {
                if (k in meta && meta[k] != v) warnings += "Metadata differs for $k."
                meta[k] = v
            }
        } catch (_: Exception) {
            warnings += "Couldn’t read Android metadata$suffix."
        }
    }
    val result = file.readMember(payload, dir.offset, MAX_MANIFEST + 1024 * 1024) {
        // Only a stored entry maps directly to offsets in the document.
        val location = if (it is Window) OtaFile(file, it.next, payload.size) else null
        inspectPayload(it, payload.size, meta, true, location, progress).also { inspection ->
            if (location != null) inspection.evidence.payload =
                StoredPayload(location.documentOffset(0), payload.size, payload.crc)
        }
    }
    return result.copy(details = warnings + result.details)
}
