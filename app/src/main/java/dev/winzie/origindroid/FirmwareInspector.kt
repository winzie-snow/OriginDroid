package dev.winzie.origindroid

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

data class Inspection(val format: String, val recognised: Boolean, val details: List<String> = emptyList())

private const val LIMIT = 2 * 1024 * 1024
private const val METADATA_LIMIT = 65536
private const val MAX_ENTRIES = 200
private const val PARTIAL = "Stopped at the preview limit. Later entries were not checked."

private fun ByteArray.has(at: Int, vararg bytes: Int) =
    size >= at + bytes.size && bytes.indices.all { this[at + it] == bytes[it].toByte() }

private fun InputStream.prefix(limit: Int): ByteArray {
    val bytes = ByteArray(limit)
    var total = 0
    while (total < limit) {
        val count = read(bytes, total, limit - total)
        if (count <= 0) break
        total += count
    }
    return bytes.copyOf(total)
}

private class PreviewLimit : IOException()

/** Bound compressed input as well as decoded data, including entry names and headers. */
private class PreviewStream(source: InputStream) : FilterInputStream(source) {
    private var remaining = LIMIT
    override fun read(): Int {
        if (remaining == 0) throw PreviewLimit()
        remaining--
        return super.read()
    }

    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        if (count == 0) return 0
        if (remaining == 0) throw PreviewLimit()
        val result = super.read(bytes, offset, minOf(count, remaining))
        if (result > 0) remaining -= result
        return result
    }
}

private fun imageType(head: ByteArray): String? = when {
    head.has(0, 0x3A, 0xFF, 0x26, 0xED) -> "Android sparse image"
    head.has(4096, 0x67, 0x44, 0x6C, 0x61) -> "Dynamic partitions (super) image"
    head.has(1024, 0xE2, 0xE1, 0xF5, 0xE0) -> "EROFS image"
    head.has(1080, 0x53, 0xEF) -> "ext filesystem image"
    else -> null
}

private fun isPayload(head: ByteArray): Boolean =
    head.size >= 24 && head.has(0, 0x43, 0x72, 0x41, 0x55, 0, 0, 0, 0, 0, 0, 0, 2)

private fun metadata(bytes: ByteArray): List<String> {
    val allowed = setOf("post-build", "post-sdk-level", "pre-device", "ota-type", "pre-build-incremental")
    val values = bytes.toString(Charsets.UTF_8).lineSequence()
        .filter { '=' in it && it.substringBefore('=') in allowed }
        .associate { it.substringBefore('=') to it.substringAfter('=').take(200) }
    return buildList {
        values["post-sdk-level"]?.let {
            add(if (it == "35") "Android 15 (API 35)" else "Target API $it differs from Android 15 (API 35)")
        }
        values["pre-device"]?.let { add("Device: $it") }
        values["post-build"]?.let { add("Build: $it") }
        values["ota-type"]?.let { add("OTA type: $it") }
        if ("pre-build-incremental" in values) add("May require a previous build. Prefer a full OTA.")
    }
}

private fun inspectZip(source: InputStream): Inspection {
    val details = mutableListOf<String>()
    var recognised = false
    var budget = LIMIT
    val scratch = ByteArray(8192)
    try {
        ZipInputStream(source).use { zip ->
            for (i in 0 until MAX_ENTRIES) {
                // nextEntry may inflate an unfinished entry. Only advance after EOF.
                val entry = zip.nextEntry ?: break
                val name = entry.name.substringAfterLast('/')
                if (name == "payload.bin" || name.endsWith(".img", ignoreCase = true)) {
                    val head = zip.prefix(minOf(4100, budget))
                    budget -= head.size
                    val kind = if (isPayload(head)) "Android OTA payload v2" else imageType(head)
                    if (kind != null) {
                        recognised = true
                        details += "${name.take(120)} • $kind"
                        details += "Preview ends at the first recognised image or payload."
                        break
                    }
                } else if (entry.name == "META-INF/com/android/metadata" ||
                           entry.name.endsWith("/META-INF/com/android/metadata")) {
                    val data = zip.prefix(minOf(METADATA_LIMIT, budget))
                    budget -= data.size
                    if (details.size < 12) details += metadata(data)
                }
                if (entry.size > LIMIT) throw PreviewLimit()
                while (budget > 0) {
                    val n = zip.read(scratch, 0, minOf(scratch.size, budget))
                    if (n < 0) break
                    if (n == 0) throw PreviewLimit()
                    budget -= n
                }
                if (budget == 0 || i + 1 == MAX_ENTRIES) throw PreviewLimit()
            }
        }
    } catch (_: PreviewLimit) {
        details += PARTIAL
    }
    if (!recognised) details += "No supported Android image or payload found in this preview."
    return Inspection("ZIP package", recognised, details)
}

/** A bounded streaming preview, without extracting or executing anything. Takes ownership of source. */
fun inspectStream(source: InputStream): Inspection = PreviewStream(source).buffered().use { input ->
    input.mark(8192)
    val head = input.prefix(4100)
    if (head.has(0, 0x50, 0x4B, 0x03, 0x04)) {
        input.reset()
        return inspectZip(input)
    }
    if (isPayload(head)) return Inspection("Android OTA payload v2", true)
    val image = imageType(head)
    Inspection(image ?: "Unrecognised format", image != null)
}
