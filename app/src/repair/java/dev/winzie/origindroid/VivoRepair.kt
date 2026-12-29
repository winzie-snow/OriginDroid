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
import javax.net.ssl.HttpsURLConnection

internal class RepairFailure(val detail: String) : IOException(detail)

internal data class Span(val start: Long, val length: Long, val total: Long) {
    init { require(start >= 0 && length > 0 && start <= total - length && total > 0) }
    val end get() = start + length - 1
}

internal class Proposal(val span: Span, val hash: ByteArray)

// This test is intentionally tied to one public package. Never construct a
// request from a file name, URL, offset or other string supplied by a document.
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

    fun select(total: Long, inspection: Inspection?): Proposal {
        if (total != TOTAL || inspection == null || !inspection.recognised ||
            !inspection.canVerify || inspection.evidence.build != BUILD)
            throw RepairFailure("Choose the original 8,525 MiB X100 ZIP for build compiler11211803.")
        val evidence = inspection.evidence
        if (evidence.vendorMatched)
            throw RepairFailure("This vendor chunk already matches and decodes. No repair needed for this chunk.")
        val op = evidence.vendorMismatch
        if (op == null || op.offset != START || op.length != LENGTH || op.decoded != 32 * MIB ||
            op.expected.size != 32) throw RepairFailure("The known vendor mismatch was not found. No download.")
        return Proposal(Span(START, LENGTH, total), op.expected.clone())
    }

    fun inspect(source: FileChannel): Proposal {
        val total = source.size()
        if (total != TOTAL) throw RepairFailure("Choose the original 8,525 MiB X100 ZIP.")
        return select(total, inspectSeekable(source))
    }

    fun download(plan: Proposal, cache: File, progress: (String) -> Unit) {
        require(plan.span.start == START && plan.span.length == LENGTH && plan.span.total == TOTAL)
        progress("Connecting to Vivo…")
        val connection = URL(URL_PATH).openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 20000
            connection.readTimeout = 25000
            connection.setRequestProperty("Range", "bytes=$START-${START + LENGTH - 1}")
            connection.setRequestProperty("Accept-Encoding", "identity")
            val status = connection.responseCode
            // Reject a redirect or an entire ZIP before opening the body.
            checkResponse(plan.span, status, connection.getHeaderField("Content-Range"),
                connection.contentLengthLong, connection.contentEncoding)
            connection.inputStream.use { body ->
                cache.outputStream().use { sink -> receive(plan, body, sink, progress) }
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
            progress("Downloading 26.4 MiB · ${count * 100 / plan.span.length}%")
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

    fun copy(span: Span, source: FileChannel, replacement: FileChannel, output: OutputStream,
             progress: (String) -> Unit) {
        if (source.size() != span.total || replacement.size() != span.length)
            throw RepairFailure("The file size changed during repair.")
        val bytes = ByteArray(CHUNK)
        var written = 0L
        fun append(file: FileChannel, from: Long, n: Long) {
            stream(file, from, n, bytes) { size, _ ->
                progress("Saving a new copy · ${written * 100 / span.total}%")
                output.write(bytes, 0, size)
                written += size
            }
        }
        append(source, 0, span.start)
        append(replacement, 0, span.length)
        append(source, span.end + 1, span.total - span.end - 1)
        if (written != span.total) throw RepairFailure("The copy is incomplete.")
    }

    internal fun checkZip(file: FileChannel, total: Long, reference: String, progress: (String) -> Unit) {
        if (file.size() != total) throw RepairFailure("The saved copy has the wrong size.")
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(CHUNK)
        stream(file, 0L, total, buffer) { size, bytes ->
            progress("Checking saved ZIP · ${bytes * 100 / total}%")
            hash.update(buffer, 0, size)
        }
        val actual = hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        if (actual != reference)
            throw RepairFailure("The replacement matched but the ZIP still differs from the reference. SHA-256 $actual")
    }

    fun verify(file: FileChannel, plan: Proposal, progress: (String) -> Unit) {
        checkZip(file, plan.span.total, REFERENCE, progress)
        progress("ZIP matches. Checking Android images…")
        val result = inspectSeekable(file, progress)
        if (result == null || result.evidence.build != BUILD || result.evidence.verified != 5) {
            val clue = result?.details?.firstOrNull { "SHA-256 •" in it && "matches target image" !in it }
            throw RepairFailure("ZIP matches. Verified ${result?.evidence?.verified ?: 0} of 5 images. ${clue.orEmpty()}")
        }
    }
}
