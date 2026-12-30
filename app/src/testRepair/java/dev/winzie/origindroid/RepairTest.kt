// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class RepairTest {
    private val size = 8939420189L
    private val hash = ByteArray(32) { it.toByte() }
    private val marker = Write(14, 7341375318L - 1024, 27634878L, hash, 196608, 8192, true, false)
    private fun evidence(build: String = VivoRepair.BUILD, op: Write? = marker): Inspection {
        val parts = List(38) { i ->
            ImagePlan().apply {
                name = if (i == 0) "vendor" else "p$i"
                repeat(if (i == 0) 96 else 1) { j ->
                    writes.add(Write(14, i * 100L + j, 1, this@RepairTest.hash, j.toLong(), 1, true, false))
                }
                if (i == 0 && op != null) writes.add(op)
            }
        }
        return Inspection("ZIP package", true, canVerify = true).apply {
            evidence.build = build
            evidence.layout = OtaLayout(1024, size - 4096, parts)
            evidence.payload = StoredPayload(128, size - 512, 123)
        }
    }
    private fun fixture() = RepairScan.select(size, evidence()).chunks.last()
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun hex(bytes: ByteArray) = sha(bytes).joinToString("") { "%02x".format(it) }

    @Test fun acceptsOnlyTheReportedPackageAndExactVendorRange() {
        val plan = fixture()
        assertEquals(7341375318L, plan.span.start)
        assertEquals(7369010195L, plan.span.end)
        assertArrayEquals(hash, plan.hash)
        assertEquals("https://sysuptxdl.vivo.com.cn/upgrade/oem/files/2025112122094088357ac0f321957cc8cb51ef5806ff68.zip", VivoRepair.URL_PATH)
        for (wrong in listOf(null, evidence("other"), evidence(op = null),
            evidence(op = Write(14, marker.offset + 1, marker.length, hash, 196608, 8192, true, false)),
            evidence(op = Write(14, marker.offset, marker.length + 1, hash, 196608, 8192, true, false)),
            evidence(op = Write(14, marker.offset, marker.length, null, 196608, 8192, true, false)),
            evidence(op = Write(14, marker.offset, marker.length, hash, 196608, 300, true, false)))) {
            assertThrows(RepairFailure::class.java) { RepairScan.select(size, wrong) }
        }
        assertThrows(RepairFailure::class.java) { RepairScan.select(size - 1, evidence()) }
    }

    @Test fun refusesFullResponsesRedirectsWrongRangeOrTransferredEncoding() {
        val span = fixture().span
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
                    val view = RepairedView(input.channel, part.channel, listOf(span))
                    copy.outputStream().use { VivoRepair.copy(view, it) {} }
                    assertEquals(0L, input.channel.position())
                    assertEquals(0L, part.channel.position())
                    assertThrows(CancellationException::class.java) {
                        VivoRepair.copy(view, ByteArrayOutputStream()) {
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
        val span = fixture().span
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
                    RepairedView(original.channel, replacement.channel, listOf(span)).use { VivoRepair.copy(it, sink) {} }
                }
            }
            assertEquals(size, sink.done)
        } finally { root.deleteRecursively() }
    }

    @Test fun checksAllChunksAndRejectsChangedInputsBeforeAnyNetworkAccess() {
        val input = ByteArray(950000) { (it * 33).toByte() }
        val expected = input.clone().apply { this[300]++; this[949900]++ }
        fun operation(offset: Int, length: Int) = Proposal(
            Span(offset.toLong(), length.toLong(), input.size.toLong()),
            sha(expected.copyOfRange(offset, offset + length)), "vendor", offset.toLong())
        val chunks = listOf(operation(200, 280000), operation(300000, 201000), operation(600000, 350000))
        val map = Catalog(StoredPayload(100, 949900, 10), chunks, 1)
        val source = File.createTempFile("od-scan", ".test")
        val parts = File.createTempFile("od-parts", ".test")
        try {
            source.writeBytes(input)
            parts.writeBytes(expected.copyOfRange(200, 280200) + expected.copyOfRange(600000, 950000))
            source.inputStream().use { f ->
                val offer = RepairScan.scan(f.channel, map) {}
                assertEquals(listOf(chunks.first().span, chunks.last().span), offer.spans)
                assertEquals(630000L, offer.bytes)
                assertTrue("630000 bytes" in offer.summary)
                RepairScan.confirm(f.channel, offer, map) {}
                val changed = Catalog(map.payload, chunks.drop(1), 1)
                assertThrows(RepairFailure::class.java) { RepairScan.confirm(f.channel, offer, changed) {} }
                parts.inputStream().use { p ->
                    RepairedView(f.channel, p.channel, offer.spans).use { view ->
                        val sink = ByteArrayOutputStream()
                        VivoRepair.copy(view, sink) {}
                        assertArrayEquals(expected, sink.toByteArray())
                        val crc = java.util.zip.CRC32().apply { update(expected, 100, 949900) }
                        val check = VivoRepair.archiveCheck(view, view.size(), map.payload.copy(crc = crc.value)) {}
                        assertTrue(check.crcMatches)
                        assertEquals(hex(expected), check.sha)
                        assertFalse(VivoRepair.archiveCheck(view, view.size(), map.payload) {}.crcMatches)
                        assertTrue(RepairScan.scan(view, map) {}.failed.isEmpty())
                    }
                }
                assertArrayEquals(input, source.readBytes())
                java.io.RandomAccessFile(source, "rw").use { it.seek(300); it.write(expected[300].toInt()) }
                assertThrows(RepairFailure::class.java) { RepairScan.confirm(f.channel, offer, map) {} }
            }
        } finally { source.delete(); parts.delete() }
    }

    @Test fun boundsTheCombinedDownloadAndDeduplicatesSharedRanges() {
        val payload = StoredPayload(0, size, 1)
        val a = Write(14, 0, 300, hash, 0, 1, true, false)
        fun index(b: Write) = RepairScan.index(OtaLayout(1024, 700, listOf(
            ImagePlan().apply { name = "a"; writes.add(a) }, ImagePlan().apply { name = "b"; writes.add(b) }
        )), payload, size)
        assertEquals(1, index(a).chunks.size)
        for (bad in listOf(Write(14, 55, 100, hash, 0, 1, true, false),
            Write(14, 0, 300, ByteArray(32), 0, 1, true, false),
            Write(14, 600, 101, hash, 0, 1, true, false)))
            assertThrows(RepairFailure::class.java) { index(bad) }
        fun batch(extra: Long): Offer {
            val n = 128 * VivoRepair.MIB
            val chunks = listOf(Proposal(Span(0, n, size), hash), Proposal(Span(n, n, size), hash)) +
                if (extra > 0) listOf(Proposal(Span(n * 2, extra, size), hash)) else emptyList()
            return Offer(Catalog(payload, chunks, 1), chunks.map { Mismatch(it, ByteArray(32)) })
        }
        batch(0).requireDownloadable()
        assertThrows(RepairFailure::class.java) { batch(1).requireDownloadable() }
    }

    @Test fun reportsFiveImageChecksEvenWhenWholeArchiveDiffersAndKeepsBothGates() {
        val checked = evidence().apply { evidence.verified = 5 }
        val mismatch = assertThrows(RepairFailure::class.java) {
            VivoRepair.validate(ArchiveCheck("wrong", true), checked)
        }
        assertTrue("Verified 5 of 5" in mismatch.detail && "differs from reference" in mismatch.detail)
        assertTrue("matches ZIP index" in mismatch.detail)
        VivoRepair.validate(ArchiveCheck(VivoRepair.REFERENCE, true), checked)
        assertThrows(RepairFailure::class.java) { VivoRepair.validate(ArchiveCheck(VivoRepair.REFERENCE, false), checked) }
        checked.evidence.verified = 4
        assertThrows(RepairFailure::class.java) { VivoRepair.validate(ArchiveCheck(VivoRepair.REFERENCE, true), checked) }
    }

    @Test fun combinedViewRestoresFiveImagesAndSeparatesOuterDamage() {
        fun num(n: Long): ByteArray = if (n < 128) byteArrayOf(n.toByte())
            else byteArrayOf((128L or (n and 127L)).toByte()) + num(n ushr 7)
        fun scalar(n: Int, v: Long) = num(n * 8L) + num(v)
        fun field(n: Int, b: ByteArray) = num(n * 8L + 2) + num(b.size.toLong()) + b
        val payload = ByteArrayOutputStream()
        val manifest = ByteArrayOutputStream()
        val names = listOf("system", "system_ext", "product", "vendor", "odm")
        for ((i, name) in names.withIndex()) {
            val raw = ByteArray(4096) { (it + i).toByte() }
            val frame = byteArrayOf(40, -75, 47, -3, 96, 0, 15, 1, -128, 0) + raw
            val op = scalar(1, 14) + scalar(2, payload.size().toLong()) + scalar(3, frame.size.toLong()) +
                field(6, scalar(1, 0) + scalar(2, 1)) + field(8, sha(frame))
            manifest.write(field(13, field(1, name.toByteArray()) +
                field(7, scalar(1, 4096) + field(2, sha(raw))) + field(8, op)))
            payload.write(frame)
        }
        val body = java.nio.ByteBuffer.allocate(24).put("CrAU".toByteArray()).putLong(2)
            .putLong(manifest.size().toLong()).putInt(0).array() + manifest.toByteArray() + payload.toByteArray()
        val dir = java.nio.file.Files.createTempDirectory("od-payload").toFile()
        try {
            val file = File(dir, "test.zip")
            java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
                zip.setComment("untouched")
                zip.putNextEntry(java.util.zip.ZipEntry("payload.bin").apply {
                    method = java.util.zip.ZipEntry.STORED
                    this.size = body.size.toLong()
                    crc = java.util.zip.CRC32().apply { update(body) }.value
                })
                zip.write(body)
                zip.closeEntry()
                zip.putNextEntry(java.util.zip.ZipEntry("META-INF/com/android/metadata"))
                zip.write("pre-device=PD2309\npost-sdk-level=35\npost-build=${VivoRepair.BUILD}\n".toByteArray())
                zip.closeEntry()
            }
            val good = file.readBytes()
            fun readMap() = file.inputStream().use {
                val e = requireNotNull(inspectSeekable(it.channel)).evidence
                RepairScan.index(requireNotNull(e.layout), requireNotNull(e.payload), it.channel.size())
            }
            val map = readMap()
            val spans = listOf(map.chunks[1].span, map.chunks[3].span)
            val parts = File(dir, "parts")
            parts.outputStream().use { out ->
                java.io.RandomAccessFile(file, "rw").use { bad ->
                    for (span in spans) {
                        out.write(good, span.start.toInt(), span.length.toInt())
                        bad.seek(span.start + 200)
                        bad.write(0)
                    }
                }
            }
            val damaged = file.readBytes()
            val parsed = readMap()
            file.inputStream().use { orig ->
                val offer = RepairScan.scan(orig.channel, parsed) {}
                assertEquals(spans, offer.spans)
                assertEquals(listOf("system_ext", "vendor"), offer.failed.map { it.chunk.partition })
                RepairScan.confirm(orig.channel, offer, readMap()) {}
                parts.inputStream().use { part ->
                    RepairedView(orig.channel, part.channel, offer.spans).use { view ->
                        val fixed = VivoRepair.archiveCheck(view, view.size(), map.payload) {}
                        assertTrue(fixed.crcMatches)
                        assertEquals(hex(good), fixed.sha)
                        val report = requireNotNull(inspectSeekable(view) {})
                        assertEquals(5, report.evidence.verified)
                        val bytes = ByteArrayOutputStream()
                        VivoRepair.copy(view, bytes) {}
                        assertArrayEquals(good, bytes.toByteArray())
                        assertArrayEquals(damaged, file.readBytes())
                        // Changing only a ZIP comment leaves every Android image intact.
                        java.io.RandomAccessFile(file, "rw").use { f -> f.seek(f.length() - 1); f.write(33) }
                        val changed = VivoRepair.archiveCheck(view, view.size(), map.payload) {}
                        assertTrue(changed.crcMatches)
                        assertNotEquals(fixed.sha, changed.sha)
                        val after = requireNotNull(inspectSeekable(view) {})
                        assertEquals(5, after.evidence.verified)
                        assertThrows(RepairFailure::class.java) { VivoRepair.validate(changed, after) }
                    }
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun extendedBudgetAppliesOnlyToTheReportedScan() {
        // First eight lengths and starts came from the 0.11 screen. All other
        // entries are generated to exercise the displayed total, not phone evidence.
        val first = listOf(27634878L, 25492144L, 24798413L, 28256325L,
            12340337L, 28286227L, 30913379L, 19649047L)
        val rest = 1076507804L - first.sum()
        fun reported(delta: Long = 0, parts: Int = 38, count: Int = 394,
                     different: Boolean = false, start: Long = 7341375318L): Offer {
            val lengths = first + List(43) { rest / 44 } + (rest / 44 + rest % 44 + delta)
            var next = start
            val failed = lengths.mapIndexed { i, len ->
                val span = Span(next, len, size)
                next += len
                val name = if (different && i == 7) "other" else if (i < 49) "vendor" else "test"
                Mismatch(Proposal(span, hash, name, 196608L + 8192L * i), ByteArray(32))
            }
            val other = List(count - failed.size) { Proposal(Span(it.toLong(), 1, size), hash) }
            return Offer(Catalog(StoredPayload(0, size, 1), other + failed.map { it.chunk }, parts), failed)
        }
        val quote = reported()
        quote.requireDownloadable()
        assertEquals(1076507804L, quote.bytes)
        assertEquals("1026.64 MiB", quote.amount)
        assertTrue("vendor · 49" in quote.summary && "test · 3" in quote.summary)
        for (wrong in listOf(reported(1), reported(-1), reported(parts = 37), reported(count = 395),
            reported(different = true), reported(start = 7341375319L), Offer(quote.catalog, quote.failed.dropLast(1))))
            assertThrows(RepairFailure::class.java) { wrong.requireDownloadable() }
    }

    @Test fun wifiPolicyRejectsMobileMixedVpnAndDisconnectedNetworks() {
        val choices = listOf(true, false)
        for (wifi in choices) for (cell in choices) for (vpn in choices) for (internet in choices)
            assertEquals(listOf(wifi, cell, vpn, internet) == listOf(true, false, false, true),
                allowedWifi(wifi, cell, vpn, internet))
    }

    @Test fun resumeQuotesOnlyMissingChunksAndDetectsChangesBeforeFetching() {
        val root = java.nio.file.Files.createTempDirectory("od-resume").toFile()
        val pristine = ByteArray(1000000) { (it * 9).toByte() }
        val spans = listOf(Span(25, 310009, 1000000), Span(400000, 100000, 1000000), Span(750000, 250000, 1000000))
        val damaged = pristine.clone().apply { for (s in spans) this[s.start.toInt()]++ }
        val original = File(root, "source").apply { writeBytes(damaged) }
        fun bytes(s: Span) = pristine.copyOfRange(s.start.toInt(), s.end.toInt() + 1)
        val proposals = spans.mapIndexed { i, s -> Proposal(s, sha(bytes(s)), "vendor", i.toLong()) }
        val catalog = Catalog(StoredPayload(0, 1000000, 1), proposals, 1)
        val received = mutableListOf<Long>()
        fun fetch(chunk: Proposal, out: java.io.OutputStream, update: (String) -> Unit) {
            received.add(chunk.block)
            VivoRepair.receive(chunk, bytes(chunk.span).inputStream(), out, update)
        }
        try {
            val offer = original.inputStream().use { RepairScan.scan(it.channel, catalog) {} }
            val storage = PatchStore(root)
            val full = storage.inspect(offer) {}
            assertEquals(660009L, full.remaining)
            assertThrows(CancellationException::class.java) {
                storage.fill(full, {}) { chunk, out, update ->
                    if (chunk.block == 1L) {
                        out.write(1)
                        throw CancellationException()
                    }
                    fetch(chunk, out, update)
                }
            }
            assertEquals(listOf(0L), received)
            assertEquals(310009L, storage.patch.length())
            assertEquals(2, requireNotNull(root.list()).size)
            // Recreate objects after simulated process loss, then re-quote.
            val resumed = PatchStore(root)
            val remaining = resumed.inspect(offer) {}
            assertEquals(350000L, remaining.remaining)
            assertEquals(listOf(1, 2), remaining.missing)
            assertTrue("350000 bytes" in remaining.summary)
            assertThrows(RepairFailure::class.java) {
                resumed.fill(remaining, {}) { c, out, _ -> out.write(ByteArray(c.span.length.toInt())) }
            }
            assertEquals(remaining, resumed.inspect(offer) {})
            resumed.fill(remaining, {}, ::fetch)
            assertEquals(listOf(0L, 1L, 2L), received)
            val offline = resumed.inspect(offer) {}
            assertEquals(0L, offline.remaining)
            resumed.fill(offline, {}) { _, _, _ -> fail("No request when complete") }
            assertArrayEquals(spans.fold(ByteArray(0)) { all, s -> all + bytes(s) }, resumed.patch.readBytes())
            // Damage saved progress after the quote. No surprise network use.
            java.io.RandomAccessFile(resumed.patch, "rw").use { it.seek(310019); it.write(1) }
            assertThrows(RepairFailure::class.java) { resumed.fill(offline, {}, ::fetch) }
            assertEquals(3, received.size)
            val repairCache = resumed.inspect(offer) {}
            assertEquals(listOf(1), repairCache.missing)
            resumed.fill(repairCache, {}, ::fetch)
            assertEquals(listOf(0L, 1L, 2L, 1L), received)
            original.inputStream().use { src ->
                resumed.patch.inputStream().use { patch ->
                    RepairedView(src.channel, patch.channel, offer.spans).use { view ->
                        val output = ByteArrayOutputStream()
                        VivoRepair.copy(view, output) {}
                        assertArrayEquals(pristine, output.toByteArray())
                    }
                }
            }
            resumed.clear()
            assertFalse(resumed.hasData())
            assertArrayEquals(damaged, original.readBytes())
        } finally { root.deleteRecursively() }
    }
}
