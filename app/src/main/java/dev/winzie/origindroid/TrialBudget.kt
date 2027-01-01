// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

/** Logical bytes written into one private trial root. Text gets a separate
 * allowance only after the complete eager preload selection is known. */
internal class TrialBudget private constructor(bytes: Long) {
    companion object {
        private const val MIB = 1048576L
        private const val GENERAL = 768 * MIB
        private const val TEXT = 1024 * MIB
        private const val MARGIN = 256 * MIB
        private const val FILE_LIMIT = 128 * MIB
        const val TEXT_FILES = 640
        const val SCRATCH_RESERVE = GENERAL + TEXT + MARGIN

        private fun mib(bytes: Long) = (bytes + MIB - 1) / MIB
    }

    constructor() : this(GENERAL)
    private var remaining = bytes

    fun charge(size: Long) {
        layout(size in 1..minOf(FILE_LIMIT, remaining), "Trial file exceeds the size limit")
        remaining -= size
    }

    fun stageText(assets: Map<String, Long>, report: MutableList<String>, usableSpace: () -> Long,
                  copy: (String, TrialBudget) -> Unit) {
        layout(assets.size <= TEXT_FILES, "Preload · too many text assets")
        if (assets.isEmpty()) {
            report += "Preload · no regular text assets found"
            return
        }
        // ImageTree bounds each inode. Even a full selection fits in a Long.
        layout(assets.values.all { it in 1..MAX_IMAGE }, "Preload · invalid text asset size")
        val total = assets.values.sum()
        val largest = assets.values.max()
        val fonts = assets.filterKeys { it.startsWith("fonts/") }
        val configs = assets.filterKeys { it.startsWith("etc/") }
        val dictionaries = assets.size - fonts.size - configs.size
        val fontBytes = fonts.values.sum()
        val configBytes = configs.values.sum()
        report += "Preload · text assets · $total bytes (${mib(total)} MiB rounded up) · largest $largest bytes"
        report += "Preload · font configs ×${configs.size} ($configBytes bytes) · " +
            "fonts ×${fonts.size} ($fontBytes bytes) · hyphenation files ×$dictionaries (${total - fontBytes - configBytes} bytes)"
        layout(largest <= FILE_LIMIT, "Preload · largest text asset exceeds ${mib(FILE_LIMIT)} MiB")
        layout(total <= TEXT, "Preload · text assets exceed ${mib(TEXT)} MiB")

        val text = TrialBudget(total)
        for ((path, size) in assets) {
            // Check the entire outstanding set before the first write and again
            // between files. Leave room for later libraries and guest scratch.
            val needed = text.remaining + remaining + MARGIN
            val free = usableSpace()
            layout(free > 0, "Preload · no usable scratch space reported")
            if (free < needed)
                throw LayoutError("Preload · text storage short by ${mib(needed - free)} MiB including reserve")
            val before = text.remaining
            copy(path, text)
            layout(text.remaining == before - size, "Preload · text asset size changed")
        }
        report += "Preload · text assets verified · ${assets.size} files · SHA-256 read-back"
    }
}
