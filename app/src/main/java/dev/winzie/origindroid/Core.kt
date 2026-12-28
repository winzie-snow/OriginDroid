package dev.winzie.origindroid

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.util.UUID

object Probe {
    init { System.loadLibrary("probe") }
    external fun run(): String
}

/** Integration point for a future native runtime. */
interface ContainerRuntime {
    val blocker: String?
    fun start(containerDir: File): Result<Unit>
    fun stop(containerDir: File)
}

object NoRuntime : ContainerRuntime {
    override val blocker = "Only metadata is saved. Starting OriginOS needs a guest runtime."
    override fun start(containerDir: File) = Result.failure<Unit>(UnsupportedOperationException(blocker))
    override fun stop(containerDir: File) = Unit
}

data class Firmware(val name: String, val size: Long, val preview: Inspection)

fun inspect(context: Context, uri: Uri): Firmware {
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
    val stream = requireNotNull(resolver.openInputStream(uri)) { "File unavailable" }
    return Firmware(name, size, inspectStream(stream))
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
