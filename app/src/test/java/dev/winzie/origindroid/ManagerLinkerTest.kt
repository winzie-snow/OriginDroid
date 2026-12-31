// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ManagerLinkerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun selectionSeparatesMissingEntryMissingInterpreterAndUnsupportedPath() {
        for (linker in ManagerLinker.entries) {
            val report = mutableListOf<String>()
            assertEquals(linker, ManagerLinker.select(TrialElf(linker.path, emptySet(), true), report))
            assertTrue(report.single().contains("PT_INTERP ${linker.path} · executable entry"))
        }
        fun rejection(path: String?, entry: Boolean = true): String {
            val report = mutableListOf<String>()
            val error = assertThrows(LayoutError::class.java) {
                ManagerLinker.select(TrialElf(path, emptySet(), entry), report)
            }
            return report.single() + " " + error.message
        }
        assertTrue("invalid entry" in rejection(BOOT_LINKER, false))
        assertTrue("no PT_INTERP" in rejection(null))
        assertTrue("/vendor/bin/linker64" in rejection("/vendor/bin/linker64"))
        for (path in listOf("/data/private_file", "/system/../private_file", "/system/bin/ld\nprivate_file")) {
            val reason = rejection(path)
            assertTrue("hidden" in reason && "private_file" !in reason)
        }
    }

    @Test fun bootstrapRequiresTheExpectedLibrariesWithoutDuplicatesOrMixedBionic() {
        val libc = "libc.so => $BOOT_BIONIC/libc.so (0xa)\n"
        val binder = "libbinder.so => /system/lib64/libbinder.so (0xb)\n"
        val listing = libc + binder + "libdl.so => $BOOT_BIONIC/libdl.so (0xc)\n"
        BinderTrial.checkListing(TrialResult(0, listing), ManagerLinker.BOOTSTRAP)
        for (bad in listOf(listing.replace(BOOT_BIONIC, BIONIC), listing + libc, binder,
                listing.replace("$BOOT_BIONIC/libdl.so", "$BIONIC/libdl.so"),
                listing.replace("/system/lib64/libbinder.so", "/vendor/lib64/libbinder.so"))) {
            assertThrows(LayoutError::class.java) {
                BinderTrial.checkListing(TrialResult(0, bad), ManagerLinker.BOOTSTRAP)
            }
        }
        assertThrows(LayoutError::class.java) {
            BinderTrial.checkListing(TrialResult(0, listing), ManagerLinker.APEX)
        }
        assertThrows(LayoutError::class.java) {
            BinderTrial.checkListing(TrialResult(0, listing, "using default configuration instead"), ManagerLinker.BOOTSTRAP)
        }
    }

    @Test fun onlyTheManagerAndItsListingSeeTheBootstrapConfig() {
        val guest = TrialRoot(folder.newFolder(), "", null)
        val session = folder.newFolder()
        val trial = BinderTrial(guest, folder.newFolder(), folder.newFolder(), mutableListOf()) {}
        val bind = File(guest.root, BOOT_CONFIG_DIR).absolutePath + ":/linkerconfig:ro"
        for (step in listOf(BinderStep.SERVICE, BinderStep.LIST)) {
            for (linker in ManagerLinker.entries) {
                val b = trial.command(step, session, linker = linker)
                val args = b.command()
                assertEquals(linker == ManagerLinker.BOOTSTRAP, bind in args)
                assertFalse("LD_LIBRARY_PATH" in b.environment())
                val action = args.drop(args.indexOf("--") + 1)
                if (step == BinderStep.LIST) assertEquals(listOf(linker.path, "--list", MANAGER), action)
                else assertEquals(listOf(MANAGER), action)
            }
            assertThrows(IllegalArgumentException::class.java) { trial.command(step, session) }
        }
        assertFalse(bind in trial.command(BinderStep.QUERY, session).command())
        assertThrows(IllegalArgumentException::class.java) {
            trial.command(BinderStep.QUERY, session, linker = ManagerLinker.BOOTSTRAP)
        }
    }

    private fun fixture(image: String, check: (TrialStager, ImageTree, File, File) -> Unit) {
        val dir = System.getenv("ORIGIN_FS_FIXTURES")
        assumeTrue(!dir.isNullOrBlank())
        val files = File(requireNotNull(dir))
        val base = folder.newFolder()
        Arm64Trial.inWorkspace(base) { work ->
            File(files, image).inputStream().use { input ->
                val tree = ImageTree.open(RawImage(input.channel, true), true)
                val stager = TrialStager(work, mutableListOf()) {}
                val root = stager.prepare(tree).root
                stager.prepareArt(tree, "dex\n039\u0000".toByteArray() + ByteArray(104), true)
                stager.prepareBinder(tree, File(files, "probe.elf").readBytes())
                check(stager, tree, root, files)
            }
        }
        assertTrue(base.listFiles()!!.isEmpty())
    }

    @Test fun bootstrapStagingKeepsTheOrdinaryConfigAndRuntimeIntact() {
        for (format in listOf("erofs", "ext4")) fixture("manager.$format") { stager, tree, root, files ->
            val apex = File(root, "$BIONIC/libc.so").readBytes()
            val config = File(root, ART_CONFIG).readText()
            val linker = stager.prepareManager(tree, "fixture".toByteArray())
            assertEquals(ManagerLinker.BOOTSTRAP, linker)
            assertArrayEquals(File(files, "manager.elf").readBytes(), File(root, MANAGER).readBytes())
            assertArrayEquals(File(files, "boot-bin/linker64").readBytes(), File(root, BOOT_LINKER).readBytes())
            for (name in listOf("libc.so", "libm.so", "libdl.so")) {
                val lib = File(root, "$BOOT_BIONIC/$name")
                assertArrayEquals(File(files, "boot-lib/$name").readBytes(), lib.readBytes())
                assertFalse(Files.getPosixFilePermissions(lib.toPath()).any { it.name.endsWith("_WRITE") })
            }
            assertFalse(apex.contentEquals(File(root, "$BOOT_BIONIC/libc.so").readBytes()))
            assertArrayEquals(apex, File(root, "$BIONIC/libc.so").readBytes())
            assertEquals(config, File(root, ART_CONFIG).readText())
            val special = File(root, "$BOOT_CONFIG_DIR/ld.config.txt").readText()
            assertTrue("search.paths = $BOOT_BIONIC:/system/lib64:" in special)
            assertFalse(BIONIC in special || root.path in special)
        }
    }

    @Test fun rejectedBootstrapInputsCannotUseTheOrdinaryRuntimeAsFallback() {
        for ((name, reason) in mapOf("bad-linker" to "standalone ARM64 bootstrap linker",
                "missing-libc" to "Missing guest file $BOOT_BIONIC/libc.so", "symlink" to "symlink unsupported")) {
            fixture("manager-$name.erofs") { stager, tree, root, _ ->
                val error = assertThrows(LayoutError::class.java) {
                    stager.prepareManager(tree, "fixture".toByteArray())
                }
                assertTrue(error.message, reason in error.message.orEmpty())
                assertTrue(File(root, "$BIONIC/libc.so").isFile)
                assertFalse(File(root, BOOT_CONFIG_DIR).exists())
            }
        }
    }
}
