// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp

class RepairActivity : ComponentActivity() {
    private val model by viewModels<RepairModel>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            MaterialTheme(colorScheme = colors) { RepairPanel(model) }
        }
    }
}

@Composable
private fun RepairPanel(model: RepairModel) {
    val state by model.state.collectAsState()
    var confirmClear by remember { mutableStateOf(false) }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Clear saved chunks?") },
        text = { Text("You’ll need to download them again to repair this ZIP. Your original and any exported copy will stay on the phone.") },
        confirmButton = { TextButton(onClick = { confirmClear = false; model.discard() }) { Text("Clear chunks") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Keep") } }
    )
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.choose(uri)
    }
    val view = LocalView.current
    DisposableEffect(state.busy) {
        view.keepScreenOn = state.busy
        onDispose { view.keepScreenOn = false }
    }
    Scaffold { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp, vertical = 30.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text("OriginDroid Test 0.12", style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary)
            Text("Repair Vivo ZIP", style = MaterialTheme.typography.headlineLarge)
            Text("X100 China · PD2309 · 15.1.21.3", style = MaterialTheme.typography.titleMedium)
            Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
                Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    SelectionContainer { Text(state.message, style = MaterialTheme.typography.bodyLarge) }
                    if (state.busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Keep OriginDroid open. This may take several minutes.")
                        if (!state.finishing) TextButton(onClick = model::cancel) { Text("Stop and keep progress") }
                    } else {
                        state.plan?.let { plan ->
                            Button(onClick = model::start, modifier = Modifier.fillMaxWidth()) {
                                Text(if (plan.remaining == 0L) "Verify & save offline"
                                    else "Download ${downloadSize(plan.remaining)} & repair")
                            }
                        }
                        if (state.retry) Button(onClick = model::review, modifier = Modifier.fillMaxWidth()) {
                            Text("Check progress offline")
                        }
                        OutlinedButton(onClick = { choose.launch(arrayOf("*/*")) },
                            modifier = Modifier.fillMaxWidth()) {
                            Text(if (state.plan != null || state.complete) "Choose another ZIP" else "Choose X100 ZIP")
                        }
                        if (state.saved) {
                            Text("Select the same original ZIP to resume. Completed chunks stay private until you save the verified ZIP or clear them.")
                            TextButton(onClick = { confirmClear = true }) { Text("Clear saved chunks") }
                        }
                    }
                }
            }
            Text("Your original stays unchanged", style = MaterialTheme.typography.titleMedium)
            Text("Allow 11 GB free. After all checks pass, a new ZIP appears in Downloads/OriginDroid.")
            Text("Only Download contacts sysuptxdl.vivo.com.cn. Wi-Fi only, no uploads. The 52-chunk X100 scan allows 1,026.64 MiB. Other scans stop above 256 MiB.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("For offline inspection only. Never flash this X100 firmware to your phone. Guest launch is disabled in this test.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
