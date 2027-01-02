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
    LIST("servicemanager dependencies"), SERVICE("servicemanager"), QUERY("Manager inquiry"),
    REGISTRY_DRIVER("Registry binderd"), POLICY("Private registry policy"),
    FRAMEWORK("app_process64 tool"), ZYGOTE("Guest Zygote"),
    LISTENER("Private readiness socket"), READ("Guest property reader"), REGISTRY("Guest service list")
}

/** A short-lived driver per test, with no connection to the phone's Binder.
 * The first driver never hosts the real service. The second never runs the
 * challenge peer. Nothing from this workspace can mark a container booted. */
internal class BinderTrial(private val guest: TrialRoot, private val lib: File, private val work: File,
                           private val report: MutableList<String>, private val preload: Boolean = false,
                           private val progress: (String) -> Unit) {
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
                step == BinderStep.POLICY -> when (result.exit) {
                    51 -> "guest process label unavailable"
                    52 -> "could not open the private decision socket"
                    53 -> "timed out waiting for a policy query"
                    54 -> "manager credentials unconfirmed"
                    55 -> "invalid policy packet"
                    56 -> "could not send the decision"
                    57 -> RegistryPolicy.rejection(result.text)
                    58 -> "query limit reached"
                    else -> result.hint()
                }
                step == BinderStep.LISTENER -> when (result.exit) {
                    41, 42 -> "could not listen in the guest directory"
                    43 -> "no manager property request"
                    44, 45 -> "peer identity unavailable"
                    46, 47 -> "unrecognized readiness request"
                    else -> result.hint()
                }
                step == BinderStep.SERVICE && result.exit == 98 -> "could not prepare the private process label"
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
                         linker: ManagerLinker? = null, jars: List<String> = emptyList()): ProcessBuilder {
        if (step == BinderStep.ZYGOTE) {
            require(linker == null && nonce.isEmpty())
            return ZygoteTrial.command(File(lib, "libtawcroot.so"), guest, dir, jars, preload)
        }
        if (step == BinderStep.FRAMEWORK) {
            require(linker == null)
            return FrameworkTrial.command(File(lib, "libtawcroot.so"), guest, dir, jars, nonce, checkPreload = preload)
        }
        require(jars.isEmpty())
        require(if (step == BinderStep.CLIENT) challenge.matches(nonce) else nonce.isEmpty())
        require((linker != null) == (step == BinderStep.LIST || step == BinderStep.SERVICE))
        val mode = when (step) {
            BinderStep.DRIVER -> "--trial-binderd"
            BinderStep.REGISTRY_DRIVER -> "--trial-registry-driver"
            BinderStep.LISTENER -> "--trial-ready"
            BinderStep.POLICY -> "--trial-policy"
            else -> null
        }
        if (mode != null) {
            val driver = step == BinderStep.DRIVER || step == BinderStep.REGISTRY_DRIVER
            return ProcessBuilder(File(lib, "liborigin_engine.so").absolutePath, mode)
                .directory(if (driver) dir else guest.root).apply { environment().clear() }
        }
        val args = mutableListOf(File(lib, "libtawcroot.so").absolutePath, "-r", guest.root.absolutePath,
            "--host-user", "-b", "/dev/urandom:/dev/urandom:ro")
        if (step != BinderStep.LIST && step != BinderStep.READ)
            args += listOf("-b", File(dir, "binderfs").absolutePath + ":/dev/binderfs")
        // Android's property reader expects guest filesystem ownership. The
        // engine records virtual owners inside the disposable trial only.
        if (step == BinderStep.READ || step == BinderStep.REGISTRY) args += "--owners"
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
            BinderStep.READ -> listOf(BINDER_PROBE, "read-ready")
            BinderStep.REGISTRY -> listOf(SERVICE_TOOL, "list")
            else -> error("Unexpected helper command")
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
        var diagnostics = ArtDiagnostics()
        private val children = mutableListOf<Child>()
        fun start(step: BinderStep, nonce: String = "", linker: ManagerLinker? = null,
                  jars: List<String> = emptyList()): Child {
            progress("Running ${step.label}…")
            val out = File(dir, "${step.name}.out")
            val err = File(dir, "${step.name}.err")
            val process = try {
                command(step, dir, nonce, linker, jars).redirectOutput(out).redirectError(err).start()
            } catch (_: IOException) { throw LayoutError("${step.label} · could not start") }
            try { process.outputStream.close() } catch (_: IOException) { /* Child exited. */ }
            return Child(step, process, out, err).also { children += it }
        }

        fun waitFor(label: String, seconds: Long = 12, done: () -> Boolean) {
            val start = System.nanoTime()
            while (true) {
                progress("$label…")
                layout(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(seconds), "$label · timed out")
                layout(kmsg.length() <= LIMIT && children.all { it.out.length() + it.err.length() <= LIMIT },
                    "$label · output limit")
                children.firstOrNull { it.step == BinderStep.POLICY }?.requireLive()
                if (done()) return
                if (log == null || !log.receive(diagnostics)) Thread.sleep(25)
            }
        }

        fun failure() {
            log?.drain(diagnostics)
            val messages = if (children.lastOrNull()?.step in setOf(BinderStep.FRAMEWORK, BinderStep.ZYGOTE))
                listOf(prefix(children.last().err), prefix(kmsg))
            else listOf(prefix(kmsg)) + children.asReversed().map { prefix(it.err) }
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

    private fun Session.withDriver(registry: Boolean = false, block: (Child) -> Unit) {
        start(if (registry) BinderStep.REGISTRY_DRIVER else BinderStep.DRIVER).use { driver ->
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

    private fun Session.readReady(published: Boolean, vivo: VivoOsVersion? = null) {
        start(BinderStep.READ).use { reader ->
            waitFor("Reading the guest property area") { !reader.process.isAlive }
            checked(reader.step, reader.result())
            GuestRegistry.verifyRead(reader.result(), published, vivo, preload && published)
        }
    }

    private fun Session.inquire(driver: Child, server: Child) {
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
        report += "servicemanager · android.os.IServiceManager replied"
    }

    private fun Session.registry(driver: Child, server: Child, policy: Child): String {
        val baseline = start(BinderStep.REGISTRY).use { client ->
            waitFor("Reading the guest service registry") {
                driver.requireLive()
                server.requireLive()
                !client.process.isAlive
            }
            policy.requireLive()
            GuestRegistry.verifyList(client.result(), driver.process.isAlive && server.process.isAlive,
                "Could not self register" in prefix(kmsg))
            prefix(policy.out).also { RegistryPolicy.verify(prefix(server.err), it, complete = true) }
        }
        report += "Guest policy · client list and find verified"
        report += "Guest service list · manager [android.os.IServiceManager] · registration confirmed"
        return baseline
    }

    private fun Session.withPolicy(block: (Child) -> Unit) {
        start(BinderStep.POLICY).use { policy ->
            waitFor("Opening private registry policy") { prefix(policy.out) == "OD23_POLICY\n" }
            block(policy)
            policy.requireLive()
        }
    }

    private fun Session.framework(driver: Child, server: Child, policy: Child, jars: List<String>,
                                  baseline: String, targets: List<String>) {
        report += "Starting app_process64 · tool mode"
        log?.drain(diagnostics)
        diagnostics = ArtDiagnostics()
        val nonce = ArtTrial.challenge()
        start(BinderStep.FRAMEWORK, nonce, jars = jars).use { client ->
            fun reportDenials() {
                val denied = RegistryPolicy.verifyFramework(prefix(server.err), baseline, prefix(policy.out), targets)
                if (denied.isNotEmpty()) {
                    val mapped = denied.distinct().take(6).joinToString(", ")
                    report += "Guest policy · reader find denied ×${denied.size} · mappings · $mapped"
                }
            }
            try {
                waitFor("Waiting for the guest Android framework", 90) {
                    driver.requireLive()
                    server.requireLive()
                    !client.process.isAlive
                }
                policy.requireLive()
            } catch (e: LayoutError) {
                // A timeout can follow a normal denial. Preserve it only if
                // the complete transcript still checks out for this manager.
                try {
                    report += FrameworkTrial.interrupted(nonce, prefix(client.out))
                    reportDenials()
                } catch (_: IOException) { /* Preserve the original stop. */ }
                throw e
            }
            reportDenials()
            report += "Private registry · active through framework tool exit"
            FrameworkTrial.verify(nonce, client.result(), report, checkPreload = preload)
        }
    }

    private fun Session.zygote(driver: Child, server: Child, policy: Child, jars: List<String>,
                               baseline: String, targets: List<String>) {
        val prior = prefix(policy.out)
        val denied = RegistryPolicy.verifyFramework(prefix(server.err), baseline, prior, targets)
        log?.drain(diagnostics)
        val trace = if (preload) PreloadTrace() else null
        diagnostics = ArtDiagnostics(zygote = true, preload = trace)
        report += "Starting app_process64 · Zygote mode · " + if (preload) "eager preload" else "lazy preload"
        start(BinderStep.ZYGOTE, jars = jars).use { supervisor ->
            try {
                val status = if (preload) "Waiting for class and resource preload and both Zygote listeners"
                    else "Waiting for the two private Zygote listeners"
                waitFor(status, if (preload) 110 else 85) {
                    driver.requireLive()
                    server.requireLive()
                    !supervisor.process.isAlive
                }
            } finally {
                ZygoteTrial.checkpoints(prefix(supervisor.out), report, preload)
                log?.drain(diagnostics)
                if (trace != null) report += trace.summary()
                if (diagnostics.sawZygoteAnnouncement)
                    report += "Zygote · Android announced it was accepting command connections"
            }
            policy.requireLive()
            val current = prefix(policy.out)
            layout(current.startsWith(prior), "Zygote · registry history changed")
            val more = RegistryPolicy.verifyFramework(prefix(server.err), baseline, current, targets).drop(denied.size)
            if (more.isNotEmpty()) report += "Zygote · guest reader find denied ×${more.size}"
            ZygoteTrial.verify(supervisor.result(), preload)
            if (trace == null) report += "Zygote listener test passed · supervisor exited 0"
            else {
                report += "Zygote · eager startup reached both listeners · supervisor exited 0"
                trace.verify()
                report += "Zygote preload test passed · preload returned and both listeners confirmed"
            }
        }
    }

    fun manager(linker: ManagerLinker, publish: (String, String) -> VivoOsVersion?,
                jars: List<String> = emptyList(), targets: List<String> = emptyList(),
                prepareZygote: (() -> Unit)? = null, prepareClient: () -> Unit) {
        require(jars.isNotEmpty() || targets.isEmpty())
        require(prepareZygote == null || jars.isNotEmpty())
        require(!preload || prepareZygote != null)
        session("manager") {
            start(BinderStep.LIST, linker = linker).use { listing ->
                waitFor("Checking servicemanager libraries") { !listing.process.isAlive }
                checkListing(listing.result(), linker)
            }
            report += "servicemanager · system libbinder.so and ${linker.bionicDir}/libc.so resolved"
            readReady(false)
            report += "Guest readiness property · initially absent"
            withDriver(registry = true) { driver ->
                withPolicy { policy ->
                    start(BinderStep.LISTENER).use { receiver ->
                        waitFor("Opening private readiness socket") {
                            receiver.requireLive()
                            prefix(receiver.out) == "OD22_LISTEN\n"
                        }
                        start(BinderStep.SERVICE, linker = linker).use { server ->
                            inquire(driver, server)
                            val message = prefix(kmsg)
                            if ("Could not self register" in message) report += "Manager self-registration failed"
                            layout("Failed to set servicemanager ready property" !in message,
                                "Manager could not send the guest readiness property")
                            waitFor("Checking the manager's readiness request") {
                                driver.requireLive()
                                server.requireLive()
                                !receiver.process.isAlive
                            }
                            val received = receiver.result()
                            checked(receiver.step, received)
                            val vivo = publish(prefix(server.err), received.text)
                            report += "servicemanager · guest UID 1000 · host app identity unchanged"
                            report += "Guest readiness property · request verified from live manager"
                            readReady(true, vivo)
                            server.requireLive()
                            driver.requireLive()
                            report += "Guest Bionic · servicemanager.ready=true read back"
                            if (vivo != null)
                                report += "Guest Bionic · ro.vivo.os.version=" + vivo.value + " read back"
                            if (preload)
                                report += "Guest Bionic · ${PreloadInputs.HEAP_KEY}=${PreloadInputs.HEAP_SIZE} read back"
                            policy.requireLive()
                            RegistryPolicy.verify(prefix(server.err), prefix(policy.out), complete = false)
                            report += "Guest policy · manager add verified"
                            prepareClient()
                            val baseline = registry(driver, server, policy)
                            if (jars.isNotEmpty()) framework(driver, server, policy, jars, baseline, targets)
                            if (prepareZygote != null) {
                                report += "Preparing guest Zygote"
                                prepareZygote()
                                zygote(driver, server, policy, jars, baseline, targets)
                            }
                        }
                    }
                }
            }
        }
        report += "Registry test passed · test processes stopped"
    }
}
