// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val SERVICE_TOOL = "/system/bin/service"

/** The OriginOS display name and Android release are separate from this value. */
internal class VivoOsVersion private constructor(val value: String) {
    companion object {
        const val KEY = "ro.vivo.os.version"
        private val decimal = Regex("""[1-9][0-9]?(?:\.[0-9]{1,2})?""")

        fun fromSystem(lines: List<String>): VivoOsVersion? {
            val values = lines.filter { it.substringBefore('=').trim() == KEY }
                .map { it.substringAfter('=', "").trim() }.distinct()
            if (values.isEmpty()) return null
            val version = values.singleOrNull()
            layout(version != null && decimal.matches(version),
                "Preload · invalid or conflicting ro.vivo.os.version in system")
            return VivoOsVersion(requireNotNull(version))
        }
    }
}

/** Evidence for a single manager in the private, short-lived trial. No host
 * property access, init script execution, service creation or boot state. */
internal object GuestRegistry {
    private val whitespace = Regex("""\s+""")
    private val loaderPid = Regex("""OD22_MANAGER ([1-9][0-9]{0,8})""")
    private val request = Regex("""OD22_LISTEN\nOD22_SET ([1-9][0-9]{0,8}) (servicemanager\.ready)=(true)\n""")

    // Select exactly one known command and primary role. Never interpret
    // additional init commands, group memberships or image arguments.
    fun checkRole(rc: String) {
        val lines = rc.lineSequence().map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }.map { it.split(whitespace) }.toList()
        val start = lines.indices.singleOrNull {
            lines[it].take(2) == listOf("service", "servicemanager")
        } ?: throw LayoutError("Expected one servicemanager rc declaration")
        layout(lines[start] == listOf("service", "servicemanager", MANAGER),
            "Unrecognized servicemanager rc command")
        val stanza = lines.drop(start + 1).takeWhile { it.first() !in setOf("service", "on", "import") }
        val user = stanza.singleOrNull { it.first() == "user" }
        val group = stanza.singleOrNull { it.first() == "group" }
        val system = setOf("1000", "system")
        layout(user?.size == 2 && user[1] in system && group?.getOrNull(1) in system,
            "servicemanager rc · system user and primary group unconfirmed")
    }

    // The fixed manager emits its real PID before the user-space ELF handoff.
    // Compare it with kernel peer credentials, never include it in reports.
    fun managerPid(loader: String): String = loader.lineSequence()
        .mapNotNull { loaderPid.matchEntire(it)?.groupValues?.get(1) }
        .singleOrNull()?.takeIf { it.toInt() > 1 } ?: throw LayoutError("Manager process identity unconfirmed")

    fun snapshot(loader: String, received: String, framework: Boolean = false, preload: Boolean = false,
                 vivo: VivoOsVersion? = null): ByteArray {
        require(!preload || framework)
        require(vivo == null || preload)
        val pid = managerPid(loader)
        val match = request.matchEntire(received) ?: throw LayoutError("Missing manager readiness request")
        val (sender, key, value) = match.destructured
        layout(sender == pid, "Readiness request came from a different process")
        val keys = linkedMapOf(key to value)
        // Only after validating a release API 35 image and an ARM64 app_process.
        // This describes the test ABI, never the host or a completed boot.
        if (framework) {
            keys["ro.build.version.sdk"] = "35"
            keys["ro.build.version.release"] = "15"
            keys["ro.build.version.codename"] = "REL"
            keys["ro.build.version.all_codenames"] = "REL"
            keys["ro.product.cpu.abilist"] = "arm64-v8a"
            keys["ro.product.cpu.abilist64"] = "arm64-v8a"
        }
        if (preload) {
            if (vivo != null) keys[VivoOsVersion.KEY] = vivo.value
            // Without init, AndroidRuntime falls back to a small -Xmx even
            // when the separate standalone dalvikvm trial specified its own.
            keys[PreloadInputs.HEAP_KEY] = PreloadInputs.HEAP_SIZE
            // The class/resource trial has no vendor graphics stack. Only
            // the disposable guest sees this headless test configuration.
            keys["ro.zygote.disable_gl_preload"] = "true"
            keys["config.disable_renderscript"] = "true"
            keys["log.tag.Zygote"] = "I"
            keys["log.tag.Resources"] = "I"
            keys["log.tag.Typeface"] = "I"
            keys["log.tag.SystemFonts"] = "I"
        }
        return encode(keys)
    }

    // Read-only Bionic property area for fresh guest clients. In each
    // sibling tree, Bionic compares the byte length before lexicographic order.
    private fun encode(keys: Map<String, String>): ByteArray {
        val header = 128
        val out = ByteBuffer.allocate(128 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(4, 1) // area serial
        out.putInt(8, 0x504f5250)
        out.putInt(12, 0xfc6ed0ab.toInt())
        fun align(n: Int) = (n + 3) and -4
        fun text(at: Int, s: String) {
            out.position(header + at)
            out.put(s.toByteArray(Charsets.US_ASCII))
        }
        var next = 20 + 92 // empty root node and Bionic's dirty backup area
        val names = mutableMapOf<Int, String>()
        for ((key, value) in keys) {
            var node = 0
            for (part in key.split('.')) {
                var ptr = header + node + 16
                while (true) {
                    node = out.getInt(ptr)
                    if (node == 0) {
                        node = next
                        out.putInt(ptr, node)
                        names[node] = part
                        out.putInt(header + node, part.length)
                        text(node + 20, part)
                        next += align(20 + part.length + 1)
                        break
                    }
                    val found = names.getValue(node)
                    if (found == part) break
                    val left = part.length < found.length || (part.length == found.length && part < found)
                    ptr = header + node + if (left) 8 else 12
                }
            }
            out.putInt(header + node + 4, next)
            out.putInt(header + next, value.length shl 24)
            text(next + 4, value)
            text(next + 96, key)
            next += align(96 + key.length + 1)
        }
        out.putInt(0, next) // Each property already advanced the aligned data cursor.
        return out.array()
    }

    fun verifyRead(result: TrialResult, published: Boolean, vivo: VivoOsVersion? = null,
                   preload: Boolean = false) {
        require(!preload || published)
        require(vivo == null || preload)
        val expected = if (published) "OD22_READ true" else "OD22_UNSET"
        val lines = result.text.removeSuffix("\n").lines()
        layout(result.exit == 0 && !result.configRejected() && lines.first() == expected,
            if (published) "Guest Bionic did not read back servicemanager.ready"
            else "Cannot confirm an empty guest property area")
        val extra = buildList {
            if (vivo != null) add("OD38_VIVO_OS " + vivo.value)
            if (preload) add("OD39_HEAP_PROP " + PreloadInputs.HEAP_SIZE)
        }
        layout(lines.drop(1) == extra, "Guest Bionic · unexpected Vivo version or heap setting")
    }

    fun verifyList(result: TrialResult, live: Boolean, managerFailed: Boolean) {
        layout(live, "Manager or private driver stopped during service list")
        layout(result.exit == 0 && !result.configRejected(), "Guest service list · ${result.hint()}")
        val rows = result.text.trimEnd().lines()
        layout(rows.firstOrNull() != "Found 0 services:", "Guest service list returned zero entries")
        layout(rows.size == 2 && rows[0] == "Found 1 services:" &&
            rows[1].split(whitespace) == listOf("0", "manager:", "[android.os.IServiceManager]"),
            "Guest service list · exact manager entry and interface unconfirmed")
        layout(!managerFailed, "Registry result conflicts with the manager error")
    }
}
