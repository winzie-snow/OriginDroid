// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer

internal const val MAX_MANIFEST = 32 * 1024 * 1024

// Walk only the needed fields of AOSP ota_metadata.proto and update_metadata.proto.
// Nested messages are bounded views of the same buffer. No recursion through unknown fields.
private class Wire(val data: ByteBuffer) {
    fun number(): Long {
        var value = 0L
        for (shift in 0..63 step 7) {
            val byte = data.get().toInt() and 255
            if (shift == 63) require(byte < 2)
            value = value or ((byte and 127).toLong() shl shift)
            if (byte < 128) return value
        }
        error("Invalid integer")
    }

    fun message(): Wire {
        val length = number()
        require(length in 0..data.remaining().toLong())
        val part = data.slice()
        part.limit(length.toInt())
        data.position(data.position() + length.toInt())
        return Wire(part)
    }

    fun text(): String {
        val part = message().data
        require(part.remaining() in 1..1024)
        return Charsets.UTF_8.decode(part).toString()
    }

    // Tags include the wire type. Unknown length-delimited values are skipped in place.
    fun fields(visit: (Int) -> Boolean) {
        while (data.hasRemaining()) {
            val tag = number()
            require(tag in 8..0xffffffffL)
            if (visit(tag.toInt())) continue
            when (tag.toInt() and 7) {
                0 -> number()
                1 -> data.long
                2 -> {
                    val bytes = number()
                    require(bytes in 0..data.remaining().toLong())
                    data.position(data.position() + bytes.toInt())
                }
                5 -> data.int
                else -> error("Unsupported wire type")
            }
        }
    }
}

internal fun binaryMetadata(bytes: ByteArray): Map<String, String> {
    val root = Wire(ByteBuffer.wrap(bytes))
    val values = mutableMapOf<String, String>()
    root.fields { tag ->
        when (tag) {
            8 -> if (root.number() == 1L) values["ota-type"] = "AB"
            42, 50 -> {
                val state = root.message()
                val pre = tag == 42
                state.fields { field ->
                    val key = when (field) {
                        10 -> if (pre) "pre-device" else "post-device"
                        18 -> if (pre) "pre-build" else "post-build"
                        26 -> if (pre) "pre-build-incremental" else "post-build-incremental"
                        42 -> if (pre) "pre-sdk-level" else "post-sdk-level"
                        else -> null
                    }
                    if (key != null) {
                        val value = state.text()
                        val previous = values[key]
                        values[key] = if (previous == null) value else "$previous|$value".take(1024)
                    }
                    key != null
                }
            }
            else -> return@fields false
        }
        true
    }
    return cleanMetadata(values)
}

private val keys = setOf("pre-device", "post-device", "post-build", "post-build-incremental",
    "post-sdk-level", "ota-type", "pre-build", "pre-build-incremental", "post-originos-version")

private fun cleanMetadata(data: Map<String, String>) = data.filterKeys { it in keys }.mapValues { (_, value) ->
    value.take(240).filter { it in ' '..'~' }.trim()
}.filterValues { it.isNotBlank() }

internal fun textMetadata(bytes: ByteArray): Map<String, String> {
    val values = mutableMapOf<String, String>()
    for (line in bytes.toString(Charsets.UTF_8).lineSequence()) {
        val key = line.substringBefore('=')
        if (key in keys && '=' in line) values[key] = line.substringAfter('=')
    }
    return cleanMetadata(values)
}

private val validName = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,95}")
private val core = listOf("system", "system_ext", "product", "vendor", "odm")
private val x100 = Regex("""(?i)(?<![a-z0-9])(?:V2309A|PD2309)(?![a-z0-9])""")

private class Payload {
    val parts = linkedMapOf<String, Long?>()
    var minor = 0L
    var partial = false
    var old = false
    var incomplete = false
    val formats = sortedSetOf<Int>()

    private fun operation(op: Wire) {
        var type: Int? = null
        op.fields { tag ->
            if (tag == 8) {
                require(type == null)
                type = op.number().also { require(it in 0..65535L) }.toInt()
            }
            tag == 8
        }
        val kind = requireNotNull(type)
        when (kind) {
            0, 1, 6, 7, 8 -> formats.add(kind)
            2, 3, 4, 5, in 9..13 -> old = true
            else -> incomplete = true
        }
    }

    private fun partition(p: Wire) {
        var name: String? = null
        var size: Long? = null
        var operations = 0
        p.fields { tag ->
            when (tag) {
                10 -> {
                    require(name == null)
                    name = p.text()
                }
                50 -> { old = true; p.message() }
                58 -> {
                    val info = p.message()
                    info.fields { field ->
                        if (field == 8) size = info.number().also { require(it >= 0 && size == null) }
                        field == 8
                    }
                }
                66 -> { operation(p.message()); operations++ }
                else -> return@fields false
            }
            true
        }
        val label = requireNotNull(name)
        require(validName.matches(label) && label !in parts && parts.size < 512)
        if (size == null || operations == 0) incomplete = true
        parts[label] = size
    }

    fun read(bytes: ByteArray) {
        val manifest = Wire(ByteBuffer.wrap(bytes))
        manifest.fields { tag ->
            when (tag) {
                96 -> minor = maxOf(minor, manifest.number().also { require(it in 0..0xffffffffL) })
                106 -> partition(manifest.message())
                128 -> if (manifest.number() != 0L) partial = true
                else -> return@fields false
            }
            true
        }
        require(parts.isNotEmpty())
    }

    fun details(base: Boolean) = buildList {
        val delta = old || minor != 0L || base
        add(when {
            partial && delta -> "Partial update with incremental indicators. Check the base build."
            partial -> "Partial update. Only some partitions are included."
            delta -> "Likely incremental update. A previous build may be required."
            incomplete -> "Full or incremental unknown. Incomplete or unfamiliar operations."
            else -> "Looks like a full payload. No previous image reference found."
        })
        add("Partitions (${parts.size}) • payload minor version $minor")
        for (name in core) {
            if (name in parts) {
                val size = parts[name]?.let { "$it bytes" } ?: "size unavailable"
                add("$name · $size")
            }
        }
        val missing = core.take(4).filterNot(parts::containsKey)
        if (missing.isNotEmpty()) add("No separate entry for ${missing.joinToString()}. Check for merged content.")
        val other = (parts.keys - core.toSet()).sorted()
        if (other.isNotEmpty()) add("Other partitions • ${other.joinToString()}")
        val names = mapOf(0 to "raw", 1 to "bzip2", 6 to "zero", 7 to "discard", 8 to "xz")
        if (formats.isNotEmpty()) add("Write formats • ${formats.joinToString { names.getValue(it) }}")
    }
}

internal fun inspectPayload(source: InputStream, length: Long, metadata: Map<String, String>, zip: Boolean): Inspection {
    val input = DataInputStream(source)
    val format = if (zip) "ZIP package" else "Android OTA payload v2"
    if (length < 24 || input.readInt() != 0x43724155 || input.readLong() != 2L)
        return Inspection("Unrecognised payload", false, listOf("No standard Android OTA v2 header."))
    val details = buildList {
        if (zip) add("payload.bin • Android OTA payload v2")
        val device = metadata["pre-device"] ?: metadata["post-device"]
        val build = metadata["post-build"]
        val target = device ?: build?.substringBefore(':')?.substringAfterLast('/')
        add("Device • " + when {
            target == null -> "Unknown"
            x100.containsMatchIn(target) -> "vivo X100 China ($target)"
            else -> target
        })
        val api = metadata["post-sdk-level"]
        val release = build?.substringAfter(':', "")?.substringBefore('/')?.takeIf { it.matches(Regex("[0-9.]{1,8}")) }
        val android = release ?: when (api) {
            "33" -> "13"
            "34" -> "14"
            "35" -> "15"
            "36" -> "16"
            else -> "version unknown"
        }
        add("Android $android" + (api?.let { " (API $it)" } ?: " (API unknown)"))
        if (api != null && api != "35" || release != null && release != "15")
            add("Check target. OriginDroid needs Android 15 (API 35).")
        add("OriginOS • " + (metadata["post-originos-version"] ?: "Version unconfirmed in OTA metadata"))
        build?.let { add("Build • $it") }
        metadata["post-build-incremental"]?.let { add("Build number • $it") }
        metadata["ota-type"]?.let { add("OTA type • $it") }
        val base = "pre-build" in metadata || "pre-build-incremental" in metadata
        if (base) add("Package specifies a previous build.")
        val size = input.readLong()
        val signature = input.readInt().toLong() and 0xffffffffL
        when {
            size > MAX_MANIFEST -> add("Manifest exceeds the 32 MiB preview limit. Partitions unknown.")
            size <= 0 || size > length - 24 - signature -> add("Incomplete payload header. Partitions unknown.")
            else -> try {
                val data = ByteArray(size.toInt())
                input.readFully(data)
                val payload = Payload()
                payload.read(data)
                addAll(payload.details(base))
            } catch (_: Exception) {
                add("Cannot read this manifest. Partitions and update type unknown.")
            }
        }
        add("Read-only preview. File integrity and boot support are unverified.")
    }
    return Inspection(format, true, details)
}
