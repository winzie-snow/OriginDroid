// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

internal fun arm64Header(bytes: ByteArray?): Boolean =
    bytes != null && bytes.size >= 20 && bytes.little().le32(0) == 0x464c457fL &&
        bytes[4] == 2.toByte() && bytes[5] == 1.toByte() && bytes.little().le16(18) == 183

private const val LIMIT = 512L * 1024 * 1024
private const val BUFFER = 128 * 1024

private class GuestInput(private val tree: ImageTree, private val file: DiskNode) : InputStream() {
    private var at = 0L
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (at == file.size) return -1
        val n = minOf(BUFFER, len, (file.size - at).coerceAtMost(BUFFER.toLong()).toInt())
        tree.readFile(file, at, n).copyInto(b, off)
        at += n
        return n
    }
    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255
    }
}

/** Stage only allowlisted runtime modules, never arbitrary ZIP paths. The buffers
 * are anonymous files owned by this operation. No mounts or execution. */
internal class ApexReader(private val scratch: File, private val verified: Boolean,
                          private val progress: (String) -> Unit) {
    private fun <T> temporary(action: (FileChannel) -> T): T {
        val tmp = File.createTempFile("od-module-", ".tmp", scratch)
        try {
            return RandomAccessFile(tmp, "rw").use {
                layout(tmp.delete(), "Unable to isolate module scratch file")
                action(it.channel)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun manifest(bytes: ByteArray, expected: String): Long {
        val message = Wire(ByteBuffer.wrap(bytes))
        var found: String? = null
        var version: Long? = null
        message.fields { tag ->
            when (tag) {
                10 -> { require(found == null); found = message.text() }
                16 -> { require(version == null); version = message.number() }
                else -> return@fields false
            }
            true
        }
        layout(found == expected && (version ?: 0L) > 0L, "Unexpected APEX name or version")
        return requireNotNull(version)
    }

    /** Parse bounded local entries and validate the bytes consumed, including
     * data descriptors. CRC protects against read errors, not signing identity. */
    private fun stage(input: InputStream, name: String, module: String, dest: FileChannel): Long {
        var payload = false
        var version: Long? = null
        var extra = 0L
        var entries = 0
        val buffer = ByteArray(BUFFER)
        ZipInputStream(BufferedInputStream(input, BUFFER)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                layout(++entries <= 64, "Too many APEX entries")
                val target = entry.name == name
                val meta = entry.name == "apex_manifest.pb"
                if (target) {
                    layout(!payload, "Duplicate $name")
                    payload = true
                    if (name == "apex_payload.img")
                        layout(entry.method == ZipEntry.STORED, "Unsupported compressed inner image")
                }
                if (meta) layout(version == null, "Duplicate module manifest")
                val proto = if (meta) ByteArrayOutputStream() else null
                val crc = CRC32()
                var size = 0L
                while (true) {
                    progress("Preparing $module · ${dest.position() / 1048576} MiB")
                    val n = zip.read(buffer)
                    if (n < 0) break
                    layout(n > 0, "APEX read stalled")
                    size += n
                    crc.update(buffer, 0, n)
                    if (target) {
                        layout(size <= LIMIT, "APEX payload exceeds 512 MiB")
                        val chunk = ByteBuffer.wrap(buffer, 0, n)
                        while (chunk.hasRemaining()) layout(dest.write(chunk) > 0, "Short APEX write")
                    } else {
                        extra += n
                        layout(extra <= 4L * 1048576 && (!meta || size <= BUFFER), "APEX metadata exceeds limit")
                        proto?.write(buffer, 0, n)
                    }
                }
                zip.closeEntry()
                layout(entry.size == size && crc.value == entry.crc, "APEX size or CRC mismatch")
                if (proto != null) version = manifest(proto.toByteArray(), module)
            }
        }
        layout(payload && dest.size() in 256..LIMIT && version != null, "Incomplete APEX payload or manifest")
        dest.position(0)
        return requireNotNull(version)
    }

    // Keep the image channel alive only during the caller's read. Both the
    // inspector and the native trial use exactly the same checked staging path.
    fun <T> withModule(tree: ImageTree, file: DiskNode, module: String, capex: Boolean,
                       read: (ImageTree, Long) -> T): T {
        layout((module in setOf("com.android.runtime", "com.android.tzdata") ||
            (verified && (module in FrameworkTrial.modules || module == ZygotePlugin.APEX)) ||
            module in setOf("com.android.art",
                "com.android.i18n", "com.android.conscrypt", STATS_APEX)) &&
            file.regular && file.size in 256..LIMIT, "Unsupported module file")
        fun payload(input: InputStream, expected: Long?): T = temporary { image ->
            val version = stage(input, "apex_payload.img", module, image)
            layout(expected == null || expected == version, "Inner and outer module versions differ")
            val source = RawImage(image, moduleScan = true) { progress("Checking $module files…") }
            read(ImageTree.open(source, verified), version)
        }
        val input = GuestInput(tree, file)
        if (!capex) return payload(input, null)
        return temporary { inner ->
            val outerVersion = stage(input, "original_apex", module, inner)
            payload(Channels.newInputStream(inner), outerVersion)
        }
    }

    fun probe(tree: ImageTree, file: DiskNode, module: String, capex: Boolean): List<String> {
        try {
            return withModule(tree, file, module, capex) { image, version ->
                describe(image, module, version)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LayoutError) {
            return listOf("$module · ${e.message}")
        } catch (_: java.util.zip.ZipException) {
            return listOf("$module · invalid ZIP data or CRC")
        } catch (_: IOException) {
            return listOf("$module · module read or scratch I/O failed")
        } catch (_: RuntimeException) {
            return listOf("$module · unsupported package structure")
        } catch (_: LinkageError) {
            return listOf("$module · decoder unavailable")
        }
    }

    private fun describe(tree: ImageTree, module: String, version: Long): List<String> {
        val results = mutableListOf("$module · version $version · ${tree.format} · payload CRC matches")
        val paths = if (module == "com.android.runtime")
            listOf("bin/linker64", "lib64/bionic/libc.so", "lib64/bionic/libm.so", "lib64/bionic/libdl.so")
        else listOf("lib64/libart.so", "bin/dex2oat64", "bin/artd", "javalib/core-oj.jar")
        for (path in paths) {
            val f = tree.find(path)
            val kind = when {
                f == null -> "not listed"
                !f.regular -> f.type
                path.endsWith(".jar") -> "present"
                else -> {
                    val bytes = tree.prefix(f, 20)
                    when {
                        arm64Header(bytes) -> "ARM64 ELF"
                        bytes == null -> "ABI unchecked"
                        else -> "ARM64 ELF not confirmed"
                    }
                }
            }
            results += "  $path · $kind"
        }
        return results
    }
}
