// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.nio.ByteBuffer

private val targets = listOf("system", "system_ext", "product", "vendor", "odm")
private val validName = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,95}")
private val kinds = mapOf(0 to "raw", 1 to "bzip2", 6 to "zero", 7 to "discard", 8 to "xz", 14 to "Zstd candidate")
private fun usesSource(code: Int) = code in 2..5 || code in 9..13
private fun describe(code: Int) = "#$code " + (kinds[code] ?: if (usesSource(code)) "source" else "unknown")
private fun Wire.unsigned() = number().also { require(it >= 0) }
private fun Wire.digest(): ByteArray? {
    val bytes = message().data
    if (!bytes.hasRemaining()) return null
    require(bytes.remaining() == 32)
    return ByteArray(32).also { bytes.get(it) }
}

// Only consecutive destination extents can be combined for streaming verification.
internal class Write(val code: Int, val offset: Long, val length: Long, val hash: ByteArray?,
                     val first: Long, val blocks: Long, val contiguous: Boolean, val source: Boolean)

internal class ImagePlan {
    var name = ""
    var bytes: Long? = null
    var hash: ByteArray? = null
    var old = false
    var fsHint: String? = null
    val writes = ArrayList<Write>()
    val counts = sortedMapOf<Int, Int>()
    val needsBase get() = old || writes.any { it.source }

    fun issue(): String? {
        val reasons = buildList {
            if (bytes == null) add("no target size")
            if (writes.isEmpty()) add("no operations")
            if (old) add("previous image")
            if (writes.any { it.source }) add("source data")
            val unknown = counts.keys.filter { it !in kinds && !usesSource(it) }
            if (unknown.isNotEmpty()) add("unrecognized ${unknown.take(6).joinToString { "#$it" }}")
        }
        return if (reasons.isEmpty()) null else reasons.joinToString()
    }

    fun countsText() = counts.entries.take(16).joinToString { (code, count) -> "${describe(code)} ×$count" } +
        if (counts.size > 16) " and ${counts.size - 16} more types" else ""
}

// Tags include wire type. See AOSP update_engine/update_metadata.proto.
internal class Payload(private val evidence: OtaEvidence) {
    private val parts = linkedMapOf<String, ImagePlan>()
    private var minor = 0L
    private var partial = false
    private var totalOps = 0
    private var totalExtents = 0
    private var blockSize = 4096L
    private var signaturesOffset: Long? = null
    private var signaturesSize: Long? = null
    private val apex = mutableListOf<String>()

    private fun operation(op: Wire): Write {
        require(++totalOps <= 100000)
        var type: Int? = null
        var offset: Long? = null
        var length: Long? = null
        var source = false
        var hash: ByteArray? = null
        var first = -1L
        var blocks = 0L
        var adjacent = true
        op.fields { tag ->
            when (tag) {
                8 -> {
                    require(type == null)
                    type = op.unsigned().also { require(it <= 65535L) }.toInt()
                }
                16 -> { require(offset == null); offset = op.unsigned() }
                24 -> { require(length == null); length = op.unsigned() }
                34 -> { source = true; op.message() }
                40 -> if (op.unsigned() > 0) source = true
                50 -> {
                    require(++totalExtents <= 200000)
                    val dest = op.message()
                    var at: Long? = null
                    var count: Long? = null
                    dest.fields destination@{ key ->
                        when (key) {
                            8 -> { require(at == null); at = dest.unsigned() }
                            16 -> { require(count == null); count = dest.unsigned() }
                            else -> return@destination false
                        }
                        true
                    }
                    val start = at ?: -1L
                    val n = count ?: 0L
                    if (blocks == 0L) first = start
                    if (n == 0L || start < 0 || start != Math.addExact(first, blocks)) adjacent = false
                    blocks = Math.addExact(blocks, n)
                }
                66 -> { require(hash == null); hash = op.digest() }
                74 -> if (op.message().data.hasRemaining()) source = true
                else -> return@fields false
            }
            true
        }
        val code = requireNotNull(type)
        return Write(code, offset ?: 0, length ?: 0, hash, first, blocks, adjacent && blocks > 0,
            source || usesSource(code))
    }

    private fun partition(p: Wire) {
        val image = ImagePlan()
        p.fields { tag ->
            when (tag) {
                10 -> { require(image.name.isEmpty()); image.name = p.text() }
                34 -> image.fsHint = p.text().takeIf { it in setOf("ext4", "erofs", "f2fs") }
                50 -> { image.old = true; p.message() }
                58 -> {
                    val info = p.message()
                    info.fields target@{ field ->
                        when (field) {
                            8 -> { require(image.bytes == null); image.bytes = info.unsigned() }
                            18 -> { require(image.hash == null); image.hash = info.digest() }
                            else -> return@target false
                        }
                        true
                    }
                }
                66 -> {
                    val write = operation(p.message())
                    image.writes.add(write)
                    image.counts[write.code] = (image.counts[write.code] ?: 0) + 1
                }
                else -> return@fields false
            }
            true
        }
        require(validName.matches(image.name) && image.name !in parts && parts.size < 512)
        parts[image.name] = image
    }

    fun read(bytes: ByteArray) {
        val manifest = Wire(ByteBuffer.wrap(bytes))
        manifest.fields { tag ->
            when (tag) {
                24 -> blockSize = manifest.unsigned()
                32 -> { require(signaturesOffset == null); signaturesOffset = manifest.unsigned() }
                40 -> { require(signaturesSize == null); signaturesSize = manifest.unsigned() }
                96 -> minor = maxOf(minor, manifest.unsigned().also { require(it <= 0xffffffffL) })
                106 -> partition(manifest.message())
                128 -> if (manifest.number() != 0L) partial = true
                138 -> {
                    val module = manifest.message()
                    var name = ""
                    var compressed = false
                    module.fields item@{ field ->
                        when (field) {
                            10 -> name = module.text()
                            24 -> compressed = module.number() != 0L
                            else -> return@item false
                        }
                        true
                    }
                    if (apex.size < 4 && name in setOf("com.android.runtime", "com.android.art", "com.android.art.debug"))
                        apex.add(name + if (compressed) " (compressed)" else " (listed)")
                }
                else -> return@fields false
            }
            true
        }
        require(parts.isNotEmpty())
    }

    fun report(base: Boolean, location: OtaFile?, blobStart: Long, blobBytes: Long,
               progress: ((String) -> Unit)?, lines: MutableList<String>, isX100: Boolean): Boolean {
        val delta = minor != 0L || base || parts.values.any { it.needsBase }
        val issues = parts.values.mapNotNull { p -> p.issue()?.let { "${p.name} ($it)" } }
        lines += when {
            partial && delta -> "Partial update with incremental indicators. Check the base build."
            partial -> "Partial update. Only some partitions are included."
            delta -> "Likely incremental update. A previous build may be required."
            issues.isNotEmpty() -> "Minor 0 indicates full update. Some operations remain unconfirmed."
            else -> "Manifest indicates a full payload. No previous image reference found."
        }
        lines += "Partitions (${parts.size}) • payload minor version $minor • $blockSize bytes/block"
        if (apex.isNotEmpty()) lines += "APEX in manifest • ${apex.joinToString()}"
        // 0.6 treated every type above 13 as unknown, even on peripheral partitions.
        val extras = parts.values.flatMap { it.counts.keys }.filter { it >= 14 }.distinct().sorted()
        for (code in extras.take(8)) {
            val affected = parts.values.filter { code in it.counts }
            if (code == 14) lines += "Operation #14 • ${affected.size} partitions • codec checked from data below"
            else lines += "New operation ${describe(code)} • ${affected.take(38).joinToString { it.name }}" +
                if (affected.size > 38) " and ${affected.size - 38} more" else ""
        }
        if (issues.isNotEmpty()) lines += "Review • ${issues.take(38).joinToString()}" +
            if (issues.size > 38) " and ${issues.size - 38} other partitions" else ""
        val selected = targets.mapNotNull { parts[it] }
        val missing = targets.take(4).filterNot(parts::containsKey)
        if (missing.isNotEmpty()) lines += "No separate entry for ${missing.joinToString()}. Check for merged content."
        val dataBytes = signaturesOffset ?: blobBytes
        val bounds = dataBytes <= blobBytes && (signaturesSize ?: 0L) <= blobBytes - dataBytes &&
            (signaturesSize == null || signaturesSize == 0L || signaturesOffset != null)
        val checker = if (location != null && bounds && blockSize in setOf(4096L, 8192L, 16384L))
            ImageReader(location, blobStart, dataBytes, blockSize) else null
        // Preserve the validated offsets of a full X100 payload for the optional
        // repair build. No boot or peripheral image is unpacked by the scan.
        if (isX100 && location != null && bounds && blockSize == 4096L && !partial && !delta &&
            issues.isEmpty() && progress == null) {
            evidence.layout = OtaLayout(location.documentOffset(blobStart), dataBytes, parts.values.toList())
        }
        if (checker == null) lines += when {
            !bounds -> "Invalid payload data bounds. No image bytes read."
            location == null -> "No direct access to payload data. Only the manifest was inspected."
            else -> "Unsupported payload block size. No image bytes read."
        }
        var eligible = 0
        var matches = 0
        for (image in selected) {
            val bytes = image.bytes?.let { "$it bytes" } ?: "size unavailable"
            lines += "${image.name} · $bytes · ${image.countsText()}"
            image.fsHint?.let { lines += "  Declared filesystem • $it" }
            if (checker == null) continue
            val plan = checker.plan(image)
            val first = image.writes.singleOrNull { it.first == 0L }
            if (first != null && first.blocks in 1..Long.MAX_VALUE / blockSize) {
                lines += "  Block 0 • #${first.code} • ${first.length} encoded bytes • ${first.blocks * blockSize} target bytes"
            }
            if (progress == null || plan.reason != null) lines += "  ${checker.preview(image)}"
            if (plan.reason != null) {
                lines += "  Cannot check whole image • ${plan.reason}"
                continue
            }
            eligible++
            if (progress == null && isX100 && image.name == "vendor")
                checker.probeVendor(plan, lines, evidence)
            if (progress != null && checker.verify(image, plan, progress, lines)) matches++
        }
        val other = (parts.keys - targets.toSet()).sorted()
        if (other.isNotEmpty()) lines += "Other partitions • ${other.joinToString()}"
        evidence.verified = matches
        if (progress != null) lines += "Verified $matches of ${selected.size} listed Android images against their manifest hashes."
        else if (eligible > 0) lines += "Whole-image check available for $eligible of ${selected.size} listed Android images."
        return eligible > 0
    }
}
