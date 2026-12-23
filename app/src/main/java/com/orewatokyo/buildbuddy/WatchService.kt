package com.orewatokyo.buildbuddy

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.io.File
import java.util.zip.ZipInputStream

class ZipInfo(val name: String, val bytes: ByteArray, val files: List<String>, val warnings: List<String>)

private val secret = Regex("""\.(jks|keystore|p12|pem)$|(^|/)\.env$|signing-secrets|KEYSTORE_BASE64""", RegexOption.IGNORE_CASE)

fun inspect(name: String, bytes: ByteArray): ZipInfo {
    val files = mutableListOf<String>()
    ZipInputStream(bytes.inputStream()).use { z ->
        while (true) {
            val e = z.nextEntry ?: break
            if (!e.isDirectory) files.add(e.name)
        }
    }
    val warnings = mutableListOf<String>()
    if (files.isEmpty()) warnings.add("No files found. Is this really a zip?")
    val top = files.map { it.substringBefore('/', "") }.toSet().singleOrNull()
    if (!top.isNullOrEmpty() && top != "app" && top != ".github")
        warnings.add("Everything is inside $top/, so it won't land at the repo root.")
    files.filter { secret.containsMatchIn(it) }.take(5).forEach { warnings.add("Possible secret: $it") }
    if (files.any { it.startsWith(".github/") }) warnings.add("Files in .github/ are skipped by unzip.yml.")
    if (bytes.size > 25_000_000) warnings.add("Large zip, the upload may fail.")
    return ZipInfo(name, bytes, files, warnings)
}

/** State shared by the screen and the service. */
object Watch {
    var busy by mutableStateOf(false)
    var message by mutableStateOf("")
    var runs by mutableStateOf(emptyList<Run>())
    var errors by mutableStateOf("")
    var files by mutableStateOf(emptyList<File>())
    var title = ""
    var branch = ""
    var started = 0L
    var repo = ""
    var zip: ZipInfo? = null
    var again = emptyList<Run>()

    fun start(ctx: Context, target: String, upload: ZipInfo? = null, rerun: List<Run> = emptyList(), ref: String = "") {
        if (busy) return
        busy = true; repo = target; zip = upload; again = rerun
        errors = ""; files = emptyList(); branch = ref
        File(ctx.cacheDir, "files").deleteRecursively(); runs = emptyList()
        message = if (upload != null) "Uploading…" else "Re-running…"
        started = SystemClock.elapsedRealtime()
        ContextCompat.startForegroundService(ctx, Intent(ctx, WatchService::class.java))
    }
}

class WatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    private fun note(channel: String, text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, channel)
            .setSmallIcon(if (channel == "watch") android.R.drawable.stat_sys_upload else android.R.drawable.stat_sys_download_done)
            .setContentTitle("Build Buddy").setContentText(text)
            .setContentIntent(open).setAutoCancel(true).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("watch", "Build progress", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel("result", "Build results", NotificationManager.IMPORTANCE_HIGH))
        ServiceCompat.startForeground(this, 1, note("watch", "Watching ${Watch.repo}"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        // keeps checking with the screen off
        val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bb:watch")
        lock.acquire(35 * 60_000L)
        scope.launch {
            try {
                watch()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Watch.message = e.message ?: "Something went wrong"
            } finally {
                Watch.busy = false
                Watch.zip = null
                if (lock.isHeld) lock.release()
                manager.notify(2, note("result", "${Watch.repo}: ${Watch.message}"))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun watch() {
        val gh = GitHub(Vault.unseal(getSharedPreferences("bb", MODE_PRIVATE).getString("token", "")!!))
        val repo = Watch.repo
        val zip = Watch.zip
        val again = Watch.again
        val ref = Watch.branch
        var retried = false
        val before = withContext(Dispatchers.IO) {
            val last = gh.runs(repo).maxOfOrNull { it.id } ?: 0L
            if (zip != null) gh.upload(repo, zip.name, zip.bytes, ref) else again.forEach { gh.rerun(repo, it) }
            last
        }
        Watch.message = "Waiting for the workflow…"
        val ids = again.map { it.id }.toSet()
        var quiet = 0
        repeat(180) { tick ->
            delay(10_000)
            val runs = withContext(Dispatchers.IO) { runCatching { gh.runs(repo) }.getOrNull() }
                ?.filter { (it.id > before && (ref.isEmpty() || it.branch == ref)) || it.id in ids } ?: return@repeat
            if (runs.isEmpty()) {
                check(tick < 18) { "No workflow started. Check the repo's Actions tab." }
                return@repeat
            }
            Watch.runs = runs.reversed()
            Watch.message = "Building…"
            quiet = if (runs.all { it.done }) quiet + 1 else 0
            if (quiet < 3) return@repeat
            val bad = runs.firstOrNull { it.state != "success" && it.state != "skipped" }
            var retrying = false
            withContext(Dispatchers.IO) {
                if (bad != null) {
                    gh.flaky = false
                    val found = gh.errors(repo, bad.id)
                    if (gh.flaky && !retried && getSharedPreferences("bb", MODE_PRIVATE).getBoolean("retry", true)) {
                        gh.rerun(repo, bad)
                        retried = true
                        retrying = true
                    } else {
                        Watch.title = "$repo · run #${bad.number} (${bad.branch})"
                        Watch.errors = found
                    }
                } else Watch.files = runs.filter { it.state == "success" }.flatMap { gh.files(repo, it.id, cacheDir) }
            }
            if (retrying) {
                Watch.message = "Download error, re-running once…"
                quiet = 0
                return@repeat
            }
            Watch.message = when {
                bad == null -> "Build passed"
                bad.state == "cancelled" -> "Build cancelled"
                else -> "Build failed"
            }
            return
        }
        Watch.message = "Stopped watching after 30 minutes."
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
