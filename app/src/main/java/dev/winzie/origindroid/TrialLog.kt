// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.IOException

/** Optional private sink for liblog in this temporary guest only. Never
 * connect to the phone's logd or retain arbitrary log text in a report. */
internal class TrialLog private constructor(private val socket: LocalSocket) : Closeable {
    private val buffer = ByteArray(5120)
    private var fatal = false
    var hint: String? = null
        private set

    fun reset() {
        hint = null
        fatal = false
    }

    fun drain() {
        // Bounded, nonblocking, on the existing I/O worker. Only text-buffer
        // error/fatal diagnostics are interesting, never evidence of success.
        repeat(64) {
            val count = try {
                Os.read(socket.fileDescriptor, buffer, 0, buffer.size)
            } catch (_: ErrnoException) { return }
              catch (_: IOException) { return }
            if (count <= 12) return
            val severity = buffer[11].toInt()
            if (buffer[0].toInt() !in setOf(0, 3, 4) || severity !in 6..7 || fatal) return@repeat
            val message = String(buffer, 12, count - 12, Charsets.UTF_8)
            val selected = classify(message) ?: return@repeat
            hint = selected
            fatal = severity == 7
        }
    }

    override fun close() {
        try { socket.close() } catch (_: IOException) {}
    }

    companion object {
        fun open(root: File): TrialLog? {
            val path = File(root, "dev/socket/logdw").absolutePath
            if (path.toByteArray().size > 107) return null
            val socket = LocalSocket(LocalSocket.SOCKET_DGRAM)
            return try {
                socket.bind(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
                val fd = socket.fileDescriptor
                val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
                Os.fcntlInt(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
                TrialLog(socket)
            } catch (_: Exception) {
                try { socket.close() } catch (_: IOException) {}
                null
            }
        }

        internal fun classify(line: String): String? {
            val detail = when {
                "cannot locate symbol" in line -> "unresolved symbol"
                "public.libraries.txt" in line -> "public library configuration"
                "preload" in line -> "library preloading"
                "dlopen" in line || "LoadNativeLibrary" in line -> "native library loading"
                "icu" in line.lowercase() -> "ICU initialization"
                "pthread_create" in line -> "thread creation"
                "/proc/" in line -> "process information"
                "boot class path" in line.lowercase() || "bootclasspath" in line.lowercase() -> "boot class path"
                "mmap" in line || "MemMap" in line -> "memory mapping"
                "Permission denied" in line -> "permission denied"
                "JNI" in line -> "JNI setup"
                "Check failed" in line -> "runtime assertion"
                else -> return null
            }
            // Only known platform names. Drop paths, tags, messages and addresses.
            val name = listOf("libart.so", "libartpalette-system.so", "libnativehelper.so",
                "libicu_jni.so", "libjavacore.so", "libopenjdk.so", "libnativeloader.so",
                "libicuuc.so", "libicui18n.so", "libc.so").firstOrNull { it in line }
            return if (name == null) detail else "$detail · $name"
        }
    }
}
