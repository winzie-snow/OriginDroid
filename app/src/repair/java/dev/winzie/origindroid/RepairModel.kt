// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import android.app.Application
import android.content.ContentValues
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import java.io.IOException
import java.nio.channels.FileChannel

internal data class RepairState(
    val message: String = "Select your original X100 China ZIP for an offline scan.",
    val plan: RepairPlan? = null, val busy: Boolean = false, val finishing: Boolean = false,
    val complete: Boolean = false, val retry: Boolean = false, val saved: Boolean = false
)

class RepairModel(private val app: Application) : AndroidViewModel(app) {
    // Multiple activity windows share a single private set of verified chunks.
    private companion object { val access = Mutex() }
    private val resolver = app.contentResolver
    private val store = PatchStore(app.noBackupFilesDir)
    private var selected: Uri? = null
    private var job: Job? = null
    internal val state = MutableStateFlow(RepairState(saved = store.hasData()))

    private fun <T> readOnly(uri: Uri, block: (FileChannel) -> T): T {
        val fd = resolver.openFileDescriptor(uri, "r") ?: throw IOException()
        return ParcelFileDescriptor.AutoCloseInputStream(fd).use { block(it.channel) }
    }

    fun choose(uri: Uri) {
        if (state.value.busy) return
        selected = uri
        run(uri, null)
    }

    fun start() {
        val approved = state.value.plan ?: return
        if (state.value.busy) return
        selected?.let { run(it, approved) }
    }

    fun review() {
        if (state.value.retry && !state.value.busy) selected?.let { run(it, null) }
    }

    fun discard() {
        if (state.value.busy || !access.tryLock()) return
        try {
            store.clear()
            state.value = RepairState("Saved chunks cleared. Your original ZIP is unchanged.", retry = selected != null)
        } catch (e: RepairFailure) {
            state.value = RepairState(e.detail, saved = store.hasData())
        } finally {
            access.unlock()
        }
    }

    fun cancel() {
        if (!state.value.finishing) job?.cancel()
    }

    private fun stopped(reason: String, approved: RepairPlan?) {
        val saved = store.hasData()
        val note = if (saved) "\nSelect the same ZIP to reuse verified chunks. An incomplete chunk restarts."
                   else ""
        state.value = RepairState(reason + note, retry = approved != null || saved, saved = saved)
    }

    private fun run(uri: Uri, approved: RepairPlan?) {
        state.value = RepairState("Checking the X100 manifest…", busy = true)
        job = viewModelScope.launch(Dispatchers.IO) {
            if (!access.tryLock()) {
                state.value = RepairState("Another OriginDroid window is working. Try again after it finishes.")
                return@launch
            }
            val progress: (String) -> Unit = { message ->
                ensureActive()
                if (message != state.value.message) state.value = RepairState(message, busy = true)
            }
            var stage = "reading the local ZIP"
            try {
                readOnly(uri) { source ->
                    val catalog = RepairScan.catalog(source)
                    ensureActive()
                    if (approved == null) {
                        val offer = RepairScan.scan(source, catalog, progress)
                        ensureActive()
                        if (offer.failed.isEmpty()) {
                            VivoRepair.verify(source, catalog, progress)
                            state.value = RepairState("Your original ZIP already matches. Verified 5 of 5 Android images. No download or copy needed.",
                                complete = true, saved = store.hasData())
                        } else {
                            val plan = store.inspect(offer, progress)
                            ensureActive()
                            state.value = RepairState(plan.summary, plan = plan, saved = store.hasData())
                        }
                        return@readOnly
                    }
                    RepairScan.confirm(source, approved.offer, catalog, progress)
                    val storage = StatFs(Environment.getExternalStorageDirectory().absolutePath)
                    // Allow for the final copy, the remaining patch and a temporary range.
                    if (storage.availableBytes < VivoRepair.TOTAL + approved.remaining + 256 * VivoRepair.MIB)
                        throw RepairFailure("Keep 11 GB free on internal storage and check progress again.")
                    stage = "checking saved replacements"
                    val wifi by lazy { WifiDownload(requireNotNull(app.getSystemService(ConnectivityManager::class.java))) }
                    store.fill(approved, progress) { chunk, out, update ->
                        stage = "downloading ${chunk.label} over Wi-Fi"
                        wifi.fetch(chunk, out, update)
                        stage = "saving ${chunk.label} on this phone"
                    }
                    progress("Replacements ready. Checking the combined ZIP…")
                    stage = "checking the combined ZIP"
                    val name = store.patch.inputStream().use { input ->
                        RepairedView(source, input.channel, approved.offer.spans).use { candidate ->
                            VivoRepair.verify(candidate, catalog, progress)
                            ensureActive()
                            stage = "saving the new ZIP"
                            savePending(uri, candidate, progress) { stage = "checking the saved ZIP" }
                        }
                    }
                    val cleanup = runCatching { store.clear() }.isSuccess
                    val note = if (cleanup) "" else "\nClear saved chunks to reclaim storage."
                    state.value = RepairState("ZIP SHA-256 matches the reference.\nVerified 5 of 5 Android images.\n\nDownloads/OriginDroid/$name$note",
                        complete = true, saved = !cleanup)
                }
            } catch (e: CancellationException) {
                if (!state.value.complete) stopped("Stopped. Your original ZIP is unchanged.", approved)
            } catch (e: RepairFailure) {
                stopped(e.detail, approved)
            } catch (_: LinkageError) {
                stopped("Couldn’t load the Android image decoder.", approved)
            } catch (e: Exception) {
                val message = if (isActive) "Stopped while $stage (${e.javaClass.simpleName})." else "Cancelled."
                stopped("$message Your original ZIP is unchanged.", approved)
            } finally {
                access.unlock()
            }
        }
    }

    /** Own only the newly inserted pending row. Never request source write access. */
    private fun savePending(sourceUri: Uri, source: FileChannel,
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
                VivoRepair.copy(source, output, progress)
                output.getFD().sync()
            }
            beforeVerify()
            readOnly(dest) { file -> VivoRepair.checkZip(file, VivoRepair.TOTAL, VivoRepair.REFERENCE, progress) }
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
