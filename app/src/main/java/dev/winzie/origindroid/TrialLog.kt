// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.File
import java.io.IOException

/** Only the test child's private log socket. Never open the phone's logd. */
internal class TrialLog private constructor(private val socket: LocalSocket, private val path: File) : Closeable {
    private val buffer = ByteArray(5120)
    private val poll = arrayOf(StructPollfd().apply {
        fd = socket.fileDescriptor
        events = OsConstants.POLLIN.toShort()
    })
    private var available = true

    // Wake on incoming packets rather than sleeping through an abort dump.
    // If polling is unavailable the caller will still check the child normally.
    fun receive(diagnostics: ArtDiagnostics): Boolean {
        if (!available) return false
        try {
            if (Os.poll(poll, 15) > 0) {
                if (poll[0].revents.toInt() and OsConstants.POLLIN == 0) {
                    available = false
                    return false
                }
                drain(diagnostics)
            }
        } catch (error: ErrnoException) {
            if (error.errno != OsConstants.EINTR) available = false
        }
        return available
    }

    fun drain(diagnostics: ArtDiagnostics) {
        repeat(128) {
            val count = try {
                Os.read(socket.fileDescriptor, buffer, 0, buffer.size)
            } catch (_: ErrnoException) { return }
              catch (_: IOException) { return }
            if (count <= 0) return
            diagnostics.packet(buffer, count)
        }
    }

    override fun close() {
        try { socket.close() } catch (_: IOException) {}
        path.delete()
    }

    companion object {
        fun open(root: File): TrialLog? {
            val path = File(root, "dev/socket/logdw")
            if (path.absolutePath.toByteArray().size > 107) return null
            val socket = LocalSocket(LocalSocket.SOCKET_DGRAM)
            return try {
                socket.bind(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                val fd = socket.fileDescriptor
                val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
                Os.fcntlInt(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
                TrialLog(socket, path)
            } catch (_: Exception) {
                try { socket.close() } catch (_: IOException) {}
                null
            }
        }
    }
}
