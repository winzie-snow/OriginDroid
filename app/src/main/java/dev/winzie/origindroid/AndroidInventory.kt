// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

/** Sample only fixed guest paths. Never follow links, run tools, or export file contents. */
internal class AndroidInventory(private val tree: ImageTree, private val partition: String) {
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

    private fun platform() {
        if (partition == "system") {
            val init = tree.find("init")
            result += "Image root · " + (if (root.isEmpty()) "system contents" else "contains /system") +
                " · /init ${init?.type ?: "not listed"}"
            for (path in listOf("bin/init", "bin/linker64", "bin/app_process64", "bin/servicemanager", "bin/surfaceflinger")) {
                val f = find(path)
                val bytes = f?.let { tree.prefix(it, 20) }
                val arm = bytes?.size == 20 && bytes[0] == 127.toByte() && bytes[1] == 69.toByte() &&
                    bytes[2] == 76.toByte() && bytes[3] == 70.toByte() && bytes[4] == 2.toByte() &&
                    bytes[5] == 1.toByte() && bytes.little().le16(18) == 183
                result += "$path · " + when {
                    arm -> "ARM64 ELF"
                    f == null -> "not listed"
                    bytes != null -> "ARM64 ELF not confirmed"
                    else -> "${f.type}, ABI unchecked"
                }
            }
            val zygote = listOf("etc/init/hw", "etc/init").flatMap { path ->
                listDir(path).keys.filter { "zygote" in it && it.endsWith(".rc") }
            }.distinct()
            if (zygote.isEmpty()) result += "Zygote rc · not seen in checked paths"
            else sample("Zygote rc", zygote)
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
                    result += "Packaged modules need preparation before the guest can use their contents."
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
        val data = tree.prefix(file, 128 * 1024)
        if (data == null) {
            result += "build.prop · ${file.encoding}, values unread"
            return
        }
        val allowed = setOf("ro.build.version.release", "ro.build.version.sdk", "ro.product.cpu.abilist64",
            "ro.$partition.build.version.sdk", "ro.$partition.build.version.release",
            "ro.vivo.os.name", "ro.vivo.os.version", "ro.vivo.os.build.display.id",
            "ro.vivo.os.build.version", "ro.vivo.os.build.version.release", "ro.vivo.os.build.version.sdk")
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
