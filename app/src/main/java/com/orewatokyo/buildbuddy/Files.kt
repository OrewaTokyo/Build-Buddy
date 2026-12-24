package com.orewatokyo.buildbuddy

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*

/** text is null when the file can't be edited on the phone. */
class OpenFile(val repo: String, val branch: String, val path: String, val sha: String, val text: String?)

fun Context.displayName(uri: Uri): String = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }
}.getOrNull() ?: "upload"

suspend fun Context.readFiles(uris: List<Uri>) {
    runCatching {
        withContext(Dispatchers.IO) {
            uris.map { uri ->
                val size = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
                require(size <= 20_000_000)
                displayName(uri) to contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            }
        }
    }.onSuccess { Session.pending = it }
        .onFailure { Toast.makeText(this, "Couldn't read that file (the limit is 20 MB)", Toast.LENGTH_LONG).show() }
}

private fun isWorkflow(name: String, bytes: ByteArray): Boolean {
    if (!name.endsWith(".yml") && !name.endsWith(".yaml")) return false
    val text = String(bytes)
    return Regex("(?m)^on:").containsMatchIn(text) && Regex("(?m)^jobs:").containsMatchIn(text)
}

@Composable
fun FilesTab() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<Entry>?>(null) }
    var status by remember { mutableStateOf("") }
    var reload by remember { mutableStateOf(0) }
    var commit by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var folder by remember { mutableStateOf("") }
    var replaces by remember { mutableStateOf(emptyList<String>()) }
    val repo = Session.repo
    val branch = Session.branch

    fun work(block: (GitHub) -> Unit) {
        working = true
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { block(GitHub(Session.token)) } }
                .onFailure { status = it.message ?: "Something went wrong" }
            working = false
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) scope.launch { ctx.readFiles(it) }
    }
    LaunchedEffect(repo, branch, Session.dir, reload) {
        entries = null
        val path = Session.dir
        if (Session.token.isNotEmpty() && repo.isNotEmpty()) work { entries = it.dir(repo, path, branch) }
    }
    LaunchedEffect(Session.pending) {
        replaces = emptyList()
        val all = Session.pending
        folder = if (Session.dir.isEmpty() && all.isNotEmpty() && all.all { isWorkflow(it.first, it.second) })
            ".github/workflows" else Session.dir
    }

    Title("Files")
    if (Session.token.isEmpty() || repo.isEmpty()) {
        Text("Connect GitHub and choose a repository first.", color = Muted)
        return
    }
    Text("$repo · ${branch.ifEmpty { "default branch" }}", color = Muted)
    if (status.isNotEmpty()) Text(status, color = Teal)

    val file = Session.open
    if (file != null) {
        val changed = file.text != null && Session.draft != file.text
        BackHandler { if (changed) status = "Save or discard your changes first." else Session.open = null
            Unit
        }
        Text("${file.repo}: ${file.path}")
        if (file.text == null) Text("Too large or not text, so it can only be deleted here.", color = Muted)
        else OutlinedTextField(Session.draft, { Session.draft = it }, Modifier.fillMaxWidth(),
            textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp))
        OutlinedTextField(commit, { commit = it }, Modifier.fillMaxWidth(), label = { Text("Commit message (optional)") })
        Row {
            Button({
                val text = Session.draft
                work {
                    it.upload(file.repo, file.path, text.toByteArray(), file.branch, commit, file.sha)
                    Session.open = null; status = "Saved"; reload++
                }
            }, enabled = changed && !working) { Text("Save") }
            TextButton({ deleting = true }, enabled = !working) { Text("Delete", color = Red) }
            TextButton({ Session.open = null; status = "" }) { Text(if (changed) "Discard" else "Close") }
        }
        if (deleting) AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete ${file.path}?") },
            text = { Text("This commits the deletion to GitHub.") },
            dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
            confirmButton = {
                TextButton({
                    deleting = false
                    work {
                        it.delete(file.repo, file.path, file.sha, file.branch, commit)
                        Session.open = null; status = "Deleted"; reload++
                    }
                }) { Text("Delete") }
            }
        )
        return
    }

    if (Session.pending.isNotEmpty()) Panel {
        Session.pending.forEach { Text("${it.first} · ${it.second.size / 1024} KB") }
        OutlinedTextField(folder, { folder = it; replaces = emptyList() }, Modifier.fillMaxWidth(),
            label = { Text("Folder (empty = repo root)") }, singleLine = true)
        OutlinedTextField(commit, { commit = it }, Modifier.fillMaxWidth(), label = { Text("Commit message (optional)") })
        replaces.forEach { Text("Replaces $it", color = Red) }
        Button({
            val files = Session.pending
            val dir = folder.trim().trim('/')
            val confirmed = replaces.isNotEmpty()
            work { gh ->
                val paths = files.map { if (dir.isEmpty()) it.first else "$dir/${it.first}" }
                val existing = paths.filter { gh.exists(repo, it, branch) }
                if (!confirmed && existing.isNotEmpty()) replaces = existing
                else {
                    files.forEachIndexed { i, f -> gh.upload(repo, paths[i], f.second, branch, commit) }
                    Session.pending = emptyList(); status = "Uploaded ${files.size} file(s)"; reload++
                }
                Unit
            }
        }, Modifier.fillMaxWidth(), enabled = !working) { Text(if (replaces.isEmpty()) "Upload" else "Replace and upload") }
        TextButton({ Session.pending = emptyList() }) { Text("Cancel") }
    } else Button({
        (ctx as MainActivity).external = true
        picker.launch(arrayOf("*/*"))
    }, Modifier.fillMaxWidth()) { Text("Upload files") }

    if (Session.dir.isNotEmpty()) {
        BackHandler { Session.dir = Session.dir.substringBeforeLast('/', "") }
        TextButton({ Session.dir = Session.dir.substringBeforeLast('/', "") }) { Text("‹ Up from ${Session.dir}") }
    }
    if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
    entries?.forEach { e ->
        Panel({
            status = ""; commit = ""
            if (e.dir) Session.dir = e.path
            else if (e.size > 200_000) Session.open = OpenFile(repo, branch, e.path, e.sha, null)
            else work {
                val (bytes, sha) = it.file(repo, e.path, branch)
                val decoded = String(bytes)
                val editable = !bytes.contains(0.toByte()) && decoded.toByteArray().contentEquals(bytes)
                Session.draft = if (editable) decoded else ""
                Session.open = OpenFile(repo, branch, e.path, sha, if (editable) decoded else null)
            }
            Unit
        }) { Text(if (e.dir) "📁 ${e.name}" else e.name) }
    }
}
