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

    @Test fun onlyOtherVerifiedObjectTypesEnterTheNegativeLookupTable() {
        val labels = """
            manager u:object_r:service_manager_service:s0
            alias u:object_r:service_manager_service:s0
            activity  u:object_r:activity_service:s0 # public
            package u:object_r:shared_service:s0
            private_name u:object_r:shared_service:s0
            private_name_2 u:object_r:fixture:s0
            broken u:r:reader:s0
            bad u:object_r:invalid:s0:c10
            bad u:object_r:invalid:s0 1 2
            * u:object_r:default_android_service:s0
        """.trimIndent()
        val files = mutableMapOf<String, String>()
        val names = RegistryPolicy.stageNegativeFinds(labels) { path, data ->
            assertNull(files.put(path, String(data, Charsets.US_ASCII)))
        }
        assertEquals(listOf("activity", "shared mapping", "other mapped service", "default mapping"), names)
        assertEquals(mapOf("/$APP_CONFIG/other-services" to
            "u:object_r:activity_service:s0\nu:object_r:shared_service:s0\nu:object_r:fixture:s0\n" +
            "u:object_r:default_android_service:s0\n"), files)
        assertThrows(LayoutError::class.java) {
            RegistryPolicy.stageNegativeFinds(labels.replace("manager ", "wrong ")) { _, _ -> fail() }
        }
        assertTrue(RegistryPolicy.stageNegativeFinds("manager u:object_r:service_manager_service:s0") { _, _ ->
            fail("No other mappings")
        }.isEmpty())
    }

    @Test fun onlyAcceptMappedDenialsAfterTheSameCompleteRegistryEvidence() {
        val before = begin + add + list + find
        val denied = "OD23_AV 341 DENY_FIND 1\n"
        val names = listOf("activity", "other mapped service")
        fun verify(events: String) = RegistryPolicy.verifyFramework(loader, before, events, names)
        assertEquals(emptyList<String>(), verify(before)) // the manager can cache access decisions
        assertEquals(listOf("activity", "activity"), verify(before + denied + find + denied))
        assertThrows(LayoutError::class.java) { RegistryPolicy.verify(loader, before + denied, true) }
        assertThrows(LayoutError::class.java) {
            RegistryPolicy.verifyFramework(loader, begin + add + list, before + denied, names)
        }
        for (bad in listOf(before.replace("341", "99"), begin + add + denied + list + find,
            before + add, before + list, before + denied.trimEnd(), before + denied.replace("341", "99"),
            before + denied.replace(" 1\n", " 0\n"), before + denied.replace(" 1\n", " 3\n"),
            before + denied.replace("DENY_FIND", "FIND"), before + "OD23_AV 341 DENIED\n",
            before + denied.repeat(22), before + "\n")) {
            assertThrows(LayoutError::class.java) { verify(bad) }
        }
    }

    @Test fun terminalDenialDescriptionsCannotEchoRawInput() {
        assertTrue("reader find" in RegistryPolicy.rejection("OD23_AV 341 DENIED\nOD29_REJECT READER_FIND\n"))
        assertTrue("reader add" in RegistryPolicy.rejection("OD29_REJECT READER_ADD\n"))
        val message = RegistryPolicy.rejection("OD29_REJECT MANAGER_ADD u:r:private:s0 341")
        assertFalse("private" in message || "341" in message)
        assertTrue("unrecognized" in message)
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
