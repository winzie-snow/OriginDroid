// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class RepairTest {
    private val size = 8525L * VivoRepair.MIB + 900
    private val hash = ByteArray(32) { it.toByte() }
    private val marker = VendorMismatch(7341375318L, 27634878L, 33554432L, hash)
    private fun evidence(build: String = VivoRepair.BUILD, op: VendorMismatch? = marker) =
        Inspection("ZIP package", true, canVerify = true).apply {
            evidence.build = build
            evidence.vendorMismatch = op
        }
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun hex(bytes: ByteArray) = sha(bytes).joinToString("") { "%02x".format(it) }

    @Test fun acceptsOnlyTheReportedPackageAndExactVendorRange() {
        val plan = VivoRepair.select(size, evidence())
        assertEquals(7341375318L, plan.span.start)
        assertEquals(7369010195L, plan.span.end)
        assertArrayEquals(hash, plan.hash)
        assertEquals("https://sysuptxdl.vivo.com.cn/upgrade/oem/files/2025112122094088357ac0f321957cc8cb51ef5806ff68.zip", VivoRepair.URL_PATH)
        for (wrong in listOf(null, evidence("other"), evidence(op = null),
            evidence(op = VendorMismatch(marker.offset + 1, marker.length, marker.decoded, hash)),
            evidence(op = VendorMismatch(marker.offset, marker.length + 1, marker.decoded, hash)),
            evidence(op = VendorMismatch(marker.offset, marker.length, marker.decoded, ByteArray(0))),
            evidence().apply { evidence.vendorMatched = true })) {
            assertThrows(RepairFailure::class.java) { VivoRepair.select(size, wrong) }
        }
        assertThrows(RepairFailure::class.java) { VivoRepair.select(8000, evidence()) }
    }

    @Test fun refusesFullResponsesRedirectsWrongRangeOrTransferredEncoding() {
        val span = VivoRepair.select(size, evidence()).span
        val correct = "bytes 7341375318-7369010195/$size"
        VivoRepair.checkResponse(span, 206, correct, 27634878, null)
        VivoRepair.checkResponse(span, 206, correct, -1L, "identity")
        for (code in listOf(200, 301, 302, 307, 403, 416, 500))
            assertThrows(RepairFailure::class.java) { VivoRepair.checkResponse(span, code, correct, span.length, null) }
        for (wrong in listOf(null, "bytes 0-27634877/$size", correct + "0", "bytes 7341375318-7369010195/*"))
            assertThrows(RepairFailure::class.java) { VivoRepair.checkResponse(span, 206, wrong, span.length, null) }
        assertThrows(RepairFailure::class.java) { VivoRepair.checkResponse(span, 206, correct, span.length, "gzip") }
        assertThrows(RepairFailure::class.java) { VivoRepair.checkResponse(span, 206, correct, span.length + 1, null) }
    }

    @Test fun exactLengthAndDigestAreBothRequired() {
        val good = ByteArray(850003) { (it * 5).toByte() }
        val plan = Proposal(Span(500, good.size.toLong(), 920000), sha(good))
        val out = ByteArrayOutputStream()
        VivoRepair.receive(plan, good.inputStream(), out) {}
        assertArrayEquals(good, out.toByteArray())
        for (bad in listOf(good.copyOf(good.size - 1), good + 1.toByte(), good.clone().apply { this[7133]++ }))
            assertThrows(RepairFailure::class.java) { VivoRepair.receive(plan, bad.inputStream(), ByteArrayOutputStream()) {} }
        assertThrows(CancellationException::class.java) {
            VivoRepair.receive(plan, good.inputStream(), ByteArrayOutputStream()) { throw CancellationException() }
        }
    }

    @Test fun changesOnlyTheSelectedRangeAndVerifiesTheSavedBytes() {
        val old = ByteArray(1105000) { (it * 13).toByte() }
        val replacement = ByteArray(292331) { (it * 3).toByte() }
        val expected = old.clone().also { replacement.copyInto(it, 517343) }
        val span = Span(517343, replacement.size.toLong(), old.size.toLong())
        val folder = java.nio.file.Files.createTempDirectory("od-copy").toFile()
        try {
            val source = File(folder, "original").apply { writeBytes(old) }
            val chunk = File(folder, "range").apply { writeBytes(replacement) }
            val copy = File(folder, "new")
            source.inputStream().use { input ->
                chunk.inputStream().use { part ->
                    copy.outputStream().use { VivoRepair.copy(span, input.channel, part.channel, it) {} }
                    assertEquals(0L, input.channel.position())
                    assertEquals(0L, part.channel.position())
                    assertThrows(CancellationException::class.java) {
                        VivoRepair.copy(span, input.channel, part.channel, ByteArrayOutputStream()) {
                            throw CancellationException()
                        }
                    }
                }
            }
            assertArrayEquals(expected, copy.readBytes())
            assertArrayEquals(old, source.readBytes())
            copy.inputStream().use { VivoRepair.checkZip(it.channel, span.total, hex(expected)) {} }
            copy.writeBytes(expected.clone().apply { this[7]++ })
            assertThrows(RepairFailure::class.java) {
                copy.inputStream().use { VivoRepair.checkZip(it.channel, span.total, hex(expected)) {} }
            }
        } finally { folder.deleteRecursively() }
    }

    @Test fun streamsExactRangeSizeInASynthetic8525MiBZipWithoutLargeAllocations() {
        val span = VivoRepair.select(size, evidence()).span
        val root = java.nio.file.Files.createTempDirectory("od-full").toFile()
        try {
            val source = File(root, "full")
            val part = File(root, "part")
            java.io.RandomAccessFile(source, "rw").use {
                it.setLength(size)
                it.seek(span.start - 1)
                it.write(7)
                it.write(77)
                it.seek(span.end + 1)
                it.write(9)
            }
            java.io.RandomAccessFile(part, "rw").use {
                it.setLength(span.length)
                it.write(5)
                it.seek(span.length - 1)
                it.write(6)
            }
            val sink = object : java.io.OutputStream() {
                var done = 0L
                override fun write(b: Int) { error("unbuffered") }
                override fun write(b: ByteArray, offset: Int, length: Int) {
                    require(length <= 262144)
                    for ((at, value) in markers) if (at in done until done + length)
                        assertEquals(value, b[offset + (at - done).toInt()].toInt())
                    done += length
                }
                val markers = mapOf(span.start - 1 to 7, span.start to 5, span.end to 6, span.end + 1 to 9)
            }
            source.inputStream().use { original ->
                part.inputStream().use { replacement ->
                    VivoRepair.copy(span, original.channel, replacement.channel, sink) {}
                }
            }
            assertEquals(size, sink.done)
        } finally { root.deleteRecursively() }
    }
}
