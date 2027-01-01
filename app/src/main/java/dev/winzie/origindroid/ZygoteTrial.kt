// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File

internal const val ZYGOTE_PROBE = "/system/bin/origin-zygote"

// The release runtime opens this plugin by basename in the default namespace.
// Only its client library may come from the separate adbd module.
internal object ZygotePlugin {
    const val NAME = "libadbconnection.so"
    const val PATH = "/apex/com.android.art/lib64/$NAME"
    const val CLIENT = "libadbconnection_client.so"
    const val APEX = "com.android.adbd"
    const val DIR = "/apex/$APEX/lib64"
    val clients = setOf("$DIR/$CLIENT", "/system/lib64/$CLIENT", "/system_ext/lib64/$CLIENT",
        "/apex/com.android.art/lib64/$CLIENT")
}

/** Observe the real lazy Zygote's two listens without sending any commands.
 * Android init scripts, preload, fork requests and system_server are out of scope. */
internal object ZygoteTrial {
    private val spaces = Regex("""\s+""")
    private val end = Regex("""OD31_(SIGNAL|EXIT) ([0-9]{1,3})""")

    // Read the primary stanza as evidence only. Nothing in the rc file
    // becomes a program argument, socket path, mode, UID or group list.
    fun checkRole(rc: String) {
        val lines = rc.lineSequence().map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }.map { it.split(spaces) }.toList()
        val start = lines.indices.singleOrNull { lines[it].take(2) == listOf("service", "zygote") }
            ?: throw LayoutError("Expected one primary Zygote declaration")
        val command = lines[start]
        layout(command.take(6) == listOf("service", "zygote", APP_PROCESS, "-Xzygote", "/system/bin", "--zygote") &&
            command.drop(6).filter { it.startsWith("--socket-name=") }.all { it == "--socket-name=zygote" },
            "Unrecognized primary ARM64 Zygote command")
        val stanza = lines.drop(start + 1).takeWhile { it.first() !in setOf("service", "on", "import") }
        val user = stanza.singleOrNull { it.first() == "user" }
        layout(user?.size == 2 && user[1] in setOf("root", "0"), "Zygote rc · guest user unconfirmed")
        for (name in listOf("zygote", "usap_pool_primary")) {
            val socket = stanza.singleOrNull { it.take(2) == listOf("socket", name) }
            layout(socket?.getOrNull(2)?.substringBefore('+') == "stream", "Zygote rc · missing stream socket $name")
        }
    }

    fun command(loader: File, guest: TrialRoot, session: File, jars: List<String>): ProcessBuilder {
        FrameworkTrial.validate(jars)
        // The existing loader's --init session enables its userspace mount
        // table and virtual IDs. PID 1 is the fixed observer, never /init.
        val args = listOf(loader.absolutePath, "-r", guest.root.absolutePath, "--init", "--owners",
            "-b", "/dev/urandom:/dev/urandom:ro", "-b", File(guest.root, APP_CONFIG).absolutePath + ":/linkerconfig:ro") +
            FrameworkTrial.sessionBinds(guest, session) + listOf("--", ZYGOTE_PROBE)
        return ProcessBuilder(args).directory(guest.root).apply {
            ArtTrial.environment(environment(), jars.joinToString(":"))
        }
    }

    private val stages = listOf(
        "OD31_BOUND" to "private sockets bound, unlinked and initially idle",
        "OD31_CHILD" to "guest child created",
        "OD31_PRIMARY" to "primary socket listening",
        "OD31_POOL" to "USAP socket listening",
        "OD31_STABLE" to "both listeners observed for one second",
        "OD31_REAPED" to "child stopped and reaped"
    )

    fun checkpoints(text: String, report: MutableList<String>) {
        for ((row, stage) in text.lineSequence().zip(stages.asSequence())) {
            if (row != stage.first) break
            report += "Zygote · ${stage.second}"
        }
    }

    fun verify(result: TrialResult) {
        layout(!result.configRejected(), "Zygote · guest linker configuration rejected")
        if (result.exit != 0) {
            val reason = when (result.exit) {
                60 -> "virtual supervisor identity unconfirmed"
                61 -> "unexpected boot environment"
                62 -> "could not prepare the primary socket"
                63 -> "could not prepare the USAP socket"
                64 -> "could not create the guest child"
                65 -> {
                    val status = end.matchEntire(result.text.trimEnd().substringAfterLast('\n'))
                    val code = status?.groupValues?.get(2)?.toIntOrNull()
                    when {
                        status == null || code == null || code !in 0..255 -> "guest stopped before completion"
                        status.groupValues[1] == "SIGNAL" -> "guest stopped by signal $code"
                        code == 125 -> "guest child setup failed"
                        code == 126 -> "guest execution denied for app_process64"
                        code == 127 -> "guest exec of app_process64 failed"
                        else -> "guest exited early with code $code"
                    }
                }
                66 -> "unexpected listener state"
                67 -> "listener startup timed out"
                68 -> "could not confirm guest child cleanup"
                else -> "supervisor · ${result.hint()}"
            }
            throw LayoutError("Zygote · $reason")
        }
        layout(result.text == stages.joinToString("") { it.first + "\n" },
            "Zygote · missing or unexpected listener evidence")
    }
}
