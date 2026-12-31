// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal const val MANAGER = "/system/bin/servicemanager"
internal const val BINDER_PROBE = "/system/bin/origin-binder"

internal enum class BinderStep(val label: String) {
    DRIVER("Private binderd"), PEER("Binder peer"), CLIENT("Binder client"),
    LIST("servicemanager dependencies"), SERVICE("servicemanager"), QUERY("Manager inquiry")
}

/** A short-lived driver per test, with no connection to the phone's Binder.
 * The first driver never hosts the real service. The second never runs the
 * challenge peer. Nothing from this workspace can mark a container booted. */
internal class BinderTrial(private val guest: TrialRoot, private val lib: File, private val work: File,
                           private val report: MutableList<String>, private val progress: (String) -> Unit) {
    companion object {
        private const val LIMIT = 65536
        private val challenge = Regex("[0-9a-f]{32}")

        // The child's host identity is the application's. Only copy this
        // process's own label, verbatim, into the temporary private root.
        fun currentContext(): ByteArray {
            for (path in listOf("/proc/thread-self/attr/current", "/proc/self/attr/current")) try {
                File(path).inputStream().use { input ->
                    val data = ByteArray(4097)
                    val n = input.read(data)
                    if (n in 1..4096) return data.copyOf(n)
                }
            } catch (_: IOException) { /* Never replace the label with a guessed identity. */ }
            throw LayoutError("Cannot read the app's own security context")
        }

        private fun checked(step: BinderStep, result: TrialResult) {
            if (result.exit == 0) {
                layout(!result.configRejected(), "${step.label} · linker configuration rejected")
                return
            }
            val reason = when {
                step !in setOf(BinderStep.CLIENT, BinderStep.QUERY, BinderStep.PEER) -> result.hint()
                else -> when (result.exit) {
                    11 -> "no private Binder socket"
                    12 -> "Binder socket open or file type check failed"
                    13 -> "Binder protocol version check failed"
                    14 -> "Binder thread limit failed"
                    15 -> "Binder mapping failed"
                    16, 17 -> "Binder write failed"
                    18 -> "Binder read failed"
                    in 19..24 -> "unexpected Binder message"
                    25 -> "peer context registration failed"
                    in 26..29 -> "challenge exchange failed"
                    30 -> "no manager reply"
                    31 -> "invalid ping reply"
                    32 -> "unexpected manager descriptor"
                    else -> result.hint()
                }
            }
            throw LayoutError("${step.label} · $reason" +
                if (reason.startsWith("exit ")) "" else " (exit ${result.exit})")
        }

        fun checkExchange(nonce: String, peer: TrialResult, client: TrialResult) {
            require(challenge.matches(nonce))
            checked(BinderStep.PEER, peer)
            checked(BinderStep.CLIENT, client)
            layout(peer.text.trimEnd() == "OD20_READY\nOD20_REPLIED" &&
                client.text.trimEnd() == "OD20_REPLY ${nonce.reversed()}", "Binder · reply does not match this run")
        }

        fun checkListing(result: TrialResult, linker: ManagerLinker) {
            checked(BinderStep.LIST, result)
            val rows = result.text.lineSequence().map { it.trim().split(Regex("\\s+")).take(3) }.toList()
            for (name in ManagerLinker.bionicNames + "libbinder.so") {
                val dir = if (name == "libbinder.so") "/system/lib64" else linker.bionicDir
                val matches = rows.filter { it.firstOrNull() == name }
                if (matches.isEmpty() && name != "libc.so" && name != "libbinder.so") continue
                if (matches != listOf(listOf(name, "=>", "$dir/$name"))) {
                    val actual = when (matches.size) {
                        0 -> "absent"
                        1 -> ManagerLinker.describe(matches.single().getOrNull(2))
                        else -> "multiple entries"
                    }
                    throw LayoutError("servicemanager · expected $dir/$name · found $actual")
                }
            }
        }

        fun checkManager(reply: TrialResult, live: Boolean) {
            checked(BinderStep.QUERY, reply)
            layout(live, "servicemanager or private driver exited during inquiry")
            layout(reply.text.trimEnd() == "OD20_PONG\nOD20_INTERFACE android.os.IServiceManager",
                "servicemanager · ping or interface reply unconfirmed")
        }

        private fun prefix(file: File): String {
            if (!file.isFile) return ""
            return file.inputStream().use {
                val bytes = ByteArray(LIMIT)
                String(bytes, 0, it.read(bytes).coerceAtLeast(0), Charsets.UTF_8)
            }
        }
    }

    internal fun command(step: BinderStep, dir: File, nonce: String = "",
                         linker: ManagerLinker? = null): ProcessBuilder {
        require(if (step == BinderStep.CLIENT) challenge.matches(nonce) else nonce.isEmpty())
        require((linker != null) == (step == BinderStep.LIST || step == BinderStep.SERVICE))
        if (step == BinderStep.DRIVER) {
            return ProcessBuilder(File(lib, "liborigin_engine.so").absolutePath, "--trial-binderd")
                .directory(dir).apply { environment().clear() }
        }
        val args = mutableListOf(File(lib, "libtawcroot.so").absolutePath, "-r", guest.root.absolutePath,
            "--host-user", "-b", "/dev/urandom:/dev/urandom:ro")
        if (step != BinderStep.LIST)
            args += listOf("-b", File(dir, "binderfs").absolutePath + ":/dev/binderfs")
        if (linker == ManagerLinker.BOOTSTRAP)
            args += listOf("-b", File(guest.root, BOOT_CONFIG_DIR).absolutePath + ":/linkerconfig:ro")
        if (step == BinderStep.SERVICE) args += "--service-trial"
        args += "--"
        args += when (step) {
            BinderStep.LIST -> listOf(requireNotNull(linker).path, "--list", MANAGER)
            BinderStep.SERVICE -> listOf(MANAGER)
            BinderStep.PEER -> listOf(BINDER_PROBE, "peer")
            BinderStep.CLIENT -> listOf(BINDER_PROBE, "client", nonce)
            BinderStep.QUERY -> listOf(BINDER_PROBE, "manager")
            BinderStep.DRIVER -> error("Unexpected driver command")
        }
        return ProcessBuilder(args).directory(guest.root).apply {
            environment().apply {
                clear()
                put("PATH", "/system/bin")
                put("ANDROID_ROOT", "/system")
                put("ANDROID_RUNTIME_ROOT", "/apex/com.android.runtime")
                put("ANDROID_DATA", "/data")
                put("TMPDIR", "/data/local/tmp")
            }
        }
    }

    private class Child(val step: BinderStep, val process: Process, val out: File, val err: File) : Closeable {
        fun result() = TrialResult(process.exitValue(), prefix(out), prefix(err))
        fun requireLive() {
            if (!process.isAlive) {
                checked(step, result())
                throw LayoutError("${step.label} · unexpected early exit")
            }
        }
        override fun close() {
            if (process.isAlive) {
                process.destroyForcibly()
                layout(process.waitFor(3, TimeUnit.SECONDS), "${step.label} · cleanup timed out")
            }
        }
    }

    private val kmsg = File(guest.root, "dev/kmsg")
    private inner class Session(val dir: File, val log: TrialLog?) {
        val diagnostics = ArtDiagnostics()
        private val children = mutableListOf<Child>()
        fun start(step: BinderStep, nonce: String = "", linker: ManagerLinker? = null): Child {
            progress("Running ${step.label}…")
            val out = File(dir, "${step.name}.out")
            val err = File(dir, "${step.name}.err")
            val process = try {
                command(step, dir, nonce, linker).redirectOutput(out).redirectError(err).start()
            } catch (_: IOException) { throw LayoutError("${step.label} · could not start") }
            try { process.outputStream.close() } catch (_: IOException) { /* Child exited. */ }
            return Child(step, process, out, err).also { children += it }
        }

        fun waitFor(label: String, done: () -> Boolean) {
            val start = System.nanoTime()
            while (true) {
                progress("$label…")
                layout(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(12), "$label · timed out")
                layout(kmsg.length() <= LIMIT && children.all { it.out.length() + it.err.length() <= LIMIT },
                    "$label · output limit")
                if (done()) return
                if (log == null || !log.receive(diagnostics)) Thread.sleep(25)
            }
        }

        fun failure() {
            log?.drain(diagnostics)
            val messages = listOf(prefix(kmsg)) + children.asReversed().map { prefix(it.err) }
            diagnostics.stderr(messages.joinToString("\n"))
            report += diagnostics.failure(log != null)
        }
    }

    private fun session(name: String, run: Session.() -> Unit) {
        val dir = File(work, name)
        layout(dir.mkdir(), "Cannot create private Binder session")
        TrialLog.open(guest.root).use { log ->
            val current = Session(dir, log)
            try { run(current) } catch (e: LayoutError) {
                current.failure()
                throw e
            }
        }
    }

    private fun Session.withDriver(block: (Child) -> Unit) {
        start(BinderStep.DRIVER).use { driver ->
            waitFor("Starting private Binder driver") {
                driver.requireLive()
                File(dir, "binderfs/ready").isFile
            }
            block(driver)
            driver.requireLive()
        }
    }

    fun exchange() {
        val nonce = ArtTrial.challenge()
        session("exchange") {
            withDriver { driver ->
                start(BinderStep.PEER).use { peer ->
                    waitFor("Waiting for private peer") {
                        driver.requireLive()
                        peer.requireLive()
                        peer.out.length() >= 11 && prefix(peer.out).startsWith("OD20_READY\n")
                    }
                    start(BinderStep.CLIENT, nonce).use { client ->
                        waitFor("Checking a fresh Binder reply") {
                            driver.requireLive()
                            if (!client.process.isAlive) checked(client.step, client.result())
                            if (!peer.process.isAlive) checked(peer.step, peer.result())
                            !peer.process.isAlive && !client.process.isAlive
                        }
                        checkExchange(nonce, peer.result(), client.result())
                    }
                }
            }
        }
        report += "Private Binder · two guest processes · fresh reply verified · both exited 0"
    }

    fun manager(linker: ManagerLinker) {
        session("manager") {
            start(BinderStep.LIST, linker = linker).use { listing ->
                waitFor("Checking servicemanager libraries") { !listing.process.isAlive }
                checkListing(listing.result(), linker)
            }
            report += "servicemanager · system libbinder.so and ${linker.bionicDir}/libc.so resolved"
            withDriver { driver ->
                start(BinderStep.SERVICE, linker = linker).use { server ->
                    report += "servicemanager · process launched · awaiting Binder reply"
                    start(BinderStep.QUERY).use { query ->
                        waitFor("Waiting for Android's service manager") {
                            driver.requireLive()
                            server.requireLive()
                            !query.process.isAlive
                        }
                        val reply = query.result()
                        if (reply.text.lineSequence().firstOrNull() == "OD20_PONG")
                            report += "servicemanager · ping answered"
                        checkManager(reply, driver.process.isAlive && server.process.isAlive)
                    }
                }
            }
        }
        report += "servicemanager · android.os.IServiceManager replied · test processes stopped"
        val message = prefix(kmsg)
        report += if ("Could not self register" in message) "Manager self-registration failed"
            else "Manager self-registration and other services unverified"
        if ("Failed to set servicemanager ready property" in message)
            report += "Guest readiness property unavailable"
    }
}
