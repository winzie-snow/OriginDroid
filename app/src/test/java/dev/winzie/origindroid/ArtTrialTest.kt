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
            assertEquals("/apex/com.android.os.statsd/lib64", ArtTrial.libraryDirs.last())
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
                    val report = mutableListOf<String>()
                    val stager = TrialStager(work, report) {}
                    val guest = stager.prepare(tree)
                    val root = guest.root
                    assertFalse(File(root, DALVIK).exists())
                    assertFalse(File(root, STATS_LIB64).exists())
                    assertThrows(LayoutError::class.java) { stager.prepareArt(tree, ByteArray(112)) }
                    stager.prepareArt(tree, dex)
                    assertEquals(1, report.count { it.startsWith("$STATS_APEX · version") })
                    assertTrue("libart.so → $STATS_LIB64/libstatspull.so · ARM64 ELF" in report)
                    assertTrue("libstatspull.so → $STATS_LIB64/libstatssocket.so · ARM64 ELF" in report)
                    for (name in ArtTrial.statsLibraries) {
                        assertArrayEquals(File(dir, "stats/lib64/$name").readBytes(),
                            File(root, "$STATS_LIB64/$name").readBytes())
                        assertFalse(File(root, "system/lib64/$name").exists())
                    }
                    assertTrue(File(root, "system/lib64/libstats_testdep.so").isFile)
                    assertFalse(File(root, "$STATS_LIB64/libunrelated.so").exists())
                    assertFalse(File(root, "/apex/$STATS_APEX/bin/statsd").exists())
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

    private fun statsCase(name: String, check: (TrialStager, ImageTree, File, List<String>) -> Unit) {
        val dir = System.getenv("ORIGIN_FS_FIXTURES")
        assumeTrue(!dir.isNullOrBlank())
        val base = folder.newFolder()
        Arm64Trial.inWorkspace(base) { work ->
            File(requireNotNull(dir), "stats-$name.erofs").inputStream().use { input ->
                val tree = ImageTree.open(RawImage(input.channel, true), true)
                val report = mutableListOf<String>()
                val stager = TrialStager(work, report) {}
                val guest = stager.prepare(tree)
                check(stager, tree, guest.root, report)
            }
        }
        assertTrue(base.listFiles()!!.isEmpty())
    }

    @Test fun regularSystemCopiesNeedNoStatsModule() = statsCase("system") { stager, tree, root, report ->
        stager.prepareArt(tree, dex)
        assertFalse(File(root, STATS_LIB64).exists())
        assertTrue("libart.so → /system/lib64/libstatspull.so · ARM64 ELF" in report)
        assertTrue(File(root, "system/lib64/libstatssocket.so").isFile)
    }

    @Test fun capexAliasRequiresCanonicalManifestAndNeverFollowsSystemLink() =
        statsCase("alias") { stager, tree, root, report ->
            stager.prepareArt(tree, dex)
            assertTrue(report.any { it.startsWith("$STATS_APEX · version 7") })
            assertTrue(File(root, "$STATS_LIB64/libstatspull.so").isFile)
            assertFalse(File(root, "system/lib64/libstatspull.so").exists())
        }

    @Test fun statsFailuresIdentifyRequesterWithoutFollowingLinksOrSubstitutingFiles() {
        for ((name, reason) in mapOf("missing" to "$STATS_APEX missing", "ambiguous" to "multiple packages",
            "wrong-name" to "Unexpected APEX name", "symlink" to "missing regular guest file",
            "wrong-abi" to "Expected an ARM64")) {
            statsCase(name) { stager, tree, root, report ->
                val failure = assertThrows(LayoutError::class.java) { stager.prepareArt(tree, dex) }
                assertTrue("$name · ${failure.message}", reason in failure.message.orEmpty())
                assertTrue(report.any { it.startsWith("libart.so needs libstatspull.so") })
                assertFalse(report.any { "/outside/" in it })
                assertFalse(File(root, PROBE_PATH).exists())
            }
        }
    }

    @Test fun stderrCannotProveJavaEntryOrTurnAnAbortIntoAPass() {
        val report = mutableListOf<String>()
        val error = assertThrows(LayoutError::class.java) {
            ArtTrial.assess(nonce, report) {
                if (it == ArtStep.JAVA) TrialResult(134, "", "$ok\nlibc.so JNI_CreateJavaVM")
                else valid(it)
            }
        }
        assertEquals("Java thread test · exit 134 · possible SIGABRT", error.message)
        assertTrue("Java · no main entry marker received" in report)
        assertFalse(report.any { "entered" in it || "passed" in it })
        assertThrows(LayoutError::class.java) {
            ArtTrial.assess(nonce, mutableListOf()) {
                if (it == ArtStep.JAVA) TrialResult(0, "", ok) else valid(it)
            }
        }
        assertEquals("exit 1 · ART initialization failed",
            TrialResult(1, "Failed to initialize runtime (check log for details)").hint())
        assertThrows(CancellationException::class.java) {
            ArtTrial.assess(nonce, mutableListOf()) { throw CancellationException() }
        }
    }
}
