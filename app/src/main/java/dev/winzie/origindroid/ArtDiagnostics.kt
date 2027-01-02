// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

/**
 * One ART command only. Diagnostics never supply a success marker. Copy a
 * bounded number of logdw payloads in the receive loop, and do the slower
 * filtering after the child exits. Keep separate slots for actual fatals.
 */
internal class ArtDiagnostics(private val zygote: Boolean = false, private val preload: PreloadTrace? = null) {
    var sawZygoteAnnouncement = false
        private set
    private val records = mutableListOf<Pair<Int, ByteArray>>()
    private val received = IntArray(8)
    private var clipped = false
    private var errorOutput = ""
    private var packets = 0
    private var fdMisses = 0
    private var pathFallbacks = 0
    private var lateLinkerErrors = 0
    private var lateCauses = 0

    // Android text datagrams are an 11-byte packed header, one priority byte,
    // a NUL-terminated tag and the message. Never export the tag, TID or time.
    fun packet(data: ByteArray, count: Int) {
        if (count !in 14..minOf(data.size, 5120)) return
        if (zygote) preload?.packet(data, count)
        val id = data[0].toInt()
        val priority = data[11].toInt()
        // One optional platform announcement, never evidence of a listen.
        // Retain no log tag, text or identifiers from informational packets.
        if (zygote && priority == 4 && (id == 0 || id == 3) && count == 12 + announcement.size &&
            announcement.indices.all { data[12 + it] == announcement[it] }) sawZygoteAnnouncement = true
        if ((id != 0 && id != 3 && id != 4) || priority !in 5..7) return
        var end = 12
        while (end < count && data[end] != 0.toByte()) end++
        if (end + 1 >= count) return
        packets++
        // A single library can produce both messages. Count just these
        // known single-line errors before they fill all 32 error slots.
        if (priority == 6 && count - end <= 512) {
            val message = String(data, end + 1, count - end - 1, Charsets.UTF_8).trimEnd('\u0000', '\n')
            if (fdMissing.matches(message)) {
                fdMisses++
                return
            }
            if (pathFallback.matches(message)) {
                pathFallbacks++
                return
            }
        }
        val limit = when (priority) { 5 -> 16; 6 -> 32; else -> 64 }
        if (++received[priority] > limit) {
            clipped = true
            // Early errors (including Trace) can fill the sample before a
            // later JNI load fails. Bound both further scans and retention.
            if (priority != 6 || received[priority] > 544) return
            val message = String(data, end + 1, minOf(count - end - 1, 1024), Charsets.UTF_8)
            if (zygote && preload != null && lateCauses < 4 && "Caused by:" in message) {
                lateCauses++
            } else {
                if (lateLinkerErrors >= 4 || (!linkerFailure.containsMatchIn(message) &&
                    !(zygote && zygoteFailure.containsMatchIn(message)))) return
                lateLinkerErrors++
            }
        }
        records += priority to data.copyOfRange(end + 1, count)
    }

    fun stderr(text: String) { errorOutput = text.take(65536) }

    fun failure(socketAvailable: Boolean): List<String> {
        val details = linkedMapOf<String, String>()
        val frames = linkedSetOf<String>()
        var firstFatal: String? = null
        var fatalCause: String? = null
        var firstError: String? = null
        var firstAbort: String? = null
        var firstLinker: String? = null
        var firstZygote: String? = null
        var firstStderr: String? = null
        var heapFailure: String? = null
        val eager = zygote && preload != null
        var firstCause: String? = null
        var lastCause: String? = null
        val javaFrames = linkedSetOf<String>()
        fun collect(source: String, value: String) {
            // A Java exception can follow hundreds of warnings on stderr.
            // The input is still capped at 64 KiB, and output at ten lines.
            val limit = if (eager && source == "stderr") 1024 else 128
            var inTrace = false
            var inCauseChain = false
            for (raw in value.lineSequence().take(limit)) {
                val line = raw.trim().take(4096)
                if (line.isBlank() || "OD16_" in line || "OD20_" in line || "OD22_" in line ||
                    "OD23_" in line || "OD24_" in line || "OD28_" in line || "OD29_" in line ||
                    "OD30_" in line || "OD31_" in line || "OD32_" in line || "OD33_" in line ||
                    "OD34_" in line || "OD35_" in line || "OD37_" in line || "OD38_" in line ||
                    "OD39_" in line || "OD40_" in line) continue
                if (eager) {
                    if (line.startsWith("Exception in thread \"main\" java.lang.OutOfMemoryError:")) {
                        // This is a new uncaught error. A caught font I/O
                        // exception earlier in the run is not its cause.
                        firstCause = null
                        lastCause = null
                        javaFrames.clear()
                        inTrace = true
                        inCauseChain = false
                        val bytes = growthLimit.find(line)?.groupValues?.get(1)?.toLongOrNull()
                        val mib = 1048576L
                        val limitText = if (bytes != null && bytes in mib..4096 * mib && bytes % mib == 0L)
                            " · ART growth limit ${bytes / mib} MiB" else ""
                        heapFailure = "Zygote · uncaught java.lang.OutOfMemoryError" + limitText
                        continue
                    } else if (line.startsWith("Caused by: ")) {
                        val cause = sanitize(line)
                        // Do not pair a recovered startup exception from a
                        // different packet with the final initializer failure.
                        if (!inCauseChain) firstCause = cause
                        inCauseChain = true
                        if (cause != lastCause) javaFrames.clear()
                        lastCause = cause
                        inTrace = true
                        if (!critical.containsMatchIn(line) && !linkerFailure.containsMatchIn(line)) continue
                    } else if ("ExceptionInInitializerError" in line) {
                        inTrace = lastCause == null
                        inCauseChain = false
                    } else if (inTrace && line.startsWith("at ")) {
                        if (javaFrames.size < 3)
                            javaFrame.find(line)?.groupValues?.get(1)?.let { javaFrames += sanitize(it) }
                        continue
                    } else if (!line.startsWith("... ")) {
                        inTrace = false
                        inCauseChain = false
                    }
                }
                if (frameLine.containsMatchIn(line)) {
                    // An incidental JNI_CreateJavaVM in a backtrace is not
                    // evidence of a JNI violation. Keep only ART call names.
                    if (frames.size < 5) frame.find(line)?.groupValues?.get(1)?.let { frames += it }
                    continue
                }
                val linker = linkerFailure.containsMatchIn(line)
                val startup = zygote && zygoteFailure.containsMatchIn(line)
                val abort = critical.containsMatchIn(line) || linker || startup
                if (!abort && dumpLine.containsMatchIn(line)) continue
                val body = line.substringAfter("] ").trimStart()
                // Free-form thread dumps and unrelated log text stay private.
                if (!abort && ART_CONFIG !in line && !failureText.containsMatchIn(line) &&
                    !(source == "F" && sourceLocation.containsMatchIn(line) && body.length >= 3)) continue
                val safe = sanitize(line)
                if (safe.isBlank() || safe in details) continue
                val item = "$source · $safe"
                if (abort && source == "F" && fatalCause == null) fatalCause = item
                if (abort && firstAbort == null) firstAbort = item
                if (linker && firstLinker == null) firstLinker = item
                if (startup && firstZygote == null) firstZygote = item
                when (source) {
                    "F" -> if (firstFatal == null) firstFatal = item
                    "E" -> if (firstError == null) firstError = item
                    "stderr" -> if (firstStderr == null) firstStderr = item
                }
                if (details.size < 48) details[safe] = item
            }
        }
        for ((priority, data) in records) {
            val source = when (priority) { 7 -> "F"; 6 -> "E"; else -> "W" }
            collect(source, String(data, Charsets.UTF_8).substringBefore('\u0000'))
        }
        collect("stderr", errorOutput)
        val socket = when {
            !socketAvailable -> "socket unavailable"
            clipped -> "$packets warning/error packets · sample capped"
            else -> "$packets warning/error packets"
        }
        // Reserve the innermost cause even when earlier setup errors filled
        // the sample. The same exception often arrives on both channels.
        val causes = listOfNotNull(firstCause, lastCause).distinct().map { details[it] ?: "Java · $it" }
        val javaSample = if (javaFrames.isEmpty()) null else
            "Java stack sample · " + javaFrames.joinToString(" → ").take(330)
        val selected = linkedSetOf<String>()
        selected += listOfNotNull(heapFailure, fatalCause, firstAbort, firstZygote, firstLinker)
        selected += causes
        selected += listOfNotNull(javaSample, firstFatal, firstError, firstStderr)
        selected += details.values.filterNot { it.startsWith("W · ") }.take(6)
        selected += details.values.filter { it.startsWith("W · ") }.takeLast(2)
        return buildList {
            add("Guest diagnostics · $socket")
            val repeated = fdMisses + pathFallbacks > 0
            if (selected.isEmpty() && !repeated) add("No specific guest error captured")
            addAll(selected.take(if (repeated) 9 else 10))
            if (repeated) add("Linker · /proc/self/fd missing ×$fdMisses · used supplied path ×$pathFallbacks")
            if (frames.isNotEmpty()) add("ART stack sample · " + frames.joinToString(" → "))
        }
    }

    private companion object {
        val growthLimit = Regex("""\bgrowth limit ([0-9]{1,10})(?:[;, ]|$)""")
        val announcement = "Zygote\u0000Accepting command socket connections\u0000".toByteArray()
        val zygoteFailure = Regex("""(?i)zygote died|failed to (?:unshare|mount|setpgid|drop root|restore root)|error (?:creating|changing) (?:dalvik|cache)|socket unset|error building socket|unable to fetch (?:zygote|usap)|zygote settaskprofiles|unable to determine abi|(?:error|failure) preloading|error reading /system/etc/preloaded-classes""")
        val fdMissing = Regex("""readlink\("/proc/self/fd/(\d{1,7})"\) failed: No such file or directory \[fd=\1\]""")
        val pathFallback = Regex("""warning: unable to get realpath for the library "/(?:apex|system|system_ext)/[A-Za-z0-9_+.@/-]+"\. Will use given path\.""")
        val linkerFailure = Regex("""(?i)error finding ns |dlopen failed|cannot locate symbol|LoadNativeLibrary failed|not accessible for the namespace""")
        val critical = Regex("""(?i)abort message|check failed|assertion .{0,128}failed|JNI DETECTED ERROR|UnsatisfiedLinkError|NoClassDefFoundError|ExceptionInInitializerError|failed to find required symbol|fatal error|FATAL EXCEPTION""")
        val failureText = Regex("""(?i)Waited for servicemanager\.ready|Unknown class service_manager|no match for |avc: |SELinux: |failed|failure|exception|cannot |can't |could not |unable to |denied|not found|missing |invalid |unexpected |unknown option|unrecognized |not permitted|no such file|out of memory|no space|not accessible|not supported|not initialized|not available|error:|sigabrt|fatal signal|pending throwable|caused by:|aborting due to|JNI_ERR|in call to |no such method|no such field|no implementation found""")
        val sourceLocation = Regex("""\b[\w.-]{1,96}\.(?:cc|cpp|c|h|java):\d{1,7}\]""")
        val frameLine = Regex("""(?i)(?:native:\s*)?#\d{1,3}\s+(?:pc\b|0x)|\bnative:\s+(?:/|0x)""")
        val frame = Regex("""\b(art::(?:[A-Za-z0-9_]{1,48}::){1,3}[A-Za-z0-9_]{1,64})\(""")
        val javaFrame = Regex("""^at ((?:android|com\.android|com\.vivo|vivo|java|libcore|org\.xmlpull)\.[A-Za-z0-9_$.]{1,100}\.(?:[A-Za-z0-9_$-]{1,80}|<clinit>|<init>))\(""")
        val dumpLine = Regex("""(?i)Runtime aborting|Dumping all threads|DALVIK THREADS|Aborting thread|^\s*(?:[^ ]+:\d+\]\s*)?(?:\||at |held mutexes|kernel:|sysTid=|stack=|native:|backtrace:)|\b(?:sysTid|tid|sCount)=\d+""")
        val privateData = Regex("""(?i)(?:\b[a-z][a-z0-9+.-]{0,18}://|/(?:data/(?!local/tmp/origin-probe\.dex\b|dalvik-cache/|misc/apexdata/com\.android\.art/)|sdcard/|mnt/|storage/|home/|private/|proc/(?:\d+/)?(?:cmdline|environ))|\b(?:password|passwd|cookie|token|access_token|authorization|bearer|api[_-]?key|secret|serial)\b|[\w.-]+\.(?:zip|vrom)\b).*""")
        val ids = Regex("""(?i)\b(?:0x[0-9a-f]+|[0-9a-f]{8,}|[a-z0-9_-]{40,})\b|(?:[0-9a-f]{0,4}:){3,}[0-9a-f:]*""")
        val spaces = Regex("""\s+""")
        val securityContext = Regex("""\bu:[a-zA-Z_][\w.-]*:[^\s]+""")

        fun sanitize(value: String): String {
            val printable = value.map { if (it in ' '..'~') it else ' ' }.joinToString("")
            val masked = privateData.replace(securityContext.replace(printable, "[context]"), "[private]")
            val line = ids.replace(redact(masked), "[id]").replace(spaces, " ").trim()
            return if (line.length <= 340) line else line.take(252) + " … " + line.takeLast(80)
        }
    }
}
