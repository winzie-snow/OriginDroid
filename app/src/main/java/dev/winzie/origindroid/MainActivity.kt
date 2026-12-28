package dev.winzie.origindroid

import android.app.ActivityManager
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            MaterialTheme(colorScheme = colors) { App() }
        }
    }
}

@Composable
private fun Panel(title: String, body: @Composable ColumnScope.() -> Unit) =
    Card(Modifier.fillMaxWidth().animateContentSize(), shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            body()
        }
    }

@Composable
private fun App() {
    val context = LocalContext.current
    val store = remember { Containers(context) }
    val checks = remember { Probe.run().trim().lines() }
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    var containers by remember { mutableStateOf(store.list()) }
    var firmware by remember { mutableStateOf<Firmware?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val runtime: ContainerRuntime = NoRuntime
    val tabs = listOf("Containers", "Firmware", "Device")

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        status = "Reading file. Large archives take a while."
        firmware = null
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { inspect(context, uri) } }
                .onSuccess { firmware = it; status = null }
                .onFailure { status = "Couldn’t read that file: ${it.message}" }
        }
    }

    Scaffold(bottomBar = {
        NavigationBar {
            tabs.forEachIndexed { i, label ->
                NavigationBarItem(selected = tab == i, onClick = { tab = i }, label = { Text(label) }, icon = {})
            }
        }
    }) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { Text(tabs[tab], Modifier.padding(top = 24.dp), style = MaterialTheme.typography.displaySmall) }
            when (tab) {
                0 -> {
                    item { Text(runtime.blocker.orEmpty()) }
                    if (containers.isEmpty()) item { Panel("No containers yet") { Text("Choose a file on the Firmware tab to create one.") } }
                    items(containers, key = { it.id }) { c ->
                        Panel(c.name) {
                            Text("${c.format}, not booted")
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { runtime.start(store.dir(c.id)) }, enabled = runtime.blocker == null) { Text("Start") }
                                TextButton(onClick = { store.delete(c.id); containers = store.list() }) { Text("Delete") }
                            }
                        }
                    }
                }
                1 -> {
                    item { Button(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Choose firmware file") } }
                    status?.let { item { Text(it) } }
                    firmware?.let { f ->
                        item {
                            Panel(f.name) {
                                Text(f.format + if (f.size >= 0) ", ${f.size / 1_048_576} MB" else "")
                                f.details.forEach { Text(it) }
                                Text("Only headers and metadata are read. This doesn’t verify that the file is genuine or bootable.")
                                Button(onClick = { store.create(f); containers = store.list(); tab = 0 }) { Text("Create container") }
                            }
                        }
                    }
                }
                else -> {
                    val memory = ActivityManager.MemoryInfo().also {
                        context.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
                    }
                    item {
                        Panel("${Build.MANUFACTURER} ${Build.MODEL}") {
                            Text("Android ${Build.VERSION.RELEASE}, ${Build.SUPPORTED_ABIS.first()}")
                            Text("RAM: %.1f GB".format(memory.totalMem / 1_073_741_824.0))
                            Text("Free storage: ${StatFs(context.filesDir.path).availableBytes / 1_073_741_824} GB")
                            Text("Display: up to ${context.display.supportedModes.maxOf { it.refreshRate }.toInt()} Hz")
                        }
                    }
                    items(checks) { line ->
                        val (name, result, detail) = line.split("|")
                        Panel("$name: $result") { Text(detail) }
                    }
                    item { Text("Passing these checks doesn’t mean OriginOS can boot on this phone.") }
                }
            }
        }
    }
}
