// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

/** Sample only fixed guest paths. Never follow links, run tools, or export file contents. */
internal class AndroidInventory(private val tree: ImageTree, private val partition: String,
                                private val reader: ApexReader? = null) {
    private val root = if (partition == "system" && tree.find("system")?.directory == true) "system/" else ""
    private val result = mutableListOf<String>()
    private val safeName = Regex("[A-Za-z0-9_@.+-]{1,128}")

    private fun find(path: String) = tree.find(root + path)
    private fun listDir(path: String): Map<String, Long> {
        val dir = find(path) ?: return emptyMap()
        return if (dir.directory) tree.children(dir) else emptyMap()
    }

    private fun sample(label: String, values: Collection<String>, cap: Int = 6) {
        val names = values.filter { safeName.matches(it) }.sorted()
        if (names.isEmpty()) return
        result += "$label (${names.size}) · " + names.take(cap).joinToString(", ") +
            if (names.size > cap) " …" else ""
    }

    // Keep a failed decompression local to the file. A cancellation must
    // always propagate through the Java/native callback and release scratch.
    private fun read(path: String, f: DiskNode, count: Int): ByteArray? = try {
        tree.prefix(f, count)
    } catch (e: LayoutError) {
        result += "$path · ${e.message}"
        null
    } catch (_: LinkageError) {
        result += "$path · decoder unavailable"
        null
    }

    private fun link(f: DiskNode): String {
        val text = tree.linkText(f)
        return if (text == null) f.type else "symlink → $text"
    }

    private fun zygote() {
        val files = listOf("etc/init/hw", "etc/init").flatMap { path ->
            listDir(path).keys.filter { it.startsWith("init.zygote") && it.endsWith(".rc") && safeName.matches(it) }
                .map { "$path/$it" }
        }.distinct()
        if (files.isEmpty()) result += "Zygote rc · not seen in checked paths"
        for (path in files.take(6)) {
            val file = find(path) ?: continue
            val text = read(path, file, 65536)?.toString(Charsets.UTF_8)
            val services = text?.lineSequence()?.map { it.trim().split(Regex("\\s+")) }
                ?.filter { it.size >= 3 && it[0] == "service" && it[1] in setOf("zygote", "zygote_secondary") }
                ?.map { args ->
                    val program = args[2].substringAfterLast('/').takeIf { it in setOf("app_process64", "app_process32", "app_process") }
                    "${args[1]} ${program ?: "other"}" + if ("--start-system-server" in args) " starts system_server" else ""
                }?.take(2)?.toList().orEmpty()
            result += "${path.substringAfterLast('/')} · " +
                if (services.isEmpty()) "service unchecked" else services.joinToString(", ")
        }
    }

    private fun platform() {
        if (partition == "system") {
            val init = tree.find("init")
            result += "Image root · " + (if (root.isEmpty()) "system contents" else "contains /system") +
                " · /init ${init?.let { link(it) } ?: "not listed"}"
            for (path in listOf("bin/init", "bin/linker64", "bin/app_process64", "bin/servicemanager", "bin/surfaceflinger")) {
                val f = find(path)
                val bytes = f?.let { read(path, it, 20) }
                result += "$path · " + when {
                    arm64Header(bytes) -> "ARM64 ELF"
                    f == null -> "not listed"
                    bytes != null -> "ARM64 ELF not confirmed"
                    else -> "${link(f)}, ABI unchecked"
                }
            }
            zygote()
        }
        val apex = listDir("apex")
        if (partition == "system" || apex.isNotEmpty()) {
            val dirs = apex.filterValues { tree.node(it).directory }.keys
            val packed = apex.filterValues { tree.node(it).regular }.keys
            result += "APEX · ${dirs.size} directories · ${packed.count { it.endsWith(".apex") }} .apex · " +
                "${packed.count { it.endsWith(".capex") }} .capex"
            if (partition == "system") {
                for (key in listOf("com.android.art", "com.android.runtime")) {
                    val modules = apex.filterKeys { it == key || it.startsWith("$key.") || it.startsWith("$key@") }
                        .filterKeys { safeName.matches(it) }.entries.take(4)
                    result += if (modules.isEmpty()) "$key · not listed" else
                        modules.joinToString(", ") { "${it.key} (${tree.node(it.value).type})" }
                }
                if (packed.any { it.endsWith(".apex") || it.endsWith(".capex") })
                    result += "Packaged modules need a prepared guest filesystem."
                for (key in listOf("com.android.runtime", "com.android.art")) {
                    val selected = listOf("$key.apex", "$key.capex").filter { it in packed }
                    if (selected.size == 1 && reader != null) {
                        val entry = selected.single()
                        result += reader.probe(tree, tree.node(apex.getValue(entry)), key, entry.endsWith(".capex"))
                    } else if (selected.size > 1) result += "$key · ambiguous module names"
                }
            }
        }
        val framework = listDir("framework")
        val base = listOf("framework.jar", "services.jar", "framework-res.apk").filter {
            framework[it]?.let { id -> tree.node(id).regular } == true
        }
        sample("Framework", base)
        val manufacturer = Regex("vivo|bbk|originos|oplus|mediatek|mtk", RegexOption.IGNORE_CASE)
        sample("Platform files", framework.keys.filter { manufacturer.containsMatchIn(it) })
    }

    private fun properties() {
        val paths = listOf("build.prop", "etc/build.prop")
        val file = paths.firstNotNullOfOrNull { find(it)?.takeIf { n -> n.regular } } ?: return
        val data = read("build.prop", file, 128 * 1024)
        if (data == null) {
            result += "build.prop · ${file.encoding}, values unread"
            return
        }
        val allowed = setOf("ro.zygote", "ro.product.cpu.abilist", "ro.product.cpu.abilist32", "ro.build.version.release", "ro.build.version.sdk", "ro.product.cpu.abilist64",
            "ro.$partition.build.version.sdk", "ro.$partition.build.version.release",
            "ro.vivo.os.build.version.incremental", "ro.vivo.os.build.version.sdk", "ro.vivo.os.version.name",
            "ro.vivo.os.name", "ro.vivo.os.version", "ro.vivo.os.build.display.id",
            "ro.vivo.os.build.version", "ro.vivo.os.build.version.release")
        val safe = Regex("[A-Za-z0-9_@,. +()/\\-]{1,80}")
        val seen = mutableSetOf<String>()
        for (line in data.toString(Charsets.UTF_8).lineSequence()) {
            val key = line.substringBefore('=')
            val value = line.substringAfter('=', "").trim()
            if (key in allowed && safe.matches(value) && seen.add(key)) result += "$key=$value"
        }
    }

    private fun apps() {
        val names = Regex("systemui|launcher|originhome|vivohome|trebuchet", RegexOption.IGNORE_CASE)
        val apks = mutableListOf<String>()
        for (dir in listOf("priv-app", "app")) {
            for ((name, id) in listDir(dir)) {
                if (!names.containsMatchIn(name) || !safeName.matches(name)) continue
                val node = tree.node(id)
                if (node.regular && name.endsWith(".apk")) apks += "$dir/$name"
                if (node.directory) {
                    for ((file, target) in tree.children(node)) {
                        if (file.endsWith(".apk") && safeName.matches(file) && tree.node(target).regular)
                            apks += "$dir/$name/$file"
                        if (apks.size >= 10) break
                    }
                }
                if (apks.size >= 10) break
            }
        }
        for (apk in apks.take(10)) result += "APK candidate · $apk"
    }

    private fun services() {
        val rc = listDir("etc/init").keys.filter { it.endsWith(".rc") }
        val hal = listDir("bin/hw").keys
        val manifests = listDir("etc/vintf/manifest").keys.filter { it.endsWith(".xml") }
        val manifest = find("etc/vintf/manifest.xml")?.type ?: "not listed"
        if (partition == "vendor" || partition == "odm" || hal.isNotEmpty() || manifests.isNotEmpty()) {
            result += "VINTF manifest · $manifest · ${manifests.size} fragments"
            result += "etc/init · ${rc.size} rc files · bin/hw · ${hal.size} entries"
            val vintf = find("etc/vintf/manifest.xml")
            if (vintf?.regular == true) {
                val body = read("VINTF", vintf, 262144)?.toString(Charsets.UTF_8)
                if (body != null) {
                    // Select only simple HAL names, with no XML expansion or file resolution.
                    val halNames = Regex("<name>\\s*([A-Za-z0-9_.-]{1,128})\\s*</name>")
                        .findAll(body).map { it.groupValues[1] }.filter { name ->
                            name.startsWith("android.hardware.graphics.") || name.startsWith("vendor.vivo.") ||
                                name.startsWith("vendor.mediatek.")
                        }.distinct().toList()
                    sample("VINTF name matches", halNames)
                }
            }
            val graphics = Regex("composer|graphic|gralloc|allocator|display", RegexOption.IGNORE_CASE)
            val vendor = Regex("vivo|mediatek|mtk|bbk", RegexOption.IGNORE_CASE)
            sample("Display services", hal.filter { graphics.containsMatchIn(it) })
            sample("Display init", rc.filter { graphics.containsMatchIn(it) })
            sample("Vendor services", hal.filter { vendor.containsMatchIn(it) })
            sample("Vendor manifests", manifests.filter { vendor.containsMatchIn(it) })
        }
    }

    fun report(): List<String> {
        result += "$partition · ${tree.format} · ${tree.children(tree.node(tree.root)).size} root entries"
        platform()
        properties()
        apps()
        services()
        return result
    }
}
