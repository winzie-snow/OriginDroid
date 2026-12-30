// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

internal const val LINKER = "/apex/com.android.runtime/bin/linker64"
internal const val ART_FILE = "/apex/com.android.art/lib64/libart.so"
internal const val BIONIC = "/apex/com.android.runtime/lib64/bionic"
internal const val TOYBOX = "/system/bin/toybox"
internal const val INTERP = "/system/bin/linker64"

internal class TrialRoot(val root: File, val artHash: String, val incomplete: String?)

/** Build only the guest paths needed by the fixed ARM64 trial. Never recreate
 * image symlinks, device nodes, owners or modes on the host. No vendor paths. */
internal class TrialStager(private val work: File, private val report: MutableList<String>,
                           private val progress: (String) -> Unit) {
    private val root = File(work, "rootless/rootfs")
    private val reader = ApexReader(work, true, progress)
    private var budget = 384L * 1048576
    private fun output(path: String) = File(root, path.removePrefix("/"))

    private fun write(path: String, size: Long, transfer: (FileOutputStream, MessageDigest) -> Unit): String {
        layout(size in 1..minOf(128L * 1048576, budget), "Trial file exceeds the size limit")
        budget -= size
        val dest = output(path)
        val parent = requireNotNull(dest.parentFile)
        layout((parent.isDirectory || parent.mkdirs()) && dest.createNewFile(), "Cannot create private trial file")
        val hash = MessageDigest.getInstance("SHA-256")
        FileOutputStream(dest).use { stream ->
            layout(dest.setReadOnly(), "Cannot protect trial file")
            transfer(stream, hash)
        }
        layout(dest.length() == size, "Incomplete trial file")
        val expected = hash.digest()
        val check = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(131072)
        dest.inputStream().use { input ->
            while (true) {
                progress("Verifying ${dest.name}…")
                val n = input.read(buffer)
                if (n < 0) break
                check.update(buffer, 0, n)
            }
        }
        layout(MessageDigest.isEqual(expected, check.digest()), "Trial file read-back failed")
        return expected.trialHex()
    }

    private fun copy(tree: ImageTree, src: String, dst: String): String {
        val file = tree.find(src)?.takeIf { it.regular }
            ?: throw LayoutError("Missing regular guest file $dst")
        return write(dst, file.size) { stream, hash ->
            var offset = 0L
            while (offset < file.size) {
                progress("Preparing ${dst.substringAfterLast('/')}…")
                val bytes = tree.readFile(file, offset, minOf(file.size - offset, 131072L).toInt())
                stream.write(bytes)
                hash.update(bytes)
                offset += bytes.size
            }
        }
    }

    private fun module(tree: ImageTree, base: String, key: String, read: (ImageTree, String) -> Unit) {
        val path = "${base}apex/$key"
        val candidates = listOf(path, "$path.apex", "$path.capex").mapNotNull { name ->
            tree.find(name)?.let { name to it }
        }
        layout(candidates.size == 1, "$key missing or ambiguous")
        val (name, node) = candidates.single()
        if (name == path && node.directory) {
            report += "$key · directory"
            read(tree, "$path/")
            return
        }
        layout(name != path && node.regular, "$key has unsupported packaging")
        reader.withModule(tree, node, key, name.endsWith(".capex")) { image, version ->
            report += "$key · version $version · ${image.format} · CRC matches"
            read(image, "")
        }
    }

    fun prepare(tree: ImageTree): TrialRoot {
        layout(root.mkdirs() && File(work, "rootless/tawcroot").mkdir(), "Cannot isolate trial files")
        val base = if (tree.find("system")?.directory == true) "system/" else ""
        val props = listOf("build.prop", "etc/build.prop").mapNotNull { name ->
            tree.find(base + name)?.let { tree.prefix(it, 262144)?.toString(Charsets.UTF_8) }
        }.flatMap { it.lines() }.map { it.trim() }
        layout("ro.build.version.sdk=35" in props || "ro.system.build.version.sdk=35" in props,
            "Cannot confirm guest API 35")
        report += if ("ro.vivo.os.build.display.id=OriginOS 5" in props)
            "System · OriginOS 5 · API 35" else "System · API 35"

        module(tree, base, "com.android.runtime") { runtime, prefix ->
            copy(runtime, prefix + "bin/linker64", LINKER)
            val linker = TrialElf.read(output(LINKER))
            layout(linker.entry && linker.interpreter == null && linker.needed.isEmpty(),
                "Expected a standalone ARM64 linker64")
            for (name in listOf("libc.so", "libm.so", "libdl.so", "libdl_android.so")) {
                val path = prefix + "lib64/bionic/$name"
                if (name == "libdl_android.so" && runtime.find(path)?.regular != true) continue
                copy(runtime, path, "$BIONIC/$name")
                layout(TrialElf.read(output("$BIONIC/$name")).interpreter == null || name == "libc.so",
                    "Unexpected Bionic interpreter")
            }
        }
        // Materialize a known guest alias from the verified module. Never
        // dereference /system/bin/linker64 against the phone's filesystem.
        val linker = output(LINKER)
        write(INTERP, linker.length()) { stream, hash ->
            linker.inputStream().use { src ->
                val buf = ByteArray(131072)
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    hash.update(buf, 0, n)
                    stream.write(buf, 0, n)
                }
            }
        }
        var artHash = ""
        module(tree, base, "com.android.art") { art, prefix ->
            artHash = copy(art, prefix + "lib64/libart.so", ART_FILE)
            TrialElf.read(output(ART_FILE))
        }
        report += "ARM64 linker, Bionic and libart.so · staged and read back"
        val issue = try {
            stageToybox(tree, base)
            null
        } catch (error: LayoutError) {
            error.message ?: "Incomplete Toybox preparation"
        }
        return TrialRoot(root, artHash, issue)
    }

    private fun stageToybox(tree: ImageTree, base: String) {
        copy(tree, base + "bin/toybox", TOYBOX)
        val program = TrialElf.read(output(TOYBOX))
        layout(program.entry && program.interpreter in setOf(INTERP, LINKER),
            "Toybox needs an unsupported ELF interpreter")
        val pending = ArrayDeque(program.needed)
        val visited = linkedSetOf<String>()
        while (pending.isNotEmpty()) {
            val name = pending.removeFirst()
            if (!visited.add(name)) continue
            layout(visited.size <= 64 && TrialElf.libraryName.matches(name), "Invalid library dependency")
            val bionic = output("$BIONIC/$name")
            val file = if (bionic.isFile) bionic else {
                val path = "/system/lib64/$name"
                copy(tree, base + "lib64/$name", path)
                output(path)
            }
            pending.addAll(TrialElf.read(file).needed)
        }
        layout("libc.so" in visited, "Dynamic Bionic dependency not found")
        report += "Toybox · ARM64 · ${visited.size} libraries · interpreter ${program.interpreter}"
    }
}
