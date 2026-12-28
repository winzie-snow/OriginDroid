package dev.winzie.origindroid

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

object Probe {
    init { System.loadLibrary("probe") }
    external fun run(): String
}

/** Integration point for the native runtime. A real implementation replaces NoRuntime. */
interface ContainerRuntime {
    /** Null only when start() can really boot a guest. */
    val blocker: String?
    fun start(containerDir: File): Result<Unit>
    fun stop(containerDir: File)
}

object NoRuntime : ContainerRuntime {
    override val blocker: String? = "This build has no guest runtime, so containers can’t boot yet."
    override fun start(containerDir: File) = Result.failure<Unit>(UnsupportedOperationException(blocker))
    override fun stop(containerDir: File) = Unit
}

data class Firmware(val uri: String, val name: String, val size: Long, val format: String, val details: List<String>)

private fun ByteArray.has(at: Int, vararg b: Int) =
    size >= at + b.size && b.indices.all { this[at + it] == b[it].toByte() }

/** Reads at most [limit] bytes, so untrusted input can't exhaust memory. */
private fun InputStream.head(limit: Int): ByteArray {
    val buf = ByteArray(limit)
    var n = 0
    while (n < limit) { val r = read(buf, n, limit - n); if (r < 0) break; n += r }
    return buf.copyOf(n)
}

fun inspect(context: Context, uri: Uri): Firmware {
    val resolver = context.contentResolver
    var name = "firmware"
    var size = -1L
    resolver.query(uri, null, null, null, null)?.use {
        if (it.moveToFirst()) {
            name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) ?: name
            val column = it.getColumnIndexOrThrow(OpenableColumns.SIZE)
            if (!it.isNull(column)) size = it.getLong(column)
        }
    }
    val head = resolver.openInputStream(uri)!!.use { it.head(8192) }
    val details = mutableListOf<String>()
    val format = when {
        head.has(0, 0x50, 0x4B, 0x03, 0x04) -> {
            ZipInputStream(resolver.openInputStream(uri)!!.buffered()).use { zip ->
                var count = 0
                while (count++ < 200) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name == "META-INF/com/android/metadata") {
                        details += String(zip.head(65536)).lines()
                            .filter { it.startsWith("post-") || it.startsWith("pre-device") }
                    } else if (entry.name.endsWith(".img") || entry.name.endsWith("payload.bin")) {
                        details += "Contains ${entry.name}"
                    }
                }
            }
            "ZIP package"
        }
        head.has(0, 0x43, 0x72, 0x41, 0x55) -> "OTA payload.bin"
        head.has(0, 0x3A, 0xFF, 0x26, 0xED) -> "Android sparse image"
        head.has(4096, 0x67, 0x44, 0x6C, 0x61) -> "Dynamic partitions (super) image"
        head.has(1024, 0xE2, 0xE1, 0xF5, 0xE0) -> "EROFS image"
        head.has(1080, 0x53, 0xEF) -> "ext4 image"
        else -> "Unrecognised format"
    }
    return Firmware(uri.toString(), name, size, format, details)
}

data class Container(val id: String, val name: String, val format: String)

class Containers(context: Context) {
    private val root = File(context.filesDir, "containers").apply { mkdirs() }
    fun dir(id: String) = File(root, id)
    fun list(): List<Container> = root.listFiles().orEmpty().mapNotNull {
        runCatching {
            val j = JSONObject(File(it, "meta.json").readText())
            Container(it.name, j.getString("name"), j.getString("format"))
        }.getOrNull()
    }.sortedBy { it.name }

    fun create(f: Firmware) {
        val d = dir(UUID.randomUUID().toString()).apply { mkdirs() }
        File(d, "meta.json").writeText(
            JSONObject().put("name", f.name).put("format", f.format).put("firmware", f.uri).toString()
        )
    }
    fun delete(id: String) { dir(id).deleteRecursively() }
}
