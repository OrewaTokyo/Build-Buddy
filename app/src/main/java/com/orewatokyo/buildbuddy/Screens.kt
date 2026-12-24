package com.orewatokyo.buildbuddy

import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import java.time.LocalDate
import java.time.temporal.ChronoUnit

private const val TOKEN_URL = "https://github.com/settings/personal-access-tokens/new" +
    "?name=Build+Buddy&expires_in=90&contents=write&actions=write&workflows=write"

private fun stateColor(state: String) = when (state) {
    "success" -> Green
    "failure", "startup_failure", "timed_out" -> Red
    else -> Muted
}

private fun CoroutineScope.io(block: (GitHub) -> Unit) = launch {
    runCatching { withContext(Dispatchers.IO) { block(GitHub(Session.token)) } }
        .onFailure { Watch.message = it.message ?: "Something went wrong" }
}

@Composable
fun BuildTab(openSettings: () -> Unit) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var choosing by remember { mutableStateOf(false) }
    var branches by remember { mutableStateOf<List<String>?>(null) }
    var search by remember { mutableStateOf("") }
    var showFiles by remember { mutableStateOf(false) }
    var commit by remember { mutableStateOf("") }
    var flows by remember { mutableStateOf<List<Pair<Long, String>>?>(null) }
    var seconds by remember { mutableStateOf(0L) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) scope.launch { ctx.readZip(it) }
    }
    LaunchedEffect(Watch.busy) {
        while (Watch.busy) {
            seconds = (SystemClock.elapsedRealtime() - Watch.started) / 1000
            delay(1000)
        }
    }

    Title("Build")
    if (Session.token.isEmpty()) {
        Panel {
            Text("Connect your GitHub account to start.")
            Button(openSettings, Modifier.fillMaxWidth()) { Text("Open Settings") }
        }
        return
    }
    Panel(if (Watch.busy) null else ({ search = ""; choosing = true })) {
        Text("Repository", color = Teal, style = MaterialTheme.typography.labelLarge)
        Text(Session.repo.ifEmpty { "Tap to choose" }, style = MaterialTheme.typography.titleMedium)
    }
    if (Session.repo.isNotEmpty()) Panel(if (Watch.busy) null else ({
        val target = Session.repo
        scope.io { branches = it.branches(target) }
    })) {
        Text("Branch", color = Teal, style = MaterialTheme.typography.labelLarge)
        Text(Session.branch.ifEmpty { "Default branch" }, style = MaterialTheme.typography.titleMedium)
    }
    branches?.let { names ->
        AlertDialog(
            onDismissRequest = { branches = null },
            title = { Text("Choose a branch") },
            confirmButton = { TextButton({ branches = null }) { Text("Close") } },
            text = {
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(listOf("") + names) { b ->
                        Text(b.ifEmpty { "Default branch" }, Modifier.fillMaxWidth().clickable {
                            Session.branch = b; Session.dir = ""; Session.open = null; branches = null
                            ctx.prefs.edit().putString("branch", b).apply()
                        }.padding(vertical = 14.dp))
                    }
                }
            }
        )
    }
    Panel(if (Watch.busy) null else ({
        (ctx as MainActivity).external = true
        picker.launch(arrayOf("application/zip", "application/x-zip-compressed"))
    })) {
        Text("Zip file", color = Teal, style = MaterialTheme.typography.labelLarge)
        Text(Session.zip?.name ?: "Tap to choose, or share a zip here", style = MaterialTheme.typography.titleMedium)
        Session.zip?.let { z ->
            Text("${z.files.size} files · ${z.bytes.size / 1024} KB", color = Muted)
            if (z.warnings.isEmpty()) Text("✓ No problems found", color = Green)
            z.warnings.forEach { Text("! $it", color = Red) }
            TextButton({ showFiles = !showFiles }) { Text(if (showFiles) "Hide files" else "Show files") }
            if (showFiles) Text(z.files.take(200).joinToString("\n"), fontSize = 12.sp, color = Muted)
        }
    }
    if (Session.zip != null) OutlinedTextField(commit, { commit = it }, Modifier.fillMaxWidth(),
        label = { Text("Commit message (optional)") }, enabled = !Watch.busy)
    Button(
        { Session.zip?.let { Watch.start(ctx, Session.repo, upload = it, ref = Session.branch, note = commit) } },
        Modifier.fillMaxWidth().height(56.dp),
        enabled = !Watch.busy && Session.repo.isNotEmpty() && Session.zip?.files?.isNotEmpty() == true
    ) {
        Text(when {
            Watch.busy -> "Working… %d:%02d".format(seconds / 60, seconds % 60)
            Session.zip?.warnings?.isNotEmpty() == true -> "Push anyway"
            else -> "Push and build"
        })
    }
    OutlinedButton({
        val target = Session.repo
        scope.io { flows = it.workflows(target) }
    }, Modifier.fillMaxWidth(), enabled = Session.repo.isNotEmpty() && !Watch.busy) { Text("Run a workflow") }
    flows?.let { list ->
        AlertDialog(
            onDismissRequest = { flows = null },
            title = { Text("Run on ${Session.branch.ifEmpty { "default branch" }}") },
            confirmButton = { TextButton({ flows = null }) { Text("Close") } },
            text = {
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(list) { (id, name) ->
                        Text(name, Modifier.fillMaxWidth().clickable {
                            flows = null
                            Watch.start(ctx, Session.repo, ref = Session.branch, flow = id)
                        }.padding(vertical = 14.dp))
                    }
                }
            }
        )
    }
    if (Watch.message.isNotEmpty()) Panel {
        Text(Watch.message, style = MaterialTheme.typography.titleMedium)
        if (Watch.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Watch.runs.forEach { r ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(r.name, Modifier.weight(1f))
                Text(r.state.replace('_', ' '), color = stateColor(r.state))
            }
        }
        val active = Watch.runs.filter { !it.done }
        if (Watch.busy && active.isNotEmpty()) OutlinedButton({
            val target = Watch.repo
            scope.io { gh -> active.forEach { gh.cancel(target, it.id) } }
        }) { Text("Cancel build") }
        val failed = Watch.runs.filter { it.done && it.state != "success" && it.state != "skipped" }
        if (!Watch.busy && failed.isNotEmpty()) OutlinedButton({ Watch.start(ctx, Watch.repo, rerun = failed, ref = Watch.branch) }) {
            Text("Re-run failed")
        }
        FileList()
    }
    if (Watch.errors.isNotEmpty()) Panel {
        Text("Errors", color = Red, style = MaterialTheme.typography.titleMedium)
        OutlinedButton({ clipboard.setText(AnnotatedString(Watch.errors)) }) { Text("Copy all") }
        Button({ ctx.share("Build failed: ${Watch.title}\n\n${Watch.errors}") }) { Text("Share report") }
        SelectionContainer { Text(Watch.errors, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
    }

    if (choosing) AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text("Choose a repo") },
        confirmButton = { TextButton({ choosing = false }) { Text("Close") } },
        dismissButton = { TextButton({ scope.launch { Session.refresh() } }) { Text("Reload") } },
        text = {
            Column {
                OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("Search") }, singleLine = true)
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(Session.repos.filter { it.contains(search, ignoreCase = true) }) { r ->
                        Text(r, Modifier.fillMaxWidth().clickable {
                            Session.repo = r; Session.branch = ""; Session.dir = ""; Session.open = null; choosing = false
                            ctx.prefs.edit().remove("branch").apply()
                            ctx.prefs.edit().putString("repo", r).apply()
                        }.padding(vertical = 14.dp))
                    }
                }
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryTab(showBuild: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var runs by remember { mutableStateOf<List<Run>?>(null) }
    var filter by remember { mutableStateOf("All") }
    var reload by remember { mutableStateOf(0) }
    val repo = Session.repo
    LaunchedEffect(reload) {
        if (Session.token.isNotEmpty() && repo.isNotEmpty()) scope.io { runs = it.runs(repo) }
    }

    Title("History")
    Text(repo.ifEmpty { "Choose a repository on the Build tab." }, color = Muted)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("All", "Passed", "Failed").forEach { f ->
            FilterChip(filter == f, { filter = f }, { Text(f) })
        }
        TextButton({ reload++ }) { Text("Refresh") }
    }
    val list = runs?.filter {
        filter == "All" || (filter == "Passed" && it.state == "success") || (filter == "Failed" && it.done && it.state !in listOf("success", "skipped", "cancelled"))
    }
    if (list?.isEmpty() == true) Text("No runs here.", color = Muted)
    list?.forEach { r ->
        Panel {
            Text("#${r.number} ${r.name}", style = MaterialTheme.typography.titleMedium)
            Text(r.state.replace('_', ' '), color = stateColor(r.state))
            Text("${r.branch} · ${r.created}", color = Muted, fontSize = 12.sp)
            Row {
                if (!r.done) TextButton({ scope.io { it.cancel(repo, r.id); reload++ } }) { Text("Cancel") }
                else if (r.state == "success") TextButton({
                    Watch.runs = emptyList(); Watch.errors = ""; Watch.files = emptyList(); Watch.message = "Downloading…"
                    showBuild()
                    // outlives this tab, which is about to close
                    // blocks a new build from clearing the folder mid-download
                    Watch.busy = true
                    Watch.started = SystemClock.elapsedRealtime()
                    MainScope().io {
                        try {
                            Watch.files = it.files(repo, r.id, ctx.cacheDir)
                            Watch.message = if (Watch.files.isNotEmpty()) "Files ready" else "No files kept for this run"
                        } finally {
                            Watch.busy = false
                        }
                    }
                }, enabled = !Watch.busy) { Text("Get files") }
                else {
                    TextButton({
                        Watch.message = "Errors from run #${r.number}"; Watch.runs = emptyList(); Watch.files = emptyList()
                        Watch.title = "$repo · run #${r.number} (${r.branch})"
                        showBuild()
                        MainScope().io { Watch.errors = it.errors(repo, r.id).ifEmpty { "No job log. Open the run on GitHub for details." } }
                    }, enabled = !Watch.busy) { Text("Errors") }
                    TextButton({ Watch.start(ctx, repo, rerun = listOf(r), ref = r.branch); showBuild() }, enabled = !Watch.busy) { Text("Re-run") }
                }
            }
        }
    }
}

@Composable
private fun Toggle(label: String, on: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(on, change)
    }
}

@Composable
private fun Section(name: String, content: @Composable ColumnScope.() -> Unit) {
    Text(name, color = Teal, style = MaterialTheme.typography.labelLarge)
    Panel(content = content)
}

@Composable
fun SettingsTab(showBuild: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf("") }
    var replacing by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var lock by remember { mutableStateOf(ctx.prefs.getBoolean("lock", false)) }
    var secure by remember { mutableStateOf(ctx.prefs.getBoolean("secure", false)) }
    var confirm by remember { mutableStateOf("") }
    var retry by remember { mutableStateOf(ctx.prefs.getBoolean("retry", true)) }

    fun connect() {
        val token = draft.trim()
        if (!token.startsWith("github_pat_")) {
            note = "Use a fine-grained token (it starts with github_pat_)."
            return
        }
        note = "Checking…"
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { GitHub(token).account() } }
                .onSuccess {
                    ctx.prefs.edit().putString("token", Vault.seal(token)).apply()
                    Session.token = token; draft = ""; replacing = false; note = ""
                    // don't leave the token on the clipboard
                    if (Build.VERSION.SDK_INT >= 28)
                        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).clearPrimaryClip()
                }
                .onFailure { note = it.message ?: "Could not check the token" }
        }
    }

    Title("Settings")
    Section("Account") {
        if (Session.token.isNotEmpty()) {
            Text(if (Session.login.isEmpty()) "Connected" else "@${Session.login}", style = MaterialTheme.typography.titleMedium)
            val days = runCatching { ChronoUnit.DAYS.between(LocalDate.now(), LocalDate.parse(Session.expiry)) }.getOrNull()
            if (days != null) Text("Token expires ${Session.expiry} ($days days)", color = if (days < 7) Red else Muted)
            Row {
                TextButton({ replacing = !replacing }) { Text("Replace token") }
                TextButton({ confirm = "remove" }, enabled = !Watch.busy) { Text("Remove") }
            }
        }
        if (Session.token.isEmpty() || replacing) {
            OutlinedButton({ ctx.browse(TOKEN_URL) }, Modifier.fillMaxWidth()) { Text("Create token on GitHub") }
            Text("Pick only the repos you need. Workflows access is only for repo setup.", color = Muted)
            OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), label = { Text("Paste token") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
            Button({ connect() }, Modifier.fillMaxWidth(), enabled = draft.isNotBlank()) { Text("Check and save") }
        }
        if (note.isNotEmpty()) Text(note, color = Red)
        TextButton({ ctx.browse("https://github.com/settings/personal-access-tokens") }) { Text("Manage or revoke on GitHub") }
    }
    Section("Security") {
        Toggle("App lock (screen lock or fingerprint)", lock) {
            if (it && !ctx.getSystemService(KeyguardManager::class.java).isDeviceSecure) note = "Set a phone screen lock first."
            else { lock = it; ctx.prefs.edit().putBoolean("lock", it).apply(); (ctx as MainActivity).protect() }
            Unit
        }
        Toggle("Block screenshots", secure) {
            secure = it; ctx.prefs.edit().putBoolean("secure", it).apply()
            (ctx as MainActivity).protect()
        }
        Text("The token is encrypted with Android Keystore and sent only to api.github.com.", color = Muted)
    }
    Section("Builds") {
        Toggle("Re-run once after a download error", retry) {
            retry = it
            ctx.prefs.edit().putBoolean("retry", it).apply()
        }
    }
    Section("Repository") {
        Text(Session.repo.ifEmpty { "No repository chosen" })
        OutlinedButton({ confirm = "setup" }, Modifier.fillMaxWidth(),
            enabled = Session.token.isNotEmpty() && Session.repo.isNotEmpty() && !Watch.busy) { Text("Set up workflows") }
    }
    Section("Notifications") {
        OutlinedButton({
            ctx.startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName))
        }, Modifier.fillMaxWidth()) { Text("Notification settings") }
    }
    Section("About") {
        Text("Build Buddy 1.3")
        TextButton({ ctx.browse("https://github.com/OrewaTokyo/Build-Buddy") }) { Text("Source on GitHub") }
    }

    if (confirm.isNotEmpty()) AlertDialog(
        onDismissRequest = { confirm = "" },
        title = { Text(if (confirm == "remove") "Remove token?" else "Set up ${Session.repo}?") },
        text = {
            Text(if (confirm == "remove") "This deletes it from the phone. To revoke it, use GitHub."
            else "Adds unzip.yml and build.yml for an Android project with an app/ folder. Existing files are left alone.")
        },
        dismissButton = { TextButton({ confirm = "" }) { Text("Cancel") } },
        confirmButton = {
            TextButton({
                val action = confirm
                confirm = ""
                if (action == "remove") {
                    ctx.prefs.edit().remove("token").apply()
                    Vault.wipe()
                    Session.token = ""; Session.login = ""; Session.expiry = ""; Session.repos = emptyList()
                    Watch.message = ""; Watch.errors = ""
                } else {
                    val target = Session.repo
                    showBuild()
                    MainScope().io { gh ->
                        Watch.message = listOf("build.yml", "unzip.yml").joinToString("\n") { name ->
                            val path = ".github/workflows/$name"
                            if (gh.exists(target, path)) "$name already there"
                            else {
                                gh.upload(target, path, ctx.assets.open(name).use { it.readBytes() })
                                "$name added"
                            }
                        }
                    }
                }
            }) { Text("Confirm") }
        }
    )
}
