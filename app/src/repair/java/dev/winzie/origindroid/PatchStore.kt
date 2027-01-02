// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest

/** An offline quote. The next tap authorizes exactly these still-missing indices. */
internal data class RepairPlan(val offer: Offer, val missing: List<Int>) {
    val remaining = missing.sumOf { offer.spans[it].length }
    val ready = offer.failed.size - missing.size
    val summary: String get() = buildString {
        appendLine(offer.summary)
        appendLine()
        appendLine("$ready of ${offer.failed.size} replacements saved and checked.")
        if (missing.isEmpty()) append("Ready to verify offline. No download needed.")
        else append("Wi-Fi download · ${downloadSize(remaining)} ($remaining bytes)")
    }
}

/**
 * One private, bounded patch file in the same order as RepairedView. No source
 * URI, credentials or status flags persist. A saved range is reusable only if
 * its bytes still hash to the current manifest entry. A partial write or stale
 * file therefore cannot mark a chunk complete.
 */
internal class PatchStore(directory: File) {
    val patch = File(directory, "pd2309.verified")
    private val pending = File(directory, "pd2309.incoming")
    private val buffer = ByteBuffer.allocate(256 * 1024)

    fun hasData() = patch.length() > 0 || pending.exists()

    fun clear() {
        if ((pending.exists() && !pending.delete()) || (patch.exists() && !patch.delete()))
            throw RepairFailure("Couldn’t clear saved replacements. The original ZIP is unchanged.")
    }

    fun inspect(offer: Offer, progress: (String) -> Unit): RepairPlan {
        offer.requireDownloadable()
        if (!patch.exists()) return RepairPlan(offer, offer.failed.indices.toList())
        val missing = mutableListOf<Int>()
        patch.inputStream().use { input ->
            val file = input.channel
            var pos = 0L
            for ((i, item) in offer.failed.withIndex()) {
                val size = item.chunk.span.length
                val message = "Checking saved chunks · ${i + 1} of ${offer.failed.size}"
                progress(message)
                if (pos + size > file.size() || !MessageDigest.isEqual(
                        RepairScan.digest(file, pos, size, buffer) { progress(message) }, item.chunk.hash))
                    missing.add(i)
                pos += size
            }
        }
        return RepairPlan(offer, missing)
    }

    // Recheck cached bytes after the tap. Even a newly missing single chunk
    // requires a fresh quote instead of silently increasing the transfer.
    fun fill(plan: RepairPlan, progress: (String) -> Unit,
             fetch: (Proposal, OutputStream, (String) -> Unit) -> Unit) {
        val offer = plan.offer
        if (inspect(offer, progress) != plan)
            throw RepairFailure("Saved chunks changed. Check progress again. No download.")
        val copyBuffer = ByteArray(256 * 1024)
        RandomAccessFile(patch, "rw").use { saved ->
            if (saved.length() > offer.bytes) saved.setLength(offer.bytes)
            var pos = 0L
            var complete = plan.ready
            for ((i, mismatch) in offer.failed.withIndex()) {
                val chunk = mismatch.chunk
                val length = chunk.span.length
                if (i in plan.missing) {
                    val stage = "$complete of ${offer.failed.size} saved · ${chunk.label}"
                    progress(stage)
                    try {
                        pending.outputStream().use { out ->
                            fetch(chunk, out) { progress("$stage\nDownloading over Wi-Fi · $it") }
                        }
                        val checking = "Checking ${chunk.label}…"
                        pending.inputStream().use { input ->
                            if (input.channel.size() != length || !MessageDigest.isEqual(
                                    RepairScan.digest(input.channel, 0, length, buffer) { progress(checking) },
                                    chunk.hash)) throw RepairFailure("Replacement failed verification at ${chunk.label}.")
                            // digest uses positional reads. The stream cursor is still at zero.
                            saved.seek(pos)
                            var left = length
                            while (left > 0) {
                                progress(checking)
                                val n = input.read(copyBuffer, 0, minOf(copyBuffer.size.toLong(), left).toInt())
                                if (n <= 0) throw RepairFailure("Incomplete local replacement.")
                                saved.write(copyBuffer, 0, n)
                                left -= n
                            }
                            saved.getFD().sync()
                        }
                    } finally {
                        pending.delete()
                    }
                    complete++
                    progress("$complete of ${offer.failed.size} replacements saved.")
                }
                pos += length
            }
            if (saved.length() != offer.bytes) throw RepairFailure("Incomplete replacement file.")
        }
    }
}
