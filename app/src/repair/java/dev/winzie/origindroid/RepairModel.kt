// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel

internal data class RepairState(
    val message: String = "Select your original X100 China ZIP. The first check is offline.",
    val ready: Boolean = false, val busy: Boolean = false, val finishing: Boolean = false,
    val complete: Boolean = false
)

class RepairModel(private val app: Application) : AndroidViewModel(app) {
    private val resolver = app.contentResolver
    private var selected: Uri? = null
    private var job: Job? = null
    internal val state = MutableStateFlow(RepairState())

    private fun <T> readOnly(uri: Uri, block: (FileChannel) -> T): T {
        val fd = resolver.openFileDescriptor(uri, "r") ?: throw IOException()
        return ParcelFileDescriptor.AutoCloseInputStream(fd).use { block(it.channel) }
    }

    fun choose(uri: Uri) {
        if (state.value.busy) return
        selected = uri
        run(uri, false)
    }

    fun start() {
        if (!state.value.ready || state.value.busy) return
        selected?.let { run(it, true) }
    }

    fun cancel() {
        if (!state.value.finishing) job?.cancel()
    }

    private fun run(uri: Uri, repair: Boolean) {
        state.value = RepairState("Checking the local vendor operation…", busy = true)
        job = viewModelScope.launch(Dispatchers.IO) {
            val progress: (String) -> Unit = { message ->
                ensureActive()
                if (message != state.value.message) state.value = RepairState(message, busy = true)
            }
            var stage = "reading the local ZIP"
            try {
                readOnly(uri) { source ->
                    // Revalidate on the actual descriptor used for copying. A
                    // provider can change its file after the initial preview.
                    val plan = VivoRepair.inspect(source)
                    ensureActive()
                    if (!repair) {
                        state.value = RepairState("X100 · Android 15\nThe vendor chunk at block 196608 differs from the manifest. Ready for repair.", ready = true)
                        return@readOnly
                    }
                    val storage = StatFs(Environment.getExternalStorageDirectory().absolutePath)
                    if (storage.availableBytes < plan.span.total + 256 * VivoRepair.MIB)
                        throw RepairFailure("Free up at least 9 GiB on internal storage and choose the ZIP again.")
                    val patch = File.createTempFile("x100-", ".part", app.cacheDir)
                    try {
                        stage = "downloading the range from Vivo"
                        VivoRepair.download(plan, patch, progress)
                        progress("Replacement SHA-256 matches. Preparing a new ZIP…")
                        stage = "saving the new ZIP"
                        val name = savePending(uri, source, patch, plan, progress) {
                            stage = "checking the saved ZIP"
                        }
                        state.value = RepairState("ZIP SHA-256 matches the reference.\nVerified 5 of 5 Android images.\n\nDownloads/OriginDroid/$name", complete = true)
                    } finally {
                        patch.delete()
                    }
                }
            } catch (e: CancellationException) {
                if (!state.value.complete) state.value = RepairState("Cancelled. Your original ZIP is unchanged.")
            } catch (e: RepairFailure) {
                state.value = RepairState(e.detail)
            } catch (_: LinkageError) {
                state.value = RepairState("Couldn’t load the Android image decoder.")
            } catch (e: Exception) {
                val message = if (isActive) "Stopped while $stage (${e.javaClass.simpleName})." else "Cancelled."
                state.value = RepairState(message + " Your original ZIP is unchanged.")
            }
        }
    }

    /** Own only the newly inserted pending row. Never request source write access. */
    private fun savePending(sourceUri: Uri, source: FileChannel, patch: File, plan: Proposal,
                            progress: (String) -> Unit, beforeVerify: () -> Unit): String {
        val name = "OriginDroid-PD2309-${System.currentTimeMillis()}.zip"
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/OriginDroid")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val dest = resolver.insert(collection, values) ?: throw IOException()
        check(dest != sourceUri)
        var published = false
        try {
            val fd = resolver.openFileDescriptor(dest, "w") ?: throw IOException()
            ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output ->
                patch.inputStream().use { part -> VivoRepair.copy(plan.span, source, part.channel, output, progress) }
                output.getFD().sync()
            }
            beforeVerify()
            readOnly(dest) { file -> VivoRepair.verify(file, plan, progress) }
            progress("Publishing the verified copy…")
            state.value = state.value.copy(finishing = true)
            val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(dest, publish, null, null) != 1) throw IOException()
            published = true
            return name
        } finally {
            if (!published) {
                val deleted = runCatching { resolver.delete(dest, null, null) }.getOrNull()
                if (deleted != 1) throw RepairFailure("Couldn’t clear the pending copy. Your original ZIP is unchanged.")
            }
        }
    }
}
