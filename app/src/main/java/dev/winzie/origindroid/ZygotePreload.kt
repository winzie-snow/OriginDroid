// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** These names never come from an intent, an init command or a class list. */
internal object PreloadInputs {
    const val CLASSES = "/system/etc/preloaded-classes"
    // Only the eager private app_process profile reads this ceiling. Starting
    // the VM does not reserve this much physical memory up front.
    const val HEAP_KEY = "dalvik.vm.heapsize"
    const val HEAP_MIB = 256
    const val HEAP_SIZE = "${HEAP_MIB}m"
    const val LEGACY = "etc/fonts.xml"
    const val FALLBACK = "etc/font_fallback.xml"
    val systemJars = listOf("android.hidl.base-V1.0-java.jar", "android.hidl.manager-V1.0-java.jar",
        "android.test.base.jar", "org.apache.http.legacy.jar")
    val windowJars = listOf("androidx.window.extensions.jar", "androidx.window.sidecar.jar")
    val platform = GuestLookup.entries.mapNotNull { it.platform }
    val libraries = setOf("libjnigraphics.so", ConscryptJni.LIB) + platform.map { it.library }
    val font = Regex("""[A-Za-z0-9][A-Za-z0-9+_.-]{0,123}\.(ttf|ttc|otf|otc)""", RegexOption.IGNORE_CASE)
    val dictionary = Regex("""hyph-[A-Za-z0-9_-]{1,48}\.hyb""")
    private val binaryName = Regex("""[A-Za-z0-9_$-]+(?:\.[A-Za-z0-9_$-]+)*""")

    // Both Android 15 filenames feed FontListParser. Only recognize its
    // familyset root, never interpret XML paths, entities or font names here.
    fun familySetPrefix(bytes: ByteArray): Boolean {
        val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        var pos = 0
        while (pos < text.length) {
            if (text[pos].isWhitespace()) {
                pos++
                continue
            }
            val end = when {
                pos == 0 && text.startsWith("<?xml", pos) && text.getOrNull(5)?.isWhitespace() == true -> "?>"
                text.startsWith("<!--", pos) -> "-->"
                else -> {
                    if (!text.startsWith("<familyset", pos)) return false
                    val next = text.getOrNull(pos + "<familyset".length) ?: return false
                    return next in "> \n\r\t"
                }
            }
            val at = text.indexOf(end, pos)
            if (at < 0) return false
            pos = at + end.length
        }
        return false
    }

    // Class.forName also accepts JVM array names. R8 can generate names
    // with dashes. The trial only counts entries and passes the original file.
    private fun valid(name: String): Boolean {
        if (name.length !in 1..512) return false
        if (name[0] != '[') return binaryName.matches(name)
        val element = name.dropWhile { it == '[' }
        if (name.length - element.length > 255) return false
        if (element.length == 1) return element[0] in "BCDFIJSZ"
        return element.startsWith('L') && element.endsWith(';') &&
            binaryName.matches(element.substring(1, element.lastIndex))
    }

    fun count(lines: Sequence<String>): Int {
        var count = 0
        lines.forEachIndexed { index, line ->
            val name = line.trim()
            if (name.isEmpty() || name.startsWith('#')) return@forEachIndexed
            layout(valid(name), "Preload · invalid class entry at line ${index + 1}")
            layout(++count <= 65536, "Preload · too many class entries")
        }
        layout(count > 0, "Preload · empty class list")
        return count
    }
}

/** One eager session. Capture only fixed progress events and aggregate counts
 * from the private guest socket. Never retain raw tags, class names or IDs.
 * This supplements the mandatory supervisor evidence and cannot replace it. */
internal class PreloadTrace {
    private var start = -1L
    private var duration = -1L
    private var invalid = false
    private var classes = 0
    private val resources = mutableListOf<Int>()
    private var hooksEnded = false
    private var classErrors = 0
    private var classMissing = 0
    private val missingLibraries = linkedMapOf<String, Int>()
    private var problem: String? = null
    private val fontConfigs = linkedSetOf<String>()
    private var fontWarmups = 0
    private var fontError: String? = null

    // Only summarize the exception attached to this SystemFonts message.
    // Unknown paths are reduced to a location, never echoed or opened.
    private fun fontFailure(message: String): String {
        val failure = "open or read failed"
        val file = fontOpen.find(message)
        val code = file?.groupValues?.get(2) ?: fontErrno.find(message)?.groupValues?.get(1)
            ?: return failure
        val path = when (val name = file?.groupValues?.get(1)) {
            "/system/${PreloadInputs.LEGACY}" -> "fonts.xml"
            "/system/${PreloadInputs.FALLBACK}" -> "font_fallback.xml"
            "/product/etc/fonts_customization.xml" -> "product fonts_customization.xml"
            null -> "path unconfirmed"
            else -> when {
                name.startsWith("/system/etc/") -> "other system config"
                name.startsWith("/system_ext/etc/") -> "system_ext config"
                name.startsWith("/product/etc/") -> "product config"
                name.startsWith("/system/fonts/") -> "system font"
                else -> "other path"
            }
        }
        return "$failure · $path · $code"
    }

    // Android 15 ZygoteInit writes two EventLog LONG values around preload().
    // The transport header is 11 bytes, followed by a tag, type and uptime.
    private fun event(data: ByteArray, count: Int) {
        if (count != 24 || data[15].toInt() != 1) return
        val packet = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val tag = packet.getInt(11)
        if (tag != 3020 && tag != 3030) return
        val time = packet.getLong(16)
        when {
            time < 0 || duration >= 0 -> invalid = true
            tag == 3020 && start < 0 -> start = time
            tag == 3030 && start >= 0 && time >= start && time - start <= 100000 -> duration = time - start
            else -> invalid = true
        }
    }

    fun packet(data: ByteArray, count: Int) {
        if (count !in 14..minOf(data.size, 5120)) return
        val id = data[0].toInt()
        if (id == 2) return event(data, count)
        if (id != 0 && id != 3 || data[11].toInt() !in 4..6 || data[count - 1].toInt() != 0) return
        var end = 12
        while (end < minOf(count, 24) && data[end].toInt() != 0) end++
        if (end >= count - 1 || data[end].toInt() != 0) return
        val tag = String(data, 12, end - 12, Charsets.US_ASCII)
        if (tag != "Zygote" && tag != "Resources" && tag != "SystemFonts" && tag != "Typeface") return
        val text = String(data, end + 1, minOf(256, count - end - 2), Charsets.UTF_8)
            .substringBefore('\n').trimEnd().replace(sequence, "")
        // Requests are diagnostic only. Do not claim a successful open or
        // retain an arbitrary font path from a guest log message.
        if (tag == "SystemFonts" || tag == "Typeface") {
            if (data[11].toInt() == 4 && tag == "Typeface" && text.startsWith("Preloading /system/fonts/")) {
                fontWarmups++
            } else if (tag == "SystemFonts") {
                when (text) {
                    "Loading font config from /system/${PreloadInputs.LEGACY}" -> fontConfigs += "fonts.xml"
                    "Loading font config from /system/${PreloadInputs.FALLBACK}" -> fontConfigs += "font_fallback.xml"
                    "Failed to open/read system font configurations." -> {
                        val message = String(data, end + 1, minOf(2048, count - end - 2), Charsets.UTF_8)
                        fontError = fontFailure(message)
                    }
                    "Failed to parse the system font configuration." -> fontError = "XML parse failed"
                }
            }
            return
        }
        if (data[11].toInt() != 4) {
            when {
                tag == "Resources" && text.startsWith("Failure preloading resources") ->
                    problem = "Android reported a resource preload failure"
                tag == "Zygote" && (text.startsWith("Error preloading ") ||
                    text.startsWith("Error reading ${PreloadInputs.CLASSES}") ||
                    text.startsWith("Couldn't find ${PreloadInputs.CLASSES}")) ->
                    problem = "Android reported a class preload failure"
                tag == "Zygote" && text.startsWith("Problem preloading ") -> {
                    classErrors++
                    // Count only explicit linker failures. Multiple classes can
                    // all require the same object, even after the log sample fills.
                    val name = missingLibrary.find(text)?.groupValues?.get(1)
                    if (name != null && (name in missingLibraries || missingLibraries.size < 4))
                        missingLibraries[name] = missingLibraries.getOrDefault(name, 0) + 1
                }
                tag == "Zygote" && text.startsWith("Class not found for preloading: ") -> classMissing++
            }
            return
        }
        if (tag == "Zygote" && text == "Called ZygoteHooks.endPreload()") {
            if (classes > 0 && resources.size == 2) hooksEnded = true
            return
        }
        val match = totals.matchEntire(text) ?: return
        val n = match.groupValues[1].toInt()
        if (tag == "Zygote" && match.groupValues[2] == "classes") {
            if (n == 0) problem = "Android reported zero classes loaded"
            if (classes == 0 && resources.isEmpty()) classes = n
        }
        if (tag == "Resources" && match.groupValues[2] == "resources" && resources.size < 2)
            resources += n
    }

    fun summary(): List<String> = buildList {
        if (fontConfigs.isNotEmpty() || fontWarmups > 0 || fontError != null) {
            val configs = fontConfigs.joinToString().ifEmpty { "no config request logged" }
            add("Preload · Zygote font requests · $configs · warmups ×$fontWarmups")
            fontError?.let { add("Preload · SystemFonts · $it") }
        }
        if (classes > 0) add("Preload · Android reported $classes classes")
        if (classMissing + classErrors > 0)
            add("Preload · class warnings · $classMissing missing · $classErrors native load errors")
        if (missingLibraries.isNotEmpty())
            add("Preload · missing libraries · " + missingLibraries.entries.joinToString(" · ") { "${it.key} ×${it.value}" })
        if (resources.isNotEmpty()) add("Preload · resource batches · " + resources.joinToString(" + "))
        when {
            invalid -> add("Preload · inconsistent Android progress events")
            duration >= 0 -> add("Preload · Android start and end events · $duration ms")
            hooksEnded -> add("Preload · class and resource counts followed by end hook")
            start >= 0 -> add("Preload · Android start event only")
            else -> add("Preload · Android completion unconfirmed")
        }
        problem?.let { add("Preload · $it") }
    }

    fun verify() {
        problem?.let { throw LayoutError("Preload · $it") }
        layout(!invalid && (duration >= 0 || hooksEnded), "Preload · missing or inconsistent Android completion evidence")
    }

    private companion object {
        const val FILE_ERRNO = "(ENOENT|EACCES|EPERM|EIO|EISDIR|ENOTDIR|ELOOP|EMFILE|ENFILE)"
        val fontOpen = Regex("""java\.io\.FileNotFoundException: ([^:\r\n]{1,192}): open failed: $FILE_ERRNO\b""")
        val fontErrno = Regex("""\b(?:open|read) failed: $FILE_ERRNO\b""")
        val sequence = Regex(""" <[0-9]{1,6}>$""")
        val missingLibrary = Regex("""dlopen failed: library "(lib[A-Za-z0-9_+-]{1,60}\.so)" not found\b""")
        val totals = Regex("""\.\.\.preloaded ([0-9]{1,6}) (classes|resources) in [0-9]{1,7}ms\.""")
    }
}
