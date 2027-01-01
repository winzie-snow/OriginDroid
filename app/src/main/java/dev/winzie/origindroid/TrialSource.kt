// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile

internal const val GSI_ZIP = "System image ZIP candidate"
internal enum class TrialSource { X100, AOSP }
internal val Inspection.trialSource: TrialSource?
    get() = when {
        !recognised -> null
        evidence.build == X100Package.BUILD && evidence.layout != null -> TrialSource.X100
        format == GSI_ZIP -> TrialSource.AOSP
        else -> null
    }

internal fun ByteArray.trialHex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

internal object TrialImages {
    // developer.android.com/topic/generic-system-image/releases, Android 15 QPR2,
    // aosp_arm64-exp-BP1A.250405.005.C1-13151952-61d23231.zip (no GMS).
    private const val GOOGLE_SHA256 = "61d232315ad773bd4820c76c175efe6a61cd8a9a257508db588032be213e15f7"
    private const val RESERVE = TrialBudget.SCRATCH_RESERVE

    private fun x100(file: FileChannel, out: FileChannel, work: File, progress: (String) -> Unit,
                      ota: OtaLayout, name: String) {
        val image = ota.partitions.singleOrNull { it.name == name }
            ?: throw LayoutError("Missing X100 $name partition")
        val reader = ImageReader(OtaFile(file, 0, file.size()), ota.firstBlob, ota.blobBytes, 4096)
        val plan = reader.plan(image)
        layout(plan.reason == null && plan.writes.all { it.code == 6 || it.hash != null },
            "Incomplete X100 $name manifest")
        val size = requireNotNull(image.bytes)
        layout(work.usableSpace >= size + RESERVE, "Allow 12 GB free for the X100 test")
        layout(reader.verify(image, plan, progress, mutableListOf(), out) && out.size() == size,
            "The $name image did not verify. Reselect the repaired ZIP.")
    }

    // Take a single snapshot. A later change to the selected document cannot
    // substitute a different system.img after the archive digest check.
    internal fun readGsi(file: FileChannel, out: FileChannel, work: File,
                         expected: String, progress: (String) -> Unit) {
        val size = file.size()
        layout(size in 1..(4L shl 30) && work.usableSpace >= size + RESERVE, "Check ZIP size and free space")
        val archive = File.createTempFile("gsi-", ".zip", work)
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            val buffer = ByteBuffer.allocate(256 * 1024)
            archive.outputStream().use { copy ->
                layout(archive.setReadOnly(), "Cannot protect the GSI snapshot")
                var pos = 0L
                while (pos < size) {
                    progress("Checking Android 15 ZIP · ${pos * 100 / size}%")
                    buffer.clear()
                    val n = file.read(buffer, pos)
                    layout(n > 0 && n <= size - pos, "Incomplete GSI read")
                    sha.update(buffer.array(), 0, n)
                    copy.write(buffer.array(), 0, n)
                    pos += n
                }
            }
            layout(file.size() == size && sha.digest().trialHex() == expected,
                "ZIP mismatch. Use the original ARM64 AOSP ZIP ending in 61d23231.zip.")
            ZipFile(archive).use { zip ->
                val system = zip.entries().asSequence().singleOrNull {
                    !it.isDirectory && it.name.substringAfterLast('/') == "system.img"
                } ?: throw LayoutError("Expected one system.img in the GSI ZIP")
                layout(system.size in 2048..(8L shl 30) && work.usableSpace >= system.size + RESERVE,
                    "Check system image size and free space")
                val crc = CRC32()
                zip.getInputStream(system).buffered(256 * 1024).use { input ->
                    while (true) {
                        progress("Preparing system.img · ${out.position() * 100 / system.size}%")
                        val n = input.read(buffer.array())
                        if (n < 0) break
                        layout(n > 0 && out.position() <= system.size - n, "Bad GSI size")
                        buffer.clear()
                        buffer.limit(n)
                        crc.update(buffer.array(), 0, n)
                        while (buffer.hasRemaining()) layout(out.write(buffer) > 0, "Short image write")
                    }
                }
                layout(out.size() == system.size && crc.value == system.crc, "GSI size or CRC mismatch")
            }
        } finally {
            archive.delete()
        }
    }

    fun withSystem(source: TrialSource, file: FileChannel, work: File, report: MutableList<String>,
                   progress: (String) -> Unit, use: (ImageTree) -> Unit) {
        withImages(source, file, work, report, progress, false) { system, _ -> use(system) }
    }

    fun withImages(source: TrialSource, file: FileChannel, work: File, report: MutableList<String>,
                   progress: (String) -> Unit, framework: Boolean, use: (ImageTree, ImageTree?) -> Unit) {
        val ota = if (source == TrialSource.X100) Inventory.verifiedX100(file, progress) else null
        val temp = File.createTempFile("system-", ".tmp", work)
        return RandomAccessFile(temp, "rw").use { handle ->
            layout(temp.delete(), "Cannot isolate system scratch file")
            val output = handle.channel
            when (source) {
                TrialSource.X100 -> {
                    x100(file, output, work, progress, requireNotNull(ota), "system")
                    report += "PD2309 · reference ZIP and system SHA-256 match"
                }
                TrialSource.AOSP -> {
                    readGsi(file, output, work, GOOGLE_SHA256, progress)
                    report += "AOSP BP1A.250405.005.C1 · reference ZIP SHA-256 and system CRC match"
                }
            }
            val raw = RawImage(output, moduleScan = true, framework = framework) { progress("Preparing Android 15 files…") }
            val sparse = raw.read(0, 4).le32(0) == 0xed26ff3aL
            val tree = ImageTree.open(if (sparse) SparseImage(raw) else raw, verified = true)
            report += "System · ${if (sparse) "sparse" else "raw"} ${tree.format}"
            if (!framework || ota == null) {
                use(tree, null)
            } else {
                // Reuse the manifest bound to the reference ZIP. A changed
                // document cannot supply an unchecked extension partition.
                val ext = File.createTempFile("system-ext-", ".tmp", work)
                RandomAccessFile(ext, "rw").use { f ->
                    layout(ext.delete(), "Cannot isolate system_ext scratch file")
                    x100(file, f.channel, work, progress, ota, "system_ext")
                    val rawExt = RawImage(f.channel, moduleScan = true) { progress("Reading system_ext…") }
                    val extension = ImageTree.open(rawExt, verified = true)
                    report += "system_ext · ${extension.format} · SHA-256 matches"
                    use(tree, extension)
                }
            }
        }
    }
}
