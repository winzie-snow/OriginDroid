// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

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
    private var budget = 768L * 1048576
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

    private fun writeBytes(path: String, bytes: ByteArray) {
        write(path, bytes.size.toLong()) { out, digest ->
            out.write(bytes)
            digest.update(bytes)
        }
    }

    // Read the verified ART payload a second time only on explicit request,
    // after the file test. No arbitrary extraction or symlink traversal.
    fun prepareArt(tree: ImageTree, probe: ByteArray) {
        layout(probe.size in 112..65536 && dexHeader(probe), "Invalid packaged test DEX")
        val base = if (tree.find("system")?.directory == true) "system/" else ""
        for (key in listOf("com.android.art", "com.android.i18n", "com.android.conscrypt", "com.android.tzdata")) {
            progress("Preparing $key…")
            module(tree, base, key) { image, prefix ->
                val dir = "/apex/$key"
                fun stage(name: String) = copy(image, prefix + name, "$dir/$name")
                fun selected(folder: String, pattern: Regex) {
                    val parent = image.find(prefix + folder)?.takeIf { it.directory } ?: return
                    val names = image.children(parent).keys.filter { pattern.matches(it) }
                    layout(names.size <= 128, "Too many files in $key/$folder")
                    for (name in names) {
                        val relative = "$folder/$name"
                        if ("$dir/$relative" == ART_FILE || image.find(prefix + relative)?.regular != true) continue
                        stage(relative)
                    }
                }
                for (jar in ArtTrial.jars.filter { it.startsWith("$dir/") }) {
                    stage(jar.removePrefix("$dir/"))
                    checkJar(output(jar))
                }
                if (key == "com.android.art") stage("bin/dalvikvm64")
                if (key != "com.android.tzdata") selected("lib64", TrialElf.libraryName)
                if (key == "com.android.i18n" || key == "com.android.tzdata") {
                    selected("etc/icu", Regex("""icu[A-Za-z0-9_+-]{1,40}\.dat"""))
                    if (image.find(prefix + "etc/tz/tzdata")?.regular == true) stage("etc/tz/tzdata")
                }
            }
        }
        report += "Boot class path · ${ArtTrial.jars.size} core JARs with DEX headers"
        val launcher = TrialElf.read(output(DALVIK))
        layout(launcher.entry && launcher.interpreter in setOf(INTERP, LINKER),
            "dalvikvm64 needs an unsupported ELF interpreter")
        // Include runtime dlopen targets as well as ELF DT_NEEDED edges.
        val pending = ArrayDeque(launcher.needed)
        pending.addAll(listOf("libart.so", "libartpalette-system.so", "libicu_jni.so",
            "libjavacore.so", "libopenjdk.so", "libnativehelper.so", "libnativeloader.so"))
        val seen = linkedSetOf<String>()
        while (pending.isNotEmpty()) {
            val name = pending.removeFirst()
            if (!seen.add(name)) continue
            layout(seen.size <= 128 && TrialElf.libraryName.matches(name), "Invalid ART dependency")
            val file = ArtTrial.libraryDirs.asSequence().map { output("$it/$name") }.firstOrNull { it.isFile }
                ?: run {
                    val path = "/system/lib64/$name"
                    copy(tree, base + "lib64/$name", path)
                    output(path)
                }
            pending.addAll(TrialElf.read(file).needed)
        }
        layout("libc.so" in seen, "No Bionic dependency for ART")
        // libnativeloader preloads every public library listed here. This
        // isolated test advertises only its three verified Bionic libraries.
        writeBytes("/system/etc/public.libraries.txt", "libc.so\nlibm.so\nlibdl.so\n".toByteArray())
        writeBytes(PROBE_PATH, probe)
        for (path in listOf("/data/dalvik-cache/arm64", "/data/misc/apexdata/com.android.art/dalvik-cache/arm64",
            "/proc/self", "/dev/socket", "/system/framework")) {
            val dst = output(path)
            layout(dst.isDirectory || dst.mkdirs(), "Cannot create private ART directory")
        }
        report += "dalvikvm64 · ARM64 · ${seen.size} libraries checked · read-only test DEX"
    }

    private fun dexHeader(bytes: ByteArray): Boolean =
        bytes.size >= 8 && bytes[0] == 100.toByte() && bytes[1] == 101.toByte() &&
            bytes[2] == 120.toByte() && bytes[3] == 10.toByte() && bytes[7] == 0.toByte() &&
            (4..6).all { bytes[it].toInt() in 48..57 }

    private fun checkJar(jar: File) {
        ZipFile(jar).use { zip ->
            val dex = zip.getEntry("classes.dex")?.takeIf { it.size in 112..(128L shl 20) }
                ?: throw LayoutError("${jar.name} · missing or unsupported classes.dex")
            val header = ByteArray(8)
            DataInputStream(zip.getInputStream(dex)).use { it.readFully(header) }
            layout(dexHeader(header), "${jar.name} · unsupported DEX header")
        }
    }
}
