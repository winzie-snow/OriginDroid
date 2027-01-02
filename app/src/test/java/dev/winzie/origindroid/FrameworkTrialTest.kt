// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FrameworkTrialTest {
    @get:Rule val folder = TemporaryFolder()
    private val nonce = "0123456789abcdef0123456789abcdef"
    private val jars = ArtTrial.jars.take(5) + FRAMEWORK +
        "/system_ext/framework/fixture.jar" + ArtTrial.jars.drop(5).reversed()

    private fun jar(path: String, type: Int = 1, min: String = "", max: String = ""): ByteArray {
        fun str(tag: Int, s: String) = byteArrayOf(tag.toByte(), s.length.toByte()) + s.toByteArray()
        val b = str(10, path) + byteArrayOf(16, type.toByte()) + str(26, min) + str(34, max)
        return byteArrayOf(10, b.size.toByte()) + b
    }

    @Test fun filterApi35InFragmentOrderAndRejectMalformedInput() {
        val data = jar(FRAMEWORK, min = "VanillaIceCream") + jar("/system/framework/skip.jar", 3) +
            jar("/system/framework/old.jar", max = "34") + jar("/system/framework/future.jar", min = "36") +
            jar("/system_ext/framework/fixture.jar", max = "35")
        assertEquals(jars.subList(5, 7), FrameworkTrial.parse(data))
        for (bad in listOf(jar("/system/framework/../test.jar"), jar("/data/secret.jar"),
            jar("/apex/com.unknown/javalib/core.jar"), jar("/system/framework/a.jar:/data/b.jar"),
            jar(FRAMEWORK, min = "unknown"), jar(FRAMEWORK, 0), data.copyOf(data.size - 1))) {
            assertThrows(LayoutError::class.java) { FrameworkTrial.parse(bad) }
        }
    }

    @Test fun orderedBootFragmentsMustBeUniqueAndComplete() {
        val parts = mapOf("com.android.i18n" to jars.takeLast(1),
            "system" to jars.subList(5, 7), "com.android.art" to jars.take(5),
            "com.android.conscrypt" to listOf(jars[7]))
        assertEquals(jars, FrameworkTrial.ordered(parts))
        assertThrows(LayoutError::class.java) { FrameworkTrial.ordered(parts - "system") }
        assertThrows(LayoutError::class.java) { FrameworkTrial.ordered(parts + ("system" to listOf(FRAMEWORK, FRAMEWORK))) }
        assertThrows(LayoutError::class.java) { FrameworkTrial.ordered(parts - "com.android.conscrypt") }
    }

    @Test fun realToolCommandHasOnlyThePrivateDriverAndNeverStartsZygote() {
        val root = TrialRoot(folder.newFolder(), "", null)
        val session = folder.newFolder()
        val tool = folder.newFile()
        val pre = FrameworkTrial.command(tool, root)
        assertEquals(listOf(LINKER, "--list", APP_PROCESS), pre.command().takeLast(3))
        assertFalse(pre.command().any { "binderfs" in it })
        val run = FrameworkTrial.command(tool, root, session, jars, nonce)
        assertEquals(root.root, run.directory())
        val args = run.command()
        assertEquals(APP_PROCESS, args[args.indexOf("--") + 1])
        assertEquals(listOf("-cp", PROBE_PATH, "/system/bin", "OriginFramework", nonce), args.takeLast(5))
        assertTrue(File(session, "binderfs").absolutePath + ":/dev/binderfs" in args)
        assertTrue(File(root.root, "$APP_CONFIG/cmdline").absolutePath + ":/proc/self/cmdline:ro" in args)
        assertFalse(pre.command().any { "cmdline" in it })
        assertFalse(FrameworkTrial.lookupCommand(tool, root, GuestLookup.GRAPHICS).command().any { "cmdline" in it })
        assertTrue("--owners" in args && "--host-user" in args)
        assertFalse(args.any { it in setOf("--service-trial", "--init", "--zygote", "--start-system-server",
            "--application", "su", "/dev/binder") || it.startsWith("/proc:") || it.startsWith("/sys:") })
        assertEquals(jars.joinToString(":"), run.environment()["BOOTCLASSPATH"])
        assertFalse(run.environment().keys.any { it.startsWith("LD_") })
        assertThrows(LayoutError::class.java) { FrameworkTrial.command(tool, root, session, jars + "/data/a.jar", nonce) }
        assertThrows(IllegalArgumentException::class.java) { FrameworkTrial.command(tool, root, session, jars, "bad") }
        assertThrows(IllegalArgumentException::class.java) { FrameworkTrial.command(tool, root, checkPreload = true) }
        val eager = BinderTrial(root, tool.parentFile!!, folder.newFolder(), mutableListOf(), preload = true) {}
        val client = eager.command(BinderStep.FRAMEWORK, session, nonce, jars = jars)
        assertEquals(args.drop(1) + "--check-preload", client.command().drop(1))
        assertFalse("--check-preload" in eager.command(BinderStep.ZYGOTE, session, jars = jars).command())
    }

    @Test fun toolFontFindingsAreOptionalAndCannotSupplyTheBinderReply() {
        val prefix = "OD24_ENTER\nOD24_MAPPINGS\nOD24_TRACE\nOD24_FRAMEWORK\nOD24_PARCEL\n"
        val ok = "OD24_OK ${nonce.reversed()} android.os.IServiceManager\n"
        val probes = "OD37_ICU OK\nOD37_TYPEFACE OK\n"
        fun checked(markers: String, enabled: Boolean = true): String {
            val lines = mutableListOf<String>()
            FrameworkTrial.verify(nonce, TrialResult(0, prefix + markers + ok), lines, enabled)
            return lines.last()
        }
        assertTrue(checked(probes).contains("ICU en-US → Latn · Typeface initialized"))
        assertTrue(checked(probes, false).startsWith("Framework test passed"))
        assertTrue(checked("OD37_ICU RESOURCE\nOD37_TYPEFACE CLASS\n")
            .contains("ICU missing resource · Typeface missing class"))
        assertTrue(checked("OD37_ICU OK\nOD37_TYPEFACE EMPTY_NUMBER\n").endsWith("Typeface empty numeric input"))
        assertTrue(checked("OD37_ICU OK\nOD37_TYPEFACE NUMBER\n").endsWith("Typeface invalid numeric input"))
        for (bad in listOf("", probes + probes, "OD37_TYPEFACE OK\nOD37_ICU OK\n",
            probes.replace("ICU OK", "ICU /data/PRIVATE"), probes.replace("TYPEFACE OK", "TYPEFACE SCRIPT")))
            assertEquals("Font check · guest tool results unconfirmed", checked(bad))
        assertThrows(LayoutError::class.java) {
            FrameworkTrial.verify(nonce, TrialResult(0, prefix + probes), mutableListOf(), true)
        }
        for (stale in listOf(probes + prefix + ok, prefix + ok + probes)) {
            val report = mutableListOf<String>()
            FrameworkTrial.verify(nonce, TrialResult(0, stale), report, true)
            assertEquals("Font check · guest tool results unconfirmed", report.last())
        }
    }

    @Test fun toolHeapObservationShowsTheEffectiveLimitAndRejectsMalformedOrDuplicateSamples() {
        val prefix = "OD24_ENTER\nOD24_MAPPINGS\nOD24_TRACE\nOD24_FRAMEWORK\nOD24_PARCEL\n"
        val ok = "OD37_ICU OK\nOD37_TYPEFACE OK\nOD24_OK ${nonce.reversed()} android.os.IServiceManager\n"
        fun check(body: String): String {
            val report = mutableListOf<String>()
            FrameworkTrial.verify(nonce, TrialResult(0, prefix + body + ok), report, true)
            assertTrue(report.last().contains("Typeface initialized"))
            return report.single { it.contains("Java heap limit") }
        }
        val actual = "OD39_HEAP_MAX 268435456\n"
        assertTrue(check(actual).endsWith(" · 256 MiB"))
        assertTrue(check("OD39_HEAP_MAX 16777216\n").endsWith(" · 16 MiB · requested 256 MiB"))
        for (bad in listOf("", actual + actual, "OD39_HEAP_MAX 0\n", "OD39_HEAP_MAX /data/PRIVATE\n",
            "OD39_HEAP_MAX 99999999999999999999\n", "OD39_HEAP_MAX 16777215\n")) {
            val result = check(bad)
            assertTrue(result.endsWith("unconfirmed"))
            assertFalse("PRIVATE" in result)
        }
        assertThrows(LayoutError::class.java) {
            FrameworkTrial.verify(nonce, TrialResult(0, prefix + actual), mutableListOf(), true)
        }
    }

    @Test fun preloadToolObservationsAreBoundedAndIndependentOfFrameworkProof() {
        val prefix = "OD24_ENTER\nOD24_MAPPINGS\nOD24_TRACE\nOD24_FRAMEWORK\nOD24_PARCEL\n"
        val ok = "OD24_OK ${nonce.reversed()} android.os.IServiceManager\n"
        val files = "OD40_FONT_XML 59677 59677\n"
        val media = "OD40_CLASSES OK OK OK\n"
        fun check(text: String, enabled: Boolean = true): List<String> {
            val report = mutableListOf<String>()
            FrameworkTrial.verify(nonce, TrialResult(0, text), report, enabled)
            return report
        }
        val good = prefix + files + "OD37_ICU OK\nOD37_TYPEFACE OK\n" + media + ok
        val lines = check(good)
        assertTrue("Font files · guest tool · fonts.xml 59677 bytes · font_fallback.xml 59677 bytes" in lines)
        assertTrue("Media classes · guest tool · SoundPool initialized · AudioEffect initialized · RtpStream initialized" in lines)
        assertTrue(check(good, false).last().startsWith("Framework test passed"))
        val errors = check(prefix + "OD40_FONT_XML IO LIMIT\nOD40_CLASSES NATIVE OK CLASS\n" + ok)
        assertTrue(errors.any { "fonts.xml I/O error · font_fallback.xml over 1 MiB" in it })
        assertTrue(errors.any { "SoundPool native link error · AudioEffect initialized · RtpStream missing class" in it })
        for (bad in listOf(prefix + files + ok, prefix + media + files + ok, files + prefix + media + ok,
            prefix + files + ok + media, prefix + files + media + media + ok,
            good.replace("59677", "1048577"), good.replace("59677", "-1"),
            good.replace("OK OK OK", "OK /data/PRIVATE OK"), good.replace("OK OK OK", "OK OK OK OK"))) {
            val report = check(bad)
            assertTrue("Preload · guest file and class checks unconfirmed" in report)
            assertFalse(report.any { "PRIVATE" in it || "Media classes" in it || "Font files" in it })
        }
        assertThrows(LayoutError::class.java) { check(prefix + files + media) }
    }

    @Test fun platformLookupsRequireTheMatchingJniEntryPointAndNoOtherMarkers() {
        val guest = TrialRoot(folder.newFolder(), "", null)
        fun check(lookup: GuestLookup, mode: String, library: String, marker: String) {
            val cmd = FrameworkTrial.lookupCommand(folder.newFile(), guest, lookup)
            assertEquals(listOf("--", BINDER_PROBE, mode), cmd.command().takeLast(3))
            assertFalse(cmd.command().any { "binderfs" in it || "cmdline" in it })
            assertFalse(cmd.environment().keys.any { it.startsWith("LD_") })
            val ok = "$marker JNI /system/lib64/$library\n"
            val wrong = if (lookup == GuestLookup.RTP) "OD40_EFFECT" else "OD40_RTP"
            assertTrue("JNI_OnLoad confirmed" in FrameworkTrial.verifyPlatformJni(lookup, TrialResult(0, ok)))
            for (bad in listOf(TrialResult(0, "", ok), TrialResult(0, ok + ok), TrialResult(0, ok + "OD34_VIVO"),
                TrialResult(0, ok.replace("JNI", "OPEN")), TrialResult(0, ok.replace("/system/", "/system_ext/")),
                TrialResult(0, ok.replace(library, "other.so")), TrialResult(0, ok.replace(marker, wrong)),
                TrialResult(0, ok, "using default configuration instead"),
                TrialResult(51, ok), TrialResult(52, ok), TrialResult(53, ok))) {
                assertThrows(LayoutError::class.java) { FrameworkTrial.verifyPlatformJni(lookup, bad) }
            }
            assertThrows(LayoutError::class.java) { ZygoteTrial.verify(TrialResult(0, ok), true) }
        }
        check(GuestLookup.MEDIA, "check-media-jni", "libmedia_jni.so", "OD39_MEDIA")
        check(GuestLookup.SOUNDPOOL, "check-soundpool", "libsoundpool.so", "OD40_SOUNDPOOL")
        check(GuestLookup.EFFECT, "check-audioeffect-jni", "libaudioeffect_jni.so", "OD40_EFFECT")
        check(GuestLookup.RTP, "check-rtp-jni", "librtp_jni.so", "OD40_RTP")
    }

    @Test fun listingRequiresRealRuntimeAndExactLinkerPaths() {
        val rows = "libbinder.so => /system/lib64/libbinder.so\n" +
            "libandroid_runtime.so => /system/lib64/libandroid_runtime.so\nlibc.so => $BIONIC/libc.so\n"
        FrameworkTrial.verifyListing(TrialResult(0, rows))
        for (bad in listOf(TrialResult(1, rows), TrialResult(0, rows + rows),
            TrialResult(0, rows.replace(BIONIC, "/vendor/lib64")), TrialResult(0, rows.substringAfter('\n')),
            TrialResult(0, rows, "using default configuration instead"))) {
            assertThrows(LayoutError::class.java) { FrameworkTrial.verifyListing(bad) }
        }
    }

    @Test fun isolatedGraphicsLookupNeedsItsOwnCleanResultAndNoBinderOrJava() {
        val guest = TrialRoot(folder.newFolder(), "", null)
        val tool = folder.newFile()
        val probe = FrameworkTrial.lookupCommand(tool, guest, GuestLookup.GRAPHICS)
        assertEquals(FrameworkTrial.command(tool, guest).command().dropLast(3) +
            listOf(BINDER_PROBE, "check-graphics"), probe.command())
        assertFalse(probe.command().any { "binderfs" in it || it == APP_PROCESS })
        assertFalse(probe.environment().keys.any { it.startsWith("LD_") || it == "BOOTCLASSPATH" })
        val ok = "OD28_GRAPHICS\n"
        FrameworkTrial.verifyGraphics(TrialResult(0, ok))
        for (bad in listOf(TrialResult(0, "", ok), TrialResult(0, ok + ok), TrialResult(0, "OD24_ENTER"),
            TrialResult(134, ok), TrialResult(0, ok, "using default configuration instead"))) {
            assertThrows(LayoutError::class.java) { FrameworkTrial.verifyGraphics(bad) }
        }
        for ((code, label) in listOf(40 to "libandroid.so", 41 to "AHardwareBuffer_fromHardwareBuffer",
            42 to "AHardwareBuffer_toHardwareBuffer", 43 to "ANativeWindow_fromSurface")) {
            val error = assertThrows(LayoutError::class.java) {
                FrameworkTrial.verifyGraphics(TrialResult(code, "", "/data/user/PRIVATE/file"))
            }
            assertTrue(label in error.message.orEmpty())
            assertFalse("PRIVATE" in error.message.orEmpty())
        }
        assertThrows(LayoutError::class.java) { FrameworkTrial.verify(nonce, TrialResult(0, ok), mutableListOf()) }
    }

    @Test fun requiresRealJavaStagesFreshParcelAndManagerReply() {
        val ok = "OD24_ENTER\nOD24_MAPPINGS\nOD24_TRACE\nOD24_FRAMEWORK\nOD24_PARCEL\n" +
            "OD24_OK ${nonce.reversed()} android.os.IServiceManager\n"
        val report = mutableListOf<String>()
        FrameworkTrial.verify(nonce, TrialResult(0, ok), report)
        assertTrue(report.last().startsWith("Framework test passed"))
        assertTrue(report.any { "libandroid.so" in it } && report.any { "Trace.isEnabled()" in it })
        assertFalse(report.any { nonce in it || nonce.reversed() in it })
        for (bad in listOf(TrialResult(134, ok), TrialResult(0, "", ok), TrialResult(0, ok + ok),
            TrialResult(0, ok.replace("OD24_MAPPINGS\n", "")), TrialResult(0, ok.replace("OD24_TRACE\n", "")),
            TrialResult(0, ok.replace("OD24_MAPPINGS\nOD24_TRACE", "OD24_TRACE\nOD24_MAPPINGS")),
            TrialResult(0, ok.replace("IServiceManager", "IFoo")), TrialResult(0, ok.replace(nonce.reversed(), nonce)),
            TrialResult(0, ok.replace("OD24_PARCEL\n", "")), TrialResult(0, ok, "using default configuration instead"))) {
            val failed = mutableListOf<String>()
            assertThrows(LayoutError::class.java) { FrameworkTrial.verify(nonce, bad, failed) }
            assertFalse(failed.any { "passed" in it })
        }
        val partial = mutableListOf<String>()
        val stop = assertThrows(LayoutError::class.java) {
            FrameworkTrial.verify(nonce, TrialResult(134, ok.substringBefore("OD24_TRACE")), partial)
        }
        assertTrue("Trace.isEnabled()" in stop.message.orEmpty())
        assertTrue("libandroid.so" in partial.last())
        assertTrue("no main entry" in FrameworkTrial.interrupted(nonce, "OD24_TRACE\n"))
        val interrupted = FrameworkTrial.interrupted(nonce, ok.substringBefore("OD24_FRAMEWORK"))
        assertTrue("Trace.isEnabled()" in interrupted)
        assertFalse("passed" in interrupted || "OD24_" in interrupted)
        assertFalse("passed" in FrameworkTrial.interrupted(nonce, ok))
    }

    @Test fun bootJniProbesRequireIndependentCleanStdoutAndTheirOwnNamespace() {
        val guest = TrialRoot(folder.newFolder(), "", null)
        val tool = folder.newFile()
        val net = "OD30_CONNECTIVITY\n"
        val stats = "OD33_STATSD\n"
        fun check(lookup: GuestLookup, command: String, ns: String, lib: String, ok: String, other: String) {
            val probe = FrameworkTrial.lookupCommand(tool, guest, lookup)
            assertEquals(FrameworkTrial.command(tool, guest).command().dropLast(3) +
                listOf(BINDER_PROBE, command), probe.command())
            assertFalse(probe.command().any { "binderfs" in it || "cmdline" in it || it == APP_PROCESS })
            assertFalse(probe.environment().keys.any { it.startsWith("LD_") || it == "BOOTCLASSPATH" })
            val success = FrameworkTrial.verifyBootJni(lookup, TrialResult(0, ok))
            assertTrue(ns in success && lib in success && "JNI_OnLoad resolved" in success)
            for (bad in listOf(TrialResult(0, "", ok), TrialResult(0, ok + ok), TrialResult(0, "OD28_GRAPHICS"),
                TrialResult(0, other), TrialResult(0, ok + other), TrialResult(134, ok),
                TrialResult(0, ok, "using default configuration instead"))) {
                assertThrows(LayoutError::class.java) { FrameworkTrial.verifyBootJni(lookup, bad) }
            }
            for ((code, label) in listOf(44 to "namespace API", 45 to ns, 46 to lib, 47 to "JNI_OnLoad")) {
                val error = assertThrows(LayoutError::class.java) {
                    FrameworkTrial.verifyBootJni(lookup, TrialResult(code, "", "/data/user/PRIVATE/file"))
                }
                assertTrue(label in error.message.orEmpty())
                assertFalse("PRIVATE" in error.message.orEmpty())
            }
            assertThrows(LayoutError::class.java) { FrameworkTrial.verify(nonce, TrialResult(0, ok), mutableListOf()) }
            assertThrows(LayoutError::class.java) { ZygoteTrial.verify(TrialResult(0, ok)) }
        }
        check(GuestLookup.CONNECTIVITY, "check-connectivity", "com_android_tethering",
            "libframework-connectivity-tiramisu-jni.so", net, stats)
        check(GuestLookup.STATSD, "check-statsd", "com_android_os_statsd", "libstats_jni.so", stats, net)
        check(GuestLookup.CONSCRYPT, "check-conscrypt", "com_android_conscrypt", "libjavacrypto.so",
            "OD35_CONSCRYPT\n", stats)
        assertThrows(IllegalArgumentException::class.java) {
            FrameworkTrial.verifyBootJni(GuestLookup.ART_PLUGIN, TrialResult(0, stats))
        }
    }

    @Test fun artPluginLookupRequiresDistinctGuestOwnersAndAnIndependentCleanExit() {
        val guest = TrialRoot(folder.newFolder(), "", null)
        val tool = folder.newFile()
        val probe = FrameworkTrial.lookupCommand(tool, guest, GuestLookup.ART_PLUGIN)
        assertEquals(FrameworkTrial.command(tool, guest).command().dropLast(3) +
            listOf(BINDER_PROBE, "check-art-plugin"), probe.command())
        assertFalse(probe.command().any { "binderfs" in it || "cmdline" in it || it == APP_PROCESS })
        assertFalse(probe.environment().keys.any { it.startsWith("LD_") || it == "BOOTCLASSPATH" })
        val plugin = "OD32_PLUGIN /apex/com.android.art/lib64/libadbconnection.so\n"
        val client = "OD32_CLIENT /apex/com.android.adbd/lib64/libadbconnection_client.so\n"
        val ok = plugin + client
        FrameworkTrial.verifyArtPlugin(TrialResult(0, ok))
        FrameworkTrial.verifyArtPlugin(TrialResult(0, ok.replace("/apex/com.android.adbd/", "/system/")))
        for (bad in listOf(TrialResult(0, "", ok), TrialResult(0, ok + client), TrialResult(0, client + plugin),
            TrialResult(0, plugin), TrialResult(0, client), TrialResult(134, ok),
            TrialResult(0, ok.replace("com.android.art", "com.android.fake")),
            TrialResult(0, ok.replace("/apex/com.android.adbd", "/data/local/tmp")),
            TrialResult(0, ok, "using default configuration instead"))) {
            assertThrows(LayoutError::class.java) { FrameworkTrial.verifyArtPlugin(bad) }
        }
        for ((code, label) in listOf(48 to "libadbconnection.so", 49 to "entry points", 50 to "adbconnection_client_new")) {
            val error = assertThrows(LayoutError::class.java) {
                FrameworkTrial.verifyArtPlugin(TrialResult(code, "", "/data/user/PRIVATE/file"))
            }
            assertTrue(label in error.message.orEmpty())
            assertFalse("PRIVATE" in error.message.orEmpty())
        }
        assertThrows(LayoutError::class.java) { FrameworkTrial.verify(nonce, TrialResult(0, ok), mutableListOf()) }
    }

    @Test fun connectivityCannotWidenTheStandaloneOrDefaultSearchPath() {
        assertFalse("tethering" in ArtTrial.linkerConfig())
        assertFalse("tethering" in ArtTrial.linkerConfig(true))
        assertThrows(IllegalArgumentException::class.java) { ArtTrial.linkerConfig(connectivityImports = setOf("libc.so")) }
        assertThrows(IllegalArgumentException::class.java) {
            ArtTrial.linkerConfig(true, listOf(ConnectivityJni.DIR), setOf("libc.so"))
        }
        for (bad in listOf("liba.so:libb.so", "liba.so\nnamespace.other.visible = true", "/host/libc.so")) {
            assertThrows(IllegalArgumentException::class.java) { ArtTrial.linkerConfig(true, emptyList(), setOf(bad)) }
        }
    }

    @Test fun privatePropertyReaderCanWalkAllSiblingAndParentLinks() {
        val pid = "OD22_MANAGER 120\n"
        val msg = "OD22_LISTEN\nOD22_SET 120 servicemanager.ready=true\n"
        val normal = GuestRegistry.snapshot(pid, msg, true)
        val eager = GuestRegistry.snapshot(pid, msg, true, preload = true)
        fun read(key: String, area: ByteArray = normal): String? {
            val b = ByteBuffer.wrap(area).order(ByteOrder.LITTLE_ENDIAN)
            var root = 128
            for (part in key.split('.')) {
                var offset = b.getInt(root + 16)
                while (offset != 0) {
                    root = 128 + offset
                    val len = b.getInt(root)
                    val found = String(area, root + 20, len)
                    if (part == found) break
                    val smaller = part.length < len || (part.length == len && part < found)
                    offset = b.getInt(root + if (smaller) 8 else 12)
                }
                if (offset == 0) return null
            }
            val prop = b.getInt(root + 4)
            if (prop == 0) return null
            val end = (prop + 96 + key.length + 1 + 3) and -4
            assertTrue(end <= b.getInt(0))
            if (key == "ro.product.cpu.abilist64" && area === normal) assertEquals(end, b.getInt(0))
            return String(area, 128 + prop + 4, b.getInt(128 + prop) ushr 24)
        }
        assertEquals("true", read("servicemanager.ready"))
        assertEquals("35", read("ro.build.version.sdk"))
        assertEquals("15", read("ro.build.version.release"))
        assertEquals("REL", read("ro.build.version.codename"))
        assertEquals("REL", read("ro.build.version.all_codenames"))
        assertEquals("arm64-v8a", read("ro.product.cpu.abilist"))
        assertEquals("arm64-v8a", read("ro.product.cpu.abilist64"))
        assertNull(read("sys.boot_completed"))
        assertNull(read("ro.product.cpu.abilist32"))
        assertNull(read("sys.boot_completed", eager))
        assertEquals("true", read("servicemanager.ready", eager))
        assertEquals("arm64-v8a", read("ro.product.cpu.abilist64", eager))
        val version = requireNotNull(VivoOsVersion.fromSystem(listOf("ro.vivo.os.version=15.1")))
        val vivo = GuestRegistry.snapshot(pid, msg, true, true, version)
        assertNull(read("dalvik.vm.heapsize", normal))
        assertEquals("256m", read("dalvik.vm.heapsize", eager))
        assertEquals("256m", read("dalvik.vm.heapsize", vivo))
        assertNull(read("dalvik.vm.extra-opts", vivo))
        assertEquals("15.1", read("ro.vivo.os.version", vivo))
        assertEquals("true", read("servicemanager.ready", vivo))
        assertEquals("I", read("log.tag.Typeface", vivo))
        assertNull(read("ro.vivo.os.version", eager))
        assertNull(read("ro.vivo.os.version", normal))
        assertNull(read("sys.boot_completed", vivo))
        assertThrows(IllegalArgumentException::class.java) { GuestRegistry.snapshot(pid, msg, true, false, version) }
        for (key in listOf("ro.zygote.disable_gl_preload", "config.disable_renderscript",
            "log.tag.Zygote", "log.tag.Resources", "log.tag.Typeface", "log.tag.SystemFonts")) {
            assertNull(read(key))
            assertEquals(if (key.startsWith("log.tag")) "I" else "true", read(key, eager))
        }
        assertThrows(IllegalArgumentException::class.java) { GuestRegistry.snapshot(pid, msg, preload = true) }
        assertThrows(LayoutError::class.java) { GuestRegistry.snapshot(pid, msg.replace("120", "222"), true) }
    }

    private fun withFramework(image: String, extension: String? = null,
                              check: (TrialStager.Framework, File, List<String>, TrialStager) -> Unit) {
        val path = System.getenv("ORIGIN_FS_FIXTURES")
        assumeTrue(!path.isNullOrBlank())
        val fixtures = File(requireNotNull(path))
        val base = folder.newFolder()
        Arm64Trial.inWorkspace(base) { dir ->
            File(fixtures, image).inputStream().use { input ->
                val tree = ImageTree.open(RawImage(input.channel, true), true)
                val lines = mutableListOf<String>()
                val stager = TrialStager(dir, lines) {}
                val guest = stager.prepare(tree)
                stager.prepareArt(tree, "dex\n039\u0000".toByteArray() + ByteArray(104), true)
                stager.prepareBinder(tree, File(fixtures, "probe.elf").readBytes())
                stager.prepareManager(tree, "fixture".toByteArray())
                assertFalse(File(guest.root, APP_PROCESS).exists())
                val ext = extension?.let { File(fixtures, it).inputStream() }
                ext.use { stream ->
                    val other = stream?.let { ImageTree.open(RawImage(it.channel, true), true) }
                    check(stager.Framework(tree, other), guest.root, lines, stager)
                }
            }
        }
        assertTrue(base.listFiles()!!.isEmpty())
    }

    private val pool = "libstagefright_bufferpool@2.0.1.so"
    private val request = "libcodec2_vndk.so · DT_NEEDED #21 · 34 bytes · $pool"
    private val checked = "Checked ARM64 ELF · /system/lib64/$pool"

    @Test fun neverSubstitutesAnOlderLibraryOrFollowsAnImageSymlink() {
        withFramework("codec-symlink.erofs") { framework, root, lines, _ ->
            val failure = assertThrows(LayoutError::class.java) { framework.prepare() }
            assertEquals("Incomplete app_process64 library set", failure.message)
            assertTrue(request in lines)
            assertTrue("libcodec2_vndk.so needs $pool" in lines)
            assertFalse(checked in lines)
            assertFalse(File(root, "/system/lib64/$pool").exists())
            assertFalse(File(root, "/system/lib64/libstagefright_bufferpool@2.0.so").exists())
            assertFalse(File(root, "$APP_CONFIG/ld.config.txt").exists())
        }
    }

    @Test fun reuseLinkedGraphicsLibraryAndRejectSymlinksOrWrongAbiEvenWithExtensionCopy() {
        withFramework("graphics-linked.erofs") { framework, root, lines, _ ->
            framework.prepare()
            assertTrue(lines.any { "libandroid.so" in it && "already linked" in it })
            assertTrue(File(root, "/system/lib64/libgraphics_fixture.so").isFile)
        }
        for ((variant, cause) in listOf("symlink" to "Missing regular guest file", "wrong-abi" to "Expected an ARM64")) {
            withFramework("graphics-$variant.erofs") { framework, root, lines, _ ->
                val error = assertThrows(LayoutError::class.java) { framework.prepare() }
                assertTrue(cause in error.message.orEmpty() && "libandroid.so" in error.message.orEmpty())
                assertFalse(File(root, "/system_ext/lib64/libandroid.so").exists())
                assertFalse(File(root, "$APP_CONFIG/ld.config.txt").exists())
                assertFalse(lines.any { it.startsWith("HWUI · ") })
            }
        }
    }

    @Test fun stageVerifiedModulesExtensionAndBootJarsOnBothFilesystems() {
        for (format in listOf("erofs", "ext4")) {
            withFramework("modules.$format") { framework, root, lines, _ ->
                assertFalse(File(root, "/system/lib64/libandroid.so").exists())
                assertEquals(jars, framework.prepare())
                assertFalse("tethering" in File(root, "$APP_CONFIG/ld.config.txt").readText())
                assertTrue("libandroid_runtime.so needs android.hardware.camera.device@3.2.so" in lines)
                assertEquals(listOf("libgui.so · DT_NEEDED #7 · 31 bytes · android.hidl.token@1.0-utils.so",
                    request), lines.filter { "DT_NEEDED #" in it })
                assertTrue(lines.indexOf(checked) > lines.indexOf(request))
                assertFalse(File(root, "/system/lib64/libstagefright_bufferpool@2.0.so").exists())
                assertTrue(lines.any { it.startsWith("app_process64 · ") && it.endsWith("6 versioned") })
                assertTrue(lines.any { "libandroid.so" in it && "2 additional libraries" in it })
                for (name in jars + listOf(APP_PROCESS, "/system_ext/lib64/libfixture_ext.so",
                    "/system/lib64/libandroid.so", "/system/lib64/libgraphics_fixture.so",
                    "/system/lib64/android.hardware.camera.device@3.2.so",
                    "/system/lib64/android.hardware.camera.common@1.0.so",
                    "/system/lib64/libgui.so", "/system/lib64/android.hidl.token@1.0-utils.so",
                    "/system/lib64/android.hidl.token@1.0.so",
                    "/system/lib64/libcodec2_vndk.so", "/system/lib64/$pool",
                    "/system/lib64/android.hardware.media.bufferpool@2.0.so",
                    "/system/framework/framework-res.apk", "$APP_CONFIG/ld.config.txt")) {
                    val file = File(root, name)
                    assertTrue(name, file.isFile)
                    assertFalse(Files.getPosixFilePermissions(file.toPath()).any { it.name.endsWith("WRITE") })
                }
                assertFalse(File(root, "/system/bin/init").exists())
                assertFalse(File(root, "/dev/__properties__").exists())
            }
        }
    }

    @Test fun zygoteFollowsArtClientAndItsTransitiveEdgesWithoutIncludingTheDaemonOrBootFragment() {
        val dir = "/apex/com.android.adbd/lib64"
        val client = "$dir/libadbconnection_client.so"
        for (format in listOf("erofs", "ext4")) {
            withFramework("plugin.$format") { framework, root, lines, _ ->
                assertEquals(jars, framework.prepare(TrialSource.AOSP))
                assertTrue("com.android.adbd · version 7 · ext4 · CRC matches" in lines)
                assertTrue("Zygote ART plugin · ${ZygotePlugin.PATH} · ARM64 ELF" in lines)
                assertTrue("Zygote ART client · $client · ARM64 ELF" in lines)
                assertEquals(listOf("libadbconnection_client.so"), File(root, dir).list()!!.toList())
                assertTrue(File(root, "/system/lib64/libclient_fixture.so").isFile)
                assertFalse(File(root, "/system/lib64/libadbconnection_client.so").exists())
                assertFalse(File(root, "/apex/com.android.adbd/bin").exists())
                assertFalse(Files.getPosixFilePermissions(File(root, client).toPath()).any { it.name.endsWith("WRITE") })
                val config = File(root, "$APP_CONFIG/ld.config.txt").readLines()
                val search = config.single { it.startsWith("namespace.default.search.paths = ") }
                assertTrue(dir in search.substringAfter(" = ").split(':'))
                assertEquals(1, config.count { "adbd" in it })
            }
        }
        assertThrows(LayoutError::class.java) { FrameworkTrial.moduleOf("/apex/com.android.adbd/javalib/never.jar") }
    }

    @Test fun standaloneFrameworkSkipsAdbdAndARegularPlatformClientNeedsNoExtraProvider() {
        withFramework("plugin-identity.erofs") { framework, root, lines, _ ->
            assertEquals(jars, framework.prepare())
            assertFalse(lines.any { "adbd" in it || "Zygote ART" in it })
            assertFalse(File(root, "/apex/com.android.adbd").exists())
            assertFalse(File(root, "/system/lib64/libclient_fixture.so").exists())
            assertFalse("adbd" in File(root, "$APP_CONFIG/ld.config.txt").readText())
        }
        withFramework("plugin-platform.erofs") { framework, root, lines, _ ->
            assertEquals(jars, framework.prepare(TrialSource.AOSP))
            assertTrue("Zygote ART client · /system/lib64/libadbconnection_client.so · ARM64 ELF" in lines)
            assertTrue(File(root, "/system/lib64/libclient_fixture.so").isFile)
            assertFalse(File(root, "/apex/com.android.adbd").exists())
            assertFalse("adbd" in File(root, "$APP_CONFIG/ld.config.txt").readText())
        }
    }

    @Test fun unverifiedInspectionCannotOpenTheClientProvider() {
        val path = System.getenv("ORIGIN_FS_FIXTURES")
        assumeTrue(!path.isNullOrBlank())
        val scratch = folder.newFolder()
        File(requireNotNull(path), "plugin.erofs").inputStream().use { stream ->
            val tree = ImageTree.open(RawImage(stream.channel, true), true)
            val file = requireNotNull(tree.find("system/apex/com.android.adbd.apex"))
            val reader = ApexReader(scratch, false) {}
            val error = assertThrows(LayoutError::class.java) {
                reader.withModule(tree, file, "com.android.adbd", false) { _, _ -> fail() }
            }
            assertEquals("Unsupported module file", error.message)
        }
        assertTrue(scratch.listFiles()!!.isEmpty())
    }

    @Test fun zygoteRejectsMissingClientBadApexUnsafeLibrariesAndBrokenEdgesBeforeConfig() {
        for ((image, cause) in listOf("modules" to "Missing framework module com.android.adbd",
            "plugin-identity" to "Unexpected APEX name", "plugin-symlink" to "Missing regular guest file",
            "plugin-wrong-abi" to "Expected an ARM64", "plugin-missing-edge" to "Incomplete app_process64 library set")) {
            withFramework("$image.erofs") { framework, root, lines, _ ->
                val error = assertThrows(LayoutError::class.java) { framework.prepare(TrialSource.AOSP) }
                assertTrue(error.message, cause in error.message.orEmpty())
                assertTrue("libadbconnection.so needs libadbconnection_client.so · checking com.android.adbd" in lines)
                if (image == "plugin-missing-edge")
                    assertTrue("libadbconnection_client.so needs libclient_fixture.so" in lines)
                assertFalse(File(root, "$APP_CONFIG/ld.config.txt").exists())
            }
        }
    }

    @Test fun eagerInputsStayReadOnlyAndOutsideTheBootClassPath() {
        for (image in listOf("eager.erofs", "eager.ext4")) {
            withFramework(image) { framework, root, lines, stager ->
                val active = framework.prepare(TrialSource.X100, preload = true)
                val version = stager.publishReady("OD22_MANAGER 120\n",
                    "OD22_LISTEN\nOD22_SET 120 servicemanager.ready=true\n", true, true)
                assertEquals("15.1", version?.value)
                assertTrue("Preload · system ro.vivo.os.version · 15.1" in lines)
                val props = File(root, "dev/__properties__").readText(Charsets.ISO_8859_1)
                assertTrue("ro.vivo.os.version\u0000" in props && "15.1\u0000" in props)
                assertFalse("sys.boot_completed" in props || "PRIVATE" in props || "OriginOS" in props)
                assertTrue(ConscryptJni.JAR in active && StatsJni.JAR in active && ConnectivityJni.T_JAR in active)
                assertFalse(active.any { "android.test.base" in it || "androidx.window" in it })
                val config = File(root, "$APP_CONFIG/ld.config.txt").readText()
                assertTrue("namespace.com_android_conscrypt.visible = true" in config)
                assertTrue("namespace.com_android_conscrypt.isolated = true" in config)
                assertTrue("namespace.com_android_conscrypt.link.default.shared_libs = libjavacrypto.so" in config.lines())
                assertFalse("allow_all" in config || "vendor" in config)
                assertTrue("Preload · /system/etc/preloaded-classes · 4 entries · read back" in lines)
                assertTrue("Preload · ICU data · i18n packages ×1 (4 bytes)" in lines)
                assertTrue(lines.any { "font configs ×2 (24 bytes) · fonts ×2 (8 bytes) · hyphenation files ×1 (4 bytes)" in it })
                assertTrue("Preload · text assets verified · 5 files · SHA-256 read-back" in lines)
                assertTrue(lines.any { "fonts.xml 12 bytes · font_fallback.xml 12 bytes" in it })
                assertFalse(lines.any { "compatibility copy" in it })
                assertTrue(lines.any { "5 additional framework JARs" in it })
                for (name in listOf("libmedia_jni.so", "libsoundpool.so", "libaudioeffect_jni.so", "librtp_jni.so"))
                    assertEquals(1, lines.count { "/system/lib64/$name · ARM64 ELF · dependencies checked" in it })
                for (path in listOf(PreloadInputs.CLASSES, ConscryptJni.PATH, "/system/lib64/libjnigraphics.so",
                    "/system/lib64/libmedia_jni.so", "/system/lib64/libmedia_fixture.so",
                    "/system/lib64/libsoundpool.so", "/system/lib64/libaudioeffect_jni.so",
                    "/system/lib64/librtp_jni.so", "/system/lib64/libaudio_fixture.so",
                    "/system/lib64/libpreload_fixture.so", "/system/fonts/Example-Regular.ttf", "/system/fonts/Fallback.ttc",
                    "/system/etc/fonts.xml", "/system/etc/font_fallback.xml", "/system/usr/hyphen-data/hyph-en-us.hyb",
                    "/system/framework/android.test.base.jar", "/system_ext/framework/androidx.window.extensions.jar")) {
                    val file = File(root, path)
                    assertTrue(path, file.isFile)
                    assertFalse(Files.getPosixFilePermissions(file.toPath()).any { it.name.endsWith("WRITE") })
                }
                assertTrue(File(root, PreloadInputs.CLASSES).readText().startsWith("# fixture\n"))
                for (path in listOf("system/framework/unused.jar", "system/fonts/Linked.otf", "system/fonts/never.bin",
                    "system/usr/hyphen-data/unrelated.hyb", "system_ext/framework/androidx.window.sidecar.jar"))
                    assertFalse(Files.exists(File(root, path).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            }
        }
    }

    @Test fun aospPreloadCannotImportVivoPropertiesEvenIfTheyArePresent() {
        withFramework("eager.erofs") { framework, root, lines, stager ->
            framework.prepare(TrialSource.AOSP, preload = true)
            assertNull(stager.publishReady("OD22_MANAGER 120\n",
                "OD22_LISTEN\nOD22_SET 120 servicemanager.ready=true\n", true, true))
            assertFalse(lines.any { "ro.vivo.os.version" in it })
            assertFalse("ro.vivo.os.version" in File(root, "dev/__properties__").readText(Charsets.ISO_8859_1))
        }
    }

    @Test fun singleGuestFamilySetCanSupplyMissingNamesAndExactLegacyAliasesWithSeparateReadOnlyCopies() {
        for ((image, missing) in listOf("eager-legacy.erofs" to PreloadInputs.FALLBACK,
            "eager-fallback.ext4" to PreloadInputs.LEGACY, "eager-font-alias.erofs" to PreloadInputs.LEGACY,
            "eager-font-absolute.erofs" to PreloadInputs.LEGACY)) {
            withFramework(image) { framework, root, lines, _ ->
                framework.prepare(TrialSource.AOSP, preload = true)
                val legacy = File(root, "system/${PreloadInputs.LEGACY}")
                val fallback = File(root, "system/${PreloadInputs.FALLBACK}")
                assertTrue(lines.any { "font compatibility copy · /system/$missing from " in it })
                if ("eager-font" in image) assertTrue(lines.any { "fonts.xml link to font_fallback.xml" in it })
                assertFalse(Files.isSymbolicLink(legacy.toPath()))
                assertTrue(lines.any { "font configs ×2 (${legacy.length() * 2} bytes)" in it })
                assertTrue(legacy.readText().contains("<!-- fixture -->"))
                assertArrayEquals(legacy.readBytes(), fallback.readBytes())
                assertFalse(Files.isSameFile(legacy.toPath(), fallback.toPath()))
                for (file in listOf(legacy, fallback))
                    assertFalse(Files.getPosixFilePermissions(file.toPath()).any { it.name.endsWith("WRITE") })
            }
        }
    }

    @Test fun pd2309IgnoresLegacyLinkTextAndUsesOnlyVerifiedFallbackBytes() {
        for (image in listOf("eager-font-link.erofs", "eager-font-traversal.erofs", "eager-font-alias.erofs")) {
            withFramework(image) { framework, root, lines, _ ->
                framework.prepare(TrialSource.X100, preload = true)
                val legacy = File(root, "system/etc/fonts.xml")
                val fallback = File(root, "system/etc/font_fallback.xml")
                assertTrue(lines.any { "fonts.xml image link ignored" in it })
                assertTrue(lines.any { "font compatibility copy" in it && "verified" in it })
                assertFalse(lines.any { "/outside" in it || "../" in it })
                assertTrue(Files.isRegularFile(legacy.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                assertFalse(Files.isSameFile(legacy.toPath(), fallback.toPath()))
                assertFalse(Files.getPosixFilePermissions(legacy.toPath()).any { it.name.endsWith("WRITE") })
                assertTrue(fallback.readText().contains("<!-- fixture -->"))
                assertArrayEquals(fallback.readBytes(), legacy.readBytes())
            }
        }
    }

    @Test fun skipOtherAospLinksAndRejectInvalidFontRootsOnBothProfiles() {
        for (image in listOf("eager-font-link.erofs", "eager-font-other.erofs",
            "eager-font-traversal.erofs", "eager-font-invalid.erofs")) {
            withFramework(image) { framework, root, lines, _ ->
                framework.prepare(if ("invalid" in image) TrialSource.X100 else TrialSource.AOSP, preload = true)
                assertFalse(Files.exists(File(root, "system/etc/fonts.xml").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                assertTrue(File(root, "system/etc/font_fallback.xml").isFile)
                assertFalse(lines.any { "compatibility copy" in it || "/outside" in it })
                if ("link" in image) assertTrue(lines.any { "fonts.xml link skipped" in it })
            }
        }
    }

    @Test fun eagerStagesMoreThan256MiBAndFinishesLinkerSetup() {
        withFramework("eager-large.ext4") { framework, root, lines, _ ->
            framework.prepare(TrialSource.X100, preload = true)
            val bytes = 128L * 1048576
            assertTrue(lines.any { "text assets · ${2 * bytes + 36} bytes" in it })
            assertTrue("Preload · text assets verified · 7 files · SHA-256 read-back" in lines)
            for (name in listOf("LargeA", "LargeB")) {
                val font = File(root, "system/fonts/$name.ttc")
                assertEquals(bytes, font.length())
                assertFalse(Files.getPosixFilePermissions(font.toPath()).any { it.name.endsWith("WRITE") })
                java.io.RandomAccessFile(font, "r").use {
                    val header = ByteArray(name.length)
                    it.readFully(header)
                    assertArrayEquals(name.toByteArray(), header)
                    it.seek(bytes - 1)
                    assertEquals(0, it.read())
                }
            }
            assertTrue(File(root, "$APP_CONFIG/ld.config.txt").isFile)
        }
    }

    @Test fun lazyAndStandaloneTrialsNeverSelectPreloadInputs() {
        assertThrows(IllegalArgumentException::class.java) { ArtTrial.linkerConfig(conscryptJni = true) }
        for (mode in listOf(null, TrialSource.X100)) {
            withFramework("eager.erofs") { framework, root, lines, _ ->
                if (mode == null) assertThrows(IllegalArgumentException::class.java) { framework.prepare(preload = true) }
                framework.prepare(mode)
                assertFalse(File(root, PreloadInputs.CLASSES).exists())
                assertFalse(File(root, "system/lib64/libpreload_fixture.so").exists())
                for (jni in PreloadInputs.platform) assertFalse(File(root, jni.path).exists())
                assertFalse(File(root, "system/lib64/libaudio_fixture.so").exists())
                assertFalse(File(root, "system/lib64/libmedia_fixture.so").exists())
                assertFalse(File(root, "system/fonts").exists())
                assertFalse(ConscryptJni.NAMESPACE in File(root, "$APP_CONFIG/ld.config.txt").readText())
                assertFalse(lines.any { it.startsWith("Preload ·") })
            }
        }
    }

    @Test fun eagerPreparationRejectsInvalidInputsBeforeWritingTheLinkerConfig() {
        for ((image, cause) in listOf("vivo" to "preloaded-classes", "eager-link" to "preloaded-classes",
            "eager-media-missing" to "Incomplete app_process64", "eager-media-link" to "missing regular guest /system/lib64/libmedia_jni.so",
            "eager-media-program" to "Expected a shared libmedia_jni.so",
            "eager-audio-missing" to "Incomplete app_process64",
            "eager-effect-program" to "Expected a shared libaudioeffect_jni.so",
            "eager-rtp-link" to "missing regular guest /system/lib64/libsoundpool.so, /system/lib64/librtp_jni.so",
            "eager-missing-edge" to "Incomplete app_process64", "eager-program" to "Expected a shared libjnigraphics",
            "eager-crypto" to ConscryptJni.PATH)) {
            withFramework("$image.erofs") { framework, root, lines, _ ->
                val error = assertThrows(LayoutError::class.java) { framework.prepare(TrialSource.X100, true) }
                assertTrue(error.message, cause in error.message.orEmpty())
                assertFalse("outside" in error.message.orEmpty())
                assertFalse(File(root, "$APP_CONFIG/ld.config.txt").exists())
                if (image == "eager-missing-edge") assertTrue(lines.any { "needs libpreload_fixture.so" in it })
                if (image == "eager-media-missing") assertTrue("libmedia_jni.so needs libmedia_fixture.so" in lines)
                if (image == "eager-audio-missing") assertTrue("libsoundpool.so needs libaudio_fixture.so" in lines)
            }
        }
    }

    @Test fun vivoRootSharesTheFrameworkGraphAndUsesSystemBeforeTheExtension() {
        for (image in listOf("vivo.erofs", "vivo.ext4", "vivo-linked.erofs")) {
            withFramework(image) { framework, root, lines, _ ->
                assertTrue(StatsJni.JAR in framework.prepare(TrialSource.X100))
                assertTrue(ConnectivityJni.T_LIB in File(root, ConnectivityJni.DIR).list()!!.toList())
                assertTrue(File(root, "${ZygotePlugin.DIR}/${ZygotePlugin.CLIENT}").isFile)
                assertEquals(1, lines.count { it == "Vivo runtime · ${VivoRuntime.SYSTEM} · ARM64 ELF · 3 direct dependencies" })
                val added = if (image == "vivo-linked.erofs") 0 else 2
                assertTrue("Vivo runtime · dependencies checked · $added new libraries" in lines)
                assertFalse(lines.any { "Vivo runtime lookup" in it })
                val config = File(root, "$APP_CONFIG/ld.config.txt").readText()
                assertFalse("vivo" in config || "allow_all" in config)
                for (path in listOf(VivoRuntime.SYSTEM, "/system_ext/lib64/libvivo_fixture.so")) {
                    val staged = File(root, path)
                    assertTrue(staged.isFile)
                    assertFalse(Files.getPosixFilePermissions(staged.toPath()).any { it.name.endsWith("WRITE") })
                }
                assertFalse(File(root, VivoRuntime.EXTENSION).exists())
                assertFalse(File(root, "/system/lib64/libvivo_unused.so").exists())
            }
        }
    }

    @Test fun vivoCanReadASeparateVerifiedExtensionOrUseItsRegularFileBesideASystemLink() {
        for ((image, ext) in listOf("stats-jni.erofs" to "vivo-extension.erofs", "vivo-ext.erofs" to null)) {
            withFramework(image, ext) { framework, root, lines, _ ->
                framework.prepare(TrialSource.X100)
                assertTrue(File(root, VivoRuntime.EXTENSION).isFile)
                assertFalse(File(root, VivoRuntime.SYSTEM).exists())
                assertTrue(File(root, "/system_ext/lib64/libvivo_fixture.so").isFile)
                assertTrue(lines.any { VivoRuntime.EXTENSION in it && "ARM64 ELF" in it })
            }
        }
    }

    @Test fun frameworkOnlyAndAospZygoteDoNotRequestTheVivoRoot() {
        for (source in listOf(null, TrialSource.AOSP)) {
            withFramework("vivo-wrong-abi.erofs") { framework, root, lines, _ ->
                framework.prepare(source)
                assertFalse(lines.any { it.startsWith("Vivo runtime") })
                assertFalse(File(root, VivoRuntime.SYSTEM).exists() || File(root, VivoRuntime.EXTENSION).exists())
                assertFalse(File(root, "/system_ext/lib64/libvivo_fixture.so").exists())
            }
        }
    }

    @Test fun vivoRootRejectsLinksMissingFilesWrongAbiProgramsShadowingAndMissingDependencies() {
        for ((image, cause) in listOf("stats-jni" to "/system/lib64 missing", "vivo-links" to "/system_ext/lib64 symlink",
            "vivo-wrong-abi" to "Expected an ARM64", "vivo-program" to "Expected a shared",
            "vivo-missing-edge" to "Incomplete app_process64 library set", "vivo" to "Shadowed guest")) {
            withFramework("$image.erofs") { framework, root, lines, _ ->
                if (image == "vivo") File(root, "/apex/com.android.art/lib64/${VivoRuntime.LIB}").writeText("decoy")
                val error = assertThrows(LayoutError::class.java) { framework.prepare(TrialSource.X100) }
                assertTrue(error.message, cause in error.message.orEmpty())
                if (image == "vivo-missing-edge") assertTrue("libvivo_runtime.so needs libvivo_fixture.so" in lines)
                else assertTrue(VivoRuntime.LIB in error.message.orEmpty())
                assertFalse("/outside" in error.message.orEmpty())
                assertFalse(File(root, "$APP_CONFIG/ld.config.txt").exists())
                assertFalse(lines.any { "Vivo runtime · dependencies checked" in it })
            }
        }
    }

    @Test fun statsNamespaceLinksOnlyTheSelectedJniRootAndPreservesTheExistingArtSearchPath() {
        assertFalse("com_android_os_statsd" in ArtTrial.linkerConfig())
        assertFalse("com_android_os_statsd" in ArtTrial.linkerConfig(true))
        assertThrows(IllegalArgumentException::class.java) { ArtTrial.linkerConfig(statsJni = true) }
        val ns = "namespace.com_android_os_statsd"
        val config = ArtTrial.linkerConfig(true, statsJni = true).lines()
        assertTrue("additional.namespaces = com_android_art,com_android_os_statsd" in config)
        assertEquals(listOf("$ns.isolated = true", "$ns.visible = true", "$ns.links = default",
            "$ns.link.default.shared_libs = libstats_jni.so"), config.filter { it.startsWith("$ns.") })
        assertEquals(ArtTrial.linkerConfig(true).lines().filter { it.startsWith("namespace.default.") },
            config.filter { it.startsWith("namespace.default.") })
    }

    @Test fun activeStatsJarSharesTheArtSocketLibraryAndCoexistsWithConnectivityAndZygote() {
        for (format in listOf("erofs", "ext4")) {
            withFramework("stats-jni.$format") { framework, root, lines, _ ->
                assertFalse(File(root, StatsJni.PATH).exists())
                val socket = File(root, "$STATS_LIB64/libstatssocket.so")
                val before = socket.readBytes()
                val active = framework.prepare(TrialSource.AOSP)
                assertTrue(StatsJni.JAR in active && ConnectivityJni.T_JAR in active)
                assertArrayEquals(before, socket.readBytes())
                assertEquals(setOf("libstats_jni.so", "libstatssocket.so", "libstatspull.so"),
                    File(root, STATS_LIB64).list()!!.toSet())
                for (file in listOf(StatsJni.PATH, StatsJni.JAR, "/system/lib64/libstats_fixture.so")) {
                    val staged = File(root, file)
                    assertTrue(file, staged.isFile)
                    assertFalse(Files.getPosixFilePermissions(staged.toPath()).any { it.name.endsWith("WRITE") })
                }
                assertFalse(File(root, "/apex/$STATS_APEX/bin").exists())
                assertTrue(lines.any { "StatsD JNI" in it && StatsJni.PATH in it })
                assertFalse(lines.any { "JNI_OnLoad resolved" in it })
                val config = File(root, "$APP_CONFIG/ld.config.txt").readLines()
                assertTrue("additional.namespaces = com_android_art,com_android_tethering,com_android_os_statsd" in config)
                assertTrue("namespace.com_android_os_statsd.link.default.shared_libs = libstats_jni.so" in config)
                assertFalse(config.any { "allow_all" in it })
                val dirs = config.single { it.startsWith("namespace.default.search.paths = ") }.substringAfter(" = ").split(':')
                assertTrue(ZygotePlugin.DIR in dirs && ConnectivityJni.DIR !in dirs)
                for (name in ArtTrial.statsLibraries + StatsJni.LIB)
                    assertEquals(listOf(STATS_LIB64), dirs.filter { File(root, "$it/$name").isFile })
            }
        }
    }

    @Test fun statsJniFollowsTheActiveBootFragmentEvenWhenSuppliedBySystem() {
        withFramework("stats-jni-inactive.erofs") { framework, root, lines, _ ->
            assertFalse(StatsJni.JAR in framework.prepare())
            assertFalse(File(root, StatsJni.PATH).exists())
            assertFalse(File(root, "/system/lib64/libstats_fixture.so").exists())
            assertFalse(lines.any { "StatsD JNI" in it })
            assertFalse(StatsJni.NAMESPACE in File(root, "$APP_CONFIG/ld.config.txt").readText())
        }
        withFramework("stats-jni-system.erofs") { framework, root, _, _ ->
            assertTrue(StatsJni.JAR in framework.prepare())
            assertTrue(File(root, StatsJni.PATH).isFile)
            assertTrue(StatsJni.NAMESPACE in File(root, "$APP_CONFIG/ld.config.txt").readText())
        }
    }

    @Test fun refuseBadStatsJniBeforeWritingConfigEvenWithAPlatformCopy() {
        for ((variant, reason) in listOf("symlink" to "Missing regular guest file", "missing" to "Missing regular guest file",
            "program" to "Expected a shared", "wrong-abi" to "Expected an ARM64",
            "missing-edge" to "Incomplete app_process64 library set")) {
            withFramework("stats-jni-$variant.erofs") { framework, root, lines, _ ->
                val error = assertThrows(LayoutError::class.java) { framework.prepare() }
                assertTrue(error.message, reason in error.message.orEmpty())
                if (variant == "missing-edge") assertTrue("libstats_jni.so needs libstats_fixture.so" in lines)
                else assertTrue(StatsJni.LIB in error.message.orEmpty())
                assertFalse(File(root, "/system/lib64/${StatsJni.LIB}").exists())
                assertFalse(File(root, "$APP_CONFIG/ld.config.txt").exists())
            }
        }
        withFramework("stats-jni.erofs") { framework, root, _, _ ->
            File(root, "/system/lib64/${StatsJni.LIB}").writeText("decoy")
            val error = assertThrows(LayoutError::class.java) { framework.prepare() }
            assertTrue("Shadowed guest libstats_jni.so" in error.message.orEmpty())
            assertFalse(File(root, "$APP_CONFIG/ld.config.txt").exists())
        }
    }

    @Test fun activeConnectivityJarsUseOnlyTheirOwnLibrariesAndExactGuestImports() {
        val dir = "/apex/com.android.tethering/lib64"
        val ns = "namespace.com_android_tethering"
        val first = "/apex/com.android.tethering/javalib/framework-connectivity.jar"
        for (format in listOf("erofs", "ext4")) {
            withFramework("network.$format") { framework, root, lines, _ ->
                assertEquals(jars + listOf(first, ConnectivityJni.T_JAR), framework.prepare())
                val config = File(root, "$APP_CONFIG/ld.config.txt").readLines()
                assertTrue("additional.namespaces = com_android_art,com_android_tethering" in config)
                assertTrue("$ns.visible = true" in config && "$ns.isolated = true" in config)
                assertTrue("$ns.search.paths = $dir" in config && "$ns.links = default" in config)
                assertTrue("$ns.link.default.shared_libs = libandroid.so:libc.so:libnativehelper.so:libplatform_net.so" in config)
                assertFalse(config.any { "allow_all" in it || (it.startsWith("namespace.default.") && "tethering" in it) })
                assertEquals(setOf("libframework-connectivity-jni.so", "libframework-connectivity-tiramisu-jni.so",
                    "libprivate_net.so"), File(root, dir).list()!!.toSet())
                for (file in File(root, dir).listFiles()!!.toList() + File(root, "/system/lib64/libplatform_net.so")) {
                    assertTrue(file.isFile)
                    assertFalse(Files.getPosixFilePermissions(file.toPath()).any { it.name.endsWith("WRITE") })
                }
                assertTrue(lines.any { "3 APEX libraries" in it && "4 guest imports" in it })
                assertFalse(lines.any { "JNI_OnLoad resolved" in it })
            }
        }
        withFramework("network-system.erofs") { framework, root, _, _ ->
            val active = framework.prepare()
            assertTrue(ConnectivityJni.T_JAR in active && first !in active)
            assertTrue(File(root, "$dir/${ConnectivityJni.T_LIB}").isFile)
            assertFalse(File(root, "$dir/libframework-connectivity-jni.so").exists())
        }
    }

    @Test fun refuseWrongAbiLinksAndUnresolvedConnectivityDependenciesBeforeWritingConfig() {
        for ((variant, reason) in listOf("symlink" to "Missing regular guest file", "wrong-abi" to "Expected an ARM64",
            "missing" to "Incomplete app_process64 library set")) {
            withFramework("network-$variant.erofs") { framework, root, lines, _ ->
                val error = assertThrows(LayoutError::class.java) { framework.prepare() }
                assertTrue(error.message, reason in error.message.orEmpty())
                if (variant == "missing") assertTrue("libprivate_net.so needs libplatform_net.so" in lines)
                else assertTrue(ConnectivityJni.T_LIB in error.message.orEmpty())
                assertFalse(File(root, "$APP_CONFIG/ld.config.txt").exists())
                assertFalse(File(root, "/system/lib64/${ConnectivityJni.T_LIB}").exists())
            }
        }
    }

    @Test fun frameworkStagesOnlyArgvZeroAndOtherPlatformTypesAsReadOnlyFiles() {
        for (format in listOf("erofs", "ext4")) {
            withFramework("modules.$format") { framework, root, lines, stager ->
                val config = File(root, APP_CONFIG)
                val cmdline = File(config, "cmdline")
                val types = File(config, "other-services")
                assertFalse(cmdline.exists() || types.exists())
                framework.prepare()
                assertEquals(listOf("default mapping"), stager.prepareFrameworkLookups())
                assertEquals(APP_PROCESS + "\u0000", cmdline.readText())
                assertEquals("u:object_r:default_android_service:s0\n", types.readText())
                for (file in listOf(cmdline, types)) {
                    assertFalse(Files.getPosixFilePermissions(file.toPath()).any { it.name.endsWith("WRITE") })
                }
                assertFalse(File(root, "proc/self/cmdline").exists())
                assertFalse(lines.any { "u:object_r:" in it })
            }
        }
    }
}
