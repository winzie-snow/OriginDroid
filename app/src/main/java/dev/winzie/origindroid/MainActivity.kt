package dev.winzie.origindroid

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.compose.ui.platform.LocalView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    private val model by viewModels<GuestModel>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            MaterialTheme(colorScheme = colors) { App(model) }
        }
    }
}

@Composable
private fun Panel(title: String, body: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            body()
        }
    }
}

@Composable
private fun DeviceCard(report: List<Pair<String, String>>) {
    val context = LocalContext.current
    Column(
        Modifier.fillMaxWidth().background(
            Brush.linearGradient(listOf(Color(0xFF263474), Color(0xFF3F58BA))), RoundedCornerShape(26.dp)
        ).padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("HOST DEVICE", color = Color(0xFFABF5E1), style = MaterialTheme.typography.labelMedium)
        Text(report.first().second, color = Color.White, style = MaterialTheme.typography.headlineSmall)
        Text("Android ${Build.VERSION.RELEASE}   ·   API ${Build.VERSION.SDK_INT}", color = Color.White)
        Button(
            onClick = {
                val text = report.joinToString("\n", prefix = "OriginDroid • Host report\n") { "${it.first}: ${it.second}" }
                context.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("OriginDroid report", text))
                if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Report copied", Toast.LENGTH_SHORT).show()
            },
            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF263474))
        ) { Text("Copy device report") }
    }
}

@Composable
private fun App(model: GuestModel) {
    val context = LocalContext.current
    val store = remember { Containers(context) }
    val report = remember { deviceReport(context) }
    val scope = rememberCoroutineScope()
    val label = remember(context) { context.applicationInfo.loadLabel(context.packageManager).toString() }
    var tab by rememberSaveable { mutableIntStateOf(if (context.packageName.endsWith(".test38")) 1 else 2) }
    var containers by remember { mutableStateOf<List<Container>>(emptyList()) }
    var firmware by remember { mutableStateOf<Firmware?>(null) }
    var selected by remember { mutableStateOf<Uri?>(null) }
    var checkJob by remember { mutableStateOf<Job?>(null) }
    val checkStatus = remember { MutableStateFlow("") }
    val status by checkStatus.collectAsState()
    var pendingDelete by remember { mutableStateOf<Container?>(null) }
    var busy by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val guest by model.state.collectAsState()
    var screen by rememberSaveable { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf(false) }
    val view = LocalView.current
    DisposableEffect(guest.active, guest.stage == Stage.IMPORTING, checkJob != null) {
        view.keepScreenOn = guest.active || guest.stage == Stage.IMPORTING || checkJob != null
        onDispose { view.keepScreenOn = false }
    }
    LaunchedEffect(guest.active) { if (!guest.active) screen = false }
    if (reviewing) LogDialog(model, guest.report) { reviewing = false }
    val tabs = listOf("Device", "Firmware", "Containers")
    val icons = listOf(R.drawable.ic_device, R.drawable.ic_firmware, R.drawable.ic_containers)

    LaunchedEffect(store) { containers = withContext(Dispatchers.IO) { store.list() } }

    fun changeRecords(action: () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                containers = withContext(Dispatchers.IO) { action(); store.list() }
                firmware = null
                tab = 2
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                snackbar.showSnackbar("Can’t update saved records. Check available storage.")
            } finally {
                busy = false
            }
        }
    }

    fun checkImages(document: Uri, inventory: Boolean = false, trial: TrialSource? = null,
                    art: Boolean = false, binder: Boolean = false, framework: Boolean = false,
                    zygote: ZygoteMode? = null) {
        if (busy) return
        if (trial != null && (guest.active || guest.stage == Stage.IMPORTING)) return
        val original = firmware ?: return
        busy = true
        checkStatus.value = "Reading the selected file…"
        checkJob = scope.launch {
            try {
                val checked = withContext(Dispatchers.IO) {
                    val show: (String) -> Unit = { message ->
                        ensureActive()
                        checkStatus.value = message
                    }
                    if (!inventory && trial == null) inspect(context, document, show)
                    else {
                        val fd = requireNotNull(context.contentResolver.openFileDescriptor(document, "r"))
                        val lines = ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                            when {
                                trial == null -> Inventory.inspect(input.channel, context.cacheDir, show)
                                original.preview.trialSource != trial ||
                                    context.packageName != "dev.winzie.origindroid.runtime.test38" ||
                                    android.system.Os.getuid() != android.system.Os.geteuid() ||
                                    android.system.Os.getuid() % 100000 !in 10000..19999 ||
                                    !android.os.Process.is64Bit() || "arm64-v8a" !in Build.SUPPORTED_64_BIT_ABIS ->
                                    listOf("Stopped · this test requires the ordinary ARM64 app identity.")
                                else -> {
                                    val probe = if (art || binder) context.assets.open("origin-probe.dex").use {
                                        it.readBytes()
                                    } else null
                                    val client = if (binder) context.assets.open("origin-binder").use {
                                        it.readBytes()
                                    } else null
                                    val supervisor = zygote?.let { mode ->
                                        ZygoteRequest(mode, context.assets.open("origin-zygote").use { it.readBytes() })
                                    }
                                    Arm64Trial.run(input.channel, context.noBackupFilesDir, trial,
                                        File(context.applicationInfo.nativeLibraryDir), show, probe, client, framework, supervisor)
                                }
                            }
                        }
                        original.copy(preview = original.preview.copy(details = lines))
                    }
                }
                firmware = checked
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                snackbar.showSnackbar("Couldn’t check the images. Select the local ZIP again.")
            } finally {
                checkJob = null
                busy = false
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        selected = uri
        firmware = null
        busy = true
        scope.launch {
            try {
                firmware = withContext(Dispatchers.IO) { inspect(context, uri) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                snackbar.showSnackbar("Can’t preview that file. Try a local, unencrypted package.")
            } finally {
                busy = false
            }
        }
    }

    pendingDelete?.let { record ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Remove this record?") },
            text = { Text("The original file will stay on your device.") },
            confirmButton = { TextButton(onClick = {
                pendingDelete = null
                changeRecords { store.delete(record.id) }
            }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } }
        )
    }

    if (screen && guest.active) {
        RunningGuest(model, guest, close = { screen = false }, review = { reviewing = true })
        return
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, bottomBar = {
        NavigationBar {
            tabs.forEachIndexed { i, label ->
                NavigationBarItem(selected = tab == i, onClick = { tab = i }, enabled = checkJob == null || i == tab,
                    label = { Text(label) }, icon = { Icon(painterResource(icons[i]), null) })
            }
        }
    }) { padding ->
        key(tab) {
            LazyColumn(
                Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item {
                    Text(label, style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary)
                    Text(tabs[tab], style = MaterialTheme.typography.displaySmall)
                }
                when (tab) {
                    0 -> {
                        item { DeviceCard(report) }
                        item {
                            Panel("Host details") {
                                report.drop(2).forEach { (name, value) ->
                                    HorizontalDivider()
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Text(name, Modifier.weight(0.43f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(value, Modifier.weight(0.57f), textAlign = TextAlign.End)
                                    }
                                }
                            }
                        }
                        item { Text("This report describes the host phone. This test targets a native Android 13 guest. OriginOS 5 is a later milestone.") }
                    }
                    1 -> {
                        item {
                            Panel("Inspect a local file") {
                                Text("Choose the repaired X100 ZIP or the Android 15 QPR2 ARM64 AOSP ZIP. Selecting a file only previews it.")
                                Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Choose firmware file") }
                                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                                if (checkJob != null) {
                                    Text(status)
                                    TextButton(onClick = { checkJob?.cancel() }) { Text("Cancel check") }
                                } else if (selected != null) {
                                    firmware?.preview?.trialSource?.let { source ->
                                        val available = !guest.active && guest.stage != Stage.IMPORTING
                                        Text("Run the preload test to load guest classes and resources before checking both Zygote sockets. The original Zygote test defers preload. Both run the framework checks first and stop before app launch. Keep this screen open with 12 GB free.")
                                        if (!available) Text("Finish importing or stop Android 13 first.")
                                        Button(onClick = { selected?.let { checkImages(it, trial = source, binder = true, framework = true, zygote = ZygoteMode.EAGER) } },
                                            enabled = !busy && available) { Text("Run preload test") }
                                        OutlinedButton(onClick = { selected?.let { checkImages(it, trial = source, binder = true, framework = true, zygote = ZygoteMode.LAZY) } },
                                            enabled = !busy && available) { Text("Run Zygote test") }
                                        OutlinedButton(onClick = { selected?.let { checkImages(it, trial = source, binder = true, framework = true) } },
                                            enabled = !busy && available) { Text("Run framework test") }
                                        OutlinedButton(onClick = { selected?.let { checkImages(it, trial = source, binder = true) } },
                                            enabled = !busy && available) { Text("Run Binder test") }
                                        OutlinedButton(onClick = { selected?.let { checkImages(it, trial = source, art = true) } },
                                            enabled = !busy && available) { Text("Run ART test") }
                                        OutlinedButton(onClick = { selected?.let { checkImages(it, trial = source) } },
                                            enabled = !busy && available) { Text("Run ARM64 test") }
                                    }
                                    if (firmware?.preview?.canListFiles == true) {
                                        Text("Check startup files offline without running them. Raw system.img files support inspection only.")
                                        OutlinedButton(onClick = { selected?.let { checkImages(it, inventory = true) } }, enabled = !busy) {
                                            Text("Check Android runtime")
                                        }
                                    }
                                    if (firmware?.preview?.canVerify == true) {
                                        OutlinedButton(onClick = { selected?.let { checkImages(it) } }, enabled = !busy) {
                                            Text("Check image hashes")
                                        }
                                    }
                                }
                            }
                        }
                        firmware?.let { f ->
                            item {
                                Panel(f.name) {
                                    Text(f.preview.format + if (f.size >= 0) " • ${f.size / 1_048_576} MiB" else "")
                                    if (f.preview.details.isNotEmpty()) {
                                        TextButton(enabled = !busy, onClick = {
                                            val text = f.preview.details.joinToString("\n")
                                            context.getSystemService(ClipboardManager::class.java)
                                                ?.setPrimaryClip(ClipData.newPlainText("Firmware preview", text))
                                            if (Build.VERSION.SDK_INT < 33)
                                                Toast.makeText(context, "Preview copied", Toast.LENGTH_SHORT).show()
                                        }) { Text("Copy preview") }
                                        Text(f.preview.details.joinToString("\n"))
                                    }
                                    if (f.preview.recognised) {
                                        Text("Saving keeps only the name and format. It won’t install or start this firmware.")
                                        Button(onClick = { changeRecords { store.create(f) } }, enabled = !busy) {
                                            Text("Save firmware record")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    else -> {
                        item { ContainerCard(model, guest, open = { screen = true }, review = { reviewing = true }) }
                        item { Text("This test supports Android 13 only. Vivo firmware can be inspected on the Firmware tab.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        if (containers.isNotEmpty()) item { Text("Firmware records", style = MaterialTheme.typography.titleLarge) }
                        items(containers, key = { it.id }) { record ->
                            Panel(record.name) {
                                Text(record.format)
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("Preview only", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    TextButton(onClick = { pendingDelete = record }, enabled = !busy) { Text("Remove") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
