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
        assertFalse(FrameworkTrial.graphicsCommand(tool, root).command().any { "cmdline" in it })
        assertTrue("--owners" in args && "--host-user" in args)
        assertFalse(args.any { it in setOf("--service-trial", "--init", "--zygote", "--start-system-server",
            "--application", "su", "/dev/binder") || it.startsWith("/proc:") || it.startsWith("/sys:") })
        assertEquals(jars.joinToString(":"), run.environment()["BOOTCLASSPATH"])
        assertFalse(run.environment().keys.any { it.startsWith("LD_") })
        assertThrows(LayoutError::class.java) { FrameworkTrial.command(tool, root, session, jars + "/data/a.jar", nonce) }
        assertThrows(IllegalArgumentException::class.java) { FrameworkTrial.command(tool, root, session, jars, "bad") }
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
        val probe = FrameworkTrial.graphicsCommand(tool, guest)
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

    @Test fun privatePropertyReaderCanWalkAllSiblingAndParentLinks() {
        val pid = "OD22_MANAGER 120\n"
        val msg = "OD22_LISTEN\nOD22_SET 120 servicemanager.ready=true\n"
        val area = GuestRegistry.snapshot(pid, msg, true)
        val b = ByteBuffer.wrap(area).order(ByteOrder.LITTLE_ENDIAN)
        fun read(key: String): String? {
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
            if (key == "ro.product.cpu.abilist64") assertEquals(end, b.getInt(0))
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
        assertThrows(LayoutError::class.java) { GuestRegistry.snapshot(pid, msg.replace("120", "222"), true) }
    }

    private fun withFramework(image: String, check: (TrialStager.Framework, File, List<String>, TrialStager) -> Unit) {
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
                check(stager.Framework(tree, null), guest.root, lines, stager)
            }
        }
        assertTrue(base.listFiles()!!.isEmpty())
    }

    private val pool = "libstagefright_bufferpool@2.0.1.so"
    private val request = "libcodec2_vndk.so · DT_NEEDED #21 · 34 bytes · $pool"
    private val checked = "Checked ARM64 ELF · /system/lib64/$pool"

    @Test fun neverSubstitutesAnOlderLibraryOrFollowsAnImageSymlink() {
        withFramework("codec-symlink.erofs") { framework, root, lines, _ ->
            val failure = assertThrows(LayoutError::class.java) { framework.nativeFiles() }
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
            framework.nativeFiles()
            assertTrue(lines.any { "libandroid.so" in it && "already linked" in it })
            assertTrue(File(root, "/system/lib64/libgraphics_fixture.so").isFile)
        }
        for ((variant, cause) in listOf("symlink" to "Missing regular guest file", "wrong-abi" to "Expected an ARM64")) {
            withFramework("graphics-$variant.erofs") { framework, root, lines, _ ->
                val error = assertThrows(LayoutError::class.java) { framework.nativeFiles() }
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
                framework.nativeFiles()
                assertTrue("libandroid_runtime.so needs android.hardware.camera.device@3.2.so" in lines)
                assertEquals(listOf("libgui.so · DT_NEEDED #7 · 31 bytes · android.hidl.token@1.0-utils.so",
                    request), lines.filter { "DT_NEEDED #" in it })
                assertTrue(lines.indexOf(checked) > lines.indexOf(request))
                assertFalse(File(root, "/system/lib64/libstagefright_bufferpool@2.0.so").exists())
                assertTrue(lines.any { it.startsWith("app_process64 · ") && it.endsWith("6 versioned") })
                assertTrue(lines.any { "libandroid.so" in it && "2 additional libraries" in it })
                assertEquals(jars, framework.bootJars())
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

    @Test fun frameworkStagesOnlyArgvZeroAndOtherPlatformTypesAsReadOnlyFiles() {
        for (format in listOf("erofs", "ext4")) {
            withFramework("modules.$format") { framework, root, lines, stager ->
                val config = File(root, APP_CONFIG)
                val cmdline = File(config, "cmdline")
                val types = File(config, "other-services")
                assertFalse(cmdline.exists() || types.exists())
                framework.nativeFiles()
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
