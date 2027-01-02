// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.nio.ByteBuffer

internal class DiskNode(val id: Long, val mode: Int, val size: Long, val encoding: String,
                        val data: Long = 0, val tail: Long = 0, val extents: ByteBuffer? = null) {
    val directory get() = mode and 0xf000 == 0x4000
    val regular get() = mode and 0xf000 == 0x8000
    val symlink get() = mode and 0xf000 == 0xa000
    val type get() = when {
        directory -> "directory"
        regular -> encoding
        symlink -> "symlink"
        else -> "special"
    }
}

/** Only named paths are visited. Nothing here resolves links or creates host paths. */
internal abstract class ImageTree(val source: ImageBlocks, val format: String) {
    abstract val root: Long
    protected abstract val block: Int
    protected abstract fun inode(id: Long): DiskNode
    protected abstract fun data(node: DiskNode, index: Int, n: Int): ByteBuffer
    protected abstract fun parse(buf: ByteBuffer, into: MutableMap<String, Long>)
    private val nodes = HashMap<Long, DiskNode>()
    private val dirs = HashMap<Long, Map<String, Long>>()
    private var entries = 0

    fun node(id: Long): DiskNode = nodes.getOrPut(id) {
        layout(nodes.size < 12000, "Too many inodes")
        inode(id).also { layout(it.size in 0..MAX_IMAGE, "Invalid inode size") }
    }

    fun children(dir: DiskNode): Map<String, Long> = dirs.getOrPut(dir.id) {
        layout(dir.directory && dir.size in 1..2097152 && dirs.size < 1024, "Unsupported directory")
        val names = linkedMapOf<String, Long>()
        var off = 0
        while (off < dir.size) {
            val n = minOf(block.toLong(), dir.size - off).toInt()
            parse(data(dir, off / block, n), names)
            off += n
        }
        names
    }

    fun find(path: String): DiskNode? {
        var here = node(root)
        if (path.isEmpty()) return here
        for (part in path.split('/')) {
            if (!here.directory) return null
            here = node(children(here)[part] ?: return null)
        }
        return here
    }

    protected fun name(into: MutableMap<String, Long>, buf: ByteBuffer, id: Long, p: Int, n: Int) {
        layout(n in 1..255 && p in 0..buf.limit() - n && ++entries <= 40000, "Invalid or excessive names")
        val s = String(buf.array(), p, n, Charsets.UTF_8)
        if (s == "." || s == "..") return
        layout('/' !in s && '\u0000' !in s && id >= 0 && into.put(s, id) == null, "Invalid directory entry")
    }

    protected open val compressed: ErofsInput? = null

    fun prefix(file: DiskNode, maximum: Int): ByteArray? {
        if (!file.regular) return null
        if (file.encoding !in setOf("flat", "inline", "extents") &&
            (file.encoding != "compressed" || compressed == null)) return null
        layout(maximum in 1..262144, "File sample limit")
        return readFile(file, 0, minOf(file.size, maximum.toLong()).toInt())
    }

    fun linkText(file: DiskNode): String? {
        if (!file.symlink || file.encoding !in setOf("flat", "inline", "extents") ||
            file.size !in 1..192) return null
        val target = data(file, 0, file.size.toInt()).array().toString(Charsets.UTF_8)
        if (!target.matches(Regex("[A-Za-z0-9._/@+-]{1,192}")) ||
            target.removePrefix("/").split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return target.takeIf { !it.startsWith('/') || it.startsWith("/system/") ||
            it.startsWith("/apex/") || it.startsWith("/vendor/") }
    }

    fun readFile(file: DiskNode, at: Long, count: Int): ByteArray {
        layout(file.regular && count in 0..262144 && at in 0..file.size - count, "Invalid file range")
        if (count == 0) return ByteArray(0)
        if (file.encoding == "compressed")
            return (compressed ?: throw LayoutError("Compressed body requires a verified image")).read(file, at, count)
        layout(file.encoding in setOf("flat", "inline", "extents"), "Unsupported file layout")
        val bytes = ByteArray(count)
        var pos = 0
        while (pos < bytes.size) {
            val skip = ((at + pos) % block).toInt()
            val n = minOf(block - skip, bytes.size - pos)
            val buf = data(file, ((at + pos) / block).toInt(), skip + n)
            buf.position(skip)
            buf.get(bytes, pos, n)
            pos += n
        }
        return bytes
    }

    companion object {
        fun open(source: ImageBlocks, verified: Boolean = false): ImageTree {
            val sb = source.read(1024, 1024)
            val tree = when {
                sb.le32(0) == 0xe0f5e1e2L -> ErofsTree(source, sb, verified)
                sb.le16(56) == 0xef53 -> ExtTree(source, sb)
                else -> throw LayoutError("Unrecognised filesystem")
            }
            layout(tree.node(tree.root).directory, "Missing root directory")
            return tree
        }
    }
}

// Linux EROFS on-disk format. Directory entries are 12 bytes. Names follow
// in the same block. Flat inline inodes store their last partial block after xattrs.
private class ErofsTree(source: ImageBlocks, sb: ByteBuffer, verified: Boolean) : ImageTree(source, "EROFS") {
    override val root = sb.le16(14).toLong()
    override val block = 1 shl sb.octet(12)
    override val compressed by lazy { if (verified && block == 4096) ErofsInput(source) else null }
    private val meta = sb.le32(40) * block
    private val end = sb.le32(36) * block
    init {
        layout(sb.octet(12) in 9..16 && sb.octet(90) in setOf(0, sb.octet(12)) &&
            sb.le32(80) < 128 && sb.le16(86) == 0, "Unsupported EROFS features")
        layout(end in 1152..source.size && meta < end, "Invalid EROFS geometry")
    }

    override fun inode(id: Long): DiskNode {
        layout(id in 0..(end - meta - 32) / 32, "EROFS inode outside image")
        val at = meta + id * 32
        val h = source.read(at, 32)
        val flags = h.le16(0)
        val extended = flags and 1 != 0
        val head = if (extended) 64 else 32
        val xattrs = h.le16(2)
        val tail = at + head + if (xattrs == 0) 0 else 12 + 4 * (xattrs - 1)
        layout(flags < 32 && tail <= end, "Invalid EROFS inode")
        val encoding = when (flags shr 1 and 7) {
            0 -> "flat"
            1, 3 -> "compressed"
            2 -> "inline"
            4 -> "chunked"
            else -> throw LayoutError("Unsupported EROFS inode layout")
        }
        return DiskNode(id, h.le16(4), if (extended) h.getLong(8) else h.le32(8),
            encoding, h.le32(16) * block, tail)
    }

    override fun data(node: DiskNode, index: Int, n: Int): ByteBuffer {
        layout(node.encoding == "inline" || node.encoding == "flat", "Unsupported EROFS directory encoding")
        val offset = index.toLong() * block
        val pos = if (node.encoding == "inline" && node.size - offset < block) {
            layout(node.tail % block + node.size - offset <= block, "EROFS inline tail crosses block")
            node.tail
        } else node.data + offset
        layout(pos in 0..end - n, "EROFS data outside filesystem")
        return source.read(pos, n)
    }

    override fun parse(buf: ByteBuffer, into: MutableMap<String, Long>) {
        val size = buf.limit()
        layout(size >= 13, "Short EROFS directory")
        val first = buf.le16(8)
        layout(first in 12 until size && first % 12 == 0, "Invalid EROFS name table")
        for (at in 0 until first step 12) {
            val start = buf.le16(at + 8)
            val last = at + 12 == first
            var stop = if (last) size else buf.le16(at + 20)
            layout(start >= first && start < stop && stop <= size, "Invalid EROFS name offset")
            if (last) {
                var p = start
                while (p < size && buf.octet(p) != 0) p++
                stop = p
            }
            name(into, buf, buf.getLong(at), start, stop - start)
        }
    }
}

// Generic Android ext4 system images. Resolve a single extent path at a time.
private class ExtTree(source: ImageBlocks, sb: ByteBuffer) : ImageTree(source, "ext4") {
    override val root = 2L
    override val block = 1024 shl sb.le32(24).toInt()
    private val features = sb.le32(96)
    private val wide = features and 0x80L != 0L
    private val groupSize = if (wide) sb.le16(254) else 32
    private val inodeSize = sb.le16(88)
    private val perGroup = sb.le32(40)
    private val inodes = sb.le32(0)
    private val blocks = sb.le32(4)
    private val first = sb.le32(20)
    init {
        layout(sb.le32(24) <= 4 && blocks in 1..source.size / block &&
            first == (if (block == 1024) 1L else 0L) && (!wide || sb.le32(336) == 0L),
            "Invalid ext4 geometry")
        layout(perGroup in 1..block.toLong() * 8 && inodeSize in 128..block &&
            block % inodeSize == 0 && (if (wide) groupSize == 64 else groupSize == 32) &&
            features and 0x10L == 0L && features and 0x40L != 0L, "Unsupported ext4 group layout")
    }

    override fun inode(id: Long): DiskNode {
        layout(id in 1..inodes, "Invalid ext4 inode")
        val group = (id - 1) / perGroup
        val desc = source.read((first + 1) * block + group * groupSize, groupSize)
        val table = desc.le32(8)
        layout(table in 1 until blocks && (!wide || desc.le32(40) == 0L), "Invalid ext4 inode table")
        val at = table * block + ((id - 1) % perGroup) * inodeSize
        layout(at <= blocks * block - inodeSize, "ext4 inode past end")
        val raw = source.read(at, 128)
        val flags = raw.le32(32)
        val mapping = if (flags and 0x80000L != 0L && flags and 0x10000800L == 0L) "extents" else "unmapped"
        layout(raw.le32(108) <= 8, "Invalid ext4 size")
        return DiskNode(id, raw.le16(0), raw.le32(4) + (raw.le32(108) shl 32), mapping,
            extents = raw.array().copyOfRange(40, 100).little())
    }

    override fun data(node: DiskNode, index: Int, n: Int): ByteBuffer {
        layout(node.encoding == "extents", "Unsupported ext4 directory encoding")
        var page = requireNotNull(node.extents)
        var depth = page.le16(6)
        layout(depth <= 5, "Excessive ext4 extent depth")
        while (true) {
            val count = page.le16(2)
            layout(page.le16(0) == 0xf30a && page.le16(6) == depth &&
                count <= page.le16(4) && page.le16(4) in 1..(page.limit() - 12) / 12 &&
                (count != 0 || depth == 0), "Invalid ext4 extent node")
            var entry = 0
            for (i in 1..count) {
                val p = i * 12
                if (page.le32(p) > index) break
                entry = p
            }
            if (entry == 0 && node.regular) return ByteArray(n).little()
            layout(entry != 0, "Missing ext4 extent")
            if (depth == 0) {
                val delta = index - page.le32(entry)
                val encoded = page.le16(entry + 4)
                val len = if (encoded > 32768) encoded - 32768 else encoded
                val base = page.le32(entry + 8)
                layout(len in 1..32768 && delta >= 0 &&
                    page.le16(entry + 6) == 0 && base in 1..blocks - len, "Invalid ext4 data extent")
                // An ext4 file can have holes even inside a stored APEX payload.
                if (encoded > 32768 || delta >= len) {
                    layout(node.regular, "Unmapped directory extent")
                    return ByteArray(n).little()
                }
                return source.read((base + delta) * block, n)
            }
            val next = page.le32(entry + 4)
            layout(page.le16(entry + 8) == 0 && next in 1 until blocks, "Invalid ext4 extent index")
            page = source.read(next * block, block)
            depth--
        }
    }

    override fun parse(buf: ByteBuffer, into: MutableMap<String, Long>) {
        var at = 0
        while (at < buf.limit()) {
            layout(at <= buf.limit() - 8, "Short ext4 directory entry")
            val size = buf.le16(at + 4)
            val n = buf.octet(at + 6)
            val id = buf.le32(at)
            layout(size >= 8 + n && size % 4 == 0 && at + size <= buf.limit(), "Bad ext4 entry size")
            if (id != 0L) name(into, buf, id, at + 8, n)
            at += size
        }
    }
}
