// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArtTrialTest {
    @get:Rule val folder = TemporaryFolder()
    private val nonce = "0123456789abcdef0123456789abcdef"
    private val dex = "dex\n039\u0000".toByteArray() + ByteArray(104)
    private val ok = "OD16_ENTER\nOD16_OK fedcba9876543210fedcba9876543210-c9093395 Dalvik aarch64 mapped"
    private fun valid(step: ArtStep) = TrialResult(0, when (step) {
        ArtStep.LIST -> "libc.so => $BIONIC/libc.so (0xabcd)"
        ArtStep.VERSION -> "ART version 2.1.0 arm64\n"
        ArtStep.JAVA -> ok
    })

    @Test fun requiresArm64VersionJavaEntryFreshThreadResultAndMapping() {
        val report = mutableListOf<String>()
        ArtTrial.assess(nonce, report, ::valid)
        assertTrue(report.last().startsWith("ART test passed"))
        for (text in listOf("", "OD16_ENTER", ok.substringAfter('\n'), ok.replace("Dalvik", "OpenJDK"),
            ok.replace("aarch64", "amd64"), ok.replace("c9093395", "0"),
            ok.replace("mapped", "absent"), ok.replace("mapped", "unreadable"), "$ok\n$ok")) {
            val lines = mutableListOf<String>()
            assertThrows(LayoutError::class.java) {
                ArtTrial.assess(nonce, lines) { if (it == ArtStep.JAVA) TrialResult(0, text) else valid(it) }
            }
            assertFalse(lines.any { it.contains("test passed") })
        }
        assertThrows(LayoutError::class.java) { ArtTrial.assess("0".repeat(32), mutableListOf(), ::valid) }
        assertTrue(ArtTrial.challenge().matches(Regex("[a-f0-9]{32}")))
    }

    @Test fun stopsBeforeFollowingStepAndNeverAcceptsMarkerWithFailingExit() {
        for (step in ArtStep.entries) {
            for (bad in listOf(TrialResult(134, valid(step).text), TrialResult(0, "ART version 2.1.0 x86_64"))) {
                val seen = mutableListOf<ArtStep>()
                val lines = mutableListOf<String>()
                assertThrows(LayoutError::class.java) {
                    ArtTrial.assess(nonce, lines) {
                        seen += it
                        if (it == step) bad else valid(it)
                    }
                }
                assertEquals(ArtStep.entries.take(step.ordinal + 1), seen)
                assertFalse(lines.any { "ART test passed" in it })
            }
        }
    }

    @Test fun fixedCommandsUseOnlyPrivateGuestAndRandomDevice() {
        val tool = File("/app/lib/arm64/libtawcroot.so")
        val guest = TrialRoot(folder.newFolder(), "unused", null)
        for (step in ArtStep.entries) {
            val builder = ArtTrial.command(tool, guest, step, nonce)
            val args = builder.command()
            assertEquals(listOf(tool.path, "-r", guest.root.path, "--host-user", "-b",
                "/dev/urandom:/dev/urandom:ro", "--"), args.take(7))
            assertFalse("LD_PRELOAD" in builder.environment())
            assertEquals(ArtTrial.jars.joinToString(":"), builder.environment()["BOOTCLASSPATH"])
            assertEquals(7, ArtTrial.jars.distinct().size)
            assertEquals(ArtTrial.libraryDirs.joinToString(":"), builder.environment()["LD_LIBRARY_PATH"])
            when (step) {
                ArtStep.LIST -> assertEquals(listOf(LINKER, "--list", DALVIK), args.drop(7))
                ArtStep.VERSION -> assertEquals(listOf(DALVIK, "-XXlib:$ART_FILE", "-showversion"), args.drop(7))
                ArtStep.JAVA -> {
                    assertEquals(DALVIK, args[7])
                    assertTrue("-XXlib:$ART_FILE" in args)
                    assertEquals(listOf("-cp", PROBE_PATH, "OriginProbe", nonce), args.takeLast(4))
                    assertTrue("-Xnoimage-dex2oat" in args)
                }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ArtTrial.command(tool, guest, ArtStep.JAVA, "--init")
        }
    }

    @Test fun generatedImagesStageSevenJarsModulesAndDlopenDependencies() {
        val dir = System.getenv("ORIGIN_FS_FIXTURES")
        assumeTrue(!dir.isNullOrBlank())
        val base = folder.newFolder()
        for (format in listOf("erofs", "ext4")) {
            Arm64Trial.inWorkspace(base) { work ->
                File(requireNotNull(dir), "modules.$format").inputStream().use { input ->
                    val tree = ImageTree.open(RawImage(input.channel, true), true)
                    val stager = TrialStager(work, mutableListOf()) {}
                    val guest = stager.prepare(tree)
                    val root = guest.root
                    assertFalse(File(root, DALVIK).exists())
                    assertThrows(LayoutError::class.java) { stager.prepareArt(tree, ByteArray(112)) }
                    stager.prepareArt(tree, dex)
                    assertArrayEquals(dex, File(root, PROBE_PATH).readBytes())
                    for (path in ArtTrial.jars + listOf(DALVIK, "/system/lib64/libpalette_dep.so",
                        "/apex/com.android.i18n/lib64/libicu_jni.so", "/apex/com.android.i18n/etc/icu/icudt75l.dat",
                        "/apex/com.android.tzdata/etc/tz/tzdata")) assertTrue(path, File(root, path).isFile)
                    assertFalse(File(root, "/apex/com.android.i18n/lib64/liboutside.so").exists())
                    assertFalse(File(root, "/system/bin/init").exists())
                    assertFalse(File(root, "/system/bin/app_process64").exists())
                    assertEquals(listOf("libc.so", "libm.so", "libdl.so"),
                        File(root, "/system/etc/public.libraries.txt").readLines())
                }
            }
            assertTrue(base.listFiles()!!.isEmpty())
        }
    }

    @Test fun onlyApprovedGuestErrorCategoriesReachPreview() {
        assertEquals("native library loading · libjavacore.so", TrialLog.classify(
            "dlopen failed at /data/user/0/PRIVATE/libjavacore.so for 0x4321"))
        assertNull(TrialLog.classify("0xf00 /private/user/file libprivate.so"))
        assertEquals("exit 1 · ART initialization failed",
            TrialResult(1, "Failed to initialize runtime (check log for details)").hint())
        assertThrows(CancellationException::class.java) {
            ArtTrial.assess(nonce, mutableListOf()) { throw CancellationException() }
        }
    }
}
