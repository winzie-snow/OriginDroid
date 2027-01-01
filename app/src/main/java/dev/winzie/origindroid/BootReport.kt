// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.io.RandomAccessFile
import java.time.Instant

private val privatePath = Regex("""/data/(?:user/\d+|data|app)/[^\s]+|/storage/[^\s]+""")
private val uuid = Regex("""(?i)\b[\da-f]{8}(?:-[\da-f]{4}){3}-[\da-f]{12}\b""")
private val email = Regex("""(?<![\w.+-])[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}""")
private val ip = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
private val secret = Regex("""(?i)\b(password|access_token|authorization|cookie|bearer)\b.*""")
private val reason = Regex("""(?i)abort message|check failed|JNI DETECTED|assertion .*failed|cannot link executable|fatal exception|failed to create .*vm|could not create .*vm|runtime aborting""")
private val interesting = Regex("""(?i)zygote|app_process|SIGABRT|fatal signal|tombston|libart\.so|libandroid_runtime|AndroidRuntime|system_server|servicemanager|systemserver|surfaceflinger|boot_completed|bootanim|dex2oat|linker|#0[0-8] pc""")
private val zygoteAbort = Regex("""(?i)(?:service 'zygote(?:64)?'.*received signal 6\b|fatal signal 6\b.*zygote|zygote.*SIGABRT)""")
// The private engine file uses hex for untrusted byte strings. Never append
// arbitrary fields from that file to a report, even if the prefix is valid.
private val fdEvent = Regex("""^origin-fd pid=\d{1,10} action=(?:scan|stale|fstat|fstatat) fd=\d{1,10} errno=\d{1,10} getfd=-?\d{1,10} result=-?\d{1,20}(?= |$)""")
private val traceMarker = Regex("""origin-trace pid=\d{1,10} action=unavailable path=/sys/kernel/(?:debug/)?tracing/trace_marker result=-2""")
private val serverEvent = Regex("""\b(?:Zygote\s*:\s*System server process \d+ has (?:been created|died\. Restarting Zygote!)|SystemServer\s*:\s*Entered the Android system server!)""")
private val fdNumber = Regex("""-?\d{1,20}""")
private val fdNumbers = setOf("from", "extra", "missed", "match", "link_rc", "info_rc", "read_error",
    "limited", "opened_rc", "request_rc", "atflags", "atpath_rc")
private val fdSources = setOf("unknown", "inherited", "openat", "memfd_create", "socket", "accept",
    "accept4", "eventfd2", "epoll_create1", "timerfd_create", "inotify_init1", "dup", "dup3",
    "fcntl_dup", "socketpair", "pipe2", "scm_rights", "binder_rights")
private val fdPaths = setOf("requestHex", "routeHex", "openedHex", "linkHex", "guestHex", "socketHex",
    "socketGuestHex", "atpathHex")
private val fdInfo = Regex("""(pos|flags|mnt_id|ino|eventfd-count|eventfd-id|eventfd-semaphore|clockid|ticks|settime flags|sigmask|Pid|NSpid|size|count|seals|tfd):\s*(-?(?:0x)?[0-9a-fA-F]{1,24})(?:\s.*)?""")
private val appRoot = Regex("""^/data/(?:user(?:_de)?/\d+|data)/dev\.winzie\.origindroid\.runtime(?=/|$)""")
private val userData = Regex("""/(?:storage|sdcard|mnt/(?:user|media_rw|runtime)|data/(?:media|data|user(?:_de)?|app|misc_ce|misc_de|system_ce|system_de)|home)(?=/|$).*""")
private val token = Regex("""(?i)\b(?:[a-f0-9]{24,}|[a-z0-9_-]{40,})\b""")

private fun decodeField(value: String): String? {
    if (value.length !in 2..8192 || value.length % 2 != 0) return null
    val data = ByteArray(value.length / 2)
    for (i in data.indices) {
        val hi = value[2 * i].digitToIntOrNull(16) ?: return null
        val lo = value[2 * i + 1].digitToIntOrNull(16) ?: return null
        data[i] = (hi * 16 + lo).toByte()
    }
    return String(data, Charsets.UTF_8)
}

private fun diagnosticPath(value: String): String {
    // Keep the runtime's rootfs prefix and the guest system path. Never
    // include a personal filename, another app's data or URI parameters.
    var s = value.substringBefore('?').substringBefore('#')
        .map { if (it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() ||
                it == '\u2028' || it == '\u2029') '_' else it }.joinToString("")
    val prefix = appRoot.find(s)?.value.orEmpty()
    s = prefix.replace(Regex("""/\d+/"""), "/[user]/") +
        userData.replace(s.drop(prefix.length)) { "/[private]" }
    for (pattern in listOf(uuid, email, ip, secret, token)) s = pattern.replace(s, "[redacted]")
    return s.replace('"', '\'')
}

internal fun descriptorEvent(line: String): String? {
    if (traceMarker.matches(line)) return line
    val prefix = fdEvent.find(line)?.value ?: return null
    return buildString {
        append(prefix)
        for (part in line.drop(prefix.length).split(' ', limit = 48)) {
            val key = part.substringBefore('=')
            val value = part.substringAfter('=', "")
            when (key) {
                in fdNumbers -> if (fdNumber.matches(value)) append(" $key=$value")
                "source", "creator" -> if (value in fdSources) append(" $key=$value")
                in fdPaths -> decodeField(value)?.let {
                    append(" ${key.removeSuffix("Hex")}=\"${diagnosticPath(it)}\"")
                }
                "infoHex" -> decodeField(value)?.let { raw ->
                    val entries = raw.lineSequence().mapNotNull { field ->
                        val m = fdInfo.matchEntire(field.trim()) ?: return@mapNotNull null
                        "${m.groupValues[1]}=${m.groupValues[2]}"
                    }.take(48).joinToString(" ")
                    append(" fdinfo=[$entries]")
                }
            }
        }
    }
}

private val systemServerFd = Regex("""\(system_server\) Unable to stat (\d+)\b""")

internal fun redact(line: String): String {
    var s = line.take(900).filter { it >= ' ' && it != '\u007f' }
    for (pattern in listOf(privatePath, uuid, email, ip, secret)) s = pattern.replace(s, "[redacted]")
    return s
}

/** Preserve early aborts even if the last 40 lines are all service restarts. */
class BootReport(private val guest: File, private val reports: File, private val host: String) {
    private val started = System.currentTimeMillis()
    private val root = File(guest, "rootless")
    private val events = ArrayDeque<String>()
    private val causes = linkedSetOf<String>()
    private val firstCrash = linkedSetOf<String>()
    private val crashReasons = linkedSetOf<String>()
    private val deniedDescriptors = linkedSetOf<String>()
    private val serverEvents = linkedSetOf<String>()
    private val descriptorErrors = linkedSetOf<String>()
    private var failedDescriptor: String? = null
    var sawAbort = false
        private set

    fun event(s: String) {
        if (events.size >= 36) events.removeFirst()
        events.addLast("${Instant.now()}   ${redact(s)}")
    }

    private fun sample(name: String, head: Boolean = false, lineLimit: Int = 900): List<String> = runCatching {
        val file = File(root, name)
        if (!file.isFile || file.canonicalPath != file.absolutePath || file.lastModified() < started - 1000)
            return emptyList()
        RandomAccessFile(file, "r").use { stream ->
            val length = stream.length()
            val buffer = ByteArray(minOf(length, if (head) 16384L else 98304L).toInt())
            if (!head) stream.seek(length - buffer.size)
            stream.readFully(buffer)
            String(buffer, Charsets.UTF_8).replace('\u0000', '\n').lineSequence()
                .filter { it.isNotBlank() }.map { it.take(lineLimit) }.toList()
        }
    }.getOrElse { emptyList() }

    fun snapshot(): String {
        val sections = linkedMapOf<String, List<String>>()
        fun capture(source: String, lines: List<String>, full: Boolean = false, crash: Boolean = false) {
            if (lines.isEmpty()) return
            val hits = ArrayDeque<String>()
            for ((index, line) in lines.withIndex()) {
                if (serverEvents.size < 8 && source.startsWith("Guest logcat") &&
                    serverEvent.containsMatchIn(line)) serverEvents += redact(line)
                val abort = zygoteAbort.containsMatchIn(line)
                if (abort) sawAbort = true
                if (failedDescriptor == null && line.contains("Unable to stat")) {
                    failedDescriptor = systemServerFd.find(line)?.groupValues?.get(1)
                }
                val failure = reason.containsMatchIn(line)
                if (failure && (crash || line.contains("zygote", true) || line.contains("Abort message:", true))
                    && crashReasons.size < 16) crashReasons += redact(line)
                if (failure && causes.size < 12) causes += redact(line)
                if ((abort || failure) && firstCrash.isEmpty()) {
                    firstCrash += "--- $source"
                    lines.subList(maxOf(0, index - 12), minOf(lines.size, index + 7))
                        .mapTo(firstCrash, ::redact)
                }
                if (full || abort || failure || interesting.containsMatchIn(line)) {
                    hits.addLast(line)
                    if (hits.size > 42) hits.removeFirst()
                }
            }
            if (hits.isNotEmpty()) sections[source] = hits.map(::redact)
        }
        val fdRows = sample("run/origin-fd.log", lineLimit = 32768).mapNotNull(::descriptorEvent)
        for (row in fdRows) {
            if (" errno=13 " in row && " source=" in row) {
                if (deniedDescriptors.size < 4) deniedDescriptors += row
            } else if ("action=scan " !in row && descriptorErrors.size < 16) descriptorErrors += row
        }
        capture("Guest crash buffer", sample("logs/crash.log"), crash = true)
        capture("Guest logcat", sample("run/origin.log.1").takeLast(100) + sample("run/origin.log"))
        capture("Guest logcat snapshot", sample("logs/snapshot.log"))
        capture("Guest init messages", sample("rootfs/dev/kmsg"))
        for (name in listOf("prepare", "init", "binderd", "vine_wl", "vine_pulse")) {
            capture("$name.log", sample("logs/$name.log").takeLast(24), true)
        }
        val tombs = File(root, "data/tombstones")
        if (tombs.canonicalPath == tombs.absolutePath) {
            tombs.listFiles().orEmpty().filter { it.name.matches(Regex("tombstone_[0-9]{2,3}")) }
                .sortedByDescending { it.lastModified() }.take(5).forEach { file ->
                    val lines = sample("data/tombstones/${file.name}", true)
                    if (lines.any { (it.startsWith("Cmdline:") || it.startsWith("pid:")) &&
                            ("zygote" in it || "app_process" in it) }) {
                        if (lines.any { it.startsWith("signal 6 ") } &&
                            lines.any { it.startsWith("Cmdline: zygote") }) sawAbort = true
                        capture("Guest crash ${file.name}", lines.filter { line ->
                            line.startsWith("signal ") || line.startsWith("Cmdline:") ||
                                line.startsWith("Abort message:") || line.startsWith("pid:") ||
                                line.trimStart().startsWith("#0")
                        }, full = true, crash = true)
                    }
                }
        }
        val text = buildString {
            appendLine("OriginDroid 0.32 · Wayondroid 99f64b1 · ARM64 · rootless")
            appendLine("Host $host · Guest Android 13 · 576 × 1280 at 60 Hz")
            appendLine("Session ${Instant.ofEpochMilli(started)}")
            if (sawAbort) appendLine("Zygote received SIGABRT")
            failedDescriptor?.let { appendLine("Zygote could not inspect fd $it before forking system_server.") }
            if (serverEvents.isNotEmpty()) {
                appendLine("\n--- Guest system_server messages")
                serverEvents.forEach { appendLine(it) }
            }
            if (deniedDescriptors.isNotEmpty() || descriptorErrors.isNotEmpty() || fdRows.isNotEmpty()) {
                appendLine("\n--- Guest file descriptor checks")
                (deniedDescriptors + descriptorErrors + fdRows.takeLast(12)).forEach { appendLine(it) }
            } else if (failedDescriptor != null) appendLine("No guest descriptor trace was recorded.")
            if (crashReasons.isEmpty() && causes.isEmpty()) appendLine("No explicit abort reason captured so far.")
            else {
                appendLine("\n--- Possible crash reasons")
                (crashReasons + causes).forEach { appendLine(it) }
            }
            appendLine("\n--- Session events")
            events.forEach { appendLine(it) }
            if (firstCrash.isNotEmpty()) {
                appendLine("\n--- First failure context")
                firstCrash.forEach { appendLine(it) }
            }
            for ((title, lines) in sections) {
                appendLine("\n--- $title")
                lines.forEach { appendLine(it) }
            }
        }.take(160_000)
        check(reports.mkdirs() || reports.isDirectory)
        val temp = File(reports, "pending.tmp")
        temp.writeText(text)
        check(temp.renameTo(File(reports, "OriginDroid-boot.txt")))
        return text
    }
}
