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
private val fdEvent = Regex("""origin-fd pid=\d+ action=(?:scan|stale|fstat|fstatat) fd=\d+ errno=\d+ getfd=-?\d+ result=-?\d+""")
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
    private val descriptorErrors = linkedSetOf<String>()
    private var failedDescriptor: String? = null
    var sawAbort = false
        private set

    fun event(s: String) {
        if (events.size >= 36) events.removeFirst()
        events.addLast("${Instant.now()}   ${redact(s)}")
    }

    private fun sample(name: String, head: Boolean = false): List<String> = runCatching {
        val file = File(root, name)
        if (!file.isFile || file.canonicalPath != file.absolutePath || file.lastModified() < started - 1000)
            return emptyList()
        RandomAccessFile(file, "r").use { stream ->
            val length = stream.length()
            val buffer = ByteArray(minOf(length, if (head) 16384L else 98304L).toInt())
            if (!head) stream.seek(length - buffer.size)
            stream.readFully(buffer)
            String(buffer, Charsets.UTF_8).replace('\u0000', '\n').lineSequence()
                .filter { it.isNotBlank() }.map { it.take(900) }.toList()
        }
    }.getOrElse { emptyList() }

    fun snapshot(): String {
        val sections = linkedMapOf<String, List<String>>()
        fun capture(source: String, lines: List<String>, full: Boolean = false, crash: Boolean = false) {
            if (lines.isEmpty()) return
            val hits = ArrayDeque<String>()
            for ((index, line) in lines.withIndex()) {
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
        val fdRows = sample("run/origin-fd.log").filter { fdEvent.matches(it) }
        for (row in fdRows) {
            if ("action=scan " !in row && descriptorErrors.size < 16) descriptorErrors += row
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
            appendLine("OriginDroid 0.3 · Wayondroid 99f64b1 · ARM64 · rootless")
            appendLine("Host $host · Guest Android 13 · 576 × 1280 at 60 Hz")
            appendLine("Session ${Instant.ofEpochMilli(started)}")
            if (sawAbort) appendLine("Zygote received SIGABRT")
            failedDescriptor?.let { appendLine("Zygote could not inspect fd $it before forking system_server.") }
            if (descriptorErrors.isNotEmpty() || fdRows.isNotEmpty()) {
                appendLine("\n--- Guest file descriptor checks")
                (descriptorErrors + fdRows.takeLast(12)).forEach { appendLine(it) }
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
