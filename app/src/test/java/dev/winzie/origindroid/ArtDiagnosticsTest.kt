// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import org.junit.Assert.*
import org.junit.Test

/** Entirely generated packets. No phone logs or device identifiers. */
class ArtDiagnosticsTest {
    private fun makePacket(message: String, priority: Int = 7, buffer: Int = 0): ByteArray =
        ByteArray(11).apply { this[0] = buffer.toByte() } + priority.toByte() +
            "PRIVATE_TAG\u0000$message\u0000".toByteArray()

    private fun ArtDiagnostics.send(message: String, priority: Int = 7, buffer: Int = 0) {
        val bytes = makePacket(message, priority, buffer)
        packet(bytes, bytes.size)
    }

    @Test fun sourceAssertionSurvivesJavaVmFramesAndAbortDump() {
        val logs = ArtDiagnostics()
        logs.send("runtime.cc:531] Runtime aborting...\nruntime.cc:531] native: #02 pc 000af000 " +
            "/apex/com.android.art/lib64/libart.so (art::Runtime::Start()+11)\n" +
            "runtime.cc:531] native: #03 pc 0000a330 libart.so (JNI_CreateJavaVM+21)")
        logs.send("thread.cc:987] Check failed: stack_size > 0 (0 vs. 0)", buffer = 4)
        logs.send("thread.cc:987] Check failed: stack_size > 0 (0 vs. 0)")
        logs.send("JNI_CreateJavaVM")
        val lines = logs.failure(true)
        assertEquals("F · thread.cc:987] Check failed: stack_size > 0 (0 vs. 0)", lines[1])
        assertEquals(1, lines.count { "Check failed" in it })
        assertTrue("ART stack sample · art::Runtime::Start" in lines)
        assertFalse(lines.any { "JNI" in it || "000af000" in it || "PRIVATE_TAG" in it })
    }

    @Test fun handlesMultilineJniWithCauseAndStderrWithoutRawPaths() {
        val logs = ArtDiagnostics()
        logs.send("java_vm_ext.cc:612] JNI DETECTED ERROR IN APPLICATION: pending exception\n" +
            "Caused by: java.lang.UnsatisfiedLinkError: dlopen failed for /apex/com.android.art/lib64/libjavacore.so\n" +
            "java_vm_ext.cc:612] in call to GetMethodID", buffer = 3)
        logs.send("Permission denied opening /proc/self/maps", 6)
        logs.stderr("Abort message: cannot locate symbol trial_symbol in libjavacore.so\n" +
            "OD16_ENTER\nOD16_OK unexpected\nunrelated line")
        val report = logs.failure(true).joinToString("\n")
        for (part in listOf("JNI DETECTED ERROR", "Caused by:", "/apex/com.android.art/lib64/libjavacore.so",
            "in call to GetMethodID", "E · Permission denied opening /proc/self/maps", "stderr · Abort message:",
            "trial_symbol")) assertTrue(report, part in report)
        assertFalse("OD16_" in report || "unrelated" in report)
    }

    @Test fun filtersPrivateDataControlCharactersAndChallenge() {
        val logs = ArtDiagnostics()
        logs.send("Check failed: /data/user/10/PRIVATE/file.zip")
        logs.send("Unable to read content://PRIVATE/files/scan", 6)
        logs.send("error: /storage/emulated/0/My PRIVATE folder/image.zip")
        logs.send("failed with 0xabcd1234 0123456789abcdef0123456789abcdef")
        logs.send("Cannot resolve person@example.org 192.0.2.1 \u202eAuthorization: PRIVATE")
        logs.send("Invalid /sdcard/PRIVATE")
        logs.stderr("failed at /home/PRIVATE/secret")
        val result = logs.failure(true).joinToString("\n")
        assertTrue("Check failed" in result && "[private]" in result && "[id]" in result)
        for (part in listOf("PRIVATE", "image.zip", "content://", "0xabcd", "0123456789", "person@",
            "192.0.2.", "\u202e", "/storage/", "/sdcard/", "/data/user/")) assertFalse(result, part in result)
    }

    @Test fun skipsInvalidPacketsAndIgnoresUnrelatedLogsAndBareJni() {
        val logs = ArtDiagnostics()
        val malformed = ByteArray(32) { 1 }.apply { this[0] = 0; this[11] = 7 }
        for (count in listOf(-1, 0, 11, 13, 32, 60)) logs.packet(malformed, count)
        logs.send("Check failed: binary", 7, 2)
        logs.send("Check failed: info", 4)
        logs.send("noise /private/user/file libprivate.so")
        logs.send("native: #03 pc 0000ffff libart.so (JNI_CreateJavaVM+200)")
        logs.send("runtime.cc:611] Runtime aborting...")
        val lines = logs.failure(true)
        assertEquals(2, lines.size)
        assertEquals("No specific guest error captured", lines.last())
    }

    @Test fun repeatedPathWarningsLeaveRoomForTheFirstNamespaceError() {
        val logs = ArtDiagnostics()
        repeat(60) {
            logs.send("readlink(\"/proc/self/fd/$it\") failed: No such file or directory [fd=$it]", 6)
            logs.send("warning: unable to get realpath for the library \"/system/lib64/liba$it.so\". " +
                "Will use given path.", 6)
        }
        logs.send("readlink(\"/proc/self/fd/64\") failed: Permission denied [fd=64]", 6)
        logs.send("Failed to get system namespace for loading libc.so", 6)
        logs.send("Abort message: 'Failed to get system namespace for loading libc.so'", 7)
        logs.stderr("WARNING: linker: $ART_CONFIG:4: warning: couldn't parse line")
        val result = logs.failure(true)
        assertEquals("Guest diagnostics · 123 warning/error packets", result.first())
        assertTrue(result[1].startsWith("F · Abort message:"))
        assertTrue(result.any { it.startsWith("E · Failed to get system namespace") })
        assertTrue(result.any { "Permission denied" in it })
        assertTrue(result.any { "couldn't parse" in it })
        assertTrue(result.any { "missing ×60" in it && "used supplied path ×60" in it })
        assertFalse(result.any { "liba" in it })
    }

    @Test fun versionedLinkerWarningsAreCountedWithoutHidingTheFailure() {
        val logs = ArtDiagnostics()
        for (root in listOf("system", "system_ext")) {
            logs.send("warning: unable to get realpath for the library " +
                "\"/$root/lib64/android.hardware.camera.device@3.2.so\". Will use given path.", 6)
        }
        logs.send("CANNOT LINK EXECUTABLE: cannot locate symbol in libcamera_client.so", 6)
        val result = logs.failure(true)
        assertTrue(result.any { "used supplied path ×2" in it })
        assertTrue(result.any { "cannot locate symbol" in it })
    }

    @Test fun fatalSymbolComesFirstWithoutLosingAnEarlierJavaFailure() {
        val logs = ArtDiagnostics()
        repeat(8) { logs.send("Error opening file $it", 6) }
        logs.send("java.lang.UnsatisfiedLinkError: android.os.Trace.nativeIsTagEnabled", 6)
        logs.send("Failed to find required symbol AHardwareBuffer_fromHardwareBuffer!")
        logs.stderr("Error: OD28_GRAPHICS\nFailed to find required symbol AHardwareBuffer_fromHardwareBuffer!")
        val lines = logs.failure(true)
        assertEquals("F · Failed to find required symbol AHardwareBuffer_fromHardwareBuffer!", lines[1])
        assertTrue("Trace.nativeIsTagEnabled" in lines[2])
        assertEquals(1, lines.count { "AHardwareBuffer" in it })
        assertFalse(lines.any { "OD28_" in it })
    }

    @Test fun lateLinkerCauseSurvivesTraceAndCappedErrorsWithoutLeakingPaths() {
        val logs = ArtDiagnostics()
        logs.send("java.lang.UnsatisfiedLinkError: android.os.Trace.nativeIsTagEnabled", 6)
        repeat(60) { logs.send("other failure $it", 6) }
        logs.send("dlopen failed: library libfixture.so not found in namespace com_android_tethering /data/user/PRIVATE", 6)
        logs.send("Abort message: Error finding ns com_android_tethering for APEX location", 7)
        logs.stderr("Error: OD30_CONNECTIVITY")
        val lines = logs.failure(true)
        assertTrue("sample capped" in lines.first())
        assertTrue("Error finding ns" in lines[1])
        assertTrue(lines.any { "Trace.nativeIsTagEnabled" in it })
        assertTrue(lines.any { "libfixture.so" in it && "[private]" in it })
        assertFalse(lines.any { "PRIVATE" in it || "OD30_" in it })
        assertTrue(lines.size <= 12)
    }

    @Test fun zygoteAnnouncementIsOptionalExactAndSeparateFromFailures() {
        fun packet(tag: String, suffix: String = "") = ByteArray(11) + 4.toByte() +
            "$tag\u0000Accepting command socket connections$suffix\u0000".toByteArray()
        val logs = ArtDiagnostics(zygote = true)
        for (wrong in listOf(packet("Other"), packet("Zygote", " extra"))) logs.packet(wrong, wrong.size)
        assertFalse(logs.sawZygoteAnnouncement)
        val info = packet("Zygote")
        val normal = ArtDiagnostics()
        normal.packet(info, info.size)
        assertFalse(normal.sawZygoteAnnouncement)
        logs.packet(info, info.size)
        assertTrue(logs.sawZygoteAnnouncement)
        repeat(70) { logs.send("other error: $it", 6) }
        logs.send("Failed to unshare() /data/user/PRIVATE", 6)
        logs.stderr("error: OD31_REAPED\nerror: OD32_CLIENT /data/local/tmp/PRIVATE/libfixture.so\nerror: OD33_STATSD\n" +
            "error: OD34_VIVO OPEN /data/local/tmp/PRIVATE/libfixture.so")
        val details = logs.failure(true)
        assertTrue(details.any { "Failed to unshare" in it })
        assertFalse(details.any { "PRIVATE" in it || "OD31_" in it || "OD32_" in it || "OD33_" in it || "OD34_" in it ||
            "Accepting command" in it })
    }

    @Test fun eagerFailureKeepsTheDeepestCauseAndOnlyJavaMethodNames() {
        val logs = ArtDiagnostics(true, PreloadTrace())
        repeat(70) { logs.send("early error: $it", 6) }
        logs.send("Error preloading android.graphics.Typeface.", 6)
        val chain = "java.lang.ExceptionInInitializerError\n" +
            "  at android.graphics.Typeface.<clinit>(Typeface.java:123)\n" +
            "Caused by: java.lang.IllegalStateException: bad input\n" +
            "  at android.graphics.Typeface.init(Typeface.java:321)\n" +
            "Caused by: java.util.MissingResourceException: data /data/user/PRIVATE\n" +
            "  at android.icu.impl.locale.LikelySubtags.<clinit>(/sdcard/PRIVATE.java:51)\n" +
            "  at android.icu.util.ULocale.addLikelySubtags(ULocale.java:123)\n" +
            "  at unrelated.PRIVATE.method(Foo.java:42)"
        logs.send(chain, 6)
        logs.stderr("ignored\n".repeat(180) + "Exception in thread \"main\" $chain\nerror: OD37_TYPEFACE PRIVATE")
        val lines = logs.failure(true)
        val text = lines.joinToString()
        assertTrue(text, "Error preloading android.graphics.Typeface" in text)
        assertTrue(text, "IllegalStateException: bad input" in text)
        assertEquals(1, lines.count { "MissingResourceException: data [private]" in it })
        assertTrue(text, "LikelySubtags.<clinit> → android.icu.util.ULocale.addLikelySubtags" in text)
        for (part in listOf("PRIVATE", "OD37_", ".java:", "Typeface.init", "/sdcard/")) assertFalse(text, part in text)
        assertTrue(lines.size <= 12 && lines.all { it.length <= 360 })
    }

    @Test fun mainThreadHeapFailureReplacesAnEarlierCaughtCauseAndKeepsOnlyBoundedSizes() {
        for ((limit, expected) in listOf("16777216" to "16 MiB", "268435456" to "256 MiB",
            "123456789012345" to "", "123" to "")) {
            val logs = ArtDiagnostics(true, PreloadTrace())
            logs.send("Caused by: android.system.ErrnoException: open failed\n" +
                " at libcore.io.Linux.open(Linux.java:123)", 6)
            repeat(70) { logs.send("early warning: failed to read file", 6) }
            logs.send("Error preloading android.media.MediaFile.", 6)
            logs.stderr("error: OD39_HEAP_MAX PRIVATE\n" +
                "Exception in thread \"main\" java.lang.OutOfMemoryError: Failed to allocate 16 bytes, " +
                "growth limit $limit; PRIVATE\n at android.media.MediaFile.<clinit>(MediaFile.java:87)")
            val lines = logs.failure(true)
            val oom = lines.single { "OutOfMemoryError" in it }
            if (expected.isEmpty()) assertFalse("growth limit" in oom)
            else assertTrue(oom.endsWith("ART growth limit $expected"))
            assertTrue(lines.any { "Error preloading android.media.MediaFile" in it })
            assertTrue(lines.any { "Java stack sample · android.media.MediaFile.<clinit>" in it })
            assertFalse(lines.any { "ErrnoException" in it || "Linux.open" in it || "PRIVATE" in it || "OD39_" in it })
        }
    }

    @Test fun eagerCauseChainDoesNotJoinUnrelatedStartupAndInitializerExceptions() {
        val logs = ArtDiagnostics(true, PreloadTrace())
        logs.send("Caused by: java.lang.ClassNotFoundException: OtherService\n" +
            " at android.example.Other.method(Other.java:1)", 6)
        logs.send("Error preloading android.graphics.Typeface.", 6)
        logs.stderr("Exception in thread \"main\" java.lang.ExceptionInInitializerError\n" +
            "Caused by: java.lang.NumberFormatException: empty String\n" +
            " at java.lang.Float.parseFloat(Float.java:23)\n" +
            " at java.lang.Float.valueOf(Float.java:42)\n" +
            " at android.graphics.Typeface.<clinit>(Typeface.java:12)\n" +
            "error: OD38_VIVO_OS PRIVATE")
        val lines = logs.failure(true)
        assertTrue(lines.any { "NumberFormatException: empty String" in it })
        assertTrue(lines.any { "Float.parseFloat → java.lang.Float.valueOf → android.graphics.Typeface.<clinit>" in it })
        assertFalse(lines.any { "OtherService" in it || "Other.method" in it || "PRIVATE" in it })
    }

    @Test fun lateEagerStderrDoesNotRequireTheSocketOrExposeAnUnrelatedStack() {
        val logs = ArtDiagnostics(true, PreloadTrace())
        logs.stderr("ignored\n".repeat(170) + "Exception in thread \"main\" java.lang.ExceptionInInitializerError\n" +
            "Caused by: java.lang.NullPointerException: missing family\n" +
            "  at android.graphics.fonts.SystemFonts.buildSystemFallback(SystemFonts.java:55)\n" +
            "unrelated\n  at android.graphics.Other.PRIVATE(other.java:10)")
        val lines = logs.failure(false)
        assertTrue(lines.first().contains("socket unavailable"))
        assertTrue(lines.any { "Caused by: java.lang.NullPointerException" in it })
        assertTrue(lines.any { "Java stack sample · android.graphics.fonts.SystemFonts.buildSystemFallback" in it })
        assertFalse(lines.any { "PRIVATE" in it })
    }

    @Test fun boundedBurstsReserveFatalAndStderrWithoutCrossStepState() {
        val logs = ArtDiagnostics()
        repeat(150) { logs.send("warning $it · could not open boot image", 5) }
        repeat(100) { logs.send("error: item $it", 6) }
        logs.send("runtime.cc:183] LoadNativeLibrary failed for libicu_jni.so")
        logs.stderr("Error: " + "x ".repeat(5000))
        val lines = logs.failure(true)
        assertTrue("sample capped" in lines.first())
        assertTrue(lines.any { "LoadNativeLibrary failed" in it })
        assertTrue(lines.any { it.startsWith("stderr · Error:") })
        assertTrue(lines.size <= 12 && lines.all { it.length <= 360 })
        val next = ArtDiagnostics().apply { stderr("Failed to initialize runtime") }.failure(false)
        assertTrue(next.first().contains("socket unavailable"))
        assertTrue(next.any { "Failed to initialize runtime" in it })
        assertFalse(next.any { "libicu" in it })
    }
}
