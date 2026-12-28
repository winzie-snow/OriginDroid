package dev.winzie.origindroid

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FirmwareInspectorTest {
    private val payloadHeader = ByteBuffer.allocate(24).put("CrAU".toByteArray())
        .putLong(2).putLong(128).putInt(0).array()
    private val metadata = "META-INF/com/android/metadata"

    private fun archive(vararg entries: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    @Test fun recognisesVersionedHeaderOnly() {
        assertTrue(inspectStream(payloadHeader.inputStream()).recognised)
        assertFalse(inspectStream(payloadHeader.copyOf(4).inputStream()).recognised)
        assertFalse(inspectStream(ByteArray(0).inputStream()).recognised)
    }

    @Test fun nestedOtaRecognisedAndMetadataFiltered() {
        val zip = archive(
            "rom/$metadata" to "post-sdk-level=35\npre-device=sample\nextra=ignore-me".toByteArray(),
            "rom/payload.bin" to payloadHeader
        )
        val report = inspectStream(zip.inputStream())
        assertTrue(report.recognised)
        assertTrue(report.details.any { it.contains("Android 15") })
        assertTrue(report.details.any { it.contains("sample") })
        assertFalse(report.details.any { it.contains("ignore-me") })
    }

    @Test fun unrelatedFilesAreNotFirmware() {
        val zip = archive("payload.bin" to byteArrayOf(42), "system.img" to "no".toByteArray())
        assertFalse(inspectStream(zip.inputStream()).recognised)
    }

    @Test fun warnsOnIncrementalOrWrongSdk() {
        val zip = archive(metadata to "post-sdk-level=36\npre-build-incremental=42".toByteArray(),
            "payload.bin" to payloadHeader)
        val details = inspectStream(zip.inputStream()).details
        assertTrue(details.any { it.contains("API 36") })
        assertTrue(details.any { it.contains("previous build") })
    }

    @Test fun skipsNoMoreThanThePreviewBudget() {
        val zip = archive("prefix" to ByteArray(3 * 1024 * 1024), "payload.bin" to payloadHeader)
        val result = inspectStream(zip.inputStream())
        assertFalse(result.recognised)
        assertTrue(result.details.any { it.contains("limit") })
    }

    @Test fun stopsAtPayloadWithoutReadingWholeFile() {
        val data = ByteArray(1024 * 1024).also { java.util.Random(1).nextBytes(it) }
        val zip = archive("payload.bin" to payloadHeader + data).inputStream()
        assertTrue(inspectStream(zip).recognised)
        assertTrue(zip.available() > 900000)
    }

    @Test fun detectsFilesystemMagicAtExpectedOffset() {
        val image = ByteArray(1100)
        image[1080] = 0x53
        image[1081] = 0xef.toByte()
        assertTrue(inspectStream(image.inputStream()).recognised)
        assertTrue(inspectStream(archive("system.img" to image).inputStream()).recognised)
    }
}
