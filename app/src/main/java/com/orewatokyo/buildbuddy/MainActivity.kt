package com.orewatokyo.buildbuddy

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import java.io.File

val Navy = Color(0xFF101A30)
val Surf = Color(0xFF1B2A4A)
val Ink = Color(0xFFEAF2FF)
val Muted = Color(0xFFA9B8D6)
val Teal = Color(0xFF7FE3D4)
val Green = Color(0xFF35C46A)
val Red = Color(0xFFFF7B7B)

/** Screen state that survives tab switches and the app lock. */
object Session {
    var token by mutableStateOf("")
    var login by mutableStateOf("")
    var expiry by mutableStateOf("")
    var repo by mutableStateOf("")
    var repos by mutableStateOf(emptyList<String>())
    var zip by mutableStateOf<ZipInfo?>(null)
    var branch by mutableStateOf("")
    var dir by mutableStateOf("")
    var open by mutableStateOf<OpenFile?>(null)
    var draft by mutableStateOf("")
    var pending by mutableStateOf(emptyList<Pair<String, ByteArray>>())

    fun load(p: SharedPreferences) {
        token = Vault.unseal(p.getString("token", "")!!)
        repo = p.getString("repo", "")!!
        branch = p.getString("branch", "")!!
    }

    suspend fun refresh() {
        if (token.isEmpty()) return
        runCatching { withContext(Dispatchers.IO) { val gh = GitHub(token); gh.account() to gh.repos() } }
            .onSuccess { (account, list) -> login = account.first; expiry = account.second; repos = list }
            .onFailure { Watch.message = it.message ?: "Could not reach GitHub" }
    }
}

val Context.prefs: SharedPreferences get() = getSharedPreferences("bb", Context.MODE_PRIVATE)

class MainActivity : ComponentActivity() {
    private var shared by mutableStateOf<Uri?>(null)
    private var locked by mutableStateOf(false)
    private var leftAt = 0L
    var external = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        super.onCreate(savedInstanceState)
        Session.load(prefs)
        locked = prefs.getBoolean("lock", false)
        protect()
        // don't re-apply an old shared zip after a restart or from recents
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) read(intent)
        setContent {
            val colors = darkColorScheme(
                primary = Teal, onPrimary = Navy, background = Navy, onBackground = Ink,
                surface = Surf, onSurface = Ink, onSurfaceVariant = Muted, secondaryContainer = Color(0xFF2E4673),
                onSecondaryContainer = Ink, surfaceContainer = Surf, surfaceContainerHigh = Surf, outline = Color(0xFF4A5E8A)
            )
            MaterialTheme(colors) {
                Surface(Modifier.fillMaxSize(), color = Navy, contentColor = Ink) {
                    if (locked) LockScreen { locked = false } else Root(shared) { shared = null }
                }
            }
        }
    }

    fun protect() {
        val lock = prefs.getBoolean("lock", false)
        var block = prefs.getBoolean("secure", false)
        // the lock also hides the preview in recent apps
        if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(!lock) else block = block || lock
        if (block) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    override fun onStop() {
        super.onStop()
        leftAt = SystemClock.elapsedRealtime()
    }

    override fun onStart() {
        super.onStart()
        val away = leftAt > 0 && SystemClock.elapsedRealtime() - leftAt > if (external) 300_000 else 60_000
        if (away && prefs.getBoolean("lock", false)) locked = true
        external = false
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

@Composable
@Suppress("DEPRECATION")
private fun LockScreen(onOpen: () -> Unit) {
    val ctx = LocalContext.current
    val auth = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) onOpen()
    }
    fun ask() {
        val intent = ctx.getSystemService(KeyguardManager::class.java)
            .createConfirmDeviceCredentialIntent("Unlock Build Buddy", null)
        if (intent == null) onOpen() else auth.launch(intent)
    }
    LaunchedEffect(Unit) { ask() }
    Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
        Text("Build Buddy is locked", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(16.dp))
        Button({ ask() }) { Text("Unlock") }
    }
}

@Composable
private fun Root(shared: Uri?, consumed: () -> Unit) {
    val ctx = LocalContext.current
    var tab by remember { mutableStateOf(0) }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) { if (android.os.Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS) }
    LaunchedEffect(Session.token) { Session.refresh() }
    LaunchedEffect(shared) {
        if (shared != null) {
            val zip = ctx.displayName(shared).endsWith(".zip") || ctx.contentResolver.getType(shared)?.contains("zip") == true
            if (zip) {
                tab = 0
                ctx.readZip(shared)
            } else {
                tab = 2
                Session.open = null
                ctx.readFiles(listOf(shared))
            }
            consumed()
        }
    }
    Scaffold(containerColor = Navy, contentColor = Ink, bottomBar = {
        NavigationBar(containerColor = Surf) {
            listOf("Build" to Icons.Filled.Build, "History" to Icons.Filled.DateRange, "Files" to Icons.Filled.Create, "Settings" to Icons.Filled.Settings)
                .forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(tab == i, { tab = i }, { Icon(icon, null) }, label = { Text(label) })
                }
        }
    }) { pad ->
        key(tab) {
            Column(
                Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                when (tab) {
                    0 -> BuildTab { tab = 3 }
                    1 -> HistoryTab { tab = 0 }
                    2 -> FilesTab()
                    else -> SettingsTab { tab = 0 }
                }
            }
        }
    }
}

suspend fun Context.readZip(uri: Uri) {
    Session.zip = null
    Session.zip = withContext(Dispatchers.IO) {
        runCatching {
            val size = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
            require(size <= 40_000_000)
            val found = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "upload"
            val name = if (found.endsWith(".zip")) found else "$found.zip"
            inspect(name, contentResolver.openInputStream(uri)!!.use { it.readBytes() })
        }.getOrNull()
    }
    if (Session.zip == null) Watch.message = "Couldn't read that zip (the limit is 40 MB)"
}

fun Context.install(apk: File) {
    val uri = FileProvider.getUriForFile(this, "$packageName.files", apk)
    startActivity(Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
}

fun Context.browse(url: String) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

@Composable
fun Panel(onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val base = Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Surf)
    Column(
        (if (onClick != null) base.clickable(onClick = onClick) else base).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), content = content
    )
}

@Composable
fun Title(text: String) = Text(text, style = MaterialTheme.typography.headlineMedium)
