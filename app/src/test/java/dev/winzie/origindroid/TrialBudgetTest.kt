// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import org.junit.Assert.*
import org.junit.Test

class TrialBudgetTest {
    private val mib = 1048576L
    private val lines = mutableListOf<String>()
    private val full = (1..8).associate { "fonts/Example$it.ttc" to 128 * mib }

    @Test fun exactReserveSupportsBothBudgetsIndependently() {
        val regular = TrialBudget()
        var free = 2048 * mib
        assertEquals(free, TrialBudget.SCRATCH_RESERVE)
        regular.charge(100 * mib)
        free -= 100 * mib
        val seen = mutableListOf<String>()
        regular.stageText(full, lines, { free }) { name, text ->
            seen.add(name)
            val bytes = full.getValue(name)
            text.charge(bytes)
            free -= bytes
        }
        assertEquals(full.keys.toList(), seen)
        assertTrue(lines.last().contains("text assets verified"))
        repeat(5) { regular.charge(128 * mib) }
        regular.charge(28 * mib)
        assertThrows(LayoutError::class.java) { regular.charge(1) }
    }

    @Test fun rejectsOversizeSetsBeforeAnyWriteEvenWithAmpleSpace() {
        fun rejected(files: Map<String, Long>, reason: String) {
            lines.clear()
            val error = assertThrows(LayoutError::class.java) {
                TrialBudget().stageText(files, lines, { Long.MAX_VALUE }) { _, _ -> fail("unexpected write") }
            }
            assertTrue(error.message.orEmpty().contains(reason))
            assertFalse(lines.any { "verified" in it || "Example" in it })
        }
        rejected(full + ("etc/fonts.xml" to 1L), "1024 MiB")
        assertTrue(lines.first().contains("1073741825 bytes"))
        rejected(mapOf("fonts/Example.ttc" to 128 * mib + 1), "128 MiB")
        assertTrue(lines.first().contains("largest 134217729 bytes"))
        rejected((1..641).associate { "fonts/Example$it.ttf" to 1L }, "too many")
        rejected(mapOf("fonts/Example.ttc" to Long.MAX_VALUE), "invalid")
    }

    @Test fun lowSpaceStopsBeforeFirstFileAndReportsRoundedShortfall() {
        for ((free, reason) in listOf(0L to "no usable", 2048 * mib - 1 to "short by 1 MiB",
            2047 * mib - 1 to "short by 2 MiB")) {
            val error = assertThrows(LayoutError::class.java) {
                TrialBudget().stageText(full, lines, { free }) { _, _ -> fail("unexpected write") }
            }
            assertTrue(error.message.orEmpty().contains(reason))
        }
        assertTrue(lines.any { "text assets · 1073741824 bytes" in it })
        assertFalse(lines.any { "verified" in it })
    }

    @Test fun lostSpaceStopsBeforeTheNextFile() {
        var free = 2048 * mib
        var count = 0
        val error = assertThrows(LayoutError::class.java) {
            TrialBudget().stageText(full, lines, { free }) { name, text ->
                text.charge(full.getValue(name))
                free -= full.getValue(name) + 5 * mib
                count++
            }
        }
        assertEquals(1, count)
        assertTrue(error.message.orEmpty().contains("short by 5 MiB"))
        assertFalse(lines.any { "verified" in it })
    }

    @Test fun changedSizeCannotConsumeAnotherFilesAllowance() {
        assertThrows(LayoutError::class.java) {
            TrialBudget().stageText(full, lines, { 2048 * mib }) { _, text -> text.charge(1) }
        }
        assertFalse(lines.any { "verified" in it })
    }
}
