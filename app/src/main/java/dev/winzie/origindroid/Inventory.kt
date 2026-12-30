// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.concurrent.CancellationException

internal object X100Package {
    const val SIZE = 8939420189L
    const val BUILD = "vivo/PD2309/PD2309:15/AP3A.240905.015.A1/compiler11211803:user/release-keys"
    const val SHA256 = "22faef6940eb6f9df62c1172995593f14a976e436ed0284873fb33cd3cbf3844"
}

private const val SYSTEM_IMAGE = "Standalone system image"
internal val Inspection.canListFiles: Boolean
    get() = recognised && (evidence.build == X100Package.BUILD || format == SYSTEM_IMAGE)

internal fun imagePreview(file: FileChannel): Inspection? {
    if (file.size() !in 2048..MAX_IMAGE) return null
    val first = RawImage(file).read(0, 2048)
    val type = when {
        first.le32(0) == 0xed26ff3aL -> "Android sparse"
        first.le32(1024) == 0xe0f5e1e2L -> "EROFS"
        first.le16(1080) == 0xef53 -> "ext4 candidate"
        else -> return null
    }
    return Inspection(SYSTEM_IMAGE, true, listOf("$type · unverified local image. Select Check Android runtime to read its layout."))
}

internal object Inventory {
    private val targets = listOf("system", "system_ext", "product", "vendor", "odm")
    private const val FOOTER = "Temporary offline checks only. APEX signatures and boot compatibility are unverified. Nothing executed."

    fun inspect(file: FileChannel, scratch: File, progress: (String) -> Unit): List<String> {
        return try {
            if (file.size() >= 4 && RawImage(file).read(0, 4).le32(0) == 0x04034b50L) {
                layout(file.size() == X100Package.SIZE, "Choose the repaired X100 ZIP from Downloads/OriginDroid.")
                val hash = MessageDigest.getInstance("SHA-256")
                val buf = ByteBuffer.allocateDirect(256 * 1024)
                var pos = 0L
                while (pos < X100Package.SIZE) {
                    progress("Checking repaired ZIP · ${pos * 100 / X100Package.SIZE}%")
                    buf.clear()
                    val n = file.read(buf, pos)
                    layout(n > 0, "Incomplete ZIP read")
                    pos += n
                    buf.flip()
                    hash.update(buf)
                }
                val hex = hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
                layout(pos == X100Package.SIZE && hex == X100Package.SHA256,
                    "ZIP differs from the reference. Choose the repaired copy in Downloads/OriginDroid.")
                val e = inspectSeekable(file)?.evidence
                layout(e?.build == X100Package.BUILD && e.layout != null, "X100 manifest unavailable")
                listOf("PD2309 · Android 15 · ZIP matches reference") +
                    fromPayload(file, requireNotNull(e?.layout), scratch, progress) + FOOTER
            } else {
                progress("Reading system image…")
                val raw = RawImage(file, moduleScan = true) { progress("Reading system image…") }
                val sparse = raw.read(0, 4).le32(0) == 0xed26ff3aL
                val tree = ImageTree.open(if (sparse) SparseImage(raw) else raw)
                listOf("Standalone ${if (sparse) "sparse" else "raw"} image · source and checksum unchecked") +
                    AndroidInventory(tree, "system", ApexReader(scratch, false, progress)).report() + FOOTER
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LayoutError) {
            listOf("Inspection stopped · ${e.message}")
        } catch (_: IOException) {
            listOf("Read error. Select a local, seekable ZIP or system.img and check free space.")
        } catch (_: RuntimeException) {
            listOf("Unsupported or incomplete Android image. No files imported.")
        }
    }

    /** Reconstruct only these five partitions, one at a time. No partition names
     * or archive paths are used for temporary filenames. Unlink on open so even
     * abrupt process exit releases the scratch file when its descriptor closes. */
    internal fun fromPayload(file: FileChannel, ota: OtaLayout, scratch: File,
                             progress: (String) -> Unit): List<String> {
        val reader = ImageReader(OtaFile(file, 0, file.size()), ota.firstBlob, ota.blobBytes, 4096)
        val images = targets.map { name ->
            ota.partitions.singleOrNull { it.name == name } ?: throw LayoutError("Missing $name")
        }
        val result = mutableListOf<String>()
        var verified = 0
        var listed = 0
        for (image in images) {
            val name = image.name
            val check = reader.plan(image)
            if (check.reason != null || check.writes.any { it.code != 6 && it.hash == null }) {
                result += "$name · ${check.reason ?: "missing operation digest"}"
                continue
            }
            val size = requireNotNull(image.bytes)
            layout(scratch.usableSpace >= size + 1280L * 1048576, "Allow 10 GB free on internal storage and try again.")
            progress("Preparing $name…")
            val temp = File.createTempFile("inventory-", ".tmp", scratch)
            try {
                RandomAccessFile(temp, "rw").use { handle ->
                    layout(temp.delete(), "Could not isolate temporary image")
                    val output = handle.channel
                    val lines = mutableListOf<String>()
                    if (!reader.verify(image, check, progress, lines, output) || output.size() != size) {
                        result += "$name · verification failed · ${lines.lastOrNull().orEmpty().trim()}"
                        return@use
                    }
                    verified++
                    val message = "Reading $name folders…"
                    progress(message)
                    val tree = ImageTree.open(RawImage(output, moduleScan = true) { progress(message) }, verified = true)
                    result += AndroidInventory(tree, name, ApexReader(scratch, true, progress)).report()
                    listed++
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LayoutError) {
                result += "$name · ${e.message}"
            } catch (_: IOException) {
                result += "$name · image read or scratch space error"
            } catch (_: RuntimeException) {
                result += "$name · unsupported or malformed image"
            } finally {
                if (temp.exists()) temp.delete()
            }
        }
        return listOf("Verified $verified of 5 images · Read $listed of 5 filesystems") + result
    }
}
