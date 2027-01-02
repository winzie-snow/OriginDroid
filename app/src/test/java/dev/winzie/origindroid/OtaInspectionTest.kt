// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class OtaInspectionTest {
    private val meta = "META-INF/com/android/metadata"
    private val text = ("pre-device=V2309A\npost-sdk-level=35\nota-type=AB\n" +
        "post-build=vivo/PD2309/PD2309:15/test/build:user/release-keys\n" +
        "post-build-incremental=test001\nserialno=never-export\n").toByteArray()

    private fun num(n: Long): ByteArray {
        if (n < 128L) return byteArrayOf(n.toByte())
        return byteArrayOf((128L or (n and 127)).toByte()) + num(n ushr 7)
    }

    private fun field(n: Int, data: ByteArray) = num(n * 8L + 2) + num(data.size.toLong()) + data
    private fun str(n: Int, value: String) = field(n, value.toByteArray())
    private fun partition(name: String, op: Int = 8, old: Boolean = false): ByteArray {
        val info = field(7, byteArrayOf(8) + num(6L shl 30))
        val base = if (old) field(6, byteArrayOf()) else byteArrayOf()
        return field(13, str(1, name) + base + info + field(8, byteArrayOf(8, op.toByte())))
    }
    private val full = partition("system") + partition("vendor", 1) + partition("product") +
        partition("system_ext") + partition("vbmeta")
    private fun payload(data: ByteArray = full, size: Long = data.size.toLong()) =
        ByteBuffer.allocate(24).put("CrAU".toByteArray()).putLong(2).putLong(size).putInt(0).array() + data

    private fun onDisk(action: (File) -> Unit) {
        val file = File.createTempFile("od-test", ".bin")
        try { action(file) } finally { file.delete() }
    }
    private fun File.preview() = inputStream().use { stream ->
        inspectSeekable(stream.channel).also { assertEquals(0L, stream.channel.position()) }
    }
    private fun archive(vararg entries: Pair<String, ByteArray>): Inspection {
        lateinit var result: Inspection
        onDisk { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.setComment("test comment")
                for ((key, bytes) in entries) {
                    zip.putNextEntry(ZipEntry(key))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            result = requireNotNull(file.preview())
        }
        return result
    }
    private fun summary(data: ByteArray) = inspectPayload(data.inputStream(), data.size.toLong(),
        emptyMap(), false).details.joinToString("\n")

    @Test fun findsLateMetadataAndExplicitBuildProperties() {
        val report = archive("nested/payload.bin" to payload(), "nested/$meta" to text,
            meta to "pre-device=wrong".toByteArray())
        val lines = report.details.joinToString("\n")
        assertTrue(report.recognised)
        for (s in listOf("Android 15 (API 35)", "vivo X100 China", "full payload", "Partitions (5)",
            "system · 6442450944", "vbmeta", "bzip2", "xz", "Version unconfirmed", "test001"))
            assertTrue("$s in $lines", s in lines)
        assertFalse("never-export" in lines || "wrong" in lines || "OriginOS 5" in lines)
    }

    @Test fun readsProtobufOnlyWithoutMistakingTargetBuildNumberForBase() {
        val pre = field(5, str(1, "device42"))
        val post = field(6, str(5, "35") + str(3, "target42"))
        val report = archive("payload.bin" to payload(), "$meta.pb" to pre + post)
        val lines = report.details.joinToString()
        assertTrue("device42" in lines && "target42" in lines && "Android 15" in lines)
        assertTrue("full payload" in lines)
    }

    @Test fun detectsEachSourceSignalAndPartialUpdates() {
        for (p in listOf(partition("system", old = true), partition("vendor", 4),
            byteArrayOf(96, 7) + full, partition("odm", 13))) {
            assertTrue("incremental" in summary(payload(p)))
        }
        val partial = summary(payload(full + byteArrayOf(0x80.toByte(), 1, 1)))
        assertTrue("Partial update" in partial && "full payload" !in partial)
        val previous = archive("payload.bin" to payload(), meta to "pre-build=base".toByteArray())
        assertTrue("incremental" in previous.details.joinToString())
        assertFalse("full payload" in summary(payload(partition("system", 100))))
    }

    @Test fun rejectsMalformedManifestWithoutClaimingFullOrBootable() {
        for (p in listOf(full + full, partition("../bad"), byteArrayOf(106, 77, 1),
            ByteArray(12) { 0xff.toByte() }, byteArrayOf(0), byteArrayOf(106, 0))) {
            val result = summary(payload(p))
            assertTrue("unknown" in result && "full payload" !in result)
        }
        assertTrue("Incomplete" in summary(payload(full, 999999)))
        assertTrue("limit" in summary(payload(full, Long.MAX_VALUE)))
        assertFalse(archive("a/payload.bin" to payload(), "payload.bin" to payload()).recognised)
        assertFalse(archive("payload.bin" to ByteArray(24)).recognised)
    }

    @Test fun readsRawPayloadAndLeavesOtherFilesForTheStreamPreview() {
        onDisk { file ->
            file.writeBytes(payload())
            assertTrue("Partitions (5)" in file.preview()!!.details.joinToString())
            file.writeBytes(ByteArray(100))
            assertNull(file.preview())
        }
    }

    @Test fun metadataIsOptionalAndNoOriginVersionIsInferredFromAndroid() {
        val noMeta = archive("payload.bin" to payload())
        assertTrue("Device • Unknown" in noMeta.details)
        val stated = archive("payload.bin" to payload(),
            meta to (text + "post-originos-version=5\n".toByteArray()))
        assertTrue("OriginOS • 5" in stated.details)
        val malformed = archive("payload.bin" to payload(), "$meta.pb" to byteArrayOf(0))
        assertTrue(malformed.details.any { it.contains("Couldn’t read") })
        assertTrue("Partitions (5)" in malformed.details.joinToString())
    }

    @Test fun onlyTheManifestInsideTheReferencePassCanSupplyTargetHashes() = onDisk { file ->
        val body = payload()
        ZipOutputStream(file.outputStream()).use { zip ->
            // Start the payload header just before the 256 KiB buffer boundary.
            for ((name, bytes) in listOf("pad" to ByteArray(262056), "payload.bin" to body, meta to text)) {
                val entry = ZipEntry(name)
                entry.method = ZipEntry.STORED
                entry.size = bytes.size.toLong()
                entry.crc = CRC32().apply { update(bytes) }.value
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        val evidence = requireNotNull(file.preview()).evidence
        val proof = requireNotNull(evidence.manifestProof)
        val start = requireNotNull(evidence.payload).start
        assertTrue(start < 262144 && start + proof.length > 262144)
        assertEquals(body.size, proof.length)
        val sha = MessageDigest.getInstance("SHA-256")
        assertArrayEquals(sha.digest(body), proof.digest)
        val expected = sha.digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        file.inputStream().use { input ->
            fun check(value: ManifestProof) =
                Inventory.checkReference(input.channel, file.length(), expected, start, value) {}
            check(proof)
            val changed = ManifestProof(proof.length, sha.digest(body + 1.toByte()))
            assertThrows(LayoutError::class.java) { check(changed) }
            assertThrows(LayoutError::class.java) {
                Inventory.checkReference(input.channel, file.length(), "bad", start, proof) {}
            }
            assertEquals(0L, input.channel.position())
        }
    }

    // Sparse file, a few occupied disk blocks. The stored payload's CRC intentionally
    // does not describe the hole. This test inspects headers, never the payload body.
    @Test fun readsZip64WithMetadataBeyondEightGiB() = onDisk { file ->
        val second = 8525L * 1024 * 1024
        val name = "payload.bin".toByteArray()
        val metaName = meta.toByteArray()
        val length = second - 30 - name.size - 20
        val crc = CRC32().apply { update(text) }.value.toInt()
        fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
        val sizes = le(20).putShort(1).putShort(16).putLong(length).putLong(length).array()
        val location = le(12).putShort(1).putShort(8).putLong(second).array()
        RandomAccessFile(file, "rw").use { f ->
            fun member(index: Boolean, entry: ByteArray, check: Int, size: Int, offset: Int, extra: ByteArray) {
                val h = if (index) le(46).putInt(0x02014b50).putShort(45) else le(30).putInt(0x04034b50)
                h.putShort(45).putLong(0).putInt(check).putInt(size).putInt(size)
                    .putShort(entry.size.toShort()).putShort(extra.size.toShort())
                if (index) h.putShort(0).putLong(0).putInt(offset)
                f.write(h.array())
                f.write(entry)
                f.write(extra)
            }
            member(false, name, 0, -1, 0, sizes)
            f.write(payload())
            f.seek(second)
            member(false, metaName, crc, text.size, 0, byteArrayOf())
            f.write(text)
            val index = f.filePointer
            member(true, name, 0, -1, 0, sizes)
            member(true, metaName, crc, text.size, -1, location)
            val end = f.filePointer
            f.write(le(56).putInt(0x06064b50).putLong(44).putShort(45).putShort(45)
                .putLong(0).putLong(2).putLong(2).putLong(end - index).putLong(index).array())
            f.write(le(20).putInt(0x07064b50).putInt(0).putLong(end).putInt(1).array())
            f.write(le(22).putInt(0x06054b50).putInt(0).putShort(2).putShort(2)
                .putInt((end - index).toInt()).putInt(-1).putShort(0).array())
        }
        assertEquals(8525L, file.length() shr 20)
        val lines = requireNotNull(file.preview()).details.joinToString()
        assertTrue("Android 15 (API 35)" in lines && "Partitions (5)" in lines && "test001" in lines)
    }
}
