package com.orewatokyo.buildbuddy

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import java.io.File

class MainActivity : ComponentActivity() {
    private var shared by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        read(intent)
        setContent {
            MaterialTheme(darkColorScheme(primary = Color(0xFF7FE3D4), background = Color(0xFF101A30))) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { App(shared) }
            }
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
    val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "upload"
    return if (name.endsWith(".zip")) name else "$name.zip"
}

private fun Context.install(apk: File) {
    val uri = FileProvider.getUriForFile(this, "$packageName.files", apk)
    startActivity(Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
}

@Composable
fun App(shared: Uri?) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val prefs = remember { ctx.getSharedPreferences("bb", Context.MODE_PRIVATE) }
    var token by remember { mutableStateOf(Vault.unseal(prefs.getString("token", "")!!)) }
    var draft by remember { mutableStateOf("") }
    var repo by remember { mutableStateOf(prefs.getString("repo", "")!!) }
    var repos by remember { mutableStateOf(emptyList<String>()) }
    var menu by remember { mutableStateOf(false) }
    var zip by remember { mutableStateOf<Uri?>(null) }
    var status by remember { mutableStateOf("") }
    var errors by remember { mutableStateOf("") }
    var apk by remember { mutableStateOf<File?>(null) }
    var busy by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) zip = it }

    LaunchedEffect(shared) { if (shared != null) zip = shared }
    LaunchedEffect(token) {
        if (token.isNotEmpty()) runCatching { withContext(Dispatchers.IO) { GitHub(token).repos() } }
            .onSuccess { repos = it }.onFailure { status = it.message ?: "Could not load repos" }
    }

    suspend fun build(uri: Uri) {
        val gh = GitHub(token)
        val target = repo
        errors = ""; apk = null; status = "Uploading…"
        val before = withContext(Dispatchers.IO) {
            val last = gh.runs(target).maxOfOrNull { it.getLong("id") } ?: 0L
            val bytes = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            gh.upload(target, ctx.nameOf(uri), bytes)
            last
        }
        status = "Uploaded. Waiting for the workflow…"
        var quiet = 0
        repeat(180) { tick ->
            delay(10_000)
            // one dropped request shouldn't end the watch
            val runs = withContext(Dispatchers.IO) { runCatching { gh.runs(target) }.getOrNull() }
                ?.filter { it.getLong("id") > before } ?: return@repeat
            if (runs.isEmpty()) {
                check(tick < 18) { "No workflow started. Check the repo's Actions tab." }
                return@repeat
            }
            status = runs.joinToString("\n") {
                it.getString("name") + ": " + if (it.isNull("conclusion")) it.getString("status") else it.getString("conclusion")
            }
            // wait three quiet checks, so a build started by the unzip step isn't missed
            quiet = if (runs.all { it.getString("status") == "completed" }) quiet + 1 else 0
            if (quiet < 3) return@repeat
            val bad = runs.firstOrNull { it.getString("conclusion") !in listOf("success", "skipped") }
            withContext(Dispatchers.IO) {
                if (bad != null) {
                    errors = gh.errors(target, bad.getLong("id"))
                } else {
                    apk = runs.firstNotNullOfOrNull { gh.apk(target, it.getLong("id"), ctx.cacheDir) }
                }
            }
            status += if (bad != null) "\n\n❌ Build failed" else "\n\n✅ Build passed"
            return
        }
        status += "\n\nStopped watching after 30 minutes."
    }

    Column(
        Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Build Buddy", style = MaterialTheme.typography.headlineMedium)
        if (token.isEmpty()) {
            Text("Paste a fine-grained GitHub token with Contents (read and write) and Actions (read).")
            OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), label = { Text("Token") },
                singleLine = true, visualTransformation = PasswordVisualTransformation())
            Button({
                token = draft.trim(); draft = ""
                prefs.edit().putString("token", Vault.seal(token)).apply()
            }, enabled = draft.isNotBlank()) { Text("Save token") }
        } else {
            Box {
                OutlinedButton({ menu = true }, Modifier.fillMaxWidth(), enabled = !busy) {
                    Text(repo.ifEmpty { "Choose a repo" })
                }
                DropdownMenu(menu, { menu = false }) {
                    repos.forEach { r ->
                        DropdownMenuItem({ Text(r) }, { repo = r; menu = false; prefs.edit().putString("repo", r).apply() })
                    }
                }
            }
            OutlinedButton({ picker.launch(arrayOf("application/zip", "application/x-zip-compressed")) },
                Modifier.fillMaxWidth(), enabled = !busy) {
                Text(zip?.let { ctx.nameOf(it) } ?: "Choose a zip")
            }
            Button({
                val uri = zip ?: return@Button
                scope.launch {
                    busy = true; view.keepScreenOn = true
                    try { build(uri) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { status = e.message ?: "Something went wrong" }
                    finally { busy = false; view.keepScreenOn = false }
                }
            }, Modifier.fillMaxWidth(), enabled = !busy && repo.isNotEmpty() && zip != null) { Text("Push and build") }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(status)
            apk?.let { file -> Button({ ctx.install(file) }, Modifier.fillMaxWidth()) { Text("Install APK") } }
            if (errors.isNotEmpty()) {
                Button({ clipboard.setText(AnnotatedString(errors)) }) { Text("Copy errors") }
                SelectionContainer { Text(errors, style = MaterialTheme.typography.bodySmall) }
            }
            TextButton({ token = ""; repos = emptyList(); prefs.edit().remove("token").apply() }, enabled = !busy) {
                Text("Remove token")
            }
        }
    }
}
