// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Paths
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
    private val budget = TrialBudget()
    private var vivoVersion: VivoOsVersion? = null
    private fun output(path: String) = File(root, path.removePrefix("/"))

    private fun write(path: String, size: Long, allowance: TrialBudget = budget,
                      transfer: (FileOutputStream, MessageDigest) -> Unit): String {
        allowance.charge(size)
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

    private fun copy(tree: ImageTree, src: String, dst: String, allowance: TrialBudget = budget): String {
        val file = tree.find(src)?.takeIf { it.regular }
            ?: throw LayoutError("Missing regular guest file $dst")
        return write(dst, file.size, allowance) { stream, hash ->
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
        val paths = mutableListOf(path, "$path.apex", "$path.capex")
        if (key in FrameworkTrial.modules || key == ZygotePlugin.APEX) {
            // A packaging alias never changes the required APEX manifest identity.
            val alias = key.replaceFirst("com.android.", "com.google.android.")
            paths += "${base}apex/$alias.apex"
            paths += "${base}apex/$alias.capex"
        }
        val candidates = paths.mapNotNull { name ->
            tree.find(name)?.let { name to it }
        }
        layout(candidates.isNotEmpty(), "$key missing in system/apex")
        layout(candidates.size == 1, "$key has multiple packages")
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
            for (name in ManagerLinker.bionicNames) {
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
    fun prepareArt(tree: ImageTree, probe: ByteArray, binder: Boolean = false) {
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
        val checked = resolveLibraries(tree, base, DALVIK, launcher)
        // libnativeloader preloads every public library listed here. This
        // isolated test advertises only its three verified Bionic libraries.
        writeBytes("/system/etc/public.libraries.txt", "libc.so\nlibm.so\nlibdl.so\n".toByteArray())
        writeBytes(ART_CONFIG, ArtTrial.linkerConfig(binder).toByteArray())
        report += "Linker config · default and com_android_art · staged and read back"
        writeBytes(PROBE_PATH, probe)
        for (path in listOf("/data/dalvik-cache/arm64", "/data/misc/apexdata/com.android.art/dalvik-cache/arm64",
            "/proc/self", "/dev/socket", "/system/framework")) {
            val dst = output(path)
            layout(dst.isDirectory || dst.mkdirs(), "Cannot create private ART directory")
        }
        report += "dalvikvm64 · ARM64 · ${checked.size} libraries checked · read-only test DEX"
    }

    private fun stageHelper(tree: ImageTree, binary: ByteArray, path: String, label: String) {
        layout(binary.size in 128..1048576, "Unexpected $label probe size")
        writeBytes(path, binary)
        val elf = TrialElf.read(output(path))
        layout(elf.entry && elf.interpreter == INTERP && "libc.so" in elf.needed &&
            elf.needed.all { it in setOf("libc.so", "libdl.so", "libm.so") },
            "Expected an ARM64 $label probe using only Bionic")
        val base = if (tree.find("system")?.directory == true) "system/" else ""
        resolveLibraries(tree, base, path, elf)
    }

    fun prepareBinder(tree: ImageTree, binary: ByteArray) {
        stageHelper(tree, binary, BINDER_PROBE, "Binder")
        layout(output("/dev/binderfs").mkdir(), "Cannot prepare private Binder directory")
        // Constant guest-relative alias. Never follow a link from an image.
        Files.createSymbolicLink(output("/dev/binder").toPath(), Paths.get("binderfs/binder"))
    }

    fun prepareZygote(tree: ImageTree, binary: ByteArray) {
        val base = if (tree.find("system")?.directory == true) "system/" else ""
        val rc = listOf("etc/init/hw", "etc/init").mapNotNull { tree.find("${base}$it/init.zygote64.rc") }
            .singleOrNull() ?: throw LayoutError("Expected one init.zygote64.rc in system")
        layout(rc.regular && rc.size in 1..65536L, "Unsupported init.zygote64.rc")
        ZygoteTrial.checkRole(tree.readFile(rc, 0, rc.size.toInt()).toString(Charsets.UTF_8))
        report += "init.zygote64.rc · primary app_process64 and two stream sockets confirmed"
        stageHelper(tree, binary, ZYGOTE_PROBE, "Zygote")
        val program = output(APP_PROCESS)
        // The guest exec path checks the executable bit. Grant owner execute
        // only to the already verified private copy, preserving read-only data.
        layout(program.isFile && TrialElf.read(program).entry && program.setExecutable(true, true),
            "Cannot prepare guest app_process64 for Zygote")
        report += "Zygote supervisor · ARM64 ELF · private guest session"
    }

    fun prepareManager(tree: ImageTree, appContext: ByteArray): ManagerLinker {
        val base = if (tree.find("system")?.directory == true) "system/" else ""
        val rc = listOf("etc/init/servicemanager.rc", "etc/init/hw/servicemanager.rc")
            .mapNotNull { tree.find(base + it) }.singleOrNull()
            ?: throw LayoutError("Expected one servicemanager.rc in system")
        layout(rc.regular && rc.size in 1..65536L, "Unsupported servicemanager.rc")
        GuestRegistry.checkRole(tree.readFile(rc, 0, rc.size.toInt()).toString(Charsets.UTF_8))
        report += "servicemanager.rc · guest system user and group confirmed"
        copy(tree, base + "bin/servicemanager", MANAGER)
        val program = TrialElf.read(output(MANAGER))
        val linker = ManagerLinker.select(program, report)
        val bootstrap = linker == ManagerLinker.BOOTSTRAP
        if (bootstrap) {
            copyBootstrap(tree, base, BOOT_LINKER)
            val loader = TrialElf.read(output(BOOT_LINKER))
            layout(loader.entry && loader.interpreter == null && loader.needed.isEmpty(),
                "servicemanager · expected a standalone ARM64 bootstrap linker")
            report += "Bootstrap linker · ARM64 · staged and read back"
        }
        val libs = resolveLibraries(tree, base, MANAGER, program, bootstrap)
        layout("libbinder.so" in libs, "servicemanager · libbinder.so dependency unconfirmed")
        if (bootstrap) {
            writeBytes("/$BOOT_CONFIG_DIR/ld.config.txt", ManagerLinker.bootstrapConfig().toByteArray())
            report += "Bootstrap Bionic · ${libs.intersect(ManagerLinker.bionicNames).sorted().joinToString()}"
        }
        report += "servicemanager · ARM64 · ${libs.size} libraries checked"
        val contexts = "etc/selinux/plat_service_contexts"
        val labels = tree.find(base + contexts)
        layout(labels?.regular == true && labels.size in 1..1048576L, "Platform service labels unavailable")
        copy(tree, base + contexts, "/system/$contexts")
        RegistryPolicy.checkMapping(output("/system/$contexts").readText())
        report += "Platform labels · manager service mapping confirmed"
        // getcon() reads the app's actual label. Do not synthesize a system
        // identity, bind a host proc tree or include any label in a report.
        layout(appContext.size in 1..4096, "App security context unavailable")
        writeBytes("/proc/thread-self/attr/current", appContext)
        RegistryPolicy.stage(::writeBytes)
        layout(output("/dev/kmsg").createNewFile(), "Cannot prepare private service files")
        report += "Guest policy · private service_manager class · add, find, list"
        return linker
    }

    fun prepareRegistryClient(tree: ImageTree) {
        val base = if (tree.find("system")?.directory == true) "system/" else ""
        copy(tree, base + "bin/service", SERVICE_TOOL)
        val client = TrialElf.read(output(SERVICE_TOOL))
        layout(client.entry && client.interpreter in setOf(INTERP, LINKER),
            "Guest service client · unsupported entry or linker ${ManagerLinker.describe(client.interpreter)}")
        val dependencies = resolveLibraries(tree, base, SERVICE_TOOL, client)
        layout("libbinder.so" in dependencies, "Guest service client · libbinder.so unconfirmed")
        report += "Guest service client · ARM64 · ${dependencies.size} libraries checked"
    }

    fun prepareFrameworkLookups(): List<String> {
        val labels = output("/system/etc/selinux/plat_service_contexts")
        layout(labels.isFile && labels.length() in 1..1048576L, "Missing staged service mappings")
        val targets = RegistryPolicy.stageNegativeFinds(labels.readText(), ::writeBytes)
        // Expose only the fixed guest argv[0]. Do not copy the loader command
        // line, the host app's identity, temporary paths or the challenge.
        writeBytes("/$APP_CONFIG/cmdline", (APP_PROCESS + "\u0000").toByteArray(Charsets.US_ASCII))
        report += "Framework · private process name staged · ${targets.size} other service mappings · access denied by default"
        return targets
    }

    fun publishReady(loader: String, received: String, framework: Boolean = false,
                     preload: Boolean = false): VivoOsVersion? {
        val vivo = if (preload) vivoVersion else null
        writeBytes("/dev/__properties__", GuestRegistry.snapshot(loader, received, framework, preload, vivo))
        return vivo
    }

    // A bootstrap executable must use the corresponding files from the
    // verified system image. Never follow links to an APEX or the host.
    private fun copyBootstrap(tree: ImageTree, base: String, path: String) {
        val source = base + path.removePrefix("/system/")
        val node = tree.find(source) ?: throw LayoutError("Missing guest file $path")
        layout(!node.symlink, "Bootstrap symlink unsupported · $path")
        copy(tree, source, path)
    }

    // The statsd executable and its init files have no role in the ART test.
    // Look up these two shared objects only if a verified ELF requests one.
    private fun stageStats(tree: ImageTree, base: String) {
        module(tree, base, STATS_APEX) { image, prefix ->
            for (lib in ArtTrial.statsLibraries) {
                val src = "${prefix}lib64/$lib"
                if (tree.find("${base}lib64/$lib")?.regular == true ||
                    image.find(src)?.regular != true) continue
                copy(image, src, "$STATS_LIB64/$lib")
            }
        }
    }

    private fun resolveLibraries(tree: ImageTree, base: String, programPath: String, launcher: TrialElf,
                                 bootstrap: Boolean = false): Set<String> {
        val pending = ArrayDeque<Pair<String, String>>()
        fun enqueue(parent: String, names: Collection<String>) {
            for (name in names) pending.addLast(parent to name)
        }
        val program = programPath.substringAfterLast('/')
        enqueue(program, launcher.needed)
        // Dynamic entry points are explicit roots, not presumed DT_NEEDED edges.
        if (programPath == DALVIK) enqueue("ART setup", listOf("libart.so", "libartpalette-system.so") + ArtTrial.coreJni +
            listOf("libnativehelper.so", "libnativeloader.so"))
        val seen = mutableSetOf<String>()
        var statsChecked = output(STATS_LIB64).isDirectory
        val dirs = if (bootstrap) ManagerLinker.bootstrapDirs else ArtTrial.libraryDirs
        while (pending.isNotEmpty()) {
            val (parent, name) = pending.removeFirst()
            if (!seen.add(name)) continue
            layout(seen.size <= 128 && TrialElf.libraryName.matches(name), "Invalid $program dependency")
            val stats = name in ArtTrial.statsLibraries
            val location = dirs.firstOrNull { output("$it/$name").isFile }
            val system = "${base}lib64/$name"
            val path = when {
                bootstrap && name in ManagerLinker.bionicNames ->
                    "$BOOT_BIONIC/$name".also { copyBootstrap(tree, base, it) }
                bootstrap && location != "/system/lib64" && tree.find(system)?.regular == true ->
                    "/system/lib64/$name".also { copy(tree, system, it) }
                location != null -> "$location/$name"
                tree.find(system)?.regular == true -> "/system/lib64/$name".also { copy(tree, system, it) }
                stats -> {
                    if (!statsChecked) {
                        val state = if (tree.find(system)?.symlink == true) "symlink" else "no regular file"
                        report += "$parent needs $name · /system/lib64 has $state"
                        stageStats(tree, base)
                        statsChecked = true
                    }
                    "$STATS_LIB64/$name"
                }
                else -> throw LayoutError("$parent needs $name · no regular file in the staged modules or /system/lib64")
            }
            val file = output(path)
            layout(file.isFile, "$parent needs $name · missing regular guest file $path")
            val elf = try {
                TrialElf.read(file)
            } catch (error: LayoutError) {
                throw LayoutError("$parent needs $name · ${error.message}")
            }
            if (stats) report += "$parent → $path · ARM64 ELF"
            enqueue(name, elf.needed)
        }
        layout("libc.so" in seen, "No Bionic dependency for $program")
        return seen
    }

    // Only the framework trial can read the optional verified system_ext.
    // No product, vendor, boot or host files enter the guest.
    inner class Framework(private val tree: ImageTree, private val extension: ImageTree?) {
        private val base = if (tree.find("system")?.directory == true) "system/" else ""
        private val ext = extension ?: tree
        private val extBase = when {
            extension != null -> ""
            tree.find("system_ext")?.directory == true -> "system_ext/"
            else -> base + "system_ext/"
        }
        private fun findSources(modules: Set<String>) = buildMap<String, Pair<ImageTree, String>> {
            for ((image, prefix) in listOf(tree to base, ext to extBase)) {
                val dir = image.find(prefix + "apex")?.takeIf { it.directory } ?: continue
                val names = image.children(dir).keys
                for (key in modules) {
                    val alias = key.replaceFirst("com.android.", "com.google.android.")
                    if (listOf(key, "$key.apex", "$key.capex", "$alias.apex", "$alias.capex").any { it in names }) {
                        layout(put(key, image to prefix) == null, "Duplicate framework module $key")
                    }
                }
            }
        }
        private val sources = findSources(FrameworkTrial.modules)
        private fun open(key: String, read: (ImageTree, String) -> Unit) {
            // Keep native-only providers out of bootJars and the general fallback list.
            val packages = if (key == ZygotePlugin.APEX) findSources(setOf(key)) else sources
            val (image, prefix) = packages[key] ?: throw LayoutError("Missing framework module $key")
            try { module(image, prefix, key, read) }
            catch (e: LayoutError) { throw LayoutError("$key · ${e.message}") }
        }

        // Read private dependencies while the verified APEX is open. Follow
        // only exact ELF edges, never enumerate or copy a whole lib64 tree.
        private fun connectivity(image: ImageTree, prefix: String, paths: List<String>, local: MutableSet<String>,
                                 enqueue: (String, String) -> Unit): Set<String>? {
            val roots = ConnectivityJni.roots.filterKeys { it in paths }.values
            if (roots.isEmpty()) return null
            val shared = linkedSetOf<String>()
            val queue = ArrayDeque<String>()
            fun add(name: String) {
                if (local.add(name)) queue.addLast(name)
                layout(local.size <= 64, "Too many private connectivity libraries")
            }
            roots.forEach { add(it) }
            val platform = ManagerLinker.bionicNames + setOf("libart.so", "libnativehelper.so", "libandroid.so")
            while (queue.isNotEmpty()) {
                val name = queue.removeFirst()
                val path = "${ConnectivityJni.DIR}/$name"
                copy(image, prefix + "lib64/$name", path)
                val elf = try { TrialElf.read(output(path)) }
                catch (e: LayoutError) { throw LayoutError("$name · ${e.message}") }
                layout(elf.interpreter == null, "Expected a shared $name")
                if (name in roots) report += "Connectivity JNI · $path · ARM64 ELF"
                for (dep in elf.needed) {
                    if (dep in local || dep in shared) continue
                    if (dep !in platform && image.find(prefix + "lib64/$dep") != null) {
                        add(dep) // copy() rejects symlinks and other non-regular nodes
                    } else {
                        shared += dep
                        enqueue(name, dep)
                    }
                }
            }
            report += "Connectivity JNI · ${local.size} APEX libraries · ${shared.size} guest imports"
            return shared
        }

        // Match the guest's platform search order. A link is never followed.
        // If system has no regular copy, check the verified extension directly.
        private fun stageVivoRuntime(alreadyLinked: Boolean): String {
            val relative = "lib64/${VivoRuntime.LIB}"
            val system = tree.find(base + relative)
            val other = ext.find(extBase + relative)
            val path = when {
                system?.regular == true -> VivoRuntime.SYSTEM
                other?.regular == true -> VivoRuntime.EXTENSION
                else -> {
                    fun state(file: DiskNode?) = when {
                        file == null -> "missing"
                        file.symlink -> "symlink"
                        else -> "not regular"
                    }
                    throw LayoutError("Vivo runtime · ${VivoRuntime.LIB} · /system/lib64 ${state(system)} · " +
                        "/system_ext/lib64 ${state(other)}")
                }
            }
            if (!alreadyLinked) {
                if (path == VivoRuntime.SYSTEM) copy(tree, base + relative, path)
                else copy(ext, extBase + relative, path)
            }
            return path
        }

        // Use the exact class list, without rewriting, pruning or treating
        // entries as paths. The extra JARs are cached outside BOOTCLASSPATH.
        private fun stagePreloadInputs(pd2309: Boolean) {
            val classes = PreloadInputs.CLASSES
            val source = base + classes.removePrefix("/system/")
            val node = tree.find(source)
            layout(node != null && node.regular && node.size in 1..4194304L,
                "Preload · missing or invalid $classes")
            copy(tree, source, classes)
            val entries = output(classes).bufferedReader().use { PreloadInputs.count(it.lineSequence()) }
            report += "Preload · $classes · $entries entries · read back"

            var cached = 0
            fun cache(image: ImageTree, prefix: String, dir: String, name: String) {
                val from = prefix + "framework/$name"
                val path = "$dir/framework/$name"
                if (image.find(from)?.regular != true) return
                if (!output(path).isFile) {
                    copy(image, from, path)
                    checkJar(output(path))
                }
                cached++
            }
            for (name in PreloadInputs.systemJars) cache(tree, base, "/system", name)
            for (name in PreloadInputs.windowJars) cache(ext, extBase, "/system_ext", name)
            report += "Preload · $cached additional framework JARs available · DEX headers checked"

            // prepareArt already verified these data files. Report only the
            // count and size, so a guest ICU failure can be distinguished
            // from having no i18n data staged at all.
            val icu = output("/apex/com.android.i18n/etc/icu").listFiles().orEmpty()
                .filter { it.isFile && it.name.endsWith(".dat") }
            report += "Preload · ICU data · i18n packages ×${icu.size} (${icu.sumOf { it.length() }} bytes)"

            // Text assets have a separate aggregate cap. Select just the two
            // configuration files, font containers and hyphenation dictionaries.
            val assets = linkedMapOf<String, Long>()
            fun asset(path: String) {
                val file = tree.find(base + path) ?: return
                if (file.regular && file.size > 0) assets[path] = file.size
            }
            // PD2309 ships a legacy link that is unusable in this isolated
            // root. Ignore its target entirely. Only the fixed regular fallback
            // can supply bytes for the private legacy name.
            val configs = listOf(PreloadInputs.LEGACY, PreloadInputs.FALLBACK)
            val inputs = configs.associateWith { tree.find(base + it) }
            for (path in configs) asset(path)
            val legacy = inputs[PreloadInputs.LEGACY]
            val legacyLink = legacy?.symlink == true && PreloadInputs.FALLBACK in assets
            val alias = legacyLink && (pd2309 || tree.linkText(requireNotNull(legacy)) in
                setOf("font_fallback.xml", "/system/etc/font_fallback.xml"))
            report += "Preload · font config · " + configs.joinToString(" · ") { path ->
                val node = inputs[path]
                val state = when {
                    node == null -> "absent"
                    path in assets -> "${node.size} bytes"
                    path == PreloadInputs.LEGACY && alias && pd2309 -> "image link ignored"
                    path == PreloadInputs.LEGACY && alias -> "link to font_fallback.xml"
                    node.symlink -> "link skipped"
                    else -> "unusable"
                }
                "${path.substringAfterLast('/')} $state"
            }
            val original = configs.singleOrNull { it in assets }
            val destination = if (alias) PreloadInputs.LEGACY else configs.singleOrNull { inputs[it] == null }
            val alternate = if (original != null && destination != null && assets.getValue(original) <= 1048576L) {
                val header = tree.prefix(requireNotNull(inputs[original]), 16384)
                if (header != null && PreloadInputs.familySetPrefix(header)) {
                    assets[destination] = assets.getValue(original)
                    destination to original
                } else null
            } else null
            fun select(dir: String, match: Regex) {
                val parent = tree.find(base + dir)?.takeIf { it.directory } ?: return
                for (name in tree.children(parent).keys) {
                    if (match.matches(name) && ".." !in name) asset("$dir/$name")
                    layout(assets.size <= TrialBudget.TEXT_FILES, "Preload · too many text assets")
                }
            }
            select("fonts", PreloadInputs.font)
            select("usr/hyphen-data", PreloadInputs.dictionary)
            budget.stageText(assets, report, { work.usableSpace }) { path, text ->
                val from = if (alternate != null && path == alternate.first) alternate.second else path
                copy(tree, base + from, "/system/$path", text)
            }
            if (alternate != null)
                report += "Preload · font compatibility copy · /system/${alternate.first} from /system/${alternate.second} · verified"
        }

        fun prepare(zygoteSource: TrialSource? = null, preload: Boolean = false): List<String> {
            val zygote = zygoteSource != null
            require(!preload || zygote)
            copy(tree, base + "bin/app_process64", APP_PROCESS)
            val binary = TrialElf.read(output(APP_PROCESS))
            report += "app_process64 · ARM64 · PT_INTERP ${ManagerLinker.describe(binary.interpreter)}"
            layout(binary.entry && binary.interpreter in setOf(INTERP, LINKER),
                "app_process64 · unsupported entry or linker")
            val extra = linkedSetOf("/system_ext/lib64")
            val libraries = linkedSetOf<String>()
            val privateLibraries = linkedSetOf<String>()
            val pending = ArrayDeque<Pair<String, String>>()
            val missing = linkedMapOf<String, String>()
            val android = "libandroid.so"
            fun checkCount() {
                layout(libraries.size + privateLibraries.size <= 512, "Too many app_process64 dependencies")
            }
            fun enqueue(parent: String, name: String) {
                if (libraries.add(name)) pending.addLast(parent to name)
                checkCount()
            }
            fun visit(parent: String, elf: TrialElf) {
                for (name in elf.needed) enqueue(parent, name)
            }
            // Keep separate, bounded samples so repeated helper requests cannot
            // crowd out a three-part version. Record its first raw ELF position.
            val helpers = mutableSetOf<String>()
            val patches = mutableSetOf<String>()
            fun resolve(name: String, path: String) {
                val elf = try {
                    TrialElf.read(output(path)) { index, dep ->
                        val version = dep.substringAfter('@', "").removeSuffix(".so")
                        val sample = when {
                            version.count { it == '.' } == 2 -> patches
                            '-' in version -> helpers
                            else -> return@read
                        }
                        if (sample.size < 8 && sample.add(dep)) {
                            report += "$name · DT_NEEDED #$index · ${dep.length} bytes · $dep"
                        }
                    }
                } catch (e: LayoutError) { throw LayoutError("$name · ${e.message}") }
                if (name == android || name == StatsJni.LIB || name == ZygotePlugin.NAME ||
                    name == ZygotePlugin.CLIENT || name == VivoRuntime.LIB ||
                    (preload && name in PreloadInputs.libraries))
                    layout(elf.interpreter == null, "Expected a shared $name")
                if (zygoteSource == TrialSource.X100 && name == VivoRuntime.LIB)
                    report += "Vivo runtime · $path · ARM64 ELF · ${elf.needed.size} direct dependencies"
                if (zygote && name == ZygotePlugin.NAME) {
                    layout(path == ZygotePlugin.PATH, "Shadowed guest $name")
                    report += "Zygote ART plugin · $path · ARM64 ELF"
                }
                if (zygote && name == ZygotePlugin.CLIENT) {
                    layout(path in ZygotePlugin.clients, "Unexpected guest provider for $name")
                    report += "Zygote ART client · $path · ARM64 ELF"
                }
                if (name in patches || name in helpers) report += "Checked ARM64 ELF · $path"
                if (name == "libandroid_runtime.so") {
                    val versioned = elf.needed.filter { '@' in it }
                    report += "$name · ${elf.needed.size} dependencies · ${versioned.size} versioned"
                    for (dep in versioned.take(6)) report += "$name needs $dep"
                }
                visit(name, elf)
            }
            visit("app_process64", binary)
            val providers = listOf(STATS_APEX, "com.android.media", "com.android.neuralnetworks",
                "com.android.permission", "com.android.btservices").filter { it in sources }
            fun drain() {
                var passes = 0
                while (pending.isNotEmpty()) {
                    while (pending.isNotEmpty()) {
                        val (parent, name) = pending.removeFirst()
                        val existing = (ArtTrial.libraryDirs + extra).firstOrNull { output("$it/$name").isFile }
                        if (name == android) {
                            layout(existing == null || existing == "/system/lib64", "Shadowed guest libandroid.so")
                            layout(tree.find(base + "lib64/$name")?.regular == true,
                                "Missing regular guest file /system/lib64/$name")
                        }
                        val path = when {
                            existing != null -> "$existing/$name"
                            tree.find(base + "lib64/$name")?.regular == true ->
                                "/system/lib64/$name".also { copy(tree, base + "lib64/$name", it) }
                            ext.find(extBase + "lib64/$name")?.regular == true ->
                                "/system_ext/lib64/$name".also { copy(ext, extBase + "lib64/$name", it) }
                            zygote && name == ZygotePlugin.CLIENT -> {
                                report += "$parent needs $name · checking ${ZygotePlugin.APEX}"
                                val dir = ZygotePlugin.DIR
                                open(ZygotePlugin.APEX) { image, prefix ->
                                    copy(image, prefix + "lib64/$name", "$dir/$name")
                                }
                                extra += dir
                                "$dir/$name"
                            }
                            else -> { missing[name] = parent; continue }
                        }
                        resolve(name, path)
                    }
                    if (missing.isEmpty() || ++passes > 4) break
                    for (key in providers) {
                        if (missing.isEmpty()) break
                        open(key) { image, prefix ->
                            for (name in missing.keys.toList()) {
                                val from = prefix + "lib64/$name"
                                if (image.find(from)?.regular != true) continue
                                val dir = "/apex/$key/lib64"
                                if (dir !in ArtTrial.libraryDirs) extra += dir
                                copy(image, from, "$dir/$name")
                                missing.remove(name)
                                resolve(name, "$dir/$name")
                            }
                        }
                    }
                }
                if (missing.isNotEmpty()) {
                    report += "Unresolved native libraries · ${missing.size}"
                    missing.entries.take(16).forEach { (name, parent) -> report += "$parent needs $name" }
                    throw LayoutError("Incomplete app_process64 library set")
                }
            }
            drain()
            layout(libraries.containsAll(listOf("libandroid_runtime.so", "libbinder.so", "libc.so")),
                "app_process64 · missing framework dependencies")
            report += "app_process64 · ${libraries.size} libraries checked · ${libraries.count { '@' in it }} versioned"
            // HWUI uses dlopen during JNI registration. Keep the executable's
            // own dependency check independent of this additional root.
            val count = libraries.size
            enqueue("HWUI", android)
            drain()
            val origin = when (val added = libraries.size - count) {
                0 -> "already linked"
                1 -> "1 additional library"
                else -> "$added additional libraries"
            }
            report += "HWUI · /system/lib64/$android · ARM64 ELF · $origin"
            // ART requests this at runtime. Walk the plugin and its actual
            // DT_NEEDED edges before freezing the guest linker configuration.
            if (zygote) {
                layout(output(ZygotePlugin.PATH).isFile, "Missing guest ART plugin ${ZygotePlugin.PATH}")
                enqueue("Zygote ART", ZygotePlugin.NAME)
                drain()
            }
            if (zygoteSource == TrialSource.X100) {
                val lib = VivoRuntime.LIB
                val path = stageVivoRuntime(lib in libraries)
                val owners = (ArtTrial.libraryDirs + extra).map { "$it/$lib" }.filter { output(it).isFile }
                layout(owners == listOf(path), "Shadowed guest $lib")
                val before = libraries.size
                enqueue("Vivo Zygote", lib)
                drain()
                report += "Vivo runtime · dependencies checked · ${libraries.size - before} new libraries"
            }
            var imports: Set<String>? = null
            val jars = bootJars(preload && zygoteSource == TrialSource.X100) { key, image, prefix, paths ->
                if (key == ConnectivityJni.APEX)
                    imports = connectivity(image, prefix, paths, privateLibraries, ::enqueue)
                if (key == STATS_APEX && StatsJni.JAR in paths) {
                    // The JNI file and JAR must come from this same verified
                    // APEX. A platform copy cannot stand in for either one.
                    if (StatsJni.LIB !in libraries)
                        copy(image, prefix + "lib64/${StatsJni.LIB}", StatsJni.PATH)
                    val owners = (ArtTrial.libraryDirs + extra).filter { output("$it/${StatsJni.LIB}").isFile }
                    layout(owners == listOf(STATS_LIB64), "Shadowed guest ${StatsJni.LIB}")
                    enqueue("framework-statsd.jar", StatsJni.LIB)
                }
                checkCount()
            }
            // Opening another provider during an APEX read would reuse its
            // scratch file. Resolve queued platform edges only after it closes.
            drain()
            val statsJni = StatsJni.JAR in jars
            if (statsJni) report += "StatsD JNI · ${StatsJni.PATH} · ARM64 ELF · dependencies checked"
            if (preload) {
                stagePreloadInputs(zygoteSource == TrialSource.X100)
                // Conscrypt's core JAR and native files were read from the
                // same APEX in prepareArt. Never substitute a platform copy.
                layout(ConscryptJni.JAR in jars && output(ConscryptJni.PATH).isFile,
                    "Preload · missing guest ${ConscryptJni.PATH}")
                // Check every dynamic root before walking the combined graph.
                // The provider for each of these entries must be the system image.
                val absent = PreloadInputs.platform.filter {
                    tree.find(base + "lib64/${it.library}")?.regular != true
                }
                layout(absent.isEmpty(), "Preload · missing regular guest " + absent.joinToString { it.path })
                val beforePreload = libraries.size
                for (lib in PreloadInputs.libraries) enqueue("Zygote preload", lib)
                drain()
                for (lib in PreloadInputs.libraries) {
                    val paths = (ArtTrial.libraryDirs + extra).map { "$it/$lib" }.filter { output(it).isFile }
                    val expected = if (lib == ConscryptJni.LIB) ConscryptJni.PATH else "/system/lib64/$lib"
                    layout(paths == listOf(expected), "Preload · unexpected provider for $lib")
                    report += "Preload · $expected · ARM64 ELF · dependencies checked"
                }
                report += "Preload · ${libraries.size - beforePreload} additional native libraries checked"
                report += "Preload · private guest profile · GL driver preload and RenderScript disabled"
            }
            val config = ArtTrial.linkerConfig(true, extra.toList(), imports, statsJni, conscryptJni = preload)
            writeBytes("/$APP_CONFIG/ld.config.txt", config.toByteArray())
            if (imports != null) report += "Framework linker · ${ConnectivityJni.NAMESPACE} · isolated and visible in config"
            if (statsJni) report += "Framework linker · ${StatsJni.NAMESPACE} · isolated and visible in config"
            if (preload) report += "Framework linker · ${ConscryptJni.NAMESPACE} · isolated and visible in config"
            return jars
        }

        private fun bootJars(vivoPreload: Boolean,
                             stageJni: (String, ImageTree, String, List<String>) -> Unit): List<String> {
            val props = listOf("build.prop", "etc/build.prop").flatMap { path ->
                val file = tree.find(base + path)
                if (file?.regular != true) return@flatMap emptyList()
                // A truncated property could turn a malformed value into a valid number.
                if (vivoPreload) layout(file.size <= 262144, "Preload · system properties too large")
                tree.prefix(file, 262144)?.toString(Charsets.UTF_8)?.lines().orEmpty()
            }.map { it.trim() }
            fun confirmed(key: String, value: String) =
                "ro.build.version.$key=$value" in props || "ro.system.build.version.$key=$value" in props
            layout(confirmed("sdk", "35") && confirmed("release", "15") &&
                (confirmed("codename", "REL") || confirmed("all_codenames", "REL")),
                "Cannot confirm release Android 15 for the framework profile")
            report += "Guest profile · verified Android 15 release · ARM64-only test"
            vivoVersion = if (vivoPreload) VivoOsVersion.fromSystem(props) else null
            if (vivoPreload) report += "Preload · system ro.vivo.os.version · " +
                (vivoVersion?.value ?: "absent, no substitute")
            val parts = linkedMapOf<String, List<String>>()
            fun fragment(key: String, image: ImageTree, prefix: String) {
                val node = image.find(prefix + FrameworkTrial.fragment) ?: return
                layout(node.regular && node.size in 0..262144L, "$key · invalid boot class path file")
                parts[key] = try { FrameworkTrial.parse(image.readFile(node, 0, node.size.toInt())) }
                catch (e: LayoutError) { throw LayoutError("$key · ${e.message}") }
            }
            fragment("system", tree, base)
            layout("system" in parts, "Missing /system/etc/classpaths/bootclasspath.pb")
            val bad = mutableListOf<String>()
            fun jar(image: ImageTree, source: String, path: String) {
                if (output(path).isFile) return // already checked by the core ART trial
                if (image.find(source)?.regular != true) {
                    bad += "$path · no regular file"
                    return
                }
                copy(image, source, path)
                try { checkJar(output(path)) }
                catch (e: LayoutError) {
                    val stem = source.substringBeforeLast('/') + "/arm64/boot-" +
                        path.substringAfterLast('/').removeSuffix(".jar") + ".vdex"
                    val vdex = if (image.find(stem)?.regular == true) " · companion VDEX present" else ""
                    bad += "${e.message}$vdex"
                }
            }
            for (key in sources.keys.sorted()) {
                open(key) { image, prefix ->
                    fragment(key, image, prefix)
                    val names = parts[key].orEmpty()
                    layout(names.all { FrameworkTrial.moduleOf(it) == key }, "$key · foreign JAR path")
                    val paths = names + parts.getValue("system").filter { FrameworkTrial.moduleOf(it) == key }
                    for (path in paths)
                        jar(image, prefix + path.removePrefix("/apex/$key/"), path)
                    if (paths.isNotEmpty() && bad.isEmpty()) stageJni(key, image, prefix, paths)
                }
            }
            val ordered = FrameworkTrial.ordered(parts)
            report += "Boot class path · ${parts.size} fragments · ${ordered.size} API 35 JARs"
            for (path in ordered) {
                when {
                    path.startsWith("/system/") -> jar(tree, base + path.removePrefix("/system/"), path)
                    path.startsWith("/system_ext/") -> jar(ext, extBase + path.removePrefix("/system_ext/"), path)
                    !output(path).isFile && bad.none { path in it } -> bad += "$path · missing module"
                }
            }
            if (bad.isNotEmpty()) {
                report += bad.take(16)
                throw LayoutError("Framework · ${bad.size} unusable boot JARs")
            }
            val res = "/system/framework/framework-res.apk"
            copy(tree, base + "framework/framework-res.apk", res)
            ZipFile(output(res)).use {
                layout(it.getEntry("resources.arsc") != null && it.getEntry("AndroidManifest.xml") != null,
                    "Missing framework resources")
            }
            report += "Framework · boot JAR DEX headers and framework resources checked"
            return ordered
        }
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
