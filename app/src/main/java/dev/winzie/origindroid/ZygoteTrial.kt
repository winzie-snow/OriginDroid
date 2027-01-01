// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

internal const val ZYGOTE_PROBE = "/system/bin/origin-zygote"
internal enum class ZygoteMode { LAZY, EAGER }
internal class ZygoteRequest(val mode: ZygoteMode, val supervisor: ByteArray)

// Only the verified PD2309 Zygote trial requests this extra native root.
internal object VivoRuntime {
    const val LIB = "libvivo_runtime.so"
    const val SYSTEM = "/system/lib64/$LIB"
    const val EXTENSION = "/system_ext/lib64/$LIB"

    fun verify(root: File, result: TrialResult): String {
        layout(!result.configRejected(), "Guest linker configuration rejected")
        val error = when (result.exit) {
            51 -> "Cannot open $LIB · ${result.hint()}"
            52 -> "No unique mapping for $LIB"
            53 -> "Unconfirmed JNI_OnLoad origin in $LIB"
            else -> result.hint()
        }
        layout(result.exit == 0, error)
        val expected = listOf(SYSTEM, EXTENSION).singleOrNull {
            Files.isRegularFile(File(root, it).toPath(), LinkOption.NOFOLLOW_LINKS)
        } ?: throw LayoutError("No unique staged $LIB")
        val marker = result.text.lineSequence().filter { it.startsWith("OD") }.singleOrNull()
        return when (marker) {
            "OD34_VIVO JNI $expected" -> "$LIB opened · guest mapping and JNI_OnLoad confirmed"
            "OD34_VIVO OPEN $expected" -> "$LIB opened · guest mapping confirmed · no JNI_OnLoad export found"
            else -> throw LayoutError("Missing or unexpected $LIB mapping evidence")
        }
    }
}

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

/** Observe the two listeners after lazy or eager startup. No command
 * client, init scripts, fork requests or system_server in either mode. */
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

    fun command(loader: File, guest: TrialRoot, session: File, jars: List<String>, preload: Boolean): ProcessBuilder {
        FrameworkTrial.validate(jars)
        // The existing loader's --init session enables its userspace mount
        // table and virtual IDs. PID 1 is the fixed observer, never /init.
        val args = listOf(loader.absolutePath, "-r", guest.root.absolutePath, "--init", "--owners",
            "-b", "/dev/urandom:/dev/urandom:ro", "-b", File(guest.root, APP_CONFIG).absolutePath + ":/linkerconfig:ro") +
            FrameworkTrial.sessionBinds(guest, session) + listOf("--", ZYGOTE_PROBE) +
            if (preload) listOf("--eager-preload") else emptyList()
        return ProcessBuilder(args).directory(guest.root).apply {
            ArtTrial.environment(environment(), jars.joinToString(":"))
        }
    }

    private fun stages(preload: Boolean) = buildList {
        add("OD31_BOUND" to "private sockets bound, unlinked and initially idle")
        if (preload) add("OD35_EAGER" to "supervisor selected eager preload")
        add("OD31_CHILD" to "guest child created")
        if (preload) {
            add("OD35_CLASSES" to "preloaded-classes read and closed")
            add("OD35_RESOURCES" to "framework-res.apk open observed")
        }
        add("OD31_PRIMARY" to "primary socket listening")
        add("OD31_POOL" to "USAP socket listening")
        add("OD31_STABLE" to "both listeners observed for one second")
        add("OD31_REAPED" to "child stopped and reaped")
    }

    fun checkpoints(text: String, report: MutableList<String>, preload: Boolean = false) {
        for ((row, stage) in text.lineSequence().zip(stages(preload).asSequence())) {
            if (row != stage.first) break
            report += "Zygote · ${stage.second}"
        }
    }

    fun verify(result: TrialResult, preload: Boolean = false) {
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
                        code == 0 -> "guest exited early with code 0 · listener test incomplete"
                        code == 125 -> "guest child setup failed"
                        code == 126 -> "guest execution denied for app_process64"
                        code == 127 -> "guest exec of app_process64 failed"
                        else -> "guest exited early with code $code"
                    }
                }
                66 -> "unexpected listener state"
                67 -> if (preload) "eager startup timed out before stable listeners" else "listener startup timed out"
                68 -> "could not confirm guest child cleanup"
                69 -> "could not observe the two private preload files"
                70 -> "primary listener without a confirmed class list read and close"
                71 -> "primary listener without a confirmed framework resource APK open"
                else -> "supervisor · ${result.hint()}"
            }
            throw LayoutError("Zygote · $reason")
        }
        layout(result.text == stages(preload).joinToString("") { it.first + "\n" },
            "Zygote · missing or unexpected listener evidence")
    }
}
