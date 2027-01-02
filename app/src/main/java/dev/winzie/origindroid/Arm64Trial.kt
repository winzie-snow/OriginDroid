// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

internal enum class TrialStep(val label: String, val argv: List<String>) {
    LINK("linker64", listOf(LINKER, "--help")),
    LIST("linker64 --list", listOf(LINKER, "--list", TOYBOX)),
    READ("Toybox sha256sum", listOf(TOYBOX, "sha256sum", ART_FILE))
}

internal class TrialResult(val exit: Int, val text: String, private val stderr: String = "") {
    // A linker fallback can otherwise look like a successful dependency check.
    fun configRejected(): Boolean = stderr.lineSequence().any {
        "failed to find generated linker configuration" in it ||
            "using default configuration instead" in it ||
            (ART_CONFIG in it && ("couldn't read" in it || "couldn't parse" in it))
    }

    // Never include raw process output, host paths, addresses or document names.
    fun hint(): String {
        // libc and JNI are often just frames in the abort dump. An exit
        // status alone cannot identify the failing library or operation.
        if (exit == 134) return "exit 134 · possible SIGABRT"
        val text = stderr + "\n" + this.text
        val library = Regex("""\blib[A-Za-z0-9_+.-]{1,100}\.so\b""").findAll(text)
            .map { it.value }.distinct().take(3).joinToString(", ")
        val detail = when {
            "Unable to find class" in text || "ClassNotFoundException" in text -> "probe class unavailable"
            "NoClassDefFoundError" in text -> "missing Java class"
            "UnsatisfiedLinkError" in text -> "Java native library error"
            "Failed to initialize JNI invocation" in text -> "JNI invocation failed"
            "Failed to initialize runtime" in text -> "ART initialization failed"
            "Unrecognized option" in text || "Unknown option" in text -> "unsupported ART option"
            "Exception in thread" in text -> "uncaught Java exception"
            "cannot locate symbol" in text -> "unresolved symbol"
            "not found" in text -> "file or library not found"
            "Permission denied" in text -> "permission denied"
            "CANNOT LINK EXECUTABLE" in text -> "linker error"
            "No such file" in text -> "missing file"
            "Unknown command" in text -> "applet unavailable"
            exit == 139 -> "possible SIGSEGV"
            exit == 159 -> "possible SIGSYS"
            exit == 65 -> "check interpreter path"
            exit == 68 || exit == 69 -> "check ELF mapping"
            exit == 88 -> "check syscall filter setup"
            exit == 92 -> "check the loader's usercopy probe"
            else -> "unexpected result"
        }
        return "exit $exit · $detail" + if (library.isEmpty()) "" else " · $library"
    }
}

internal object Arm64Trial {
    private const val OUTPUT_LIMIT = 65536L

    internal fun assess(guest: TrialRoot, report: MutableList<String>, run: (TrialStep) -> TrialResult) {
        for (step in TrialStep.entries) {
            if (step == TrialStep.LIST && guest.incomplete != null)
                throw LayoutError("Toybox preparation · ${guest.incomplete}")
            val result = run(step)
            layout(result.exit == 0, "${step.label} · ${result.hint()}")
            when (step) {
                TrialStep.LINK -> {
                    layout(result.text.lineSequence().any { it.startsWith("Usage: ") && "[--list] PROGRAM" in it },
                        "linker64 exited 0 without the expected help output")
                    report += "linker64 · exit 0 · Android linker help confirmed"
                }
                TrialStep.LIST -> {
                    val matches = result.text.lineSequence().map { it.trim().split(Regex("\\s+")) }.any {
                        it.size >= 3 && it[0] == "libc.so" && it[1] == "=>" && it[2] == "$BIONIC/libc.so"
                    }
                    layout(matches, "linker64 --list exited 0 without resolving the staged libc.so")
                    report += "linker64 --list · exit 0 · libc.so resolved in the runtime APEX"
                }
                TrialStep.READ -> {
                    val fields = result.text.trim().split(Regex("\\s+"))
                    layout(fields.size == 2 && fields[1] == ART_FILE && fields[0] == guest.artHash,
                        "Toybox exited 0 without a matching libart.so SHA-256")
                    report += "Toybox sha256sum · exit 0 · libart.so SHA-256 matches OriginDroid"
                    report += "ARM64 file test passed"
                }
            }
        }
    }

    // Use the installed engine as a normal same-UID child. Never use a shell
    // or a caller-supplied program, bind, library search path or argument.
    internal fun command(tool: File, guest: TrialRoot, step: TrialStep): ProcessBuilder {
        val args = listOf(tool.absolutePath, "-r", guest.root.absolutePath, "--host-user", "--") + step.argv
        return ProcessBuilder(args).directory(guest.root).apply {
            environment().apply {
                clear()
                put("PATH", "/system/bin")
                put("ANDROID_ROOT", "/system")
                put("ANDROID_RUNTIME_ROOT", "/apex/com.android.runtime")
                put("ANDROID_ART_ROOT", "/apex/com.android.art")
                put("LD_LIBRARY_PATH", "$BIONIC:/system/lib64")
            }
        }
    }

    private fun invoke(work: File, process: ProcessBuilder, label: String, progress: (String) -> Unit,
                       log: TrialLog? = null, diagnostics: ArtDiagnostics? = null,
                       seconds: Long = 20): TrialResult {
        val status = "Running $label…"
        progress(status)
        val out = File.createTempFile("stdout-", ".tmp", work)
        val err = File.createTempFile("stderr-", ".tmp", work)
        val child = try {
            process.redirectOutput(out).redirectError(err).start()
        } catch (_: IOException) {
            throw LayoutError("$label · unable to start the packaged loader")
        }
        var stderr: String? = null
        try {
            child.outputStream.close()
            val start = System.nanoTime()
            while (child.isAlive) {
                if (log == null || diagnostics == null || !log.receive(diagnostics)) {
                    child.waitFor(50, TimeUnit.MILLISECONDS)
                }
                if (!child.isAlive) break
                progress(status)
                layout(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(seconds), "$label timed out")
                layout(out.length() + err.length() <= OUTPUT_LIMIT, "$label output limit")
            }
            layout(out.length() + err.length() <= OUTPUT_LIMIT, "$label output limit")
            // Only stdout can establish progress in the test.
            stderr = err.readText()
            return TrialResult(child.exitValue(), out.readText(), stderr)
        } finally {
            if (child.isAlive) {
                child.destroyForcibly()
                child.waitFor(2, TimeUnit.SECONDS)
            }
            if (diagnostics != null) {
                log?.drain(diagnostics)
                try {
                    // On a timeout or output-limit stop, retain only a prefix.
                    diagnostics.stderr(stderr ?: err.inputStream().use { input ->
                        val bytes = ByteArray(OUTPUT_LIMIT.toInt())
                        String(bytes, 0, input.read(bytes).coerceAtLeast(0), Charsets.UTF_8)
                    })
                } catch (_: IOException) { /* Keep the original failure. */ }
            }
            out.delete()
            err.delete()
        }
    }

    private fun runArt(tool: File, guest: TrialRoot, work: File, report: MutableList<String>,
                       progress: (String) -> Unit) {
        val nonce = ArtTrial.challenge()
        var last: ArtDiagnostics? = null
        var socketAvailable = false
        try {
            ArtTrial.assess(nonce, report) { step ->
                // Do not attribute a late version-query packet to Java startup.
                val diagnostics = ArtDiagnostics()
                last = diagnostics
                TrialLog.open(guest.root).use { log ->
                    socketAvailable = log != null
                    invoke(work, ArtTrial.command(tool, guest, step, nonce), step.label, progress,
                        log, diagnostics, if (step == ArtStep.JAVA) 90 else 20)
                }
            }
        } catch (error: LayoutError) {
            last?.let { report.addAll(it.failure(socketAvailable)) }
            throw error
        }
    }

    // Isolate loader diagnostics from the manager and app_process64. A failed
    // symbol check is advisory. Process limits and cancellation still apply.
    private fun checkLookup(tool: File, guest: TrialRoot, work: File, report: MutableList<String>,
                            progress: (String) -> Unit, lookup: GuestLookup) {
        val label = lookup.label
        val diagnostics = ArtDiagnostics()
        TrialLog.open(guest.root).use { log ->
            val result = invoke(work, FrameworkTrial.lookupCommand(tool, guest, lookup), label,
                progress, log, diagnostics, 40)
            try {
                when (lookup) {
                    GuestLookup.GRAPHICS -> {
                        FrameworkTrial.verifyGraphics(result)
                        report += "$label · libandroid.so opened · both AHardwareBuffer conversions and ANativeWindow_fromSurface resolved"
                    }
                    GuestLookup.CONNECTIVITY, GuestLookup.STATSD, GuestLookup.CONSCRYPT ->
                        report += FrameworkTrial.verifyBootJni(lookup, result)
                    GuestLookup.VIVO -> report += "$label · ${VivoRuntime.verify(guest.root, result)}"
                    GuestLookup.MEDIA, GuestLookup.SOUNDPOOL, GuestLookup.EFFECT, GuestLookup.RTP ->
                        report += "$label · ${FrameworkTrial.verifyPlatformJni(lookup, result)}"
                    GuestLookup.ART_PLUGIN -> {
                        FrameworkTrial.verifyArtPlugin(result)
                        report += "$label · ${ZygotePlugin.NAME} opened · plugin and client symbols resolved"
                    }
                }
            } catch (e: LayoutError) {
                report += "$label · ${e.message}"
                report += diagnostics.failure(log != null)
            }
        }
    }

    // Walk only our dedicated scratch tree. Never follow symlinks on cleanup,
    // including leftovers from a process killed during the previous trial.
    private fun clear(dir: File) {
        val path = dir.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    @Synchronized
    internal fun <T> inWorkspace(base: File, block: (File) -> T): T {
        // Keep the private log socket within sockaddr_un.sun_path on Android.
        val work = File(base, "od24")
        clear(work)
        layout(work.mkdir(), "Cannot create private trial space")
        return try { block(work) } finally { clear(work) }
    }

    fun run(file: FileChannel, base: File, source: TrialSource, libDir: File,
            progress: (String) -> Unit, probe: ByteArray? = null, binder: ByteArray? = null,
            framework: Boolean = false, zygote: ZygoteRequest? = null): List<String> {
        require(binder == null || probe != null)
        require(!framework || binder != null)
        require(zygote == null || framework)
        val preload = zygote?.mode == ZygoteMode.EAGER
        val kind = when {
            preload -> "Zygote preload"
            zygote != null -> "Zygote listener"
            framework -> "framework"
            binder != null -> "Binder"
            probe != null -> "ART"
            else -> "file"
        }
        val report = mutableListOf("OriginDroid 0.40 · Android 15 ARM64 $kind test")
        try {
            val tool = File(libDir, "libtawcroot.so")
            layout(tool.isFile && tool.canExecute(), "Installed ARM64 loader unavailable")
            inWorkspace(base) { work ->
                TrialImages.withImages(source, file, work, report, progress, framework) { tree, ext ->
                    val stager = TrialStager(work, report, progress)
                    val guest = stager.prepare(tree)
                    assess(guest, report) { step -> invoke(work, command(tool, guest, step), step.label, progress) }
                    if (probe != null) {
                        report += "Preparing standalone ART"
                        stager.prepareArt(tree, probe, binder != null)
                        runArt(tool, guest, work, report, progress)
                        if (binder != null) {
                            report += "Preparing private Binder"
                            stager.prepareBinder(tree, binder)
                            val trial = BinderTrial(guest, libDir, work, report, preload, progress)
                            trial.exchange()
                            report += "Preparing guest servicemanager"
                            val linker = stager.prepareManager(tree, BinderTrial.currentContext())
                            val jars = if (framework) {
                                report += "Preparing Android framework"
                                val zygoteSource = if (zygote != null) source else null
                                val bootJars = stager.Framework(tree, ext).prepare(zygoteSource, preload)
                                val check = FrameworkTrial.command(tool, guest)
                                val diagnostics = ArtDiagnostics()
                                TrialLog.open(guest.root).use { log ->
                                    try {
                                        FrameworkTrial.verifyListing(invoke(work, check, "app_process64 dependencies",
                                            progress, log, diagnostics, 40))
                                    } catch (e: LayoutError) {
                                        report += diagnostics.failure(log != null)
                                        throw e
                                    }
                                }
                                report += "app_process64 · framework, Binder and runtime libc.so resolved"
                                checkLookup(tool, guest, work, report, progress, GuestLookup.GRAPHICS)
                                if (ConnectivityJni.T_JAR in bootJars)
                                    checkLookup(tool, guest, work, report, progress, GuestLookup.CONNECTIVITY)
                                if (StatsJni.JAR in bootJars)
                                    checkLookup(tool, guest, work, report, progress, GuestLookup.STATSD)
                                if (zygote != null)
                                    checkLookup(tool, guest, work, report, progress, GuestLookup.ART_PLUGIN)
                                if (zygoteSource == TrialSource.X100)
                                    checkLookup(tool, guest, work, report, progress, GuestLookup.VIVO)
                                if (preload) {
                                    checkLookup(tool, guest, work, report, progress, GuestLookup.CONSCRYPT)
                                    for (lookup in GuestLookup.entries) {
                                        if (lookup.platform != null)
                                            checkLookup(tool, guest, work, report, progress, lookup)
                                    }
                                }
                                bootJars
                            } else emptyList()
                            val targets = if (framework) stager.prepareFrameworkLookups() else emptyList()
                            val prepareZygote: (() -> Unit)? = zygote?.let { request ->
                                { stager.prepareZygote(tree, request.supervisor) }
                            }
                            trial.manager(linker, { pid, message -> stager.publishReady(pid, message, framework, preload) },
                                jars, targets, prepareZygote) { stager.prepareRegistryClient(tree) }
                        }
                    }
                }
            }
            report += "Temporary test files removed"
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: LayoutError) {
            report += "Stopped · ${e.message}"
        } catch (_: java.util.zip.ZipException) {
            report += "Stopped · invalid ZIP data or CRC"
        } catch (_: IOException) {
            report += "Stopped · local file or scratch storage error"
        } catch (_: LinkageError) {
            report += "Stopped · image decoder unavailable"
        } catch (_: RuntimeException) {
            report += "Stopped · unsupported image or process setup"
        }
        return report + if (zygote != null) "$kind test only. No Android init, system_server, app launch or launcher."
        else if (framework) "Framework tool test only. No init, Zygote, system_server or launcher."
        else if (binder != null) "Standalone service test only. No init, Zygote, system_server or launcher."
        else "No init, Android services or launcher started. This test cannot confirm a boot."
    }
}
