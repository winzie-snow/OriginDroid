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
            Text("OriginDroid Test 0.11", style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary)
            Text("Repair Vivo ZIP", style = MaterialTheme.typography.headlineLarge)
            Text("X100 China · PD2309 · 15.1.21.3", style = MaterialTheme.typography.titleMedium)
            Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
                Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    SelectionContainer { Text(state.message, style = MaterialTheme.typography.bodyLarge) }
                    if (state.busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Keep OriginDroid open. This may take several minutes.")
                        if (!state.finishing) TextButton(onClick = model::cancel) { Text("Cancel") }
                    } else {
                        state.offer?.let { offer ->
                            Button(onClick = model::start, modifier = Modifier.fillMaxWidth()) {
                                Text("Download ${offer.amount} & repair")
                            }
                        }
                        OutlinedButton(onClick = { choose.launch(arrayOf("*/*")) },
                            modifier = Modifier.fillMaxWidth()) {
                            Text(if (state.offer != null || state.complete) "Choose another ZIP" else "Choose X100 ZIP")
                        }
                    }
                }
            }
            Text("Your original stays unchanged", style = MaterialTheme.typography.titleMedium)
            Text("Allow 9 GiB free. After all checks pass, a new ZIP appears in Downloads/OriginDroid.")
            Text("Only the repair button contacts Vivo. It downloads the listed total from sysuptxdl.vivo.com.cn, up to 256 MiB. Your files stay on this phone.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("For offline inspection only. Never flash this X100 firmware to your phone. Guest launch is disabled in this test.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
