package com.orewatokyo.buildbuddy

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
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
import androidx.compose.ui.platform.LocalView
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

private data class Step(val name: String, val state: String)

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
    val view = LocalView.current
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
    var search by remember { mutableStateOf("") }
    var zip by remember { mutableStateOf<Uri?>(null) }
    var message by remember { mutableStateOf("") }
    var steps by remember { mutableStateOf(emptyList<Step>()) }
    var errors by remember { mutableStateOf("") }
    var apk by remember { mutableStateOf<File?>(null) }
    var busy by remember { mutableStateOf(false) }
    var seconds by remember { mutableStateOf(0) }
    val zipName = remember(zip) { zip?.let { ctx.nameOf(it) } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) zip = it }

    LaunchedEffect(shared) { if (shared != null) zip = shared }
    LaunchedEffect(token, reload) {
        if (token.isNotEmpty()) runCatching { withContext(Dispatchers.IO) { GitHub(token).repos() } }
            .onSuccess { repos = it }.onFailure { message = it.message ?: "Could not load repos" }
    }
    LaunchedEffect(busy) {
        if (busy) {
            seconds = 0
            while (true) { delay(1000); seconds++ }
        }
    }

    suspend fun build(uri: Uri) {
        val gh = GitHub(token)
        val target = repo
        errors = ""; apk = null; steps = emptyList(); message = "Uploading…"
        val before = withContext(Dispatchers.IO) {
            val last = gh.runs(target).maxOfOrNull { it.getLong("id") } ?: 0L
            val bytes = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            gh.upload(target, ctx.nameOf(uri), bytes)
            last
        }
        message = "Uploaded. Waiting for the workflow…"
        var quiet = 0
        repeat(180) { tick ->
            delay(10_000)
            val runs = withContext(Dispatchers.IO) { runCatching { gh.runs(target) }.getOrNull() }
                ?.filter { it.getLong("id") > before } ?: return@repeat
            if (runs.isEmpty()) {
                check(tick < 18) { "No workflow started. Check the repo's Actions tab." }
                return@repeat
            }
            message = "Building…"
            steps = runs.reversed().map {
                Step(it.getString("name"), if (it.isNull("conclusion")) it.getString("status") else it.getString("conclusion"))
            }
            // three quiet checks, so a build started by the unzip step isn't missed
            quiet = if (runs.all { it.getString("status") == "completed" }) quiet + 1 else 0
            if (quiet < 3) return@repeat
            val bad = runs.firstOrNull { it.getString("conclusion") !in listOf("success", "skipped") }
            message = if (bad != null) "Build failed" else "Build passed"
            withContext(Dispatchers.IO) {
                if (bad != null) errors = gh.errors(target, bad.getLong("id"))
                else apk = runs.firstNotNullOfOrNull { gh.apk(target, it.getLong("id"), ctx.cacheDir) }
            }
            return
        }
        message = "Stopped watching after 30 minutes."
    }

    Column(
        Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Image(painterResource(R.drawable.ic_fg), null, Modifier.size(60.dp).clip(RoundedCornerShape(16.dp)).background(Surf))
            Column {
                Text("Build Buddy", style = MaterialTheme.typography.headlineMedium)
                Text("Zip in, APK out", color = Muted)
            }
        }
        if (token.isEmpty()) {
            Panel {
                Text("Connect GitHub", style = MaterialTheme.typography.titleLarge)
                Text("Use a fine-grained token with Contents (read and write) and Actions (read).", color = Muted)
                OutlinedButton({
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/settings/personal-access-tokens/new")))
                }, Modifier.fillMaxWidth()) { Text("Create a token") }
                OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), label = { Text("Paste token") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation())
                Button({
                    token = draft.trim(); draft = ""; message = ""
                    prefs.edit().putString("token", Vault.seal(token)).apply()
                }, Modifier.fillMaxWidth(), enabled = draft.isNotBlank()) { Text("Connect") }
            }
        } else {
            Choice("1 · Repository", repo.ifEmpty { null }, "Tap to choose", !busy) { search = ""; choosing = true }
            Choice("2 · Zip file", zipName, "Tap to choose, or share a zip here", !busy) {
                picker.launch(arrayOf("application/zip", "application/x-zip-compressed"))
            }
            Button({
                val uri = zip ?: return@Button
                scope.launch {
                    busy = true; view.keepScreenOn = true
                    try { build(uri) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { message = e.message ?: "Something went wrong" }
                    finally { busy = false; view.keepScreenOn = false }
                }
            }, Modifier.fillMaxWidth().height(56.dp), enabled = !busy && repo.isNotEmpty() && zip != null) {
                Text(if (busy) "Working… %d:%02d".format(seconds / 60, seconds % 60) else "Push and build")
            }
            if (message.isNotEmpty()) Panel {
                Text(message, style = MaterialTheme.typography.titleMedium, color = when (message) {
                    "Build passed" -> Green
                    "Build failed" -> Red
                    else -> Ink
                })
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                steps.forEach { s ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        when (s.state) {
                            "success" -> Text("✓", color = Green)
                            "failure", "cancelled", "timed_out", "startup_failure" -> Text("✕", color = Red)
                            "skipped" -> Text("–", color = Muted)
                            else -> CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        }
                        Text(s.name, Modifier.weight(1f))
                        Text(s.state.replace('_', ' '), color = Muted)
                    }
                }
                apk?.let { file -> Button({ ctx.install(file) }, Modifier.fillMaxWidth()) { Text("Install APK") } }
            }
            if (errors.isNotEmpty()) Panel {
                Text("Errors", color = Red, style = MaterialTheme.typography.titleMedium)
                OutlinedButton({ clipboard.setText(AnnotatedString(errors)) }) { Text("Copy all") }
                SelectionContainer { Text(errors, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
            }
            TextButton({ removing = true }, enabled = !busy) { Text("Remove token · v0.2", color = Muted) }
        }
    }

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
                removing = false; token = ""; repos = emptyList(); message = ""; errors = ""
                prefs.edit().remove("token").apply()
            }) { Text("Remove") }
        }
    )
}
