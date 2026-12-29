// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import android.app.Application
import android.net.Uri
import android.os.Build
import android.os.Process
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.TimeUnit

enum class Stage { EMPTY, IMPORTING, READY, PREPARING, STARTING, MARKER, STOPPING, FAILED }

data class GuestState(
    val stage: Stage = Stage.EMPTY,
    val detail: String = "",
    val report: String = "",
    val aborted: Boolean = false,
    val frames: Boolean = false,
    val logError: Boolean = false
) {
    val active get() = stage in setOf(Stage.PREPARING, Stage.STARTING, Stage.MARKER, Stage.STOPPING)
    val canStart get() = stage == Stage.READY || stage == Stage.FAILED
}

class GuestModel(private val app: Application) : AndroidViewModel(app) {
    private val store = Vrom(app.filesDir.canonicalFile)
    private val reports = File(app.filesDir, "reports")
    val reportFile = File(reports, "OriginDroid-boot.txt")
    val exports = File(app.cacheDir, "shared-logs")
    val framebuffer = File(store.guest, "shared/vinefb")
    val state = MutableStateFlow(GuestState(if (store.ready()) Stage.READY else Stage.EMPTY))
    private var session: Channel<String>? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
            exports.listFiles().orEmpty().filter { it.lastModified() < cutoff }.forEach { it.delete() }
            val log = runCatching { if (reportFile.length() in 1..700000L) reportFile.readText() else "" }
                .getOrDefault("")
            state.update { if (it.active || it.report.isNotEmpty()) it else it.copy(report = log) }
        }
    }

    fun install(uri: Uri) {
        if (state.value.stage != Stage.EMPTY) return
        state.update { it.copy(stage = Stage.IMPORTING, detail = "Opening file…") }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                requireNotNull(app.contentResolver.openInputStream(uri)).use { source ->
                    store.install(source) { progress ->
                        ensureActive()
                        state.update { it.copy(detail = progress) }
                    }
                }
                state.update { it.copy(stage = Stage.READY, detail = "Images verified") }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                val message = if (error is IllegalArgumentException) error.message else null
                state.update { it.copy(stage = Stage.EMPTY, detail = message ?: "Import failed. Check the .vrom and available space.") }
            }
        }
    }

    fun sendTouch(line: String) { session?.trySend(line) }
    fun drewFrame() { state.update { if (it.active) it.copy(frames = true) else it } }

    fun start() {
        if (!state.value.canStart || session != null) return
        val commands = Channel<String>(128)
        session = commands
        state.value = GuestState(Stage.PREPARING, "Preparing the guest filesystem…")
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { runGuest(commands) }
            } finally {
                commands.close()
                session = null
            }
        }
    }

    fun stop() {
        if (!state.value.active) return
        state.update { it.copy(stage = Stage.STOPPING, detail = "Stopping guest…") }
        session?.close()
    }

    private fun phase(stage: Stage, message: String) {
        state.update { if (it.stage == Stage.STOPPING) it else it.copy(stage = stage, detail = message) }
    }

    private fun save(log: BootReport) {
        runCatching { log.snapshot() }
            .onSuccess { text -> state.update { it.copy(report = text, aborted = log.sawAbort, logError = false) } }
            .onFailure { state.update { it.copy(logError = true) } }
    }

    private suspend fun runGuest(commands: Channel<String>) {
        val log = BootReport(store.guest, reports, "API ${Build.VERSION.SDK_INT} / ${Build.SOC_MODEL}")
        var child: java.lang.Process? = null
        var failure: String? = null
        var stopping = false
        try {
            check(Process.myUid() % 100000 >= 10000 && Process.is64Bit() &&
                Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a")) { "Requires an ARM64 app process." }
            check(store.ready()) { "Guest images missing or unsupported." }
            val lib = app.applicationInfo.nativeLibraryDir
            val engine = File(lib, "liborigin_engine.so")
            check(engine.canExecute()) { "The native engine is missing or not executable." }
            log.event("Start requested")
            save(log)
            val proc = ProcessBuilder(engine.path, store.guest.path, lib)
                .directory(store.guest).redirectErrorStream(true).start()
            child = proc
            coroutineScope {
                // Keep reading output while a separate writer handles taps or a graceful stop.
                val writer = launch(Dispatchers.IO) {
                    try {
                        proc.outputStream.bufferedWriter().use { pipe ->
                            for (line in commands) {
                                pipe.write(line)
                                pipe.newLine()
                                pipe.flush()
                            }
                            pipe.write("stop\n")
                            pipe.flush()
                        }
                    } catch (_: java.io.IOException) { /* The child closed its pipe. */ }
                }
                val incoming = Channel<String>(64)
                val reader = launch(Dispatchers.IO) {
                    try {
                        proc.inputStream.bufferedReader().use { lines ->
                            while (isActive) incoming.send(lines.readLine() ?: break)
                        }
                    } catch (_: java.io.IOException) {
                        // A dead engine can close the read side before sending a final status.
                    } finally { incoming.close() }
                }
                try {
                    var nextSave = 0L
                    var deadline = 0L
                    var requestedCrash = false
                    var reportedFrames = false
                    while (true) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (state.value.stage == Stage.STOPPING && deadline == 0L) deadline = now + 30000
                        if (deadline != 0L && now >= deadline) {
                            failure = "The engine did not finish stopping."
                            proc.destroy()
                            break
                        }
                        if (now >= nextSave) {
                            if (!reportedFrames && state.value.frames) {
                                reportedFrames = true
                                log.event("Display bridge drew a guest frame")
                            }
                            save(log)
                            if (!requestedCrash && log.sawAbort && state.value.stage in
                                listOf(Stage.STARTING, Stage.MARKER)) {
                                requestedCrash = commands.trySend("crash").isSuccess
                            }
                            nextSave = now + 2500
                        }
                        val result = withTimeoutOrNull(350) { incoming.receiveCatching() } ?: continue
                        val line = result.getOrNull() ?: break
                        log.event(line)
                        when {
                            line == "init" -> phase(Stage.STARTING, "Guest init started")
                            line == "marker" -> phase(Stage.MARKER, "Android signaled startup completion. Check the launcher and touch.")
                            line == "stopped" -> stopping = true
                            line.startsWith("error ") -> failure = redact(line.removePrefix("error "))
                        }
                    }
                } finally {
                    commands.close()
                    writer.cancel()
                    reader.cancel()
                    if (proc.isAlive && !proc.waitFor(2, TimeUnit.SECONDS)) proc.destroy()
                }
            }
            if (!stopping && failure == null) failure = "The engine exited unexpectedly."
        } catch (cancel: CancellationException) {
            log.event("App closed")
            throw cancel
        } catch (error: Exception) {
            failure = redact(error.message ?: "Could not start the engine.")
        } finally {
            child?.outputStream?.let { runCatching { it.close() } }
            log.event(failure ?: "Session ended")
            save(log)
            state.update { it.copy(stage = if (failure == null) Stage.READY else Stage.FAILED,
                detail = failure ?: "Stopped") }
        }
    }

    override fun onCleared() {
        session?.close()
        super.onCleared()
    }
}
