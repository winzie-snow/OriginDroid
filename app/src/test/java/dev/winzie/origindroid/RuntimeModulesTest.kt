// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException

class RuntimeModulesTest {
    @get:Rule val folder = TemporaryFolder()

    private fun fixture(name: String): File {
        val dir = System.getenv("ORIGIN_FS_FIXTURES")
        assumeTrue(!dir.isNullOrBlank())
        return File(requireNotNull(dir), name)
    }

    @Test fun headerRequiresELF64LittleEndianAndAarch64() {
        val h = ByteArray(20)
        h.little().putInt(0, 0x464c457f).put(4, 2).put(5, 1).putShort(18, 183)
        assertTrue(arm64Header(h))
        assertFalse(arm64Header(h.copyOf(19)))
        for (index in listOf(0, 4, 5, 18, 19)) {
            assertFalse(arm64Header(h.copyOf().apply { this[index] = 42 }))
        }
    }

    @Test fun compressedErofsReadsStartupFilesAndStagesBothApexImages() {
        val scratch = folder.newFolder()
        for (name in listOf("modules.erofs", "large.erofs", "legacy.erofs")) {
            fixture(name).inputStream().use { input ->
                val tree = ImageTree.open(RawImage(input.channel, true), verified = true)
                assertEquals("compressed", tree.find("system/bin/init")?.encoding)
                val reader = ApexReader(scratch, true) {}
                val report = AndroidInventory(tree, "system", reader).report().joinToString("\n")
                for (expected in listOf("bin/init · ARM64 ELF", "bin/app_process64 · ARM64 ELF",
                    "symlink → /apex/com.android.runtime/bin/linker64", "ro.build.version.sdk=35",
                    "ro.zygote=zygote64", "zygote app_process64 starts system_server",
                    "com.android.art · version 7 · ext4 · payload CRC matches",
                    "com.android.runtime · version 7 · EROFS · payload CRC matches",
                    "lib64/libart.so · ARM64 ELF", "lib64/bionic/libc.so · ARM64 ELF",
                    "bin/linker64 · ARM64 ELF", "bin/dex2oat64 · ARM64 ELF")) {
                    assertTrue("$name missing $expected in $report", expected in report)
                }
                assertFalse("PRIVATE_FIXTURE" in report)
                val vendor = AndroidInventory(tree, "vendor").report().joinToString("\n")
                assertTrue(vendor, "android.hardware.graphics.composer3" in vendor)
                val path = "system/apex/com.android.runtime.apex"
                val file = requireNotNull(tree.find(path))
                val src = fixture("modules/$path").readBytes()
                assertEquals(src.size.toLong(), file.size)
                for (at in src.indices step 131071) {
                    val end = minOf(src.size, at + 131071)
                    assertArrayEquals(src.copyOfRange(at, end), tree.readFile(file, at.toLong(), end - at))
                }
                assertEquals(0L, input.channel.position())
                assertEquals(0, requireNotNull(scratch.list()).size)
            }
        }
    }

    @Test fun nestedArchivesCheckManifestIdentityVersionsAndCrcThenDiscardScratch() {
        val scratch = folder.newFolder()
        fixture("modules.erofs").inputStream().use { input ->
            val tree = ImageTree.open(RawImage(input.channel, true), verified = true)
            val reader = ApexReader(scratch, true) {}
            fun entry(path: String) = requireNotNull(tree.find("system/apex/$path"))
            fun check(path: String, module: String = "com.android.art") =
                reader.probe(tree, entry(path), module, path.endsWith(".capex")).joinToString("\n")
            val good = check("compressed7.capex")
            assertTrue(good, "lib64/libart.so · ARM64 ELF" in good)
            assertTrue("versions differ" in check("compressed8.capex"))
            assertTrue("Unexpected APEX name" in check("com.android.runtime.apex"))
            val damaged = check("damaged.apex", "com.android.runtime")
            assertTrue(damaged, "CRC" in damaged && "matches" !in damaged)
            val cancel = ApexReader(scratch, true) { throw CancellationException() }
            assertThrows(CancellationException::class.java) {
                cancel.probe(tree, entry("compressed7.capex"), "com.android.art", true)
            }
        }
        assertEquals(0, requireNotNull(scratch.list()).size)
    }

    @Test fun standaloneImagesReadExtentsButNeverEnableTheNativeErofsDecoder() {
        val scratch = folder.newFolder()
        for (name in listOf("modules.ext4", "modules.erofs")) {
            fixture(name).inputStream().use { input ->
                val report = Inventory.inspect(input.channel, scratch) {}.joinToString("\n")
                assertTrue(report, "source and checksum unchecked" in report)
                if (name.endsWith("ext4")) {
                    assertTrue(report, "lib64/libart.so · ARM64 ELF" in report)
                    assertTrue(report, "lib64/bionic/libc.so · ABI unchecked" in report)
                } else {
                    assertTrue(report, "bin/init · compressed, ABI unchecked" in report)
                    assertFalse(report, "lib64/libart.so · ARM64 ELF" in report)
                }
            }
        }
        assertEquals(0, requireNotNull(scratch.list()).size)
    }

    @Test fun callbackCancellationPropagatesWithoutDeliveringPartialData() {
        fixture("modules.erofs").inputStream().use { input ->
            var cancel = false
            val disk = RawImage(input.channel, true) { if (cancel) throw CancellationException() }
            val tree = ImageTree.open(disk, verified = true)
            val file = requireNotNull(tree.find("system/bin/init"))
            cancel = true
            assertThrows(CancellationException::class.java) { tree.prefix(file, 20) }
            cancel = false
            assertTrue(arm64Header(tree.prefix(file, 20)))
        }
    }
}
