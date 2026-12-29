// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class OtaImagesTest {
    private fun num(n: Long): ByteArray = if (n < 128) byteArrayOf(n.toByte())
        else byteArrayOf((128L or (n and 127L)).toByte()) + num(n ushr 7)
    private fun scalar(n: Int, v: Long) = num(n * 8L) + num(v)
    private fun field(n: Int, data: ByteArray) = num(n * 8L + 2) + num(data.size.toLong()) + data
    private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
    private fun extent(first: Long, count: Long) = field(6, scalar(1, first) + scalar(2, count))
    private fun op(code: Int, dest: Long, data: ByteArray? = null, offset: Long = 0,
                   count: Long = 1, extra: ByteArray = byteArrayOf()): ByteArray {
        val body = if (data == null) byteArrayOf() else
            scalar(2, offset) + scalar(3, data.size.toLong()) + field(8, hash(data))
        return field(8, scalar(1, code.toLong()) + extent(dest, count) + body + extra)
    }
    private fun part(name: String, target: ByteArray, ops: ByteArray) =
        field(13, field(1, name.toByteArray()) + field(7, scalar(1, target.size.toLong()) +
            field(2, hash(target))) + ops)
    private fun payload(manifest: ByteArray, body: ByteArray, pad: Int = 15) =
        ByteBuffer.allocate(24).put("CrAU".toByteArray()).putLong(2).putLong(manifest.size.toLong())
            .putInt(pad).array() + manifest + ByteArray(pad) { 9 } + body

    private val erofs = ByteArray(4096).apply {
        ByteBuffer.wrap(this).putInt(1024, 0xe2e1f5e0.toInt())
    }
    private val ext = ByteArray(4096).apply { this[1080] = 0x53; this[1081] = 0xef.toByte() }
    // Standard one-frame Zstandard stream, one uncompressed 4 KiB block.
    private val frame = byteArrayOf(40, -75, 47, -3, 96, 0, 15, 1, -128, 0) + erofs

    private fun preview(data: ByteArray, stored: Boolean? = null, device: String? = null,
                        progress: ((String) -> Unit)? = {}): Inspection {
        val file = File.createTempFile("od-img", ".test")
        try {
            if (stored == null) file.writeBytes(data)
            else ZipOutputStream(file.outputStream()).use { zip ->
                val item = ZipEntry("payload.bin")
                if (stored) {
                    item.method = ZipEntry.STORED
                    item.size = data.size.toLong()
                    item.crc = CRC32().apply { update(data) }.value
                }
                zip.putNextEntry(item)
                zip.write(data)
                zip.closeEntry()
                if (device != null) {
                    zip.putNextEntry(ZipEntry("META-INF/com/android/metadata"))
                    zip.write("pre-device=$device\npost-sdk-level=35\n".toByteArray())
                    zip.closeEntry()
                }
            }
            val original = file.readBytes()
            val result = file.inputStream().use {
                val report = requireNotNull(inspectSeekable(it.channel, progress))
                assertEquals(0, it.channel.position())
                report
            }
            assertArrayEquals(original, file.readBytes())
            return result
        } finally { file.delete() }
    }

    @Test fun signedHeaderAndStoredZipVerifyMixedOperationsInDestinationOrder() {
        val ops = op(0, 2, ext, frame.size.toLong()) + op(14, 0, frame) + op(6, 1)
        val system = part("system", erofs + ByteArray(4096) + ext, ops)
        val vendor = part("vendor", ext, op(0, 0, ext, frame.size.toLong()))
        val other = part("boot", ext, op(77, 0)) + part("lk", ext, byteArrayOf()) +
            field(13, field(1, "modem".toByteArray()))
        val data = payload(system + vendor + other, frame + ext)
        val calls = mutableListOf<String>()
        val report = preview(data, true) { calls.add(it) }
        val lines = report.details.joinToString()
        assertTrue(lines, report.canVerify)
        for (s in listOf("#77 unknown", "boot", "lk (no operations)", "modem (no target size",
            "Zstandard decoded", "EROFS image", "ext filesystem image", "Verified 2 of 2")) {
            assertTrue("$s in $lines", s in lines)
        }
        assertEquals(4, calls.size)
        assertTrue(calls.all { "system" in it || "vendor" in it })
        assertFalse("Verified 2" in preview(data, true, progress = null).details.joinToString())
    }

    @Test fun detectsBlobAndTargetCorruptionIndependently() {
        val op = op(0, 0, ext)
        val badData = preview(payload(part("product", ext, op), erofs)).details.joinToString()
        assertTrue("operation SHA-256 mismatch" in badData && "Verified 0 of 1" in badData)
        val badTarget = preview(payload(part("odm", erofs, op), ext)).details.joinToString()
        assertTrue("target image mismatch" in badTarget && "Verified 0 of 1" in badTarget)
    }

    @Test fun neverTrustsType14WithoutFrameAndExactOutput() {
        for (bad in listOf(ext, frame.copyOf(200), frame + byteArrayOf(0))) {
            val report = preview(payload(part("system", erofs, op(14, 0, bad)), bad)).details.joinToString()
            assertTrue(report, "failed Zstandard" in report && "Verified 0 of 1" in report)
        }
        val data = payload(part("system", erofs + erofs, op(14, 0, frame, count = 2)), frame)
        assertTrue("failed Zstandard" in preview(data).details.joinToString())
    }

    @Test fun rejectsOverlapHoleSignatureReadsUnknownCodecAndPreviousImage() {
        for (ops in listOf(op(0, 0, ext) + op(0, 0, ext), op(0, 1, ext), op(0, 0, ext, Long.MAX_VALUE),
            op(99, 0, ext), op(0, 0, ext, extra = field(4, byteArrayOf())), op(0, 0, ext, count = 8192))) {
            val report = preview(payload(part("system", ext, ops), ext))
            assertFalse(report.details.joinToString(), report.canVerify)
        }
        val data = payload(scalar(4, 0) + scalar(5, 4096) + part("system", ext, op(0, 0, ext)), ext)
        assertTrue("outside payload" in preview(data).details.joinToString())
    }

    @Test fun deflatedZipStaysManifestOnlyAndCancellationIsPreserved() {
        val data = payload(part("system", ext, op(0, 0, ext)), ext)
        val deflated = preview(data, false)
        assertFalse(deflated.canVerify)
        assertTrue("No direct access" in deflated.details.joinToString())
        assertThrows(CancellationException::class.java) {
            preview(data) { throw CancellationException() }
        }
    }

    @Test fun positionsAboveFourGiBUseLongOffsets() {
        val offset = (1L shl 32) + 712
        val head = payload(part("system_ext", ext, op(0, 0, ext, offset)), byteArrayOf())
        val file = File.createTempFile("od-large", ".test")
        try {
            RandomAccessFile(file, "rw").use {
                it.write(head)
                it.seek(head.size + offset)
                it.write(ext)
            }
            val lines = file.inputStream().use { requireNotNull(inspectSeekable(it.channel) {}).details }
            assertTrue(lines.joinToString(), lines.any { "Verified 1 of 1" in it })
            RandomAccessFile(file, "rw").use { it.seek(head.size + offset); it.write(7) }
            val bad = file.inputStream().use { requireNotNull(inspectSeekable(it.channel) {}).details }
            assertTrue(bad.any { "document bytes ${head.size + offset}–${head.size + offset + 4095}" in it })
            assertTrue(bad.any { "both reads agree but differ from manifest" in it })
        } finally { file.delete() }
    }

    // Build real Zstandard frames deterministically. One single-segment frame,
    // with either RLE blocks or uncompressed literal blocks and a 32-bit size.
    private fun frameOf(bytes: Int, value: Byte, literal: Boolean = false): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun le(n: Int, count: Int) { repeat(count) { out.write(n ushr (it * 8)) } }
        le(0xfd2fb528.toInt(), 4)
        out.write(0xa0)
        le(bytes, 4)
        val chunk = ByteArray(128 * 1024) { value }
        var left = bytes
        while (left > 0) {
            val n = minOf(chunk.size, left)
            left -= n
            le((n shl 3) + (if (literal) 0 else 2) + (if (left == 0) 1 else 0), 3)
            if (literal) out.write(chunk, 0, n) else out.write(value.toInt())
        }
        return out.toByteArray()
    }

    private fun image(name: String, size: Long, expected: ByteArray, operations: ByteArray) =
        field(13, field(1, name.toByteArray()) + field(7, scalar(1, size) + field(2, expected)) + operations)

    // Reproduce the five reported image sizes and counts, without a single byte
    // from a phone. The 32 MiB split and placement of the raw tail are synthetic.
    @Test fun streamsAllFiveReportedSizesAndOperationCounts() {
        val shape = listOf(
            Triple("system", 7864057856L, 235), Triple("system_ext", 323686400L, 10),
            Triple("product", 332283904L, 10), Triple("vendor", 3242119168L, 97),
            Triple("odm", 24150016L, 1))
        val manifest = java.io.ByteArrayOutputStream()
        val data = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(1024 * 1024)
        for ((name, bytes, count) in shape) {
            val target = MessageDigest.getInstance("SHA-256")
            val ops = java.io.ByteArrayOutputStream()
            var offset = 0L
            repeat(count) { index ->
                val n = minOf(32L shl 20, bytes - offset).toInt()
                require(n > 0 && n % 4096 == 0)
                val value = (index + name.length).toByte()
                chunk.fill(value)
                var left = n
                while (left > 0) {
                    val take = minOf(left, chunk.size)
                    target.update(chunk, 0, take)
                    left -= take
                }
                val raw = name == "system" && index + 1 == count
                val input = if (raw) ByteArray(n) { value } else frameOf(n, value)
                ops.write(op(if (raw) 0 else 14, offset / 4096, input, data.size().toLong(), n / 4096L))
                data.write(input)
                offset += n
            }
            assertEquals(bytes, offset)
            manifest.write(image(name, bytes, target.digest(), ops.toByteArray()))
        }
        val dataFile = payload(manifest.toByteArray(), data.toByteArray())
        val sample = preview(dataFile, true, progress = null)
        assertTrue(sample.details.joinToString(), sample.canVerify)
        assertEquals(5, sample.details.count { "Zstandard decoded" in it })
        assertTrue(sample.details.any { "24150016 target bytes" in it })
        val checked = preview(dataFile, true)
        assertTrue(checked.details.joinToString(), checked.details.any { "Verified 5 of 5" in it })
        assertEquals(5, checked.details.count { "SHA-256 • matches target image" in it })
    }

    @Test fun encodedAndRawInputsCanBothExceedSixteenMiB() {
        val n = 17 * 1024 * 1024
        val value: Byte = 29
        val encoded = frameOf(n, value, literal = true)
        val raw = ByteArray(n) { value }
        val manifest = image("product", n.toLong(), hash(raw), op(14, 0, encoded, count = n / 4096L)) +
            image("vendor", n.toLong(), hash(raw), op(0, 0, raw, encoded.size.toLong(), n / 4096L))
        val file = File.createTempFile("od-wide", ".test")
        try {
            file.outputStream().use {
                it.write(payload(manifest, byteArrayOf()))
                it.write(encoded)
                it.write(raw)
            }
            val report = file.inputStream().use { requireNotNull(inspectSeekable(it.channel) {}) }
            assertTrue(report.details.joinToString(), report.details.any { "Verified 2 of 2" in it })
            // A late input corruption must invalidate even an apparently plausible header.
            RandomAccessFile(file, "rw").use {
                it.seek(it.length() - raw.size - 1)
                it.write(0)
            }
            val bad = file.inputStream().use { requireNotNull(inspectSeekable(it.channel) {}) }
            assertTrue(bad.details.any { "operation SHA-256 mismatch" in it })
            assertTrue(bad.details.any { "Verified 1 of 2" in it })
        } finally { file.delete() }
    }

    @Test fun nativeCallbacksRespectMidFrameCancellationAndSubsequentRetry() {
        val n = 4 * 1024 * 1024
        val encoded = frameOf(n, 42)
        val data = payload(image("odm", n.toLong(), hash(ByteArray(n) { 42 }),
            op(14, 0, encoded, count = n / 4096L)), encoded)
        var calls = 0
        assertThrows(CancellationException::class.java) {
            preview(data) { if (++calls == 4) throw CancellationException() }
        }
        assertEquals(4, calls)
        assertTrue(preview(data).details.any { "Verified 1 of 1" in it })
    }

    @Test fun capsWindowAndOutputAndRejectsExtraBytesInLaterChunks() {
        val n = 1024 * 1024
        val block = ByteArray(n) { 3 }
        val frameWithExtra = frameOf(n, 3, literal = true) + 0.toByte()
        val extra = preview(payload(part("system", block, op(14, 0, frameWithExtra, count = n / 4096L)), frameWithExtra))
        assertTrue(extra.details.any { "trailing bytes" in it })
        val large = frameOf(65 * n, 3)
        val window = preview(payload(image("vendor", 65L * n, hash(block),
            op(14, 0, large, count = 65L * n / 4096)), large))
        assertTrue(window.details.any { "window exceeds 64 MiB" in it })
        val limit = preview(payload(image("system", 129L * n, hash(block),
            op(14, 0, large, count = 129L * n / 4096)), large))
        assertFalse(limit.canVerify)
        assertTrue(limit.details.any { "exceeds 128 MiB" in it })
    }

    // A small stored ZIP places the failed write before the first one in the
    // manifest and file. Destination block 196608 follows a synthetic zero run.
    private fun vendorFixture(input: ByteArray, original: ByteArray? = input): ByteArray {
        val dest = 196608L
        val tested = if (original != null) op(14, dest, original, count = 256)
            else op(14, dest, count = 256, extra = scalar(3, input.size.toLong()))
        val ops = tested + op(6, 1, count = dest - 1) + op(14, 0, frame, input.size.toLong())
        val vendor = image("vendor", (dest + 256) * 4096, hash(ext), ops)
        return payload(vendor, input + frame)
    }

    private fun brokenBlock(valid: ByteArray) = valid.clone().apply {
        // Reserved block type in the fourth literal block. The decoder fails
        // during its second read, well before the end of the encoded range.
        this[9 + 3 * (128 * 1024 + 3)] = 6
    }

    @Test fun automaticallyChecksOnlyTheX100VendorWriteAndNeverCountsItAsVerified() {
        val bytes = frameOf(1024 * 1024, 7, literal = true)
        val data = vendorFixture(bytes)
        val inspected = preview(data, true, "PD2309", null)
        assertTrue(inspected.evidence.vendorMatched)
        assertNull(inspected.evidence.vendorMismatch)
        assertEquals(0, inspected.evidence.verified)
        val report = inspected.details.joinToString()
        for (s in listOf("Vendor check • block 196608", "both reads match manifest",
            "exact output length for this operation only", "Whole-image check available"))
            assertTrue(report, s in report)
        assertFalse(report, "Verified" in report || "matches target image" in report)
        assertFalse(preview(data, true, "other", null).details.any { "Vendor check" in it })
        val missing = preview(vendorFixture(bytes, null), true, "PD2309", null).details.joinToString()
        assertTrue(missing, "no operation hash" in missing && "skipped" in missing)
        val damaged = preview(vendorFixture(brokenBlock(bytes), bytes), true, "V2309A", null)
        val range = requireNotNull(damaged.evidence.vendorMismatch)
        assertArrayEquals(hash(bytes), range.expected)
        assertEquals(bytes.size.toLong(), range.length)
        assertEquals(1048576L, range.decoded)
        assertFalse(damaged.evidence.vendorMatched)
        val bad = damaged.details.joinToString()
        assertTrue(bad, "differ from manifest" in bad && "skipped" in bad)
        assertFalse(bad, "exact output length" in bad)
    }

    @Test fun completesHashAfterEarlyDecoderFailureAndKeepsOtherImagesIndependent() {
        val good = frameOf(1024 * 1024, 3, literal = true)
        val bad = brokenBlock(good)
        val others = listOf("system", "system_ext", "product", "odm").map {
            part(it, ext, op(0, 0, ext, bad.size.toLong()))
        }.reduce { a, b -> a + b }
        val vendor = image("vendor", (196608L + 256) * 4096, hash(ext),
            op(6, 0, count = 196608) + op(14, 196608, good, count = 256))
        val data = payload(others + vendor, bad + ext)
        val result = preview(data, true, "PD2309")
        assertEquals(4, result.evidence.verified)
        val report = result.details.joinToString()
        for (s in listOf("received 524288 of ${good.size}", "Data corruption detected",
            "both reads agree but differ from manifest", "at destination block 196608", "Verified 4 of 5"))
            assertTrue(report, s in report)
        assertFalse("Vendor check" in report)
    }

    @Test fun aMatchingOperationHashDoesNotExcuseAnInvalidZstdFrame() {
        val bad = brokenBlock(frameOf(1024 * 1024, 2, literal = true))
        val quick = preview(vendorFixture(bad), true, "PD2309", null).details.joinToString()
        assertTrue(quick, "both reads match manifest" in quick && "failed Zstandard" in quick)
        assertTrue(quick, "Decoder input • matches manifest" in quick)
        val data = payload(image("vendor", 1048576L, hash(ext), op(14, 0, bad, count = 256)), bad)
        val full = preview(data).details.joinToString()
        assertTrue(full, "both reads match manifest" in full && "Verified 0 of 1" in full)
        assertThrows(CancellationException::class.java) {
            preview(data) { if ("Rechecking" in it) throw CancellationException() }
        }
    }

    @Test fun providerChangesBetweenReadsNeverTurnFailureIntoSuccess() {
        val file = File.createTempFile("od-reread", ".test")
        try {
            val wrong = ext.clone().apply { this[0] = 7 }
            file.writeBytes(payload(part("vendor", ext, op(0, 0, ext)), wrong))
            val lines = file.inputStream().use { stream ->
                requireNotNull(inspectSeekable(stream.channel) { status ->
                    if ("Rechecking" in status) RandomAccessFile(file, "rw").use {
                        it.seek(it.length() - ext.size)
                        it.write(ext)
                    }
                }).details.joinToString()
            }
            assertTrue(lines, "reads differ" in lines && "operation SHA-256 mismatch" in lines)
            assertTrue(lines, "Verified 0 of 1" in lines)
        } finally { file.delete() }
    }
}
