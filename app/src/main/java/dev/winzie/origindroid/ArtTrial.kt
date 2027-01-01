// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.security.SecureRandom

internal const val DALVIK = "/apex/com.android.art/bin/dalvikvm64"
internal const val PROBE_PATH = "/data/local/tmp/origin-probe.dex"
internal const val ART_CONFIG = "/linkerconfig/ld.config.txt"
internal const val STATS_APEX = "com.android.os.statsd"
internal const val STATS_LIB64 = "/apex/$STATS_APEX/lib64"
internal enum class ArtStep(val label: String) {
    LIST("dalvikvm64 dependencies"), VERSION("ART -showversion"), JAVA("Java thread test")
}

/** A fixed standalone core-library test. No Android framework, app_process or Zygote. */
internal object ArtTrial {
    // Android 15 ART test baseline. Order matters. This is deliberately
    // smaller than the system server or full platform boot class path.
    val jars = listOf("core-oj", "core-libart", "okhttp", "bouncycastle", "apache-xml")
        .map { "/apex/com.android.art/javalib/$it.jar" } +
        listOf("/apex/com.android.i18n/javalib/core-icu4j.jar",
            "/apex/com.android.conscrypt/javalib/conscrypt.jar")
    val libraryDirs = listOf(BIONIC, "/apex/com.android.art/lib64", "/apex/com.android.i18n/lib64",
        "/system/lib64", "/apex/com.android.conscrypt/lib64", STATS_LIB64)
    val statsLibraries = setOf("libstatspull.so", "libstatssocket.so")
    val coreJni = listOf("libicu_jni.so", "libjavacore.so", "libopenjdk.so")

    // OpenSystemLibrary accepts an exported default namespace. ART also
    // requests these three JNI libraries on behalf of core-oj.jar. Route
    // those requests back to the same guest objects, with no second Bionic.
    // The dir rules match the executable, not library search locations.
    // Bionic can keep /proc/self/exe when realpath fails in the trial root.
    fun linkerConfig(binder: Boolean = false, extra: List<String> = emptyList(),
                     connectivityImports: Set<String>? = null, statsJni: Boolean = false,
                     conscryptJni: Boolean = false): String = buildString {
        val ns = ConnectivityJni.NAMESPACE
        val additional = buildList {
            add("com_android_art")
            if (connectivityImports != null) add(ns)
            if (statsJni) add(StatsJni.NAMESPACE)
            if (conscryptJni) add(ConscryptJni.NAMESPACE)
        }
        appendLine("dir.art = ${DALVIK.substringBeforeLast('/')}")
        if (binder) appendLine("dir.art = /system/bin")
        appendLine("dir.art = /proc/self")
        appendLine("[art]")
        appendLine("additional.namespaces = ${additional.joinToString(",")}")
        appendLine("namespace.default.isolated = true")
        appendLine("namespace.default.visible = true")
        appendLine("namespace.default.search.paths = ${(libraryDirs + extra).joinToString(":")}")
        appendLine("namespace.com_android_art.isolated = true")
        appendLine("namespace.com_android_art.visible = true")
        appendLine("namespace.com_android_art.links = default")
        appendLine("namespace.com_android_art.link.default.shared_libs = ${coreJni.joinToString(":")}")
        // Both modules already have a directory on the guest default path.
        // Expose only the checked JNI root to the corresponding boot JAR.
        fun bootNamespace(name: String, lib: String) {
            require(binder)
            appendLine("namespace.$name.isolated = true")
            appendLine("namespace.$name.visible = true")
            appendLine("namespace.$name.links = default")
            appendLine("namespace.$name.link.default.shared_libs = $lib")
        }
        if (statsJni) bootNamespace(StatsJni.NAMESPACE, StatsJni.LIB)
        if (conscryptJni) bootNamespace(ConscryptJni.NAMESPACE, ConscryptJni.LIB)
        if (connectivityImports != null) {
            require(binder && ConnectivityJni.DIR !in extra)
            require(connectivityImports.all { TrialElf.libraryName.matches(it) })
            appendLine("namespace.$ns.isolated = true")
            appendLine("namespace.$ns.visible = true")
            appendLine("namespace.$ns.search.paths = ${ConnectivityJni.DIR}")
            if (connectivityImports.isNotEmpty()) {
                appendLine("namespace.$ns.links = default")
                appendLine("namespace.$ns.link.default.shared_libs = ${connectivityImports.sorted().joinToString(":")}")
            }
        }
    }

    private val classPath = jars.joinToString(":")
    private val valid = Regex("[a-f0-9]{32}")
    fun challenge(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.trialHex()

    fun command(tool: File, guest: TrialRoot, step: ArtStep, nonce: String): ProcessBuilder {
        require(valid.matches(nonce))
        val argv = when (step) {
            ArtStep.LIST -> listOf(LINKER, "--list", DALVIK)
            ArtStep.VERSION -> listOf(DALVIK, "-XXlib:$ART_FILE", "-showversion")
            ArtStep.JAVA -> listOf(DALVIK, "-XXlib:$ART_FILE", "-Xbootclasspath:$classPath",
                "-Xbootclasspath-locations:$classPath", "-Ximage:/system/non-existent/boot.art",
                "-Xnoimage-dex2oat", "-Xmx256m", "-Djava.io.tmpdir=/data/local/tmp",
                "-cp", PROBE_PATH, "OriginProbe", nonce)
        }
        // The loader translates /proc/self/maps itself. Never expose all of
        // host /proc, /dev, a host APEX, a document path or the Android 13 guest.
        val args = listOf(tool.absolutePath, "-r", guest.root.absolutePath, "--host-user",
            "-b", "/dev/urandom:/dev/urandom:ro", "--") + argv
        return ProcessBuilder(args).directory(guest.root).apply {
            // No LD_LIBRARY_PATH override to conceal a missing config path.
            environment(environment(), classPath)
        }
    }

    fun environment(env: MutableMap<String, String>, cp: String) = with(env) {
        clear()
        put("PATH", "/system/bin:/apex/com.android.art/bin")
        put("ANDROID_ROOT", "/system")
        put("ANDROID_RUNTIME_ROOT", "/apex/com.android.runtime")
        put("ANDROID_ART_ROOT", "/apex/com.android.art")
        put("ANDROID_I18N_ROOT", "/apex/com.android.i18n")
        put("ANDROID_TZDATA_ROOT", "/apex/com.android.tzdata")
        put("ANDROID_DATA", "/data")
        put("ANDROID_APEX_DATA", "/data/misc/apexdata")
        put("TMPDIR", "/data/local/tmp")
        if (cp.isNotEmpty()) put("BOOTCLASSPATH", cp)
        Unit
    }

    fun assess(nonce: String, report: MutableList<String>, run: (ArtStep) -> TrialResult) {
        require(valid.matches(nonce))
        for (step in ArtStep.entries) {
            val result = run(step)
            val rows = result.text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            val entered = step == ArtStep.JAVA && "OD16_ENTER" in rows
            if (step == ArtStep.JAVA) {
                report += if (entered) "Java · OriginProbe.main entered" else "Java · no main entry marker received"
            }
            layout(result.exit == 0, "${step.label} · ${result.hint()}")
            layout(!result.configRejected(), "${step.label} · guest linker configuration missing or rejected")
            when (step) {
                ArtStep.LIST -> {
                    layout(rows.any { it.split(Regex("\\s+")).take(3) ==
                        listOf("libc.so", "=>", "$BIONIC/libc.so") }, "dalvikvm64 · unconfirmed libc.so")
                    report += "dalvikvm64 · runtime APEX libc.so resolved without LD_LIBRARY_PATH"
                }
                ArtStep.VERSION -> {
                    val version = rows.mapNotNull {
                        Regex("""ART version ([0-9.]{1,20}) (arm64|aarch64)""").matchEntire(it)
                    }.singleOrNull() ?: throw LayoutError("ART -showversion · no ARM64 version result")
                    report += "ART · version ${version.groupValues[1]} · ARM64"
                }
                ArtStep.JAVA -> {
                    val markers = rows.filter { it.startsWith("OD16_") }
                    layout(entered && markers.size == 2 && markers[0] == "OD16_ENTER",
                        "Java · missing or unexpected test markers")
                    val fields = markers[1].split(' ')
                    val expected = nonce.reversed() + "-" +
                        Integer.toHexString(Integer.rotateLeft(nonce.hashCode(), 7) xor 0x13579bdf)
                    layout(fields.size == 5 && fields[0] == "OD16_OK" && fields[1] == expected,
                        "Java · missing or wrong thread result")
                    layout(fields[2] in setOf("Dalvik", "ART") && fields[3] in setOf("aarch64", "arm64"),
                        "Java · unexpected runtime or architecture")
                    report += "Java · ARM64 thread result matches this run"
                    layout(fields[4] != "unreadable", "Java · process mappings unavailable")
                    layout(fields[4] == "mapped", "Java · libart.so executable mapping unconfirmed")
                    report += "ART test passed · libart.so mapped · exit 0"
                }
            }
        }
    }
}
