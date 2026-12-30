// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Arm64TrialTest {
    @get:Rule val folder = TemporaryFolder()

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).trialHex()
    private fun fixture(name: String): File {
        val dir = System.getenv("ORIGIN_FS_FIXTURES")
        assumeTrue(!dir.isNullOrBlank())
        return File(requireNotNull(dir), name)
    }

    @Test fun stagesCompressedApexAndRecursiveLibrariesWithoutFollowingLinks() {
        val base = folder.newFolder()
        for (name in listOf("modules.erofs", "modules.ext4")) {
            Arm64Trial.inWorkspace(base) { work ->
                val lines = mutableListOf<String>()
                val guest = fixture(name).inputStream().use { source ->
                    val tree = ImageTree.open(RawImage(source.channel, true), true)
                    TrialStager(work, lines) {}.prepare(tree)
                }
                val root = guest.root
                assertNull(guest.incomplete)
                assertEquals(sha(fixture("art/lib64/libart.so").readBytes()), guest.artHash)
                assertEquals(guest.artHash, sha(File(root, ART_FILE).readBytes()))
                assertArrayEquals(fixture("runtime/bin/linker64").readBytes(), File(root, INTERP).readBytes())
                assertFalse(Files.isSymbolicLink(File(root, INTERP).toPath()))
                assertTrue(File(root, "system/lib64/libtwo.so").isFile)
                assertTrue(lines.any { "4 libraries" in it })
                assertFalse(File(root, "system/bin/init").exists())
                assertFalse(File(root, "vendor").exists())
            }
            assertEquals(0, requireNotNull(base.list()).size)
        }
    }

    @Test fun elfParserRejectsWrongArchInvalidSegmentsAndLibraryPaths() {
        val data = fixture("modules/system/bin/toybox").readBytes()
        val file = folder.newFile()
        file.writeBytes(data)
        val elf = TrialElf.read(file)
        assertEquals(INTERP, elf.interpreter)
        assertEquals(setOf("libone.so", "libc.so"), elf.needed)
        assertTrue(elf.entry)
        for (bad in listOf(data.copyOf(42), data.clone().apply { this[18] = 62 },
            data.clone().apply { little().putLong(32, Long.MAX_VALUE) },
            data.clone().apply { little().putLong(264, Long.MAX_VALUE) },
            data.clone().apply { this[514] = '/'.code.toByte() })) {
            file.writeBytes(bad)
            assertThrows(LayoutError::class.java) { TrialElf.read(file) }
        }
    }

    @Test fun temporaryTreeIsCleanedAfterCancellationWithoutFollowingLinks() {
        val base = folder.newFolder()
        val safe = folder.newFile().apply { writeText("keep") }
        assertThrows(CancellationException::class.java) {
            Arm64Trial.inWorkspace(base) { work ->
                Files.createSymbolicLink(File(work, "link").toPath(), safe.toPath())
                throw CancellationException()
            }
        }
        assertEquals("keep", safe.readText())
        assertEquals(0, requireNotNull(base.list()).size)
    }

    private val trial = TrialRoot(File("/example/rootfs"), "a".repeat(64), null)
    private fun output(step: TrialStep) = when (step) {
        TrialStep.LINK -> "Usage: $LINKER [--list] PROGRAM [ARGS-FOR-PROGRAM...]\n"
        TrialStep.LIST -> "\tlibc.so => $BIONIC/libc.so (0x12345678)\n"
        TrialStep.READ -> "${trial.artHash}  $ART_FILE\n"
    }

    @Test fun trialRequiresAllThreeResultsAndStopsAtFirstMismatch() {
        val report = mutableListOf<String>()
        Arm64Trial.assess(trial, report) { TrialResult(0, output(it)) }
        assertEquals("ARM64 file test passed", report.last())
        for (step in TrialStep.entries) {
            for (bad in listOf(TrialResult(0, ""), TrialResult(1, output(step)),
                    TrialResult(0, "libc.so => /system/lib64/libc.so (0x123)"),
                    TrialResult(0, "${trial.artHash}  /different/file"))) {
                val seen = mutableListOf<TrialStep>()
                val lines = mutableListOf<String>()
                assertThrows(LayoutError::class.java) {
                    Arm64Trial.assess(trial, lines) {
                        seen += it
                        if (it == step) bad else TrialResult(0, output(it))
                    }
                }
                assertEquals(step, seen.last())
                assertFalse(lines.any { it.contains("test passed") })
            }
        }
        val messages = mutableListOf<String>()
        assertThrows(LayoutError::class.java) {
            Arm64Trial.assess(TrialRoot(trial.root, trial.artHash, "missing"), messages) {
                assertEquals(TrialStep.LINK, it)
                TrialResult(0, output(it))
            }
        }
        assertEquals(1, messages.size)
    }

    @Test fun commandHasNoShellExternalBindsOrInheritedSearchPaths() {
        val tool = File("/app/lib/arm64/libtawcroot.so")
        for (step in TrialStep.entries) {
            val builder = Arm64Trial.command(tool, trial, step)
            assertEquals(listOf(tool.path, "-r", trial.root.path, "--host-user", "--") + step.argv,
                builder.command())
            assertEquals(trial.root, builder.directory())
            assertEquals("$BIONIC:/system/lib64", builder.environment()["LD_LIBRARY_PATH"])
            assertFalse("LD_PRELOAD" in builder.environment())
        }
        val hint = TrialResult(1, "private/FILES/a/b/person CANNOT LINK EXECUTABLE library libmissing.so not found").hint()
        assertTrue("libmissing.so" in hint)
        assertFalse("person" in hint)
    }

    @Test fun genericZipSnapshotRequiresExactHashAndReadsOnlySystem() {
        val dir = folder.newFolder()
        val zip = folder.newFile()
        val img = ByteArray(315000) { (it % 193).toByte() }
        ZipOutputStream(zip.outputStream()).use { stream ->
            for (name in listOf("system.img", "vbmeta.img")) {
                stream.putNextEntry(ZipEntry(name))
                stream.write(img)
                stream.closeEntry()
            }
        }
        val expected = sha(zip.readBytes())
        zip.inputStream().use { input ->
            assertEquals(TrialSource.AOSP, inspectSeekable(input.channel)?.trialSource)
            RandomAccessFile(folder.newFile(), "rw").use { dest ->
                assertThrows(LayoutError::class.java) {
                    TrialImages.readGsi(input.channel, dest.channel, dir, "wrong") {}
                }
                assertEquals(0L, dest.length())
                assertThrows(CancellationException::class.java) {
                    TrialImages.readGsi(input.channel, dest.channel, dir, expected) { throw CancellationException() }
                }
                assertThrows(LayoutError::class.java) {
                    TrialImages.withSystem(TrialSource.AOSP, input.channel, dir, mutableListOf(), {}) {
                        fail("Unverified GSI reached staging")
                    }
                }
                TrialImages.readGsi(input.channel, dest.channel, dir, expected) {}
                assertEquals(img.size.toLong(), dest.length())
                dest.seek(0)
                assertArrayEquals(img, ByteArray(img.size).also { dest.readFully(it) })
            }
            assertEquals(0L, input.channel.position())
        }
        assertEquals(0, requireNotNull(dir.list()).size)
        assertNull(Inspection("Standalone system image", true).trialSource)
        assertNull(Inspection("ZIP package", true).trialSource)
    }
}
