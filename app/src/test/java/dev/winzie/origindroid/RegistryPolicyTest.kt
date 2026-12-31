// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class RegistryPolicyTest {
    private val loader = "OD22_MANAGER 341\n"
    private val begin = "OD23_POLICY\n"
    private val add = "OD23_AV 341 ADD\n"
    private val list = "OD23_AV 341 LIST\n"
    private val find = "OD23_AV 341 FIND\n"

    @Test fun exactServiceMappingRequired() {
        val label = "manager     u:object_r:service_manager_service:s0"
        val fallback = "* u:object_r:default_android_service:s0\n"
        RegistryPolicy.checkMapping("$label # manager\n$fallback")
        for (bad in listOf("", fallback, label.replace("manager ", "other "), "# $label",
            "$label\n$label", "$label trailing", label.replace("service_manager_service", "other_service"))) {
            assertThrows(LayoutError::class.java) { RegistryPolicy.checkMapping(bad) }
        }
    }

    @Test fun oneClassNoPermissiveFallbackAndNoOtherFiles() {
        val files = mutableMapOf<String, ByteArray>()
        RegistryPolicy.stage { path, bytes -> assertNull(files.put(path, bytes)) }
        val base = "/sys/fs/selinux/"
        val status = files.getValue(base + "status")
        val input = ByteBuffer.wrap(status).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(4096, status.size)
        assertEquals(listOf(1, 0, 1, 1, 1), List(5) { input.int })
        assertTrue(status.drop(20).all { it.toInt() == 0 })
        val cls = base + "class/service_manager/"
        assertEquals(mapOf(base + "deny_unknown" to "1", base + "enforce" to "1", cls + "index" to "1",
            cls + "perms/add" to "1", cls + "perms/find" to "2", cls + "perms/list" to "3"),
            files.filterKeys { it != base + "status" }.mapValues { String(it.value) })
    }

    @Test fun evidenceBelongsToOneRealManagerInThisRun() {
        val ok = begin + add + list + find
        RegistryPolicy.verify(loader, begin + add, false)
        RegistryPolicy.verify(loader, ok, true)
        for (bad in listOf("", begin, begin + add + list, begin + list + find, begin + add + find,
            ok.replace("341 LIST", "214 LIST"), ok + "OD23_AV 341 DENIED\n", ok.trimEnd(),
            begin + list + add + find, ok + "OD23_AV 341 OTHER\n", ok + add.repeat(24))) {
            assertThrows(LayoutError::class.java) { RegistryPolicy.verify(loader, bad, true) }
        }
        for (bad in listOf("", loader + loader, "OD22_MANAGER 42", "OD22_MANAGER 1")) {
            assertThrows(LayoutError::class.java) { RegistryPolicy.verify(bad, ok, true) }
        }
        assertThrows(LayoutError::class.java) { RegistryPolicy.verify(loader, ok, false) }
    }
}
