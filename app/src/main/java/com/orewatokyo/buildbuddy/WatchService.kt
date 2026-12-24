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
    var workflow = 0L
    var commit = ""
    var started = 0L
    var repo = ""
    var zip: ZipInfo? = null
    var again = emptyList<Run>()

    fun start(ctx: Context, target: String, upload: ZipInfo? = null, rerun: List<Run> = emptyList(), ref: String = "", flow: Long = 0L, note: String = "") {
        if (busy) return
        busy = true; workflow = flow; commit = note; repo = target; zip = upload; again = rerun
        errors = ""; files = emptyList(); branch = ref
        File(ctx.cacheDir, "files").deleteRecursively(); runs = emptyList()
        message = if (upload != null) "Uploading…" else if (flow != 0L) "Starting workflow…" else "Re-running…"
        started = SystemClock.elapsedRealtime()
        runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, WatchService::class.java)) }
            .onFailure { busy = false; message = "Couldn't start: ${it.message}" }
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
        try {
            ServiceCompat.startForeground(this, 1, note("watch", "Watching ${Watch.repo}"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: Exception) {
            // Android 15 limits how long apps may run this kind of service each day
            Watch.busy = false
            Watch.message = "Android blocked background work: ${e.message}"
            stopSelf()
            return START_NOT_STICKY
        }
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
        val ref = Watch.branch.ifEmpty { withContext(Dispatchers.IO) { gh.defaultBranch(repo) } }
        var retried = false
        val before = withContext(Dispatchers.IO) {
            val last = gh.runs(repo).maxOfOrNull { it.id } ?: 0L
            if (zip != null) gh.upload(repo, zip.name, zip.bytes, Watch.branch, Watch.commit)
            else if (Watch.workflow != 0L) gh.dispatch(repo, Watch.workflow, ref)
            else again.forEach { gh.rerun(repo, it) }
            last
        }
        Watch.message = "Waiting for the workflow…"
        val ids = again.map { it.id }.toSet()
        var quiet = 0
        var misses = 0
        // a re-run keeps its id, so wait for a newer attempt before trusting its state
        val wait = again.associate { it.id to it.attempt }.toMutableMap()
        repeat(180) { tick ->
            delay(10_000)
            val fetched = withContext(Dispatchers.IO) { runCatching { gh.runs(repo) } }
            val all = fetched.getOrNull()
            if (all == null) {
                check(++misses < 30) { "Lost contact with GitHub: ${fetched.exceptionOrNull()?.message}" }
                return@repeat
            }
            misses = 0
            val runs = all.filter { (it.id > before && it.branch == ref && it.event != "schedule") || it.id in ids }
            if (runs.isEmpty()) {
                check(tick < 18) { "No workflow started. Check the repo's Actions tab." }
                return@repeat
            }
            Watch.runs = runs.reversed()
            Watch.message = "Building…"
            quiet = if (runs.all { it.done && it.attempt > (wait[it.id] ?: 0) }) quiet + 1 else 0
            if (quiet < 3) return@repeat
            val bad = runs.firstOrNull { it.state != "success" && it.state != "skipped" }
            var retrying = false
            var noFiles = false
            withContext(Dispatchers.IO) {
                if (bad != null) {
                    gh.flaky = false
                    val found = runCatching { gh.errors(repo, bad.id) }.getOrElse { "Couldn't load the log: ${it.message}" }
                        .ifEmpty { if (bad.state == "cancelled") "" else "No job log. Open the run on GitHub for details." }
                    if (gh.flaky && !retried && getSharedPreferences("bb", MODE_PRIVATE).getBoolean("retry", true)
                        && runCatching { gh.rerun(repo, bad) }.isSuccess) {
                        wait[bad.id] = bad.attempt
                        retried = true
                        retrying = true
                    } else {
                        Watch.title = "$repo · run #${bad.number} (${bad.branch})"
                        Watch.errors = found
                    }
                } else runCatching { runs.filter { it.state == "success" }.flatMap { gh.files(repo, it.id, cacheDir) } }
                    .onSuccess { Watch.files = it }.onFailure { noFiles = true }
                Unit
            }
            if (retrying) {
                Watch.message = "Download error, re-running once…"
                quiet = 0
                return@repeat
            }
            Watch.message = when {
                bad == null && noFiles -> "Build passed, but the download failed. Use History, then Get files."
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
