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

    fun checkMapping(text: String) {
        val matches = text.lineSequence().map { it.substringBefore('#').trim().split(fields) }
            .filter { it.first() == "manager" }.toList()
        layout(matches == listOf(listOf("manager", LABEL)),
            "Expected one platform service label for manager")
    }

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
}
