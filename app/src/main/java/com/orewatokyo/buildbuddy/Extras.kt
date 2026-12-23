package com.orewatokyo.buildbuddy

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.*
import java.io.File

fun Context.share(text: String) = startActivity(Intent.createChooser(
    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text.take(20_000)), "Share report"))

@Suppress("DEPRECATION")
private fun Context.verdict(apk: File): String {
    val new = packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES) ?: return "Couldn't read this APK"
    val label = "${new.packageName} ${new.versionName}"
    val old = runCatching { packageManager.getPackageInfo(new.packageName, PackageManager.GET_SIGNATURES) }.getOrNull()
        ?: return "$label · new install"
    val a = new.signatures?.toSet()
    val b = old.signatures?.toSet()
    return "$label · " + when {
        a.isNullOrEmpty() || b.isNullOrEmpty() -> "couldn't compare signing keys"
        a != b -> "different signing key, so uninstall the old app first (erases its data)"
        PackageInfoCompat.getLongVersionCode(new) < PackageInfoCompat.getLongVersionCode(old) ->
            "older than installed ${old.versionName}, so Android will block it"
        else -> "will update installed ${old.versionName}"
    }
}

@Composable
fun FileList() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf<File?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val file = saving
        if (uri != null && file != null) scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    ctx.contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
                }.isSuccess
            }
            Toast.makeText(ctx, if (saved) "Saved" else "Couldn't save", Toast.LENGTH_SHORT).show()
        }
    }
    Watch.files.forEach { file ->
        val isApk = file.name.endsWith(".apk")
        Text("${file.name} · ${file.length() / 1024} KB")
        if (isApk) {
            val check = remember(file.path, file.lastModified()) { ctx.verdict(file) }
            Text(check, color = Muted, fontSize = 12.sp)
        }
        Row {
            if (isApk) Button({ ctx.install(file) }) { Text("Install") }
            TextButton({
                saving = file
                (ctx as MainActivity).external = true
                save.launch(file.name)
            }) { Text("Save") }
        }
    }
}
