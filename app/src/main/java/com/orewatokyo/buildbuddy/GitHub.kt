package com.orewatokyo.buildbuddy

import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val API = "https://api.github.com"
private val download = Regex("status code:? (429|502|503|504)|Too Many Requests|Connection reset|Read timed out")

fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

class Run(val id: Long, val name: String, val state: String, val done: Boolean, val number: Int, val created: String, val branch: String, val attempt: Int, val event: String)

class Entry(val name: String, val path: String, val dir: Boolean, val size: Long, val sha: String)

class GitHub(private val token: String) {
    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 30_000
        c.readTimeout = 60_000
        // the token is only ever sent to GitHub's API, never to redirect hosts
        if (c.url.protocol == "https" && c.url.host == "api.github.com") {
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Accept", "application/vnd.github+json")
        }
        return c
    }

    private fun stream(path: String): InputStream {
        var c = open(API + path)
        if (c.responseCode in 301..308) c = open(c.getHeaderField("Location"))
        check(c.responseCode < 300) { "GitHub error ${c.responseCode}. Check the token and its permissions." }
        return c.inputStream
    }

    private fun text(path: String) = stream(path).bufferedReader().use { it.readText() }
    private fun list(path: String, key: String) = JSONObject(text(path)).getJSONArray(key).objects()

    /** Login name and token expiry date (empty if it never expires). */
    fun account(): Pair<String, String> {
        val c = open("$API/user")
        check(c.responseCode == 200) {
            if (c.responseCode == 401) "Token is wrong, expired or revoked." else "GitHub error ${c.responseCode}"
        }
        val login = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).getString("login")
        return login to (c.getHeaderField("github-authentication-token-expiration") ?: "").take(10)
    }

    /** Set by errors() when the log shows a temporary download problem. */
    var flaky = false

    fun branches(repo: String) = JSONArray(text("/repos/$repo/branches?per_page=100")).objects().map { it.getString("name") }

    fun defaultBranch(repo: String) = JSONObject(text("/repos/$repo")).getString("default_branch")

    fun repos() = JSONArray(text("/user/repos?per_page=100&sort=pushed")).objects().map { it.getString("full_name") }
    fun runs(repo: String) = list("/repos/$repo/actions/runs?per_page=30", "workflow_runs").map {
        val done = it.getString("status") == "completed"
        Run(it.getLong("id"), it.getString("name"), it.getString(if (done) "conclusion" else "status"), done,
            it.getInt("run_number"), it.getString("created_at").take(16).replace('T', ' ') + " UTC", it.optString("head_branch"),
            it.optInt("run_attempt", 1), it.optString("event"))
    }

    private fun post(path: String) {
        val c = open(API + path)
        c.requestMethod = "POST"
        c.doOutput = true
        c.outputStream.close()
        check(c.responseCode < 300) { "GitHub said ${c.responseCode}. The token needs Actions: read and write." }
    }

    fun cancel(repo: String, run: Long) = post("/repos/$repo/actions/runs/$run/cancel")

    fun rerun(repo: String, run: Run) = post(
        "/repos/$repo/actions/runs/${run.id}/" + if (run.state == "cancelled") "rerun" else "rerun-failed-jobs"
    )

    fun exists(repo: String, path: String, branch: String = "") =
        open(API + contents(repo, path) + ref(branch)).responseCode == 200

    private fun ref(branch: String) = if (branch.isEmpty()) "" else "?ref=${Uri.encode(branch)}"
    private fun contents(repo: String, path: String) = "/repos/$repo/contents/${Uri.encode(path, "/")}"

    private fun send(method: String, path: String, body: JSONObject): Int {
        val c = open(API + path)
        c.requestMethod = method
        c.doOutput = true
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        return c.responseCode
    }

    fun dir(repo: String, path: String, branch: String) =
        JSONArray(text(contents(repo, path) + ref(branch))).objects().map {
            Entry(it.getString("name"), it.getString("path"), it.getString("type") == "dir", it.getLong("size"), it.getString("sha"))
        }.sortedWith(compareBy({ !it.dir }, { it.name.lowercase() }))

    fun file(repo: String, path: String, branch: String): Pair<ByteArray, String> {
        val o = JSONObject(text(contents(repo, path) + ref(branch)))
        return Base64.decode(o.getString("content"), Base64.DEFAULT) to o.getString("sha")
    }

    fun delete(repo: String, path: String, sha: String, branch: String, message: String) {
        val body = JSONObject().put("message", message.ifBlank { "Delete $path" }).put("sha", sha)
        if (branch.isNotEmpty()) body.put("branch", branch)
        val code = send("DELETE", contents(repo, path), body)
        check(code < 300) { "Delete failed ($code). Check write access, or open the file again." }
    }

    fun workflows(repo: String) = list("/repos/$repo/actions/workflows?per_page=100", "workflows")
        .filter { it.getString("state") == "active" }.map { it.getLong("id") to it.getString("name") }

    fun dispatch(repo: String, id: Long, branch: String) {
        val code = send("POST", "/repos/$repo/actions/workflows/$id/dispatches", JSONObject().put("ref", branch))
        check(code < 300) {
            if (code == 422) "This workflow can't be started by hand on that branch." else "GitHub said $code. The token needs Actions write access."
        }
    }

    fun upload(repo: String, name: String, bytes: ByteArray, branch: String = "", message: String = "", sha: String? = null) {
        val url = "$API/repos/$repo/contents/${Uri.encode(name, "/")}"
        val body = JSONObject().put("message", message.ifBlank { "Upload $name" })
            .put("content", Base64.encodeToString(bytes, Base64.NO_WRAP))
        if (branch.isNotEmpty()) body.put("branch", branch)
        val old = open(if (branch.isEmpty()) url else "$url?ref=${Uri.encode(branch)}")
        old.setRequestProperty("Accept", "application/vnd.github.object+json")
        if (sha != null) body.put("sha", sha)
        else if (old.responseCode == 200)
            body.put("sha", JSONObject(old.inputStream.bufferedReader().readText()).getString("sha"))
        val c = open(url)
        c.requestMethod = "PUT"
        c.doOutput = true
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        check(c.responseCode != 409) { "The file changed on GitHub. Open it again." }
        check(c.responseCode < 300) { "Upload failed (${c.responseCode}). Check Contents (and Workflows for setup) write access." }
    }

    fun errors(repo: String, run: Long) = list("/repos/$repo/actions/runs/$run/jobs", "jobs")
        .filter { it.optString("conclusion") == "failure" }
        .joinToString("\n\n") { job ->
            val lines = stream("/repos/$repo/actions/jobs/${job.getLong("id")}/logs")
                .bufferedReader().use { it.readLines() }.map { it.substringAfter("Z ") }
            if (lines.any { download.containsMatchIn(it) }) flaky = true
            val hits = lines.indices.flatMap { i ->
                val l = lines[i]
                when {
                    "What went wrong" in l -> (i..i + 4).toList()
                    l.startsWith("e: ") || "error:" in l || "##[error]" in l || "FAILED" in l -> listOf(i)
                    else -> emptyList()
                }
            }.distinct().mapNotNull { lines.getOrNull(it) }
            job.getString("name") + "\n" + hits.ifEmpty { lines.takeLast(30) }.take(40).joinToString("\n")
        }

    fun files(repo: String, run: Long, dir: File): List<File> {
        val out = mutableListOf<File>()
        for (a in list("/repos/$repo/actions/runs/$run/artifacts", "artifacts").filter { !it.optBoolean("expired") }) {
            val folder = File(dir, "files/${a.getLong("id")}").apply { mkdirs() }
            ZipInputStream(stream("/repos/$repo/actions/artifacts/${a.getLong("id")}/zip")).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    // only the file name is kept, so an entry can't write outside the folder
                    if (entry.isDirectory) continue
                    val name = File(entry.name).name
                    var target = File(folder, name)
                    if (target in out) target = File(folder, "${out.size}-$name")
                    target.outputStream().use { zip.copyTo(it) }
                    out.add(target)
                }
            }
        }
        return out
    }
}

/** Token encryption with a key that never leaves the Android Keystore. */
object Vault {
    fun wipe() {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("bb")
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("bb", null) as SecretKey?)?.let { return it }
        val spec = KeyGenParameterSpec.Builder("bb", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    fun seal(s: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(s.toByteArray()), Base64.NO_WRAP)
    }

    fun unseal(s: String): String = runCatching {
        val b = Base64.decode(s, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12))
        String(c.doFinal(b, 12, b.size - 12))
    }.getOrDefault("")
}
