// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InventoryTest {
    @get:Rule val folder = TemporaryFolder()
    private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
    private fun disk(data: ByteArray) = folder.newFile().apply { writeBytes(data) }
    private fun read(file: File) = file.inputStream().use { input ->
        assertTrue(requireNotNull(imagePreview(input.channel)).canListFiles)
        val result = Inventory.inspect(input.channel, folder.root) {}.joinToString("\n")
        assertEquals(0L, input.channel.position())
        result
    }

    // Compact and extended inodes, inline directories, xattrs, a flat data
    // block, symlink and a metadata-only compressed entry.
    private fun erofs(): ByteArray {
        val data = ByteArray(12288)
        val buf = data.little()
        buf.putInt(1024, 0xe0f5e1e2.toInt()).put(1036, 12).putShort(1038, 0)
        buf.putInt(1060, 3).putInt(1064, 1)
        fun dir(vararg entries: Pair<Int, String>): ByteArray {
            val first = entries.size * 12
            val table = ByteArray(first + entries.sumOf { it.second.length }).little()
            var p = first
            entries.forEachIndexed { i, (id, name) ->
                table.putLong(i * 12, id.toLong()).putShort(i * 12 + 8, p.toShort())
                name.toByteArray().copyInto(table.array(), p)
                p += name.length
            }
            return table.array()
        }
        fun inode(id: Int, kind: Int, content: ByteArray, fmt: Int = 4) {
            val p = 4096 + id * 32
            buf.putShort(p, fmt.toShort()).putShort(p + 2, 1).putShort(p + 4, kind.toShort())
            buf.putLong(p + 8, content.size.toLong())
            val start = if (fmt == 0) { buf.putInt(p + 16, 2); 8192 }
                else p + (if (fmt and 1 != 0) 64 else 32) + 12
            content.copyInto(data, start)
        }
        inode(0, 0x4000, dir(0 to ".", 0 to "..", 8 to "system", 16 to "init"), 5)
        inode(8, 0x4000, dir(24 to "apex", 32 to "bin", 40 to "build.prop", 48 to "priv-app"))
        inode(16, 0xa000, "/system/bin/init".toByteArray())
        inode(24, 0x4000, dir(56 to "com.android.art.apex", 64 to "com.android.runtime.capex"))
        inode(32, 0x4000, dir(72 to "init", 80 to "app_process64"), 0)
        inode(40, 0x8000, "ro.build.version.sdk=35\nprivate.key=PRIVATE_FIXTURE\n".toByteArray())
        inode(48, 0x4000, dir(88 to "ExampleLauncher"))
        inode(56, 0x8000, ByteArray(10), 2)
        inode(64, 0x8000, ByteArray(10), 6)
        val elf = byteArrayOf(127, 69, 76, 70, 2, 1) + ByteArray(12) + byteArrayOf(-73, 0)
        inode(72, 0x8000, elf)
        inode(80, 0xa000, "/outside".toByteArray())
        inode(88, 0x4000, dir(96 to "ExampleLauncher.apk"))
        inode(96, 0x8000, ByteArray(10))
        return data
    }

    @Test fun walksErofsWithoutFollowingLinksOrReadingCompressedFileBodies() {
        val image = erofs()
        val file = disk(image)
        val report = read(file)
        for (s in listOf("system · EROFS", "contains /system", "/init symlink", "bin/init · ARM64 ELF",
                "app_process64 · symlink", "com.android.runtime.capex (compressed)", "com.android.art.apex",
                "ro.build.version.sdk=35", "priv-app/ExampleLauncher/ExampleLauncher.apk"))
            assertTrue(report, s in report)
        assertFalse("PRIVATE_FIXTURE" in report || "/outside" in report)
        assertArrayEquals(image, file.readBytes())
    }

    @Test fun rejectsOutOfBoundsAndMalformedMetadata() {
        for ((offset, value) in listOf(1064 to Int.MAX_VALUE, 1104 to 128,
            4096 + 64 + 12 + 8 to 9999, 4096 + 64 + 12 + 24 to Int.MAX_VALUE,
            4096 + 32 * 32 + 16 to 4)) {
            val image = erofs()
            image.little().putInt(offset, value)
            assertTrue(read(disk(image)).startsWith("Inspection stopped"))
        }
    }

    private fun sparse(): ByteArray {
        val image = erofs()
        val b = ByteBuffer.allocate(28 + 4 * 12 + image.size + 8).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0xed26ff3a.toInt()).putShort(1).putShort(0).putShort(28).putShort(12)
            .putInt(4096).putInt(5).putInt(4).putInt(0)
        fun chunk(type: Int, count: Int, size: Int) {
            b.putShort(type.toShort()).putShort(0).putInt(count).putInt(12 + size)
        }
        chunk(0xcac1, 3, image.size); b.put(image)
        chunk(0xcac2, 1, 4); b.putInt(0x04030201)
        chunk(0xcac3, 1, 0)
        chunk(0xcac4, 0, 4); b.putInt(0)
        return b.array()
    }

    @Test fun sparseReaderMapsBoundariesAndRejectsWrongLengths() {
        val bytes = sparse()
        val file = disk(bytes)
        assertTrue("com.android.art.apex" in read(file))
        file.inputStream().use {
            val source = SparseImage(RawImage(it.channel))
            assertArrayEquals(byteArrayOf(0, 0, 1, 2, 3, 4), source.read(12286, 6).array())
            assertArrayEquals(byteArrayOf(3, 4, 0, 0), source.read(16382, 4).array())
            assertThrows(LayoutError::class.java) { source.read(20480, 1) }
        }
        for (offset in listOf(12, 16, 20, 28, 36)) {
            val bad = bytes.clone()
            bad.little().putInt(offset, -1)
            assertTrue(read(disk(bad)).startsWith("Inspection stopped"))
        }
    }

    @Test fun reconstructsVerifiedOtaTargetsOneAtATimeAndCleansScratch() {
        val image = erofs()
        val data = image.copyOfRange(0, 4096)
        val frame = byteArrayOf(40, -75, 47, -3, 96, 0, 15, 1, -128, 0) + data
        val raw = image.copyOfRange(4096, image.size)
        val file = disk(raw + frame)
        val tmp = folder.newFolder()
        val targets = listOf("system", "system_ext", "product", "vendor", "odm").map { targetName ->
            ImagePlan().apply {
                this.name = targetName
                bytes = 16384L
                hash = this@InventoryTest.hash(image + ByteArray(4096))
                writes.add(Write(0, 0, raw.size.toLong(), this@InventoryTest.hash(raw), 1, 2, true, false))
                writes.add(Write(14, raw.size.toLong(), frame.size.toLong(), this@InventoryTest.hash(frame), 0, 1, true, false))
                writes.add(Write(6, 0, 0, null, 3, 1, true, false))
            }
        }
        val ota = OtaLayout(0, file.length(), targets + ImagePlan().apply { name = "boot" })
        file.inputStream().use { input ->
            fun run(progress: (String) -> Unit = {}) =
                Inventory.fromPayload(input.channel, ota, tmp, progress).joinToString("\n")
            val all = run()
            assertTrue(all, "Verified 5 of 5 images · Read 5 of 5 filesystems" in all)
            assertTrue("bin/init · ARM64 ELF" in all)
            assertFalse("boot ·" in all)
            targets[0].hash = ByteArray(32)
            val failed = run()
            assertTrue(failed, "Verified 4 of 5 images · Read 4 of 5 filesystems" in failed)
            assertTrue("system · verification failed" in failed)
            assertFalse("bin/init · ARM64 ELF" in failed)
            assertThrows(CancellationException::class.java) {
                run { if (it.startsWith("Checking system")) throw CancellationException() }
            }
            assertEquals(0, requireNotNull(tmp.list()).size)
            assertArrayEquals(raw + frame, file.readBytes())
        }
    }

    @Test fun rejectsWrongZipBeforeCreatingScratch() {
        val file = disk(byteArrayOf(80, 75, 3, 4) + ByteArray(2048))
        val tmp = folder.newFolder()
        file.inputStream().use { input ->
            val result = Inventory.inspect(input.channel, tmp) {}
            assertTrue(result.single().startsWith("Inspection stopped"))
        }
        assertEquals(0, requireNotNull(tmp.list()).size)
    }

    @Test fun readsIndependentMkfsImagesWithMultipleDirectoryBlocks() {
        val dir = System.getenv("ORIGIN_FS_FIXTURES")
        assumeTrue(!dir.isNullOrBlank())
        for (kind in listOf("erofs", "ext4")) {
            val report = read(File(requireNotNull(dir), "system.$kind"))
            for (s in listOf("contains /system", "/init symlink", "com.android.runtime (directory)",
                "com.android.art.capex", "services.jar", "init.zygote64.rc", "ExampleSystemUI.apk"))
                assertTrue("$kind missing $s in $report", s in report)
            assertFalse("PRIVATE_FIXTURE" in report)
            if (kind == "ext4") assertTrue(report, "ro.build.version.sdk=35" in report)
        }
    }
}
