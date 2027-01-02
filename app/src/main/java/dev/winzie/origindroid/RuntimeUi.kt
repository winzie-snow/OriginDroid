// SPDX-License-Identifier: GPL-3.0-only
package dev.winzie.origindroid

import android.content.ClipData
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ContainerCard(model: GuestModel, state: GuestState, open: () -> Unit, review: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.install(uri)
    }
    val empty = state.stage == Stage.EMPTY
    val importing = state.stage == Stage.IMPORTING
    val progress = importing || state.stage == Stage.PREPARING || state.stage == Stage.STOPPING
    val label = when (state.stage) {
        Stage.EMPTY -> "NEW CONTAINER"
        Stage.IMPORTING -> "IMPORTING"
        Stage.READY -> "READY"
        Stage.PREPARING -> "PREPARING"
        Stage.STARTING -> if (state.aborted) "ZYGOTE CRASH" else "STARTING"
        Stage.MARKER -> "CHECK LAUNCHER"
        Stage.STOPPING -> "STOPPING"
        Stage.FAILED -> "SESSION ENDED"
    }
    Column(Modifier.fillMaxWidth().background(
        Brush.linearGradient(listOf(Color(0xFF192A68), Color(0xFF3C47A7), Color(0xFF5A46AB))),
        RoundedCornerShape(30.dp)).padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, color = Color(0xFFB4F6E7), style = MaterialTheme.typography.labelMedium)
        Text("Android 13", color = Color.White, style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold)
        Text("Waydroid  •  ARM64  •  Native", color = Color(0xFFE0E6FF))
        AnimatedVisibility(visible = progress) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Color(0xFFB4F6E7))
        }
        if (state.detail.isNotBlank()) Text(state.detail, color = Color.White)
        if (empty) Text("Import a trusted .vrom from your phone. Your original file stays in place.",
            color = Color(0xFFE0E6FF))
        if (state.aborted) Text("Zygote aborted. Review the saved logs before retrying.", color = Color(0xFFFFE2B8))
        if (state.logError) Text("Could not save logs. Check free storage.", color = Color(0xFFFFE2B8))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val positive = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF253778))
            when {
                empty -> Button(onClick = { confirm = true }, colors = positive) { Text("Import .vrom") }
                state.canStart -> Button(onClick = { model.start(); open() }, colors = positive) { Text("Start") }
                state.active -> {
                    Button(onClick = open, colors = positive) { Text("View guest") }
                    TextButton(onClick = model::stop, enabled = state.stage != Stage.STOPPING) {
                        Text("Stop", color = Color.White)
                    }
                }
            }
            if (!state.active && state.report.isNotEmpty()) {
                TextButton(onClick = review) { Text("Share logs", color = Color.White) }
            }
        }
        if (state.active && state.report.isNotEmpty()) TextButton(onClick = review) { Text("Share logs", color = Color.White) }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Create container") },
        text = { Text("Select your Android 13 ARM64-only .vrom. The guest shares this app’s permissions. Only use images you trust. Keep about 12 GB free for import, extraction and guest data.") },
        confirmButton = { Button(onClick = {
            confirm = false
            picker.launch(arrayOf("*/*"))
        }) { Text("Choose .vrom") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } }
    )
}

@Composable
internal fun RunningGuest(model: GuestModel, state: GuestState, close: () -> Unit, review: () -> Unit) {
    BackHandler(onBack = close)
    Column(Modifier.fillMaxSize().background(Color(0xFF0A0E1A)).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = close) { Text("Containers", color = Color(0xFFC0D3FF)) }
            Spacer(Modifier.weight(1f))
            Text("Android 13", color = Color.White, fontWeight = FontWeight.SemiBold)
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
            if (state.stage == Stage.STARTING || state.stage == Stage.MARKER) {
                AndroidView(factory = { GuestScreen(it, model.framebuffer, model) },
                    modifier = Modifier.aspectRatio(576f / 1280f))
            }
            if (!state.frames || state.stage == Stage.STOPPING) {
                Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    CircularProgressIndicator(color = Color(0xFFB4F6E7))
                    Text(if (state.stage == Stage.STARTING) "Waiting for the first guest frame…" else state.detail,
                        color = Color.White)
                }
            }
        }
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(when {
                state.logError -> "Could not save logs. Check storage."
                state.aborted -> "Zygote aborted · See logs"
                state.stage == Stage.MARKER -> "Android signaled startup completion. Check touch."
                state.frames -> "Guest display active · Waiting for Android"
                else -> state.detail
            }, color = if (state.aborted) Color(0xFFFFCC94) else Color(0xFFCED6EB),
                style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(enabled = state.report.isNotBlank(), onClick = review) { Text("Share logs", color = Color(0xFFC0D3FF)) }
                Button(enabled = state.stage != Stage.STOPPING, onClick = model::stop) { Text("Stop") }
            }
        }
    }
}

@Composable
internal fun LogDialog(model: GuestModel, report: String, dismiss: () -> Unit) {
    val context = LocalContext.current
    // Freeze the review while new diagnostics arrive, including the actual attachment.
    val snapshot = remember { report }
    val chunks = remember { snapshot.lines().chunked(20).map { it.joinToString("\n") } }
    val scope = rememberCoroutineScope()
    var sending by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("Review startup logs") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Only share with someone you trust. Logs may contain private data.")
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 340.dp)) {
                    items(chunks) { chunk ->
                        SelectionContainer {
                            Text(chunk, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }, confirmButton = {
            Button(enabled = !sending, onClick = {
                sending = true
                scope.launch {
                    try {
                        val uri = withContext(Dispatchers.IO) {
                            check(model.exports.mkdirs() || model.exports.isDirectory)
                            val file = java.io.File.createTempFile("OriginDroid-", ".txt", model.exports)
                            file.writeText(snapshot)
                            FileProvider.getUriForFile(context, context.packageName + ".logs", file)
                        }
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            clipData = ClipData.newRawUri("Startup logs", uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(intent, "Share logs"))
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        Toast.makeText(context, "Unable to share this report", Toast.LENGTH_LONG).show()
                    } finally {
                        sending = false
                    }
                }
            }) { Text("Share logs") }
        }, dismissButton = { TextButton(onClick = dismiss) { Text("Close") } })
}
