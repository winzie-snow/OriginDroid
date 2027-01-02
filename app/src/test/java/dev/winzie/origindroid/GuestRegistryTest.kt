// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class GuestRegistryTest {
    private val rc = """
        service servicemanager /system/bin/servicemanager
            class core
            user system
            group system readproc # extra groups are never granted
            onrestart restart zygote
        on boot
            setprop example ignored
    """.trimIndent()
    private val pid = "OD22_MANAGER 512\n"
    private val received = "OD22_LISTEN\nOD22_SET 512 servicemanager.ready=true\n"
    private val list = "Found 1 services:\n0\tmanager: [android.os.IServiceManager]\n"
    private val fallback = "Warning: failed to find generated linker configuration from \"$ART_CONFIG\""

    @Test fun onlyTheExpectedCommandAndPrimaryRoleAreAccepted() {
        GuestRegistry.checkRole(rc)
        GuestRegistry.checkRole(rc.replace(" system", "\t1000"))
        for (bad in listOf("", rc + "\n" + rc, rc.replace("user system", "user root"),
            rc.replace("user system", "user system\nuser system"), rc.replace("group system", "group shell"),
            rc.replace("group system", "on boot\ngroup system"), rc.replace(MANAGER, "/system/bin/sh"),
            rc.replace(MANAGER, "$MANAGER --argument"), rc.replace("user system", "# user system"))) {
            assertThrows(LayoutError::class.java) { GuestRegistry.checkRole(bad) }
        }
    }

    @Test fun requireOneRequestFromTheSameManager() {
        for (other in listOf("", pid + pid, pid.replace("512", "123"), "x$pid", "OD22_MANAGER 1\n")) {
            assertThrows(LayoutError::class.java) { GuestRegistry.snapshot(other, received) }
        }
        for (msg in listOf("", received + received, received.replace("512", "513"), received.dropLast(1),
            received.replace("true", "false"), received.replace("servicemanager.ready", "sys.boot_completed"),
            received.substringAfter('\n'), received + "anything else\n")) {
            assertThrows(LayoutError::class.java) { GuestRegistry.snapshot(pid, msg) }
        }
        assertThrows(LayoutError::class.java) {
            GuestRegistry.snapshot("OD22_MANAGER 1\n", received.replace("512", "1"))
        }
    }

    @Test fun propertyAreaContainsOnlyTheReceivedKeyAndValue() {
        val data = GuestRegistry.snapshot("other loader output\n$pid", received)
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        fun name(offset: Int) = String(data, offset,
            (offset until data.size).first { data[it].toInt() == 0 } - offset, Charsets.US_ASCII)
        fun follow(offset: Int): Int {
            val ptr = buf.getInt(offset)
            assertTrue(ptr in 1 until buf.getInt(0) && ptr % 4 == 0)
            return 128 + ptr
        }
        assertEquals(131072, data.size)
        assertEquals(0x504f5250, buf.getInt(8))
        assertEquals(0xfc6ed0ab.toInt(), buf.getInt(12))
        assertEquals(1, buf.getInt(4))
        var node = 128
        for (part in listOf("servicemanager", "ready")) {
            assertEquals(0, buf.getInt(node + 4))
            node = follow(node + 16)
            assertEquals(part.length, buf.getInt(node))
            assertEquals(part, name(node + 20))
            assertEquals(0, buf.getInt(node + 8))
            assertEquals(0, buf.getInt(node + 12))
        }
        assertEquals(0, buf.getInt(node + 16))
        val info = follow(node + 4)
        assertEquals(4 shl 24, buf.getInt(info))
        assertEquals("true", name(info + 4))
        assertEquals("servicemanager.ready", name(info + 96))
        assertTrue(data.drop(128 + buf.getInt(0)).all { it.toInt() == 0 })
    }

    @Test fun aFreshReaderMustSeeTheTransition() {
        val absent = TrialResult(0, "OD22_UNSET\n")
        val ready = TrialResult(0, "OD22_READ true\n")
        GuestRegistry.verifyRead(absent, false)
        GuestRegistry.verifyRead(ready, true)
        assertThrows(LayoutError::class.java) { GuestRegistry.verifyRead(ready, false) }
        for (bad in listOf(absent, TrialResult(1, ready.text), TrialResult(0, "", ready.text),
            TrialResult(0, ready.text, fallback), TrialResult(0, ready.text + "unexpected"))) {
            assertThrows(LayoutError::class.java) { GuestRegistry.verifyRead(bad, true) }
        }
    }

    @Test fun vivoNumberUsesOnlyTheExactSystemKeyAndRejectsAmbiguousInputs() {
        val other = listOf("ro.vivo.os.build.display.id=OriginOS 5", "ro.build.version.release=15",
            "ro.vivo.os.version.name=PRIVATE", "#ro.vivo.os.version=8.0", "persist.ro.vivo.os.version=5")
        assertNull(VivoOsVersion.fromSystem(other))
        val prop = "ro.vivo.os.version"
        val good = listOf("$prop = 15.0 ", "$prop=15.0")
        assertEquals("15.0", VivoOsVersion.fromSystem(other + good)?.value)
        for (bad in listOf("", " ", "NaN", "15..0", "1e4", "15.000", "-1", "15.0=0",
            "Infinity", "0x1p1", "15.0 PRIVATE", "12\u0000")) {
            val error = assertThrows(LayoutError::class.java) { VivoOsVersion.fromSystem(listOf("$prop=$bad")) }
            assertFalse("PRIVATE" in error.message.orEmpty())
        }
        assertThrows(LayoutError::class.java) { VivoOsVersion.fromSystem(good + "$prop=15.1") }
    }

    @Test fun bionicMustReadExactlyTheExpectedVersionAndOnlyAfterPublication() {
        val version = requireNotNull(VivoOsVersion.fromSystem(listOf("ro.vivo.os.version=15.0")))
        val ready = "OD22_READ true\n"
        val marker = "OD38_VIVO_OS 15.0\nOD39_HEAP_PROP 256m\n"
        val result = TrialResult(0, ready + marker)
        GuestRegistry.verifyRead(result, true, version, preload = true)
        assertThrows(LayoutError::class.java) { GuestRegistry.verifyRead(result, true) }
        assertThrows(LayoutError::class.java) { GuestRegistry.verifyRead(TrialResult(0, "OD22_UNSET\n" + marker), false) }
        for (bad in listOf(ready, marker, marker + ready, ready + marker + marker,
            ready + marker.replace("15.0", "15"), ready + marker.replace("15.0", "15.2"),
            ready + marker.replace("256m", "16m"), ready + marker.substringBefore("OD39_"))) {
            assertThrows(LayoutError::class.java) { GuestRegistry.verifyRead(TrialResult(0, bad), true, version, true) }
        }
        assertThrows(LayoutError::class.java) { GuestRegistry.verifyRead(TrialResult(1, result.text), true, version, true) }
        assertThrows(LayoutError::class.java) { GuestRegistry.verifyRead(TrialResult(0, result.text, fallback), true, version, true) }
    }

    @Test fun heapPropertyOnlyAppearsAfterPublicationForEagerReaders() {
        val ready = "OD22_READ true\n"
        val heap = "OD39_HEAP_PROP 256m\n"
        val ok = TrialResult(0, ready + heap)
        GuestRegistry.verifyRead(ok, true, preload = true)
        assertThrows(LayoutError::class.java) { GuestRegistry.verifyRead(ok, true) }
        assertThrows(LayoutError::class.java) { GuestRegistry.verifyRead(TrialResult(0, "OD22_UNSET\n" + heap), false) }
        for (bad in listOf(ready, heap, heap + ready, ready + heap + heap, ready + heap.replace("256m", "512m"))) {
            assertThrows(LayoutError::class.java) { GuestRegistry.verifyRead(TrialResult(0, bad), true, preload = true) }
        }
    }

    @Test fun requireLiveRegistryAndExactServiceIdentity() {
        val ok = TrialResult(0, list)
        GuestRegistry.verifyList(ok, true, false)
        assertThrows(LayoutError::class.java) { GuestRegistry.verifyList(ok, false, false) }
        assertThrows(LayoutError::class.java) { GuestRegistry.verifyList(ok, true, true) }
        for (bad in listOf(TrialResult(1, list), TrialResult(0, "", list), TrialResult(0, list, fallback),
            TrialResult(0, "Found 0 services:\n"), TrialResult(0, "OD20_PONG\n"), TrialResult(0, list + list),
            TrialResult(0, list.replace("manager:", "another:")), TrialResult(0, list.replace("IServiceManager", "IFoo")),
            TrialResult(0, list.replace("Found 1", "Found 2")))) {
            assertThrows(LayoutError::class.java) { GuestRegistry.verifyList(bad, true, false) }
        }
    }
}
