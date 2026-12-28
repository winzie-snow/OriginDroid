package dev.winzie.origindroid

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import java.util.Locale

private fun gib(bytes: Long) = String.format(Locale.US, "%.1f GiB", bytes / 1073741824.0)

/** Only public build and hardware facts. Never include files, serials, accounts or network data. */
fun deviceReport(context: Context): List<Pair<String, String>> = buildList {
    add("Device" to "${Build.MANUFACTURER} ${Build.MODEL}")
    add("Android" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
    add("Chip" to "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
    add("64-bit ABIs" to Build.SUPPORTED_64_BIT_ABIS.joinToString().ifBlank { "None" })
    try {
        for (line in Probe.run().lines()) {
            val pair = line.split('|', limit = 2)
            if (pair.size == 2) add(pair[0] to pair[1])
        }
    } catch (_: LinkageError) {
        add("Native probe" to "Unavailable on this build")
    }
    context.getSystemService(ActivityManager::class.java)?.let { manager ->
        val memory = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memory)
        add("RAM" to gib(memory.totalMem))
        add("OpenGL ES" to manager.deviceConfigurationInfo.glEsVersion)
    }
    add("Free app storage" to gib(StatFs(context.filesDir.path).availableBytes))
    context.display?.supportedModes?.maxOfOrNull { it.refreshRate }?.let {
        add("Peak display rate" to String.format(Locale.US, "%.0f Hz", it))
    }
}
