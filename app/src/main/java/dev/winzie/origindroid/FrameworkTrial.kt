// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.nio.ByteBuffer

internal const val APP_PROCESS = "/system/bin/app_process64"
internal const val APP_CONFIG = "framework-linkerconfig"
internal const val FRAMEWORK = "/system/framework/framework.jar"

// Platform libraries loaded from Java class initializers during eager preload.
// Use the same fixed names for staging and for checking each lookup result.
internal class PlatformJni(val path: String, val marker: String) {
    val library = path.substringAfterLast('/')
}

internal enum class GuestLookup(val mode: String, val label: String, val platform: PlatformJni? = null) {
    GRAPHICS("check-graphics", "Graphics lookup"),
    CONNECTIVITY("check-connectivity", "Connectivity lookup"),
    STATSD("check-statsd", "StatsD lookup"),
    CONSCRYPT("check-conscrypt", "Conscrypt lookup"),
    MEDIA("check-media-jni", "Media JNI lookup", PlatformJni("/system/lib64/libmedia_jni.so", "OD39_MEDIA")),
    SOUNDPOOL("check-soundpool", "SoundPool JNI lookup", PlatformJni("/system/lib64/libsoundpool.so", "OD40_SOUNDPOOL")),
    EFFECT("check-audioeffect-jni", "AudioEffect JNI lookup", PlatformJni("/system/lib64/libaudioeffect_jni.so", "OD40_EFFECT")),
    RTP("check-rtp-jni", "RTP JNI lookup", PlatformJni("/system/lib64/librtp_jni.so", "OD40_RTP")),
    VIVO("check-vivo-runtime", "Vivo runtime lookup"),
    ART_PLUGIN("check-art-plugin", "ART plugin lookup")
}

// Zygote warms the security providers during eager startup.
internal object ConscryptJni {
    const val NAMESPACE = "com_android_conscrypt"
    const val JAR = "/apex/com.android.conscrypt/javalib/conscrypt.jar"
    const val LIB = "libjavacrypto.so"
    const val PATH = "/apex/com.android.conscrypt/lib64/$LIB"
}

// android.util.StatsLog loads this JNI library from the boot class path.
internal object StatsJni {
    const val NAMESPACE = "com_android_os_statsd"
    const val JAR = "/apex/$STATS_APEX/javalib/framework-statsd.jar"
    const val LIB = "libstats_jni.so"
    const val PATH = "$STATS_LIB64/$LIB"
}

// The boot classes in TrafficStats and NetworkUtils call System.loadLibrary.
internal object ConnectivityJni {
    const val APEX = "com.android.tethering"
    const val NAMESPACE = "com_android_tethering"
    const val DIR = "/apex/$APEX/lib64"
    const val T_JAR = "/apex/$APEX/javalib/framework-connectivity-t.jar"
    const val T_LIB = "libframework-connectivity-tiramisu-jni.so"
    val roots = mapOf(
        T_JAR to T_LIB,
        "/apex/$APEX/javalib/framework-connectivity.jar" to "libframework-connectivity-jni.so"
    )
}

/** The host app never loads guest classes. Only validated paths in the
 * verified image can contribute to the new guest process's class path. */
internal object FrameworkTrial {
    const val fragment = "etc/classpaths/bootclasspath.pb"
    val modules = setOf("art", "i18n", "conscrypt", "adservices", "appsearch", "btservices",
        "bluetooth", "configinfrastructure", "devicelock", "extservices", "healthfitness",
        "ipsec", "media", "mediaprovider", "neuralnetworks", "nfcservices", "ondevicepersonalization",
        "os.statsd", "permission", "profiling", "scheduling", "sdkext", "tethering", "uwb",
        "virt", "wifi").map { "com.android.$it" }.toSet()
    private val jarPath = Regex("""/(?:system(?:_ext)?/framework|apex/(com\.android\.[a-z0-9_.]+)/javalib)/[A-Za-z0-9_][A-Za-z0-9_.+-]{0,127}\.jar""")
    private val validNonce = Regex("[0-9a-f]{32}")
    private val apiNames = mapOf("S" to 31, "Sv2" to 32, "Tiramisu" to 33, "UpsideDownCake" to 34,
        "VanillaIceCream" to 35, "Baklava" to 36)

    private fun level(value: String?, default: Int): Int {
        if (value.isNullOrEmpty()) return default
        return value.toIntOrNull()?.takeIf { it in 1..10000 } ?: apiNames[value]
            ?: throw LayoutError("Unsupported boot class path SDK constraint")
    }

    fun moduleOf(path: String): String? {
        val match = jarPath.matchEntire(path) ?: throw LayoutError("Unsupported guest boot JAR path")
        val key = match.groupValues[1].ifEmpty { return null }
        layout(key in modules, "Unsupported boot JAR module")
        return key
    }

    // packages/modules/common/proto/classpaths.proto. Only BOOTCLASSPATH
    // (1), never system server or compilation lists.
    fun parse(bytes: ByteArray): List<String> {
        layout(bytes.size <= 262144, "Oversized boot class path fragment")
        val paths = mutableListOf<String>()
        var entries = 0
        try {
            val top = Wire(ByteBuffer.wrap(bytes))
            top.fields outer@{ tag ->
                if (tag != 10) return@outer false
                require(++entries <= 512)
                val item = top.message()
                var path: String? = null
                var kind: Long? = null
                var min: String? = null
                var max: String? = null
                item.fields child@{ field ->
                    when (field) {
                        10 -> { require(path == null); path = item.text() }
                        16 -> { require(kind == null); kind = item.number() }
                        26 -> { require(min == null); min = item.text() }
                        34 -> { require(max == null); max = item.text() }
                        else -> return@child false
                    }
                    true
                }
                require(kind in setOf(1L, 2L, 3L, 4L) && path != null)
                if (kind == 1L && 35 in level(min, 1)..level(max, 10000)) {
                    val jar = requireNotNull(path)
                    moduleOf(jar)
                    paths.add(jar)
                }
                true
            }
        } catch (_: RuntimeException) {
            throw LayoutError("Malformed boot class path fragment")
        }
        return paths
    }

    fun ordered(parts: Map<String, List<String>>): List<String> {
        val art = "com.android.art"
        layout(parts.keys.all { it == "system" || it in modules }, "Unknown boot class path origin")
        val paths = listOf(art, "system").plus((parts.keys - art - "system").sorted())
            .flatMap { parts[it].orEmpty() }
        validate(paths)
        return paths
    }

    fun validate(paths: List<String>) {
        layout(paths.size in 1..160 && paths.distinct().size == paths.size &&
            paths.joinToString(":").length < 16384, "Empty, repeated or excessive boot class path")
        paths.forEach { moduleOf(it) }
        layout(paths.first() == ArtTrial.jars.first() && paths.containsAll(ArtTrial.jars),
            "Framework class path missing required ART libraries")
        layout(FRAMEWORK in paths, "Framework class path missing framework.jar")
    }

    private fun launcher(tool: File, guest: TrialRoot) =
        mutableListOf(tool.absolutePath, "-r", guest.root.absolutePath, "--host-user",
            "-b", "/dev/urandom:/dev/urandom:ro", "-b",
            File(guest.root, APP_CONFIG).absolutePath + ":/linkerconfig:ro")

    fun lookupCommand(tool: File, guest: TrialRoot, lookup: GuestLookup): ProcessBuilder {
        val args = launcher(tool, guest) + listOf("--", BINDER_PROBE, lookup.mode)
        return ProcessBuilder(args).directory(guest.root).apply {
            ArtTrial.environment(environment(), "")
        }
    }

    fun verifyArtPlugin(result: TrialResult) {
        layout(!result.configRejected(), "Guest linker configuration rejected")
        val error = when (result.exit) {
            48 -> "Cannot open ${ZygotePlugin.NAME} · ${result.hint()}"
            49 -> "Unconfirmed ART plugin entry points"
            50 -> "Unconfirmed adbconnection_client_new dependency"
            else -> result.hint()
        }
        layout(result.exit == 0, error)
        val markers = result.text.lines().filter { it.startsWith("OD32_") }
        layout(ZygotePlugin.clients.any { markers == listOf("OD32_PLUGIN ${ZygotePlugin.PATH}", "OD32_CLIENT $it") },
            "Missing or unexpected ART plugin origins")
    }

    fun verifyPlatformJni(lookup: GuestLookup, result: TrialResult): String {
        val spec = requireNotNull(lookup.platform)
        layout(!result.configRejected(), "Guest linker configuration rejected")
        val lib = spec.library
        val error = when (result.exit) {
            51 -> "Cannot open $lib · ${result.hint()}"
            52 -> "No unique mapping for $lib"
            53 -> "Unconfirmed JNI_OnLoad origin in $lib"
            else -> result.hint()
        }
        layout(result.exit == 0, error)
        val markers = result.text.lineSequence().filter { it.startsWith("OD") }
        layout(markers.singleOrNull() == "${spec.marker} JNI ${spec.path}",
            "Missing or unexpected $lib mapping evidence")
        return "$lib opened · guest mapping and JNI_OnLoad confirmed"
    }

    fun verifyBootJni(lookup: GuestLookup, result: TrialResult): String {
        val (namespace, library, marker) = when (lookup) {
            GuestLookup.CONNECTIVITY -> Triple(ConnectivityJni.NAMESPACE, ConnectivityJni.T_LIB, "OD30_CONNECTIVITY")
            GuestLookup.STATSD -> Triple(StatsJni.NAMESPACE, StatsJni.LIB, "OD33_STATSD")
            GuestLookup.CONSCRYPT -> Triple(ConscryptJni.NAMESPACE, ConscryptJni.LIB, "OD35_CONSCRYPT")
            else -> throw IllegalArgumentException("Expected a boot JNI lookup")
        }
        layout(!result.configRejected(), "Guest linker configuration rejected")
        val error = when (result.exit) {
            44 -> "Guest namespace API unavailable"
            45 -> "Missing exported $namespace"
            46 -> "Cannot open $library · ${result.hint()}"
            47 -> "Unconfirmed JNI_OnLoad origin in $library"
            else -> result.hint()
        }
        layout(result.exit == 0, error)
        layout(result.text.lines().filter { it.startsWith("OD") } == listOf(marker),
            "Missing or unexpected evidence for $namespace")
        return "${lookup.label} · $namespace exported · $library opened · JNI_OnLoad resolved"
    }

    // This separate process can diagnose a bad dlopen before Java starts.
    // Its result cannot prove that JNI registration worked in app_process64.
    fun verifyGraphics(result: TrialResult) {
        layout(!result.configRejected(), "Guest linker configuration rejected")
        val error = when (result.exit) {
            40 -> "libandroid.so could not open · ${result.hint()}"
            41 -> "Missing AHardwareBuffer_fromHardwareBuffer"
            42 -> "Missing AHardwareBuffer_toHardwareBuffer"
            43 -> "Missing ANativeWindow_fromSurface"
            else -> result.hint()
        }
        layout(result.exit == 0, error)
        layout(result.text.lines().filter { it.startsWith("OD28_") } == listOf("OD28_GRAPHICS"),
            "Missing or unexpected graphics evidence")
    }

    fun sessionBinds(guest: TrialRoot, session: File) = listOf(
        "-b", File(session, "binderfs").absolutePath + ":/dev/binderfs",
        "-b", File(guest.root, "$APP_CONFIG/cmdline").absolutePath + ":/proc/self/cmdline:ro")

    // No zygote flags, init scripts, user commands or shell.
    fun command(tool: File, guest: TrialRoot, session: File? = null, jars: List<String> = emptyList(),
                nonce: String = "", checkPreload: Boolean = false): ProcessBuilder {
        val args = launcher(tool, guest)
        val cp = jars.joinToString(":")
        if (session == null) {
            require(nonce.isEmpty() && jars.isEmpty() && !checkPreload)
            args += listOf("--", LINKER, "--list", APP_PROCESS)
        } else {
            require(validNonce.matches(nonce))
            validate(jars)
            args += "--owners"
            args += sessionBinds(guest, session)
            args += listOf("--", APP_PROCESS, "-Xbootclasspath:$cp", "-Xbootclasspath-locations:$cp",
                "-Ximage:/system/non-existent/boot.art", "-Xnoimage-dex2oat",
                "-Djava.io.tmpdir=/data/local/tmp", "-cp", PROBE_PATH,
                "/system/bin", "OriginFramework", nonce)
            if (checkPreload) args += "--check-preload"
        }
        return ProcessBuilder(args).directory(guest.root).apply {
            ArtTrial.environment(environment(), cp)
        }
    }

    fun verifyListing(result: TrialResult) {
        layout(result.exit == 0, "app_process64 dependencies · " + result.hint())
        layout(!result.configRejected(), "app_process64 · guest linker configuration rejected")
        val rows = result.text.lineSequence().map { it.trim().split(Regex("\\s+")).take(3) }.toList()
        for (name in listOf("libandroid_runtime.so", "libbinder.so", "libc.so")) {
            val dir = if (name == "libc.so") BIONIC else "/system/lib64"
            layout(rows.filter { it.firstOrNull() == name } == listOf(listOf(name, "=>", "$dir/$name")),
                "app_process64 · expected $dir/$name")
        }
    }

    private val stages = listOf("OriginFramework.main", "guest mappings including libandroid.so", "Trace.isEnabled()",
        "API 35 and ZygoteInit class", "Parcel round trip", "Java service lookup and ping")

    private fun markers(nonce: String, text: String): Pair<Int, Boolean> {
        require(validNonce.matches(nonce))
        val markers = text.lines().filter { it.startsWith("OD24_") }
        val expected = listOf("OD24_ENTER", "OD24_MAPPINGS", "OD24_TRACE", "OD24_FRAMEWORK", "OD24_PARCEL",
            "OD24_OK ${nonce.reversed()} android.os.IServiceManager")
        var seen = 0
        while (seen < expected.size && markers.getOrNull(seen) == expected[seen]) seen++
        return seen to (markers == expected)
    }

    // A different child may stop the session before the tool exits. Retain
    // the last ordered stdout checkpoint without treating it as a pass.
    fun interrupted(nonce: String, text: String): String {
        val seen = markers(nonce, text).first
        val last = stages.getOrNull(seen - 1) ?: "no main entry marker"
        return "Framework interrupted · last checkpoint · $last"
    }

    // These optional observations cannot satisfy a framework checkpoint
    // or the independently checked preload transcript in the next process.
    private fun heapSummary(text: String): String {
        val line = text.lineSequence().filter { it.startsWith("OD39_HEAP_MAX") }.singleOrNull()
        val bytes = line?.removePrefix("OD39_HEAP_MAX ")?.takeIf {
            it.length in 1..10 && it.all { c -> c in '0'..'9' }
        }?.toLongOrNull()
        val mib = 1048576L
        val prefix = "Preload · framework tool Java heap limit · "
        if (bytes == null || bytes !in mib..4096 * mib || bytes % mib != 0L) return prefix + "unconfirmed"
        val observed = bytes / mib
        return prefix + "$observed MiB" + if (observed == PreloadInputs.HEAP_MIB.toLong()) ""
            else " · requested ${PreloadInputs.HEAP_MIB} MiB"
    }

    private fun probePair(text: String, prefix: String): List<String>? {
        val events = text.lineSequence().filter { it.startsWith(prefix) || it.startsWith("OD24_") }.toList()
        if (events.size != stages.size + 2 || events.lastIndexOf("OD24_PARCEL") != stages.lastIndex - 1 ||
            !events.last().startsWith("OD24_OK ")) return null
        return events.subList(stages.lastIndex, events.lastIndex)
    }

    private fun outcome(code: String, success: String) = when (code) {
        "OK" -> success
        "RESOURCE" -> "missing resource"
        "CLASS" -> "missing class"
        "NATIVE" -> "native link error"
        "REFLECTION" -> "method lookup failed"
        "IO" -> "I/O error"
        "SECURITY" -> "access denied"
        "NULL" -> "null pointer"
        "EMPTY_NUMBER" -> "empty numeric input"
        "NUMBER" -> "invalid numeric input"
        "ARGUMENT" -> "invalid argument"
        "ERROR" -> "initialization failed"
        else -> null
    }

    private fun inputSummary(text: String): List<String> {
        val unknown = listOf("Preload · guest file and class checks unconfirmed")
        val probes = probePair(text, "OD40_") ?: return unknown
        val files = probes[0].split(' ', limit = 4)
        val classes = probes[1].split(' ', limit = 5)
        if (files.size != 3 || files[0] != "OD40_FONT_XML" ||
            classes.size != 4 || classes[0] != "OD40_CLASSES") return unknown
        fun file(code: String): String? = when (code) {
            "IO" -> "I/O error"
            "SECURITY" -> "access denied"
            "LIMIT" -> "over 1 MiB"
            else -> code.toIntOrNull()?.takeIf { it in 0..1048576 && it.toString() == code }?.let { "$it bytes" }
        }
        val legacy = file(files[1]) ?: return unknown
        val fallback = file(files[2]) ?: return unknown
        val pool = outcome(classes[1], "initialized") ?: return unknown
        val effect = outcome(classes[2], "initialized") ?: return unknown
        val rtp = outcome(classes[3], "initialized") ?: return unknown
        return listOf("Font files · guest tool · fonts.xml $legacy · font_fallback.xml $fallback",
            "Media classes · guest tool · SoundPool $pool · AudioEffect $effect · RtpStream $rtp")
    }

    private fun fontSummary(text: String): String {
        val unknown = "Font check · guest tool results unconfirmed"
        val probes = probePair(text, "OD37_") ?: return unknown
        if (!probes[0].startsWith("OD37_ICU ") || !probes[1].startsWith("OD37_TYPEFACE ")) return unknown
        val script = probes[0].substringAfter(' ')
        val icu = if (script == "SCRIPT") "unexpected script" else outcome(script, "en-US → Latn") ?: return unknown
        val face = outcome(probes[1].substringAfter(' '), "initialized") ?: return unknown
        return "Font check · guest tool · ICU $icu · Typeface $face"
    }

    fun verify(nonce: String, result: TrialResult, report: MutableList<String>, checkPreload: Boolean = false) {
        val (seen, exact) = markers(nonce, result.text)
        for (i in 0 until minOf(stages.lastIndex, seen)) report += "Framework · ${stages[i]} confirmed"
        val stage = stages.getOrNull(seen) ?: "process exit"
        layout(result.exit == 0, "app_process64 · $stage · ${result.hint()}")
        layout(!result.configRejected(), "app_process64 · linker configuration rejected")
        layout(exact, "app_process64 · $stage · missing or unexpected evidence")
        report += "Java Binder · manager [android.os.IServiceManager] · ping answered"
        report += "Framework test passed · app_process64 tool exited 0"
        if (checkPreload) {
            report += heapSummary(result.text)
            report += inputSummary(result.text)
            report += fontSummary(result.text)
        }
    }
}
