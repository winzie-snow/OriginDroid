package dev.winzie.origindroid

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.util.UUID

object Probe {
    init { System.loadLibrary("probe") }
    external fun run(): String
}

data class Firmware(val name: String, val size: Long, val preview: Inspection)

fun inspect(context: Context, uri: Uri, progress: ((String) -> Unit)? = null): Firmware {
    val resolver = context.contentResolver
    var name = "Firmware"
    var size = -1L
    resolver.query(uri, null, null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val display = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (display >= 0) name = cursor.getString(display)?.take(200) ?: name
            val column = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (column >= 0 && !cursor.isNull(column)) size = cursor.getLong(column)
        }
    }
    // Only use positional reads when the provider supplies the whole document.
    val descriptor = try { resolver.openFileDescriptor(uri, "r") } catch (_: java.io.IOException) { null }
    if (descriptor != null) {
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            val indexed = try {
                inspectSeekable(stream.channel, progress) ?: imagePreview(stream.channel)
            } catch (cancel: java.util.concurrent.CancellationException) {
                throw cancel
            } catch (_: Exception) { null }
            val preview = indexed ?: inspectStream(stream)
            return Firmware(name, size, preview)
        }
    }
    return Firmware(name, size, inspectStream(requireNotNull(resolver.openInputStream(uri))))
}

data class Container(val id: String, val name: String, val format: String)

class Containers(context: Context) {
    private val root = File(context.filesDir, "containers")
    fun dir(id: String) = File(root, UUID.fromString(id).toString())

    fun list(): List<Container> = root.listFiles().orEmpty().mapNotNull {
        runCatching {
            val id = UUID.fromString(it.name).toString()
            val j = JSONObject(File(it, "meta.json").readText())
            Container(id, j.getString("name"), j.getString("format"))
        }.getOrNull()
    }.sortedBy { it.name }

    fun create(f: Firmware) {
        require(f.preview.recognised)
        val d = dir(UUID.randomUUID().toString())
        check(d.mkdirs()) { "Could not create a container directory." }
        val metadata = JSONObject().put("name", f.name).put("format", f.preview.format)
        File(d, "meta.json").writeText(metadata.toString())
    }

    fun delete(id: String) {
        val d = dir(id)
        check(File(d, "meta.json").delete() && d.delete()) { "Could not remove the record." }
    }
}
