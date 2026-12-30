// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.Locale

internal class Catalog(val payload: StoredPayload, val chunks: List<Proposal>, val partitions: Int)
internal class Mismatch(val chunk: Proposal, val observed: ByteArray)

internal fun downloadSize(bytes: Long) =
    String.format(Locale.US, "%.2f MiB", bytes.toDouble() / VivoRepair.MIB)

internal class Offer(val catalog: Catalog, val failed: List<Mismatch>) {
    val bytes = failed.sumOf { it.chunk.span.length }
    val spans = failed.map { it.chunk.span }
    val amount = downloadSize(bytes)
    val summary: String get() = buildString {
        append("Checked ${catalog.chunks.size} chunks across ${catalog.partitions} partitions.")
        if (failed.isEmpty()) {
            append("\nAll encoded hashes match.")
        } else {
            append("\n${failed.size} mismatched · $amount ($bytes bytes)")
            // Include every affected partition even when the first has many bad chunks.
            for ((name, items) in failed.groupBy { it.chunk.partition }) {
                val first = items.minOf { it.chunk.block }
                val last = items.maxOf { it.chunk.block }
                append("\n$name · ${items.size} · ${downloadSize(items.sumOf { it.chunk.span.length })}")
                append(if (first == last) " · block $first" else " · first $first, last $last")
            }
        }
    }

    fun requireDownloadable() {
        if (failed.isEmpty()) throw RepairFailure("No mismatched chunks. No download needed.")
        if (failed.size > 64) throw RepairFailure("$summary\nToo many separate requests. No download.")
        // 0.11 showed the count, total, and the first eight affected blocks.
        // Do not infer the partition or offset of the other 44 from the screenshot.
        if (bytes > RepairScan.LIMIT && !reportedScan())
            throw RepairFailure("$summary\nAbove 256 MiB and different from the approved X100 scan. No download.")
    }

    private fun reportedScan(): Boolean {
        if (catalog.partitions != 38 || catalog.chunks.size != 394 ||
            failed.size != 52 || bytes != RepairScan.REPORTED_BYTES) return false
        val first = spans.first()
        if (first.start != VivoRepair.START || first.length != VivoRepair.LENGTH) return false
        return failed.take(8).withIndex().all { (i, v) ->
            v.chunk.partition == "vendor" && v.chunk.block == 196608L + 8192L * i
        }
    }
}

internal object RepairScan {
    const val LIMIT = 256 * VivoRepair.MIB
    const val REPORTED_BYTES = 1_076_507_804L
    private const val BUFFER = 256 * 1024

    fun catalog(source: FileChannel): Catalog {
        if (source.size() != VivoRepair.TOTAL)
            throw RepairFailure("Choose the original 8,525 MiB X100 ZIP.")
        return select(source.size(), inspectSeekable(source))
    }

    internal fun select(total: Long, result: Inspection?): Catalog {
        if (total != VivoRepair.TOTAL || result == null || !result.recognised || !result.canVerify ||
            result.evidence.build != VivoRepair.BUILD)
            throw RepairFailure("Choose the full PD2309 ZIP for build compiler11211803.")
        val layout = result.evidence.layout ?: throw RepairFailure("Full X100 payload layout unavailable.")
        val payload = result.evidence.payload ?: throw RepairFailure("Stored payload.bin required.")
        val vendor = layout.partitions.singleOrNull { it.name == "vendor" }
        if (layout.partitions.size != 38 || vendor == null || vendor.writes.size != 97)
            throw RepairFailure("Unexpected X100 partition layout.")
        val map = index(layout, payload, total)
        val anchor = vendor.writes.singleOrNull { it.first == 196608L }
        if (anchor == null || !anchor.contiguous || anchor.code != 14 || anchor.blocks != 8192L ||
            layout.firstBlob + anchor.offset != VivoRepair.START || anchor.length != VivoRepair.LENGTH)
            throw RepairFailure("The known vendor range is missing. No download.")
        return map
    }

    /** Only request manifest-hashed ranges inside the stored data area. */
    internal fun index(layout: OtaLayout, payload: StoredPayload, total: Long): Catalog {
        fun invalid(): Nothing = throw RepairFailure("Incomplete or inconsistent operation map. No download.")
        if (payload.length !in 1..total || payload.start !in 0..total - payload.length ||
            layout.blobBytes !in 1..payload.length ||
            layout.firstBlob !in payload.start..payload.start + payload.length - layout.blobBytes) invalid()
        val chunks = ArrayList<Proposal>()
        for (image in layout.partitions) {
            if (image.writes.isEmpty() || image.needsBase) invalid()
            for (write in image.writes) {
                if (write.code == 6 && write.length == 0L && write.hash == null) continue
                if (write.code != 0 && write.code != 14 || write.source || write.first < 0 ||
                    write.length !in 1..128 * VivoRepair.MIB || write.offset !in 0..layout.blobBytes - write.length ||
                    write.hash?.size != 32 || chunks.size >= 4096) invalid()
                val span = Span(layout.firstBlob + write.offset, write.length, total)
                chunks.add(Proposal(span, requireNotNull(write.hash).clone(), image.name, write.first))
            }
        }
        if (chunks.isEmpty()) invalid()
        val ordered = ArrayList<Proposal>()
        for (chunk in chunks.sortedBy { it.span.start }) {
            val last = ordered.lastOrNull()
            if (last != null && last.span.end >= chunk.span.start) {
                // Identical stored data may be reused by multiple destinations.
                if (last.span != chunk.span || !last.hash.contentEquals(chunk.hash)) invalid()
                continue
            }
            ordered.add(chunk)
        }
        return Catalog(payload, ordered, layout.partitions.size)
    }

    private fun hash(source: FileChannel, span: Span, buf: ByteBuffer, step: (Long) -> Unit): ByteArray {
        if (source.size() != span.total) throw RepairFailure("The selected file changed size.")
        return digest(source, span.start, span.length, buf, step)
    }

    internal fun digest(source: FileChannel, start: Long, length: Long, buf: ByteBuffer,
                        step: (Long) -> Unit): ByteArray {
        require(length > 0 && start in 0..source.size() - length)
        val digest = MessageDigest.getInstance("SHA-256")
        var next = 0L
        while (next < length) {
            step(next)
            buf.clear()
            buf.limit(minOf(length - next, buf.capacity().toLong()).toInt())
            val read = source.read(buf, start + next)
            if (read <= 0) throw RepairFailure("Incomplete read while checking local data.")
            next += read
            buf.flip()
            digest.update(buf)
        }
        return digest.digest()
    }

    fun scan(source: FileChannel, map: Catalog, progress: (String) -> Unit): Offer {
        val buf = ByteBuffer.allocateDirect(BUFFER)
        val small = ByteBuffer.allocate(BUFFER / 4)
        val total = map.chunks.sumOf { it.span.length }
        var done = 0L
        val errors = mutableListOf<Mismatch>()
        for (chunk in map.chunks) {
            val actual = hash(source, chunk.span, buf) { pos ->
                progress("Offline scan · ${(done + pos) * 100 / total}%\n${chunk.partition} · ${errors.size} mismatched")
            }
            if (!MessageDigest.isEqual(actual, chunk.hash)) {
                val second = hash(source, chunk.span, small) { progress("Confirming ${chunk.label}…") }
                if (!MessageDigest.isEqual(actual, second)) throw RepairFailure("Reads differ at ${chunk.label}. Use a stable local copy.")
                errors.add(Mismatch(chunk, actual))
            }
            done += chunk.span.length
        }
        return Offer(map, errors)
    }

    // A second file descriptor must still present the same map and the same
    // mismatches. The approved list is never enlarged after the button tap.
    fun confirm(source: FileChannel, approved: Offer, current: Catalog, progress: (String) -> Unit) {
        approved.requireDownloadable()
        val expected = approved.catalog
        fun changed(): Nothing = throw RepairFailure("The file changed. Select the ZIP again. No download.")
        if (expected.payload != current.payload || expected.chunks.size != current.chunks.size ||
            expected.partitions != current.partitions) changed()
        for ((i, chunk) in current.chunks.withIndex()) {
            val prior = expected.chunks[i]
            if (chunk.span != prior.span || chunk.block != prior.block || chunk.partition != prior.partition ||
                !MessageDigest.isEqual(chunk.hash, prior.hash)) changed()
        }
        val buf = ByteBuffer.allocateDirect(BUFFER)
        for (bad in approved.failed) {
            if (bad.chunk !in expected.chunks) changed()
            val actual = hash(source, bad.chunk.span, buf) { progress("Rechecking ${bad.chunk.label}…") }
            if (MessageDigest.isEqual(actual, bad.chunk.hash) || !MessageDigest.isEqual(actual, bad.observed)) changed()
        }
    }
}
