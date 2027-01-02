// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RuntimeTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun fixture(extra: String? = null, badHash: Boolean = false, abi: String = "arm64-v8a",
                        ext: Boolean = true, api: Int = 33): ByteArray {
        val bytes = ByteArrayOutputStream()
        val hashes = JSONObject()
        ZipOutputStream(bytes).use { zip ->
            fun write(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
            for (name in listOf("system.img", "vendor.img")) {
                val data = ByteArray(4096)
                if (ext) { data[1080] = 0x53; data[1081] = 0xef.toByte() }
                data[1400] = name.first().code.toByte()
                val digest = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
                hashes.put(name, if (badHash && name == "vendor.img") "a".repeat(64) else digest)
                write(name, data)
            }
            if (extra != null) write(extra, byteArrayOf(7))
            val meta = """{"kind":"waydroid","apiLevel":$api,"androidVersion":"13","supportedAbis":["$abi"],"has32BitSupport":false,"sha256":$hashes}"""
            write("manifest.json", meta.toByteArray())
        }
        return bytes.toByteArray()
    }

    @Test fun commitsOnceAndKeepsSource() {
        val store = Vrom(tmp.root)
        val original = tmp.newFile("source.vrom").apply { writeBytes(fixture()) }
        val bytes = original.readBytes()
        original.inputStream().use { store.install(it) {} }
        assertTrue(store.ready())
        assertEquals(3, store.guest.listFiles()!!.size)
        assertArrayEquals(bytes, original.readBytes())
        assertThrows(IllegalArgumentException::class.java) { store.install(bytes.inputStream()) {} }
        assertTrue(store.ready())
    }

    @Test fun invalidGuestsNeverBecomeRunnable() {
        val store = Vrom(tmp.root)
        for (bad in listOf(fixture("ramdisk.img"), fixture("../escape"), fixture(abi = "x86_64"),
            fixture(badHash = true), fixture(ext = false), fixture(api = 35), fixture().copyOf(100))) {
            assertThrows(Exception::class.java) { store.install(bad.inputStream()) {} }
            assertFalse(store.ready())
            for (path in listOf("guest13", "importing", "escape")) assertFalse(File(tmp.root, path).exists())
        }
    }

    @Test fun whenProvidedImportFullSizeBaseline() {
        val path = System.getenv("ORIGIN_TEST_VROM")
        assumeTrue(!path.isNullOrBlank())
        val source = File(requireNotNull(path))
        val store = Vrom(tmp.root)
        source.inputStream().use { store.install(it) {} }
        assertTrue(store.ready())
        assertEquals(1633239040L, File(store.guest, "system.img").length())
        assertEquals(235610112L, File(store.guest, "vendor.img").length())
    }

    @Test fun keepsEarliestAbortAcrossLogRotation() {
        val reports = File(tmp.root, "reports")
        val boot = BootReport(tmp.root, reports, "test host")
        fun guest(name: String, text: String) = File(tmp.root, "rootless/$name").apply {
            parentFile!!.mkdirs()
            writeText(text)
        }
        guest("rootfs/dev/kmsg", "<3>init: failed to set task profiles")
        assertTrue(boot.snapshot().contains("No explicit abort reason"))
        assertFalse(boot.sawAbort)
        guest("rootfs/dev/kmsg", "<6>init: Service 'zygote' (pid 9191) received signal 6\u0000onrestart")
        val stream = guest("run/origin.log", "F zygote64: Check failed: test-only\nDEBUG: Abort message: test abort")
        guest("data/tombstones/tombstone_01", "Cmdline: zygote64\nAbort message: test tombstone\n #00 pc 00 libart.so")
        val first = boot.snapshot()
        assertTrue(boot.sawAbort)
        assertTrue(first.contains("test tombstone"))
        stream.writeText("another line\n".repeat(12000))
        val after = boot.snapshot()
        assertTrue(after.contains("test-only"))
        assertTrue(after.contains("test abort"))
        assertEquals(after, File(reports, "OriginDroid-boot.txt").readText())
    }

    @Test fun recordsDescriptorErrorIndependentlyOfTheFirstLinkerFailure() {
        val boot = BootReport(tmp.root, tmp.newFolder("reports"), "test host")
        val run = File(tmp.root, "rootless/run").apply { mkdirs() }
        File(run, "origin.log").writeText("F linker: CANNOT LINK EXECUTABLE example\n" +
            "F DEBUG: Abort message: 'JNI FatalError called: (system_server) Unable to stat 17'")
        val trace = File(run, "origin-fd.log")
        trace.writeText("origin-fd pid=123 action=fstat fd=17 errno=9 getfd=-9 result=-9\n" +
            "origin-fd pid=123 action=fstat fd=17 errno=9 getfd=-9 result=-9 unexpected-private-data")
        val report = boot.snapshot()
        assertTrue(report.contains("could not inspect fd 17 before forking system_server"))
        assertTrue(report.contains("errno=9 getfd=-9"))
        assertFalse(report.contains("unexpected-private-data"))
        trace.writeText("origin-fd pid=124 action=scan fd=8 errno=0 getfd=1 result=96\n".repeat(90))
        assertTrue(boot.snapshot().contains("pid=123 action=fstat fd=17 errno=9"))
    }

    private fun hex(text: String) = text.toByteArray().joinToString("") { "%02x".format(it) }

    @Test fun sharesTheFailedFdAndSanitizedPathsAcrossRotation() {
        val run = File(tmp.root, "rootless/run").apply { mkdirs() }
        val boot = BootReport(tmp.root, tmp.newFolder("reports"), "test host")
        val trace = File(run, "origin-fd.log")
        val row = "origin-fd pid=123 action=fstat fd=4 errno=13 getfd=1 result=-13"
        val root = "/data/user/10/dev.winzie.origindroid.runtime/files/guest13/rootless/rootfs"
        val path = "/system/framework/example file.jar"
        val fdinfo = "pos:\t0\nflags:\t02000000\nmnt_id:\t85\nino:\t347\nunreviewed: private text\n"
        trace.writeText("$row source=dup3 creator=openat from=8 extra=0 match=1 missed=0" +
            " requestHex=${hex(path)} routeHex=${hex(root + path)} openedHex=${hex(root + path)}" +
            " newField=${hex("private".repeat(150))} linkHex=${hex(root + path)}" +
            " guestHex=${hex(path)} infoHex=${hex(fdinfo)} secret=anything\n")
        val report = boot.snapshot()
        assertTrue(report.contains("$row source=dup3 creator=openat from=8"))
        assertTrue(report.contains("link=\"/data/user/[user]/dev.winzie.origindroid.runtime/files/guest13/rootless/rootfs$path\""))
        assertTrue(report.contains("guest=\"$path\""))
        assertTrue(report.contains("fdinfo=[pos=0 flags=02000000 mnt_id=85 ino=347]"))
        assertFalse(report.contains("secret=anything") || report.contains("private text") || report.contains("newField"))
        trace.writeText("origin-fd pid=456 action=scan fd=6 errno=0 getfd=1 result=48\n".repeat(100))
        assertTrue(boot.snapshot().contains("creator=openat"))
    }

    @Test fun omitsUntrustedFieldsAndKeepsProcDenials() {
        val row = "origin-fd pid=12 action=fstatat fd=4 errno=13 getfd=1 result=-13"
        val result = descriptorEvent("$row source=scm_rights from=7 link_rc=-13 info_rc=-13" +
            " requestHex=${hex("/storage/emulated/0/Download/personal.txt")}" +
            " routeHex=${hex("/data/user/12/other.app/private.db")}" +
            " openedHex=${hex("/system/a@example.com/file?token=hidden")}" +
            " linkHex=xx guestHex=00ff01 infoHex=${hex("flags: 12\nemail: test@example.com")}" +
            " creator=privateName extra=bad data=hidden")!!
        assertTrue(result.contains("$row source=scm_rights from=7 link_rc=-13 info_rc=-13"))
        assertTrue(result.contains("/system/[redacted]/file") && result.contains("fdinfo=[flags=12]"))
        for (leak in listOf("personal.txt", "private.db", "other.app", "hidden", "example.com",
                            "privateName", "extra=bad", "linkHex", "\n")) assertFalse(result.contains(leak))
        assertNull(descriptorEvent("unrelated $row"))
        assertNull(descriptorEvent("${row}malformed"))
    }

    @Test fun distinguishesOptionalTracingFromServerStartupAndKeepsEvidence() {
        val run = File(tmp.root, "rootless/run").apply { mkdirs() }
        val boot = BootReport(tmp.root, tmp.newFolder("reports"), "test host")
        val trace = File(run, "origin-fd.log")
        val primary = "origin-trace pid=123 action=unavailable path=/sys/kernel/tracing/trace_marker result=-2"
        val fallback = primary.replace("/kernel/", "/kernel/debug/")
        trace.writeText("$primary\n$fallback\n$primary private-data\n")
        val first = boot.snapshot()
        assertTrue(first.contains(primary) && first.contains(fallback))
        assertFalse(first.contains("private-data") || first.contains("Guest system_server messages"))
        assertFalse(boot.sawAbort)
        assertNull(descriptorEvent(primary.replace("trace_marker", "trace_marker_raw")))
        val events = File(run, "origin.log")
        val fork = "I Zygote  : System server process 234 has been created"
        val entry = "I SystemServer: Entered the Android system server!"
        events.writeText("$fork\n$entry\n" + "I SystemServer: other service\n".repeat(80))
        boot.snapshot()
        trace.delete()
        events.delete()
        val next = boot.snapshot()
        assertTrue(next.contains(primary) && next.contains(fallback))
        assertTrue(next.contains(fork) && next.contains(entry))
        assertFalse(boot.sawAbort)
    }

    @Test fun crashBufferSurvivesUnrelatedServiceNoise() {
        val boot = BootReport(tmp.root, tmp.newFolder("reports"), "test host")
        val logs = File(tmp.root, "rootless/logs").apply { mkdirs() }
        File(logs, "init.log").writeText((1..20).joinToString("\n") { "Check failed: unrelated service $it" })
        boot.snapshot()
        val crash = File(logs, "crash.log").apply {
            writeText("F libc: Fatal signal 6 (SIGABRT) in tid 9 (zygote64)\nF DEBUG: Abort message: distinct failure")
        }
        assertTrue(boot.snapshot().contains("Zygote received SIGABRT"))
        crash.delete()
        assertTrue(boot.snapshot().contains("distinct failure"))
    }

    @Test fun excludesOldSymlinkedAndIdentifyingData() {
        val reports = File(tmp.root, "reports")
        val boot = BootReport(tmp.root, reports, "test host")
        val run = File(tmp.root, "rootless/run").apply { mkdirs() }
        File(run, "origin.log.1").apply {
            writeText("Abort message: stale")
            setLastModified(1000)
        }
        val other = tmp.newFile("other").apply { writeText("Abort message: unrelated") }
        java.nio.file.Files.createSymbolicLink(File(run, "origin.log").toPath(), other.toPath())
        boot.event("test@example.org 192.168.1.120 /data/user/0/private/path authorization bearer abc123")
        val log = boot.snapshot()
        for (id in listOf("stale", "unrelated", "example.org", "192.168", "private/path", "abc123")) {
            assertFalse(id, log.contains(id))
        }
    }

    @Test fun normalizesMultipleTouchPointsAndRejectsInvalidInput() {
        val points = listOf(Point(3, -0.2f, 1.1f), Point(8, 0.5f, 0.7f))
        assertEquals("touch 5 1 2 3 0.0 1.0 8 0.5 0.7", touchLine(5, 1, points))
        assertNull(touchLine(1, 3, points))
        assertNull(touchLine(2, 0, listOf(Point(1, Float.NaN, 0f))))
        assertNull(touchLine(0, 0, emptyList()))
    }
}
