// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

internal const val BOOT_LINKER = "/system/bin/bootstrap/linker64"
internal const val BOOT_BIONIC = "/system/lib64/bootstrap"
internal const val BOOT_CONFIG_DIR = "manager-linkerconfig"

// Only these fixed ELF paths can ever be used as a program or a file source.
// Keep the bootstrap config private to the service and its --list preflight.
internal enum class ManagerLinker(val path: String, val bionicDir: String) {
    SYSTEM(INTERP, BIONIC), APEX(LINKER, BIONIC), BOOTSTRAP(BOOT_LINKER, BOOT_BIONIC);

    companion object {
        val bionicNames = setOf("libc.so", "libm.so", "libdl.so", "libdl_android.so")
        val bootstrapDirs = listOf(BOOT_BIONIC, "/system/lib64") +
            ArtTrial.libraryDirs.filterNot { it == BIONIC || it == "/system/lib64" }

        fun bootstrapConfig(): String = buildString {
            appendLine("dir.manager = /system/bin")
            appendLine("dir.manager = /proc/self")
            appendLine("[manager]")
            appendLine("namespace.default.isolated = true")
            appendLine("namespace.default.visible = true")
            appendLine("namespace.default.search.paths = ${bootstrapDirs.joinToString(":")}")
        }

        private val guestPath = Regex("""/(?:system|system_ext|apex|vendor|odm|product)(?:/[A-Za-z0-9_+.-]{1,96}){1,12}""")
        fun describe(path: String?): String = when {
            path == null -> "absent"
            path.length <= 192 && guestPath.matches(path) &&
                path.split('/').none { it == "." || it == ".." } -> path
            else -> "unrecognized path (hidden)"
        }

        fun select(elf: TrialElf, report: MutableList<String>): ManagerLinker {
            val entry = if (elf.entry) "executable entry" else "invalid entry"
            report += "servicemanager · PT_INTERP ${describe(elf.interpreter)} · $entry"
            layout(elf.entry, "servicemanager · entry outside executable file segments")
            val path = elf.interpreter ?: throw LayoutError("servicemanager · no PT_INTERP")
            return entries.singleOrNull { it.path == path }
                ?: throw LayoutError("servicemanager · unrecognized guest linker")
        }
    }
}
