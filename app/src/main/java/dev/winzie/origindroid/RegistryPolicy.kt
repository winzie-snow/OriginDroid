// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The disposable registry has one private class. These indices have no
 * connection to the phone's policy. The manager uses its own libselinux. */
internal object RegistryPolicy {
    private const val LABEL = "u:object_r:service_manager_service:s0"
    private val fields = Regex("""\s+""")
    private val decision = Regex("""OD23_AV ([1-9][0-9]{0,8}) (ADD|LIST|FIND|DENIED)""")
    private val target = Regex("""u:object_r:[A-Za-z0-9_]{1,128}:s0""")
    private val deniedFind = Regex("""OD23_AV ([1-9][0-9]{0,8}) DENY_FIND ([1-9][0-9]{0,3})""")

    fun rejection(events: String): String {
        val detail = when (events.trimEnd().substringAfterLast('\n')) {
            "OD29_REJECT READER_FIND" -> "reader find outside the mapped lookup set or before registration"
            "OD29_REJECT READER_LIST" -> "reader list with unexpected target"
            "OD29_REJECT READER_ADD" -> "reader add"
            "OD29_REJECT MANAGER_FIND" -> "manager find"
            "OD29_REJECT MANAGER_LIST" -> "manager list"
            "OD29_REJECT MANAGER_ADD" -> "manager add with unexpected target"
            "OD29_REJECT SOURCE" -> "unexpected caller"
            "OD29_REJECT FORMAT" -> "unexpected class, mask or format"
            else -> "unrecognized request"
        }
        return "guest access denied · $detail"
    }

    fun checkMapping(text: String) {
        val matches = text.lineSequence().map { it.substringBefore('#').trim().split(fields) }
            .filter { it.first() == "manager" }.toList()
        layout(matches == listOf(listOf("manager", LABEL)),
            "Expected one platform service label for manager")
    }

    // The helper only needs the target types. Keep a parallel list of safe
    // descriptions in memory. A service label can cover more than one name.
    fun stageNegativeFinds(text: String, write: (String, ByteArray) -> Unit): List<String> {
        checkMapping(text)
        val targets = linkedMapOf<String, String>()
        for (line in text.lineSequence()) {
            val parts = line.substringBefore('#').trim().split(fields)
            if (parts.size != 2 || parts[1] == LABEL || !target.matches(parts[1])) continue
            val (name, label) = parts
            targets[label] = when {
                label in targets -> "shared mapping"
                name == "*" -> "default mapping"
                name in publicServices -> name
                else -> "other mapped service"
            }
            layout(targets.size <= 8192, "Too many platform service mappings")
        }
        if (targets.isNotEmpty()) {
            val data = targets.keys.joinToString("\n", postfix = "\n").toByteArray(Charsets.US_ASCII)
            layout(data.size <= 1048576, "Platform service mapping limit")
            write("/$APP_CONFIG/other-services", data)
        }
        return targets.values.toList()
    }

    private val publicServices = setOf("activity", "activity_task", "appops", "audio", "battery",
        "connectivity", "content", "device_config", "display", "dropbox", "graphicsstats", "input",
        "media.metrics", "mount", "notification", "package", "permission", "permissionmgr", "power",
        "sensorservice", "stats", "SurfaceFlinger", "thermalservice", "user", "vibrator_manager", "window")

    fun stage(write: (String, ByteArray) -> Unit) {
        val base = "/sys/fs/selinux"
        // Static status v1, stable sequence, enforcing, policy generation 1,
        // deny unknown. Only accessible under this temporary guest root.
        val status = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        for (value in intArrayOf(1, 0, 1, 1, 1)) status.putInt(value)
        write("$base/status", status.array())
        write("$base/enforce", "1".toByteArray())
        write("$base/deny_unknown", "1".toByteArray())
        val cls = "$base/class/service_manager"
        write("$cls/index", "1".toByteArray())
        for ((i, name) in listOf("add", "find", "list").withIndex()) {
            write("$cls/perms/$name", (i + 1).toString().toByteArray())
        }
    }

    fun verify(loader: String, events: String, complete: Boolean) {
        val pid = GuestRegistry.managerPid(loader)
        val rows = events.lines()
        layout(rows.first() == "OD23_POLICY" && rows.last().isEmpty() && rows.size <= 26,
            "Private registry policy output incomplete")
        val actions = rows.drop(1).dropLast(1).map { line ->
            val match = decision.matchEntire(line) ?: throw LayoutError("Unrecognized registry decision")
            layout(match.groupValues[1] == pid, "Different process queried the registry policy")
            match.groupValues[2]
        }
        layout("DENIED" !in actions, "Unsupported guest registry access request")
        layout(actions.firstOrNull() == "ADD", "Guest policy · no manager add request")
        if (complete) {
            layout("LIST" in actions, "Guest policy · no client list request")
            layout("FIND" in actions, "Guest policy · no client find request")
        } else {
            layout(actions.all { it == "ADD" }, "Unexpected query before guest client launch")
        }
    }

    // Freeze the evidence collected before launching app_process64. An
    // additional denied lookup can never satisfy the required manager FIND.
    fun verifyFramework(loader: String, baseline: String, events: String, targets: List<String>): List<String> {
        verify(loader, baseline, complete = true)
        val pid = GuestRegistry.managerPid(loader)
        layout(events.startsWith(baseline) && events.endsWith('\n') && events.count { it == '\n' } <= 25,
            "Framework registry evidence changed or incomplete")
        val denied = mutableListOf<String>()
        for (line in events.substring(baseline.length).split('\n').dropLast(1)) {
            if (line == "OD23_AV $pid FIND") continue
            val match = deniedFind.matchEntire(line) ?: throw LayoutError("Unexpected framework registry decision")
            layout(match.groupValues[1] == pid, "Different process queried the framework registry")
            val index = match.groupValues[2].toInt() - 1
            denied += targets.getOrNull(index) ?: throw LayoutError("Unknown framework service mapping")
        }
        return denied
    }
}
