// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** Only little-endian AArch64 ET_DYN. Read the program headers rather than
 * depending on section names, which may have been stripped from a device build. */
internal data class TrialElf(val interpreter: String?, val needed: Set<String>, val entry: Boolean) {
    companion object {
        // Android uses both two-part interface versions and three-part library versions.
        // All digits and dash-separated qualifiers count towards the 120-byte stem limit.
        val libraryName = Regex(
            """(?=.{4,123}\z)(?!.*\.\.)[A-Za-z0-9_][A-Za-z0-9_+.-]*(?:@[0-9]{1,5}(?:\.[0-9]{1,5}){1,2}(?:-[A-Za-z0-9][A-Za-z0-9_]*)*)?\.so"""
        )

        // Show the structure of an unsupported version without disclosing its text.
        private fun versionShape(name: String): String = buildString {
            val version = name.substringAfter('@').removeSuffix(".so")
            append('@')
            for (ch in version.take(32)) append(when (ch) {
                in '0'..'9' -> '#'
                '.', '-', '_', '+' -> ch
                else -> 'x'
            })
            if (version.length > 32) append('…')
        }

        private fun dependency(window: ByteBuffer, number: Int): String {
            val tag = "DT_NEEDED #$number"
            val end = (0 until window.limit()).firstOrNull { window.octet(it) == 0 }
                ?: throw LayoutError("$tag · unterminated within ${window.limit()} bytes")
            layout(end > 0, "$tag · empty library name")
            val name = String(window.array(), 0, end, Charsets.US_ASCII)
            if (libraryName.matches(name)) return name

            // Do not copy an untrusted path, control character or address into a shared report.
            val bad = name.indexOfFirst { it !in 'a'..'z' && it !in 'A'..'Z' &&
                it !in '0'..'9' && it !in "_+.@-" }
            val reason = when {
                bad >= 0 -> "unexpected byte 0x" + window.octet(bad).toString(16).padStart(2, '0') +
                    " at offset $bad"
                end > 123 -> "name exceeds 123 bytes"
                !name.endsWith(".so") -> "missing .so suffix"
                ".." in name -> "repeated dots"
                name.first() in "+.-@" -> "invalid first character"
                name.count { it == '@' } > 1 -> "multiple @ markers"
                '@' in name -> "expected @major.minor[.patch] with optional -qualifiers · shape ${versionShape(name)}"
                else -> "invalid basename"
            }
            throw LayoutError("$tag · $end bytes · $reason")
        }

        fun read(file: File, onNeeded: (Int, String) -> Unit = { _, _ -> }): TrialElf = RandomAccessFile(file, "r").use { input ->
            val size = input.length()
            fun bytes(off: Long, n: Int): ByteBuffer {
                layout(n in 1..2097152 && off in 0..size - n, "Invalid ELF range")
                input.seek(off)
                return ByteArray(n).also { input.readFully(it) }.little()
            }
            fun text(table: ByteBuffer, index: Long): String {
                layout(index in 0 until table.limit().toLong(), "Invalid ELF string offset")
                val start = index.toInt()
                var end = start
                while (end < table.limit() && end - start <= 192 && table.octet(end) != 0) end++
                layout(end < table.limit() && end > start && table.octet(end) == 0, "Invalid ELF string")
                return String(table.array(), start, end - start, Charsets.US_ASCII)
            }

            val h = bytes(0, 64)
            layout(arm64Header(h.array()) && h.le16(16) == 3 && h.le16(54) == 56 &&
                h.le16(56) in 1..128, "Expected an ARM64 position-independent ELF")
            val ph = bytes(h.getLong(32), h.le16(56) * 56)
            class Load(val offset: Long, val address: Long, val length: Long)
            val loads = mutableListOf<Load>()
            var interp: String? = null
            var dynamic: ByteBuffer? = null
            var entry = false
            val pc = h.getLong(24)
            for (p in 0 until ph.limit() step 56) {
                val kind = ph.le32(p)
                if (kind !in 1L..3L) continue
                val off = ph.getLong(p + 8)
                val va = ph.getLong(p + 16)
                val len = ph.getLong(p + 32)
                layout(len in 0..size && off in 0..size - len && va >= 0, "Invalid ELF segment")
                when (kind) {
                    1L -> {
                        loads += Load(off, va, len)
                        if (ph.le32(p + 4) and 1L != 0L && pc > 0 && pc >= va && pc - va < len) entry = true
                    }
                    2L -> {
                        layout(dynamic == null && len in 16..65536 && len % 16 == 0L, "Invalid ELF dynamic section")
                        dynamic = bytes(off, len.toInt())
                    }
                    3L -> {
                        layout(interp == null && len in 2..192, "Invalid ELF interpreter")
                        val raw = bytes(off, len.toInt())
                        val path = text(raw, 0)
                        layout((path.length until raw.limit()).all { raw.octet(it) == 0 },
                            "Unexpected bytes after ELF interpreter")
                        interp = path
                    }
                }
            }
            layout(loads.isNotEmpty(), "No loadable ELF data")
            var strings = -1L
            var length = 0L
            val names = mutableListOf<Long>()
            val table = dynamic ?: throw LayoutError("Missing ELF dynamic section")
            var done = false
            for (p in 0 until table.limit() step 16) {
                val value = table.getLong(p + 8)
                when (table.getLong(p)) {
                    0L -> { done = true; break }
                    1L -> names += value
                    5L -> strings = value
                    10L -> length = value
                }
            }
            layout(done && names.size <= 512, "Invalid ELF dependency list")
            val needed = linkedSetOf<String>()
            if (names.isNotEmpty()) {
                layout(length in 1..(16L shl 20) && strings >= 0, "Invalid ELF string table")
                val load = loads.firstOrNull { strings >= it.address && strings - it.address <= it.length - length }
                    ?: throw LayoutError("Unmapped ELF string table")
                val start = load.offset + (strings - load.address)
                for ((i, index) in names.withIndex()) {
                    // A large framework library may have megabytes of symbol
                    // names. Read only the bounded DT_NEEDED windows.
                    layout(index in 0 until length, "DT_NEEDED #${i + 1} · invalid string offset")
                    val name = dependency(bytes(start + index, minOf(193L, length - index).toInt()), i + 1)
                    // Report only validated names, with their ordinal before deduplication.
                    onNeeded(i + 1, name)
                    needed += name
                }
            }
            TrialElf(interp, needed, entry)
        }
    }
}
