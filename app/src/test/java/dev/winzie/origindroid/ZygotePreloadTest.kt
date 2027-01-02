// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class ZygotePreloadTest {
    private fun event(tag: Int, uptime: Long) = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        .put(0, 2.toByte()).putInt(11, tag).put(15, 1.toByte()).putLong(16, uptime).array()

    private fun info(message: String, tag: String = "Zygote", priority: Int = 4) =
        ByteArray(11) + priority.toByte() + "$tag\u0000$message\u0000".toByteArray()

    private fun ArtDiagnostics.send(bytes: ByteArray) = packet(bytes, bytes.size)
    private val begin = event(3020, 5522100)
    private val end = event(3030, 5522400)
    private val classes = info("...preloaded 20133 classes in 11ms. <002>")
    private val drawables = info("...preloaded 48 resources in 2ms.", "Resources")
    private val colors = info("...preloaded 12 resources in 0ms.", "Resources")
    private val hooks = info("Called ZygoteHooks.endPreload()")

    @Test fun recognizeFamilySetOnlyAtTheDocumentRoot() {
        for (good in listOf("<familyset>", "\uFEFF<?xml version=\"1.0\"?>\n<!--note--><familyset version=\"23\">",
            "<!--a--><!--b-->\n<familyset\nversion=\"23\">")) {
            assertTrue(PreloadInputs.familySetPrefix(good.toByteArray()))
        }
        for (bad in listOf("", "<familyset", "<familysets>", "<other><familyset>", "<!-- <familyset> -->",
            "<!DOCTYPE familyset><familyset>", "<?xml-stylesheet?><familyset>", "<!--broken<familyset>")) {
            assertFalse(PreloadInputs.familySetPrefix(bad.toByteArray()))
        }
    }

    @Test fun fontProgressIsBoundedAndNeverProvesCompletion() {
        val trace = PreloadTrace()
        val logs = ArtDiagnostics(true, trace)
        logs.send(info("Preloading /system/fonts/PRIVATE.ttf <043>", "Typeface"))
        logs.send(info("Loading font config from /system/etc/fonts.xml <044>", "SystemFonts"))
        logs.send(info("Loading font config from /system/etc/fonts.xml", "SystemFonts"))
        logs.send(info("Loading font config from /system/etc/font_fallback.xml", "SystemFonts"))
        logs.send(info("Loading font config from /data/user/PRIVATE", "SystemFonts"))
        logs.send(info("Failed to parse the system font configuration.\nPRIVATE", "SystemFonts", 6))
        logs.send(info("...preloaded 12000 classes in 1500ms.", "Typeface"))
        val lines = trace.summary()
        assertTrue(lines.any { "fonts.xml, font_fallback.xml · warmups ×1" in it })
        assertTrue(lines.any { "SystemFonts · XML parse failed" in it })
        assertFalse(lines.any { "PRIVATE" in it || "12000" in it })
        assertThrows(LayoutError::class.java) { trace.verify() }
    }

    @Test fun fontReadErrorsOnlyNameKnownFilesAndRecognizedErrnos() {
        val first = "Failed to open/read system font configurations.\n"
        fun open(path: String, errno: String) = "java.io.FileNotFoundException: $path: open failed: $errno (PRIVATE)"
        for ((exception, expected) in listOf(
            open("/system/etc/fonts.xml", "ENOENT") to " · fonts.xml · ENOENT",
            open("/system/etc/font_fallback.xml", "EPERM") to " · font_fallback.xml · EPERM",
            open("/product/etc/fonts_customization.xml", "EIO") to " · product fonts_customization.xml · EIO",
            open("/data/user/PRIVATE", "EACCES") to " · other path · EACCES",
            open("/system/etc/PRIVATE", "ENOENT") to " · other system config · ENOENT",
            "android.system.ErrnoException: read failed: EIO" to " · path unconfirmed · EIO",
            open("/system/etc/fonts.xml", "ENOENT_PRIVATE") to "",
            "PRIVATE".repeat(320) + open("/system/etc/fonts.xml", "ENOENT") to "")) {
            val trace = PreloadTrace()
            val logs = ArtDiagnostics(true, trace)
            repeat(32) { logs.send(info("noise", priority = 5)) }
            logs.send(info(first + exception, "SystemFonts", 6))
            logs.send(info(first + open("/system/etc/fonts.xml", "EISDIR"), "Other", 6))
            val lines = trace.summary()
            assertTrue(lines.any { it.endsWith("SystemFonts · open or read failed$expected") })
            assertFalse(lines.any { "PRIVATE" in it })
            assertThrows(LayoutError::class.java) { trace.verify() }
        }
    }

    @Test fun repeatedLinkerErrorsCountDistinctBasenamesWithoutRetainingGuestPaths() {
        val trace = PreloadTrace()
        val logs = ArtDiagnostics(true, trace)
        fun failed(name: String) {
            logs.send(info("Problem preloading PRIVATE: java.lang.UnsatisfiedLinkError: dlopen failed: " +
                "library \"$name\" not found: needed by /data/user/PRIVATE", priority = 5))
        }
        repeat(30) { logs.send(info("noise", priority = 5)) }
        repeat(12) { failed("libmedia_jni.so") }
        for (name in listOf("/outside/libPRIVATE.so", "lib../PRIVATE.so", "libA.so", "libB.so", "libC.so", "libD.so"))
            failed(name)
        failed("libmedia_jni.so")
        val lines = trace.summary()
        assertTrue(lines.any { "19 native load errors" in it })
        assertEquals("Preload · missing libraries · libmedia_jni.so ×13 · libA.so ×1 · libB.so ×1 · libC.so ×1",
            lines.single { "missing libraries" in it })
        assertFalse(lines.any { "PRIVATE" in it || "libD.so" in it })
        assertThrows(LayoutError::class.java) { trace.verify() }
    }

    @Test fun classListCountsDescriptorsAndSynthesizedNamesWithoutEchoingThem() {
        val valid = listOf(" # fixture", "", "android.R\$id", "android.a.Class-IA", "[B", "[[Ljava.lang.String;")
        assertEquals(4, PreloadInputs.count(valid.asSequence()))
        for (bad in listOf("", "# only a comment", "/data/PRIVATE", "a..b", "[V", "[L;", "a\u0000b",
            "class name", "a".repeat(513), "[".repeat(256) + "B")) {
            val error = assertThrows(LayoutError::class.java) { PreloadInputs.count(sequenceOf(bad)) }
            assertFalse("PRIVATE" in error.message.orEmpty())
        }
        assertThrows(LayoutError::class.java) { PreloadInputs.count(generateSequence { "A" }.take(65537)) }
    }

    @Test fun pairedEventsProveReturnIndependentlyOfTextCountsAndNeverSupplyListenerEvidence() {
        val trace = PreloadTrace()
        val logs = ArtDiagnostics(true, trace)
        logs.send(begin)
        repeat(600) { logs.send(info("unrelated message", priority = 6)) }
        logs.send(info("Class not found for preloading: PRIVATE", priority = 5))
        logs.send(info("Problem preloading PRIVATE", priority = 5))
        logs.send(end)
        trace.verify()
        val summary = trace.summary().joinToString()
        assertTrue("300 ms" in summary && "1 missing" in summary && "1 native load errors" in summary)
        assertFalse("PRIVATE" in summary || "5522" in summary)
        assertThrows(LayoutError::class.java) { ZygoteTrial.verify(TrialResult(0, summary), true) }
    }

    @Test fun malformedStaleOrOutOfOrderPacketsCannotProvePreload() {
        for (packets in listOf(listOf(begin), listOf(end), listOf(end, begin), listOf(begin, begin, end),
            listOf(begin, end, end), listOf(begin, event(3030, 15)), listOf(begin, event(3030, 6000000)),
            listOf(event(3020, -1), end), listOf(begin, end.copyOf(23)), listOf(begin, end.copyOf(25)),
            listOf(begin, end.clone().apply { this[0] = 0 }), listOf(begin, end.clone().apply { this[15] = 0 }),
            listOf(begin, event(3000, 5522400)), listOf(classes, drawables, hooks),
            listOf(drawables, classes, colors, hooks), listOf(classes, drawables, colors),
            listOf(info("...preloaded 7 classes in 10ms.", "Other"), drawables, colors, hooks))) {
            val trace = PreloadTrace()
            val logs = ArtDiagnostics(true, trace)
            for (bytes in packets) logs.send(bytes)
            assertThrows(LayoutError::class.java) { trace.verify() }
        }
        val other = PreloadTrace()
        val tool = ArtDiagnostics(false, other)
        tool.send(begin)
        tool.send(end)
        assertThrows(LayoutError::class.java) { other.verify() }
    }

    @Test fun textFallbackNeedsBothResourceBatchesAndTheSubsequentEndHook() {
        val trace = PreloadTrace()
        val logs = ArtDiagnostics(true, trace)
        for (p in listOf(classes, drawables, colors, hooks)) logs.send(p)
        trace.verify()
        val summary = trace.summary().joinToString()
        assertTrue(summary, "20133 classes" in summary && "48 + 12" in summary && "end hook" in summary)
    }

    @Test fun caughtFailuresStillBlockAPassAndMarkerTextIsPrivate() {
        for (failure in listOf(info("Failure preloading resources\nPRIVATE", "Resources", 5),
            info("Error preloading PRIVATE", priority = 6), info("Error reading /system/etc/preloaded-classes.", priority = 6),
            info("...preloaded 0 classes in 5ms."))) {
            val trace = PreloadTrace()
            val logs = ArtDiagnostics(true, trace)
            for (p in listOf(begin, failure, end)) logs.send(p)
            val error = assertThrows(LayoutError::class.java) { trace.verify() }
            assertFalse("PRIVATE" in error.message.orEmpty() || trace.summary().any { "PRIVATE" in it })
            logs.stderr("error: OD35_CLASSES\nerror: OD35_CONSCRYPT")
            assertFalse(logs.failure(true).any { "OD35_" in it })
        }
    }
}
