// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.zip.CRC32
import javax.net.ssl.HttpsURLConnection

internal class RepairFailure(val detail: String) : IOException(detail)

internal data class Span(val start: Long, val length: Long, val total: Long) {
    init { require(start >= 0 && length > 0 && start <= total - length && total > 0) }
    val end get() = start + length - 1
}

internal class Proposal(val span: Span, val hash: ByteArray, val partition: String = "", val block: Long = 0) {
    val label get() = "$partition · block $block"
}

internal class ArchiveCheck(val sha: String, val crcMatches: Boolean)

// One public package. The URL is fixed and all ranges must be inside the
// measured payload, twice checked and included in the approved total.
internal object VivoRepair {
    const val URL_PATH = "https://sysuptxdl.vivo.com.cn/upgrade/oem/files/2025112122094088357ac0f321957cc8cb51ef5806ff68.zip"
    const val BUILD = "vivo/PD2309/PD2309:15/AP3A.240905.015.A1/compiler11211803:user/release-keys"
    const val TOTAL = 8939420189L
    const val START = 7341375318L
    const val LENGTH = 27634878L
    // Whole ZIP checksum published by the X100 firmware index. This is a
    // reference for accidental damage, not proof of the publisher's identity.
    const val REFERENCE = "22faef6940eb6f9df62c1172995593f14a976e436ed0284873fb33cd3cbf3844"
    const val MIB = 1048576L
    private const val CHUNK = 256 * 1024

    fun download(offer: Offer, cache: File, progress: (String) -> Unit) {
        offer.requireDownloadable()
        cache.outputStream().use { sink ->
            for ((index, mismatch) in offer.failed.withIndex()) {
                val chunk = mismatch.chunk
                val stage = "Downloading ${index + 1} of ${offer.failed.size} · ${chunk.partition}"
                progress(stage)
                fetch(chunk, sink) { progress("$stage · $it") }
            }
        }
        if (cache.length() != offer.bytes) throw RepairFailure("Incomplete download.")
    }

    private fun fetch(plan: Proposal, sink: OutputStream, progress: (String) -> Unit) {
        require(plan.span.total == TOTAL && plan.span.length <= RepairScan.LIMIT && plan.hash.size == 32)
        val connection = URL(URL_PATH).openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 20000
            connection.readTimeout = 25000
            connection.setRequestProperty("Range", "bytes=${plan.span.start}-${plan.span.end}")
            connection.setRequestProperty("Accept-Encoding", "identity")
            val status = connection.responseCode
            // Reject a redirect or an entire ZIP before opening the body.
            checkResponse(plan.span, status, connection.getHeaderField("Content-Range"),
                connection.contentLengthLong, connection.contentEncoding)
            connection.inputStream.use { body ->
                receive(plan, body, sink, progress)
            }
        } finally {
            connection.disconnect()
        }
    }

    internal fun checkResponse(span: Span, status: Int, range: String?, length: Long, encoding: String?) {
        if (status != 206) throw RepairFailure("Vivo returned HTTP $status instead of a partial response. Full download blocked.")
        val expected = "bytes ${span.start}-${span.end}/${span.total}"
        if (!expected.equals(range?.trim(), ignoreCase = true) || (length != -1L && length != span.length) ||
            (encoding != null && !encoding.equals("identity", ignoreCase = true)))
            throw RepairFailure("Vivo returned a different range, file size or encoding. Stopped.")
    }

    internal fun receive(plan: Proposal, body: InputStream, output: OutputStream, progress: (String) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(CHUNK)
        var count = 0L
        while (count < plan.span.length) {
            progress("${count * 100 / plan.span.length}%")
            val n = body.read(bytes, 0, minOf(plan.span.length - count, CHUNK.toLong()).toInt())
            if (n <= 0) throw RepairFailure("The partial download ended early.")
            digest.update(bytes, 0, n)
            output.write(bytes, 0, n)
            count += n
        }
        if (body.read() != -1) throw RepairFailure("Unexpected data after the requested range.")
        if (!MessageDigest.isEqual(plan.hash, digest.digest()))
            throw RepairFailure("Vivo's chunk differs from the OTA manifest. No copy created.")
    }

    /** All offsets refer to the ZIP, never to an unpacked partition. */
    private fun stream(file: FileChannel, start: Long, length: Long, bytes: ByteArray,
                       useBytes: (Int, Long) -> Unit) {
        val buffer = ByteBuffer.wrap(bytes)
        var done = 0L
        while (done < length) {
            buffer.clear()
            buffer.limit(minOf(length - done, bytes.size.toLong()).toInt())
            val n = file.read(buffer, start + done)
            if (n <= 0) throw RepairFailure("A local file ended early.")
            done += n
            useBytes(n, done)
        }
    }

    fun copy(source: FileChannel, output: OutputStream, progress: (String) -> Unit) {
        val bytes = ByteArray(CHUNK)
        val total = source.size()
        stream(source, 0L, total, bytes) { size, written ->
            progress("Saving verified ZIP · ${written * 100 / total}%")
            output.write(bytes, 0, size)
        }
    }

    internal fun archiveCheck(file: FileChannel, total: Long, payload: StoredPayload?,
                              progress: (String) -> Unit): ArchiveCheck {
        if (file.size() != total) throw RepairFailure("The ZIP has the wrong size.")
        val hash = MessageDigest.getInstance("SHA-256")
        val crc = CRC32()
        val buffer = ByteArray(CHUNK)
        stream(file, 0L, total, buffer) { size, bytes ->
            progress("Checking ZIP · ${bytes * 100 / total}%")
            hash.update(buffer, 0, size)
            if (payload != null) {
                val first = maxOf(bytes - size, payload.start)
                val end = minOf(bytes, payload.start + payload.length)
                if (first < end) crc.update(buffer, (first - (bytes - size)).toInt(), (end - first).toInt())
            }
        }
        val sha = hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        return ArchiveCheck(sha, crc.value == payload?.crc)
    }

    internal fun checkZip(file: FileChannel, total: Long, reference: String, progress: (String) -> Unit) {
        if (archiveCheck(file, total, null, progress).sha != reference)
            throw RepairFailure("Saved copy failed the SHA-256 read-back check. No ZIP published.")
    }

    // The outer hash and reconstructed image checks are independent. Report
    // both even if an unrelated byte outside the Android images has changed.
    fun verify(file: FileChannel, catalog: Catalog, progress: (String) -> Unit) {
        val archive = archiveCheck(file, TOTAL, catalog.payload, progress)
        progress("Checking Android images…")
        val result = inspectSeekable(file, progress)
        validate(archive, result)
    }

    internal fun validate(archive: ArchiveCheck, result: Inspection?) {
        val zipMatch = archive.sha == REFERENCE
        val sameBuild = result?.evidence?.build == BUILD
        val count = result?.evidence?.verified ?: 0
        if (zipMatch && sameBuild && count == 5 && archive.crcMatches) return
        throw RepairFailure(buildString {
            appendLine("Verified $count of 5 Android images.")
            appendLine("Payload CRC-32 · " + if (archive.crcMatches) "matches ZIP index" else "differs from ZIP index")
            appendLine("ZIP SHA-256 · " + if (zipMatch) "matches reference" else "differs from reference")
            if (!sameBuild) appendLine("Build could not be confirmed.")
            result?.details?.firstOrNull { "SHA-256 •" in it && "matches target image" !in it }?.let { appendLine(it.trim()) }
            if (!zipMatch) appendLine(archive.sha)
            append("No ZIP saved. Original unchanged.")
        })
    }
}
