package com.orewatokyo.buildbuddy

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import java.io.File

private val Navy = Color(0xFF101A30)
private val Surf = Color(0xFF1B2A4A)
private val Ink = Color(0xFFEAF2FF)
private val Muted = Color(0xFFA9B8D6)
private val Teal = Color(0xFF7FE3D4)
private val Green = Color(0xFF35C46A)
private val Red = Color(0xFFFF7B7B)

class MainActivity : ComponentActivity() {
    private var shared by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        super.onCreate(savedInstanceState)
        read(intent)
        setContent {
            val colors = darkColorScheme(
                primary = Teal, onPrimary = Navy, background = Navy, onBackground = Ink,
                surface = Surf, onSurface = Ink, onSurfaceVariant = Muted,
                surfaceContainer = Surf, surfaceContainerHigh = Surf, outline = Color(0xFF4A5E8A)
            )
            MaterialTheme(colors) { Surface(Modifier.fillMaxSize(), color = Navy, contentColor = Ink) { App(shared) } }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        read(intent)
    }

    @Suppress("DEPRECATION")
    private fun read(i: Intent) {
        if (i.action == Intent.ACTION_SEND) shared = i.getParcelableExtra(Intent.EXTRA_STREAM)
    }
}

private fun Context.nameOf(uri: Uri): String {
    val name = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: "upload"
    return if (name.endsWith(".zip")) name else "$name.zip"
}

private fun Context.install(apk: File) {
    val uri = FileProvider.getUriForFile(this, "$packageName.files", apk)
    startActivity(Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
}

@Composable
private fun Panel(onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val base = Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Surf)
    Column(
        (if (onClick != null) base.clickable(onClick = onClick) else base).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), content = content
    )
}

@Composable
private fun Choice(label: String, value: String?, hint: String, enabled: Boolean, onClick: () -> Unit) {
    Panel(if (enabled) onClick else null) {
        Text(label, color = Teal, style = MaterialTheme.typography.labelLarge)
        Text(value ?: hint, color = if (value == null) Muted else Ink, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun App(shared: Uri?) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ctx.getSharedPreferences("bb", Context.MODE_PRIVATE) }
    var token by remember { mutableStateOf(Vault.unseal(prefs.getString("token", "")!!)) }
    var draft by remember { mutableStateOf("") }
    var repo by remember { mutableStateOf(prefs.getString("repo", "")!!) }
    var repos by remember { mutableStateOf(emptyList<String>()) }
    var reload by remember { mutableStateOf(0) }
    var choosing by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var setup by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf<Uri?>(null) }
    var picks by remember { mutableStateOf(0) }
    var info by remember { mutableStateOf<ZipInfo?>(null) }
    var showFiles by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf<List<Run>?>(null) }
    var seconds by remember { mutableStateOf(0L) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) { picked = it; picks++ }
    }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    fun io(block: (GitHub) -> Unit) {
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { block(GitHub(token)) } }
                .onFailure { Watch.message = it.message ?: "Something went wrong" }
        }
    }

    LaunchedEffect(Unit) { if (Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS) }
    LaunchedEffect(shared) { if (shared != null) { picked = shared; picks++ } }
    LaunchedEffect(picks) {
        val uri = picked ?: return@LaunchedEffect
        info = null; showFiles = false
        info = withContext(Dispatchers.IO) {
            runCatching { inspect(ctx.nameOf(uri), ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }) }.getOrNull()
        }
        if (info == null) Watch.message = "Couldn't read that zip"
    }
    LaunchedEffect(token, reload) {
        if (token.isNotEmpty()) runCatching { withContext(Dispatchers.IO) { GitHub(token).repos() } }
            .onSuccess { repos = it }.onFailure { Watch.message = it.message ?: "Could not load repos" }
    }
    LaunchedEffect(Watch.busy) {
        while (Watch.busy) {
            seconds = (SystemClock.elapsedRealtime() - Watch.started) / 1000
            delay(1000)
        }
    }

    Column(
        Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Image(painterResource(R.drawable.ic_fg), null, Modifier.size(60.dp).clip(RoundedCornerShape(16.dp)).background(Surf))
            Column {
                Text("Build Buddy", style = MaterialTheme.typography.headlineMedium)
                Text("Zip in, APK out · v0.3", color = Muted)
            }
        }
        if (token.isEmpty()) {
            Panel {
                Text("Connect GitHub", style = MaterialTheme.typography.titleLarge)
                Text("Token needs read and write for Contents, Actions and Workflows.", color = Muted)
                OutlinedButton({
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/settings/personal-access-tokens/new")))
                }, Modifier.fillMaxWidth()) { Text("Create a token") }
                OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), label = { Text("Paste token") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation())
                Button({
                    token = draft.trim(); draft = ""; Watch.message = ""
                    prefs.edit().putString("token", Vault.seal(token)).apply()
                }, Modifier.fillMaxWidth(), enabled = draft.isNotBlank()) { Text("Connect") }
            }
        } else {
            Choice("1 · Repository", repo.ifEmpty { null }, "Tap to choose", !Watch.busy) { search = ""; choosing = true }
            Choice("2 · Zip file", info?.name, "Tap to choose, or share a zip here", !Watch.busy) {
                picker.launch(arrayOf("application/zip", "application/x-zip-compressed"))
            }
            info?.let { z ->
                Panel {
                    Text("Zip check: ${z.files.size} files, ${z.bytes.size / 1024} KB")
                    if (z.warnings.isEmpty()) Text("✓ No problems found", color = Green)
                    z.warnings.forEach { Text("! $it", color = Red) }
                    TextButton({ showFiles = !showFiles }) { Text(if (showFiles) "Hide files" else "Show files") }
                    if (showFiles) Text(z.files.take(200).joinToString("\n"), fontSize = 12.sp, color = Muted)
                }
            }
            Button({ info?.let { Watch.start(ctx, repo, upload = it) } }, Modifier.fillMaxWidth().height(56.dp),
                enabled = !Watch.busy && repo.isNotEmpty() && info?.files?.isNotEmpty() == true) {
                Text(when {
                    Watch.busy -> "Working… %d:%02d".format(seconds / 60, seconds % 60)
                    info?.warnings?.isNotEmpty() == true -> "Push anyway"
                    else -> "Push and build"
                })
            }
            if (Watch.message.isNotEmpty()) Panel {
                Text(Watch.message, style = MaterialTheme.typography.titleMedium, color = when (Watch.message) {
                    "Build passed" -> Green
                    "Build failed" -> Red
                    else -> Ink
                })
                if (Watch.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Watch.runs.forEach { r ->
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(r.name, Modifier.weight(1f))
                        Text(r.state.replace('_', ' '), color = when (r.state) {
                            "success" -> Green
                            "failure" -> Red
                            else -> Muted
                        })
                    }
                }
                val active = Watch.runs.filter { !it.done }
                if (Watch.busy && active.isNotEmpty()) OutlinedButton({
                    val target = Watch.repo
                    io { gh -> active.forEach { gh.cancel(target, it.id) } }
                }) { Text("Cancel build") }
                val failed = Watch.runs.filter { it.done && it.state != "success" && it.state != "skipped" }
                if (!Watch.busy && failed.isNotEmpty()) OutlinedButton({
                    Watch.start(ctx, Watch.repo, rerun = failed)
                }) { Text("Re-run failed") }
                Watch.apk?.let { file -> Button({ ctx.install(file) }, Modifier.fillMaxWidth()) { Text("Install APK") } }
            }
            if (Watch.errors.isNotEmpty()) Panel {
                Text("Errors", color = Red, style = MaterialTheme.typography.titleMedium)
                OutlinedButton({ clipboard.setText(AnnotatedString(Watch.errors)) }) { Text("Copy all") }
                SelectionContainer { Text(Watch.errors, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
            }
            OutlinedButton({
                val target = repo
                io { history = it.runs(target) }
            }, Modifier.fillMaxWidth(), enabled = repo.isNotEmpty()) { Text("Build history") }
            OutlinedButton({ setup = true }, Modifier.fillMaxWidth(), enabled = repo.isNotEmpty() && !Watch.busy) { Text("Set up this repo") }
            TextButton({ removing = true }, enabled = !Watch.busy) { Text("Remove token", color = Muted) }
        }
    }

    history?.let { list ->
        AlertDialog(
            onDismissRequest = { history = null },
            title = { Text("Build history") },
            confirmButton = { TextButton({ history = null }) { Text("Close") } },
            text = {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(list) { r ->
                        Column(Modifier.padding(vertical = 8.dp)) {
                            Text("#${r.number} ${r.name}")
                            Text("${r.state} · ${r.created}", color = Muted, fontSize = 12.sp)
                            Row {
                                val target = repo
                                if (!r.done) TextButton({ history = null; io { it.cancel(target, r.id) } }) { Text("Cancel") }
                                else if (r.state == "success") TextButton({
                                    history = null
                                    if (!Watch.busy) { Watch.runs = emptyList(); Watch.errors = ""; Watch.apk = null; Watch.message = "Downloading…" }
                                    io {
                                        Watch.apk = it.apk(target, r.id, ctx.cacheDir)
                                        Watch.message = if (Watch.apk != null) "APK ready" else "No APK kept for this run"
                                    }
                                }, enabled = !Watch.busy) { Text("Get APK") }
                                else {
                                    TextButton({ history = null; io { Watch.errors = it.errors(target, r.id) } }, enabled = !Watch.busy) { Text("Errors") }
                                    TextButton({ history = null; Watch.start(ctx, target, rerun = listOf(r)) }, enabled = !Watch.busy) { Text("Re-run") }
                                }
                            }
                        }
                    }
                }
            }
        )
    }

    if (setup) AlertDialog(
        onDismissRequest = { setup = false },
        title = { Text("Set up $repo?") },
        text = { Text("Adds unzip.yml and build.yml for an Android project with an app/ folder. Existing files are left alone.") },
        dismissButton = { TextButton({ setup = false }) { Text("Cancel") } },
        confirmButton = {
            TextButton({
                setup = false
                val target = repo
                io { gh ->
                    Watch.message = listOf("build.yml", "unzip.yml").joinToString("\n") { name ->
                        val path = ".github/workflows/$name"
                        if (gh.exists(target, path)) "$name already there"
                        else {
                            gh.upload(target, path, ctx.assets.open(name).use { it.readBytes() })
                            "$name added"
                        }
                    }
                }
            }) { Text("Add files") }
        }
    )

    if (choosing) AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text("Choose a repo") },
        confirmButton = { TextButton({ choosing = false }) { Text("Close") } },
        dismissButton = { TextButton({ reload++ }) { Text("Reload") } },
        text = {
            Column {
                OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("Search") }, singleLine = true)
                if (repos.isEmpty()) Text("No repos loaded yet.", Modifier.padding(top = 12.dp))
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(repos.filter { it.contains(search, ignoreCase = true) }) { r ->
                        Text(r, Modifier.fillMaxWidth().clickable {
                            repo = r; choosing = false
                            prefs.edit().putString("repo", r).apply()
                        }.padding(vertical = 14.dp))
                    }
                }
            }
        }
    )

    if (removing) AlertDialog(
        onDismissRequest = { removing = false },
        title = { Text("Remove token?") },
        text = { Text("You'll need to paste it again to build.") },
        dismissButton = { TextButton({ removing = false }) { Text("Cancel") } },
        confirmButton = {
            TextButton({
                removing = false; token = ""; repos = emptyList(); Watch.message = ""; Watch.errors = ""
                prefs.edit().remove("token").apply()
            }) { Text("Remove") }
        }
    )
}
