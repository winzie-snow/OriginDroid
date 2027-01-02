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

    @Test fun acceptsOnlyBoundedLibraryBasenamesWithOptionalNumericVersion() {
        val version = "@3.2.so"
        for (name in listOf("libc++.so", "libbinder_ndk.so", "android.hardware.camera.device$version",
            "android.hidl.memory@1.0.so", "vendor.example.audio@10.12.so",
            "a".repeat(120) + ".so", "b".repeat(116) + version)) {
            assertTrue(name, TrialElf.libraryName.matches(name))
        }
        for (name in listOf("@1.0.so", "a@.0.so", "a@2.so", "a@1.2.3.4.so", "a@1.2@3.4.so",
            "a@b.so", "a@1.0.so.1", "a@1.0/other.so", "a@1.0:other.so", "a@1.0.so\n",
            "../android.hardware.camera.device$version", "/system/lib64/libc.so", ".so", "a..b.so",
            "a\u0000.so", "á@1.0.so", "a".repeat(121) + ".so", "b".repeat(117) + version)) {
            assertFalse(name, TrialElf.libraryName.matches(name))
        }
    }

    @Test fun versionedHelpersKeepTheSameBasenameAndLengthLimits() {
        val suffix = "@1.0-utils.so"
        for (name in listOf("android.hidl.token$suffix", "vendor.example@12.34-impl-v2_core.so",
            "x".repeat(123 - suffix.length) + suffix)) {
            assertTrue(name, TrialElf.libraryName.matches(name))
        }
        for (name in listOf("a@1.0-.so", "a@1.0--utils.so", "a@1.0-utils-.so", "a@1.0-utils.foo.so",
            "a@1.0-utils@2.0.so", "a@1.0-utils/other.so", "a@1.0-utils:other.so", "a@1.0-utils\\other.so",
            "a@1.0-../utils.so", "a@1.0-utils\u0000.so", "a@1.0-util\ns.so", "a@1.0-útíls.so",
            "a@1-utils.so", "a@1.0utils.so", "a@1.000000-utils.so", "a@1.0.0.1-utils.so",
            "x".repeat(124 - suffix.length) + suffix)) {
            assertFalse(name, TrialElf.libraryName.matches(name))
        }
    }

    @Test fun acceptsAnOptionalNumericPatchAndPreservesTheFullFilename() {
        val suffix = "@2.0.1.so"
        for (name in listOf("libstagefright_bufferpool$suffix", "a@1.2.3.so", "a@1.0.0-utils.so",
            "vendor.codec@12345.12345.12345-impl-v2_core.so", "a".repeat(123 - suffix.length) + suffix)) {
            assertTrue(name, TrialElf.libraryName.matches(name))
        }
        for (name in listOf("lib@2.0..so", "lib@2.0.x.so", "lib@2.0.123456.so", "lib@2.0.1@2.0.so",
            "lib@2.0.-1.so", "lib@2.0.1-.so", "lib@2.0.1--utils.so", "lib@2.0.1+build.so",
            "lib@2.0.1.so.1", "lib@2.0.1/alt.so", "lib@2.0.1:alt.so", "lib@2.0.1\n.so",
            "lib@2.0.1-../alt.so", "lib@2.0.1\u0000.so", "a".repeat(124 - suffix.length) + suffix)) {
            assertFalse(name, TrialElf.libraryName.matches(name))
        }
    }

    @Test fun readsPatchVersionAtEntry21AfterDuplicateRequests() {
        val entries = mutableListOf<Pair<Int, String>>()
        val elf = TrialElf.read(fixture("modules/system/lib64/libcodec2_vndk.so")) { i, dep ->
            entries += i to dep
        }
        val name = "libstagefright_bufferpool@2.0.1.so"
        assertEquals(34, name.length)
        assertEquals(21, entries.size)
        assertEquals(21 to name, entries.last())
        assertTrue(name in elf.needed)
        assertFalse("libstagefright_bufferpool@2.0.so" in elf.needed)
    }

    @Test fun reportsOnlyValidatedEntriesAndKeepsTheOriginalDynamicTableIndex() {
        val bytes = fixture("modules/system/lib64/libgui.so").readBytes()
        val file = folder.newFile()
        val name = "android.hidl.token@1.0-utils.so"
        assertEquals(31, name.length)
        val start = 512 + bytes.little().getLong(256 + 6 * 16 + 8).toInt()
        assertEquals(name, String(bytes, start, name.length, Charsets.US_ASCII))
        val entries = mutableMapOf<Int, String>()
        file.writeBytes(bytes)
        val elf = TrialElf.read(file) { i, dep -> entries[i] = dep }
        assertEquals(name, entries[7])
        assertEquals(7, entries.size)
        assertEquals(6, elf.needed.size)
        assertTrue(name in elf.needed)

        entries.clear()
        bytes[start + name.indexOf('-')] = '/'.code.toByte()
        file.writeBytes(bytes)
        val error = assertThrows(LayoutError::class.java) {
            TrialElf.read(file) { i, dep -> entries[i] = dep }
        }
        assertTrue(requireNotNull(error.message).startsWith("DT_NEEDED #7 · 31 bytes · unexpected byte 0x2f"))
        assertFalse("token" in requireNotNull(error.message))
        assertFalse(7 in entries)
    }

    @Test fun versionedDependencyErrorsIdentifyTheEntryWithoutEchoingRejectedBytes() {
        // The generated camera record contains exactly one DT_NEEDED entry.
        val data = fixture("modules/system/lib64/android.hardware.camera.device@3.2.so").readBytes()
        val file = folder.newFile()
        file.writeBytes(data)
        assertEquals(setOf("android.hardware.camera.common@1.0.so"), TrialElf.read(file).needed)
        fun rejected(value: String, expected: String) {
            val copy = data.clone()
            val bytes = value.toByteArray()
            bytes.copyInto(copy, 513)
            copy[513 + bytes.size] = 0
            copy.little().putLong(296, 2L + bytes.size) // DT_STRSZ, including both NULs
            file.writeBytes(copy)
            val error = assertThrows(LayoutError::class.java) { TrialElf.read(file) }
            val message = requireNotNull(error.message)
            assertTrue(message, message.startsWith("DT_NEEDED #1 · ") && expected in message)
            assertFalse("private" in message)
        }
        rejected("../private.so", "byte 0x2f at offset 2")
        rejected("private@host.so", "@major.minor")
        rejected("lib@12.0.1.2-private.so", "shape @##.#.#.#-xxxxxxx")
        rejected("lib@1.0.abcdef-private.so", "shape @#.#.xxxxxx-xxxxxxx")
        rejected("lib@2.0.1@private.so", "multiple @ markers")
        rejected("lib@2.0.1/private.so", "byte 0x2f at offset 9")
        rejected("private\nbad.so", "byte 0x0a at offset 7")
        rejected("private.so.1", "missing .so suffix")
        rejected("private" + "a".repeat(120) + ".so", "exceeds 123 bytes")
        rejected("private" + "a".repeat(190), "unterminated")
        rejected("", "empty library name")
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
