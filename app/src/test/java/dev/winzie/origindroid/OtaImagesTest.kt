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

    private fun preview(data: ByteArray, stored: Boolean? = null,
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
        assertFalse("Verified 2" in preview(data, true, null).details.joinToString())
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
        } finally { file.delete() }
    }
}
