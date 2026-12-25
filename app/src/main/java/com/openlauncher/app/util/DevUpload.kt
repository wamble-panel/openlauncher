package com.openlauncher.app.util

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * "Send to developer": uploads MMI's reports and car-app exports straight to the
 * owner's PRIVATE GitHub repo (call logs and vendor software never go public),
 * one dated folder per send, so nothing has to be picked by hand in a browser. Signing in uses GitHub's device flow: MMI shows
 * a short code once, the owner approves it on their phone, and the token is kept
 * on the unit for later uploads.
 */
object DevUpload {
    /** Client ID of the owner's "MMI" OAuth app (device flow enabled). Empty until set up. */
    const val CLIENT_ID = "Ov23limBTF4PpuP8nyzN"
    private const val REPO = "wamble-panel/mmi-unit-data"

    val configured: Boolean get() = CLIENT_ID.isNotEmpty()

    // The whole send runs on MMI's own background scope: leaving the page doesn't stop it.
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val _status = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val status: kotlinx.coroutines.flow.StateFlow<String?> = _status
    @Volatile var running = false
        private set

    fun say(text: String) { _status.value = text }

    /**
     * Signs in if needed, then sends the logs (small, wanted first), and after them the car
     * apps that are new or changed since the last send. [prepare] adds more reports.
     */
    fun start(context: Context, prepare: suspend () -> Unit = {}) {
        if (running) return
        running = true
        scope.launch {
            try {
                if (!configured) { say("Not set up yet: GitHub sign-in for MMI still needs its Client ID."); return@launch }
                if (!awaitInternet()) { say("Still no internet — connect Wi-Fi and tap again."); return@launch }
                if (!signedIn(context)) {
                    val code = requestCode() ?: run { say("GitHub isn't answering — tap again in a minute."); return@launch }
                    say("Only this once: on your phone open github.com/login/device and type  ${code.userCode}")
                    if (!awaitApproval(context, code)) { say("Not approved — tap to try again."); return@launch }
                }
                val n = moveOver(context, prepare)
                say("All moved over ($n files). Tell Claude \"sent\".")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                say("Stopped: ${e.message}. Tap again: it carries on from here.")
            } finally {
                running = false
            }
        }
    }

    private suspend fun moveOver(context: Context, prepare: suspend () -> Unit): Int {
        val dir = CarAppsExport.dir(context)
        // Zips left behind by an interrupted send: whatever hadn't arrived is packed again.
        dir.listFiles { f -> f.name.startsWith("mmi-car-apps") }?.forEach { it.delete() }
        File(dir, "mmi-export-manifest.txt").delete() // now inside each zip
        val (code, _) = online { api(context, "GET", "https://api.github.com/repos/$REPO") }
        when (code) {
            200 -> Unit
            401 -> { signOut(context); error("GitHub sign-in ended") }
            404 -> error("Private repo $REPO not found — create it on GitHub first")
            else -> error("GitHub answered $code")
        }
        val folder = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", java.util.Locale.US).format(java.util.Date())
        var count = 0
        val done = HashSet<String>()
        suspend fun sendReports() {
            for (f in reportFiles(context)) if (done.add(f.name)) {
                // The log goes on growing meanwhile: send a copy that holds still.
                val copy = f.copyTo(File(File(context.cacheDir, "send").apply { mkdirs() }, f.name), overwrite = true)
                try { put(context, folder, copy) } finally { copy.delete() }
                count++
            }
        }
        say("Sending the logs and map readings…")
        runCatching { TwBridge.flushLogNow() }
        done += listOf("mmi-system.txt", "mmi-functions.txt") // written anew below
        sendReports()

        say("Logs and map readings are over. Looking at the car apps…")
        prepare()
        CarAppsExport.writeReports(context)
        done -= listOf("mmi-system.txt", "mmi-functions.txt")
        sendReports()

        val sentList = File(context.filesDir, "sent-apps.txt")
        val sent = runCatching { sentList.readLines().toHashSet() }.getOrDefault(HashSet())
        val parts = CarAppsExport.parts(CarAppsExport.collect(context), sent)
        fun mb(p: List<List<CarAppsExport.Piece>>) = p.sumOf { part -> part.sumOf { it.length } } / (1024 * 1024)
        val total = mb(parts)
        val unreadable = ArrayList<String>()
        try {
            parts.forEachIndexed { i, part ->
                say("Logs are over. Car apps: ${mb(parts.take(i))} of $total MB…")
                if (dir.usableSpace < 60L * 1024 * 1024) error("the unit's storage is full")
                val zip = File(dir, "mmi-car-apps-${i + 1}.zip")
                try {
                    val missed = CarAppsExport.writePart(zip, part)
                    unreadable += missed.map { it.entry }
                    if (missed.size < part.size) { put(context, folder, zip); count++ }
                    // Noted only once GitHub has it: a break costs this one zip at most.
                    sentList.appendText((part - missed.toSet()).joinToString("") { it.receipt + "\n" })
                } finally {
                    zip.delete()
                }
            }
        } finally {
            File(context.cacheDir, "zlink-data.tar").delete()
        }
        if (unreadable.isNotEmpty()) {
            val f = File(dir, "mmi-not-readable.txt")
            f.writeText(unreadable.joinToString("\n"))
            put(context, folder, f)
            count++
        }
        return count
    }

    /** Runs a request; when the connection is gone, waits for it to come back and tries again. */
    private suspend fun <T> online(request: () -> T): T {
        val doing = status.value
        repeat(30) {
            try {
                return request()
            } catch (e: java.io.IOException) {
                delay(3000)
                if (!awaitInternet(60)) error("no internet for an hour")
                doing?.let { say(it) }
            }
        }
        error("the connection keeps dropping")
    }

    /** Sends one file into [folder], through dropped connections. */
    private suspend fun put(context: Context, folder: String, file: File) {
        val base = "https://api.github.com/repos/$REPO/contents/$folder"
        var answer = 0
        for (attempt in 1..5) {
            answer = online {
                // After a drop the file may have arrived although its answer was lost.
                val there = present(context, base)[file.name]
                if (there?.first == file.length()) 200
                else putFile(context, "$base/${URLEncoder.encode(file.name, "UTF-8")}", file, there?.second)
            }
            if (answer in 200..299) return
            if (answer == 401) { signOut(context); error("GitHub sign-in ended") }
            delay(5000L * attempt)
        }
        error("GitHub answered $answer for ${file.name}")
    }

    /** The files already in a folder of the repo: name to size and version. */
    private fun present(context: Context, base: String): Map<String, Pair<Long, String>> {
        val (code, listing) = api(context, "GET", base)
        if (code != 200) return emptyMap()
        val arr = org.json.JSONArray(listing)
        return (0 until arr.length()).map { arr.getJSONObject(it) }.associate { it.getString("name") to (it.optLong("size") to it.getString("sha")) }
    }

    /** Waits up to [minutes] for a working connection, so Wi-Fi may come after the tap. */
    private suspend fun awaitInternet(minutes: Int = 10): Boolean {
        repeat(minutes * 12) {
            val ok = runCatching {
                val c = URL("https://api.github.com/zen").openConnection() as HttpURLConnection
                try {
                    c.connectTimeout = 8_000
                    c.readTimeout = 8_000
                    c.responseCode > 0
                } finally {
                    c.disconnect()
                }
            }.getOrDefault(false)
            if (ok) return true
            say("Waiting for Wi-Fi…")
            delay(5000)
        }
        return false
    }

    fun signedIn(context: Context) = TokenVault.get(context) != null
    fun signOut(context: Context) = TokenVault.clear(context)

    class Code(val userCode: String, val url: String, val deviceCode: String, val interval: Int)

    private fun form(url: String, fields: Map<String, String>): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 20_000
            c.readTimeout = 30_000
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.outputStream.use { o ->
                o.write(fields.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }.toByteArray())
            }
            return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }

    /** Step 1: the code to type at github.com/login/device. */
    suspend fun requestCode(): Code? = withContext(Dispatchers.IO) {
        runCatching {
            val r = form("https://github.com/login/device/code", mapOf("client_id" to CLIENT_ID, "scope" to "repo"))
            Code(r.getString("user_code"), r.getString("verification_uri"), r.getString("device_code"), r.optInt("interval", 5))
        }.getOrNull()
    }

    /** Step 2: waits (up to ~10 minutes) until the owner approves the code. */
    suspend fun awaitApproval(context: Context, code: Code): Boolean = withContext(Dispatchers.IO) {
        var wait = code.interval.coerceAtLeast(5)
        repeat(120) {
            delay(wait * 1000L)
            val r = runCatching {
                form(
                    "https://github.com/login/oauth/access_token",
                    mapOf("client_id" to CLIENT_ID, "device_code" to code.deviceCode, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"),
                )
            }.getOrNull() ?: return@repeat
            r.optString("access_token").takeIf { it.isNotEmpty() }?.let {
                TokenVault.set(context, it)
                return@withContext true
            }
            when (r.optString("error")) {
                "slow_down" -> wait += 5
                "expired_token", "access_denied" -> return@withContext false
            }
        }
        false
    }

    private fun api(context: Context, method: String, url: String, body: ByteArray? = null, type: String = "application/json"): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
        c.requestMethod = method
        c.setRequestProperty("Authorization", "Bearer " + TokenVault.get(context).orEmpty())
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.connectTimeout = 20_000
        c.readTimeout = 120_000
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", type)
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
        }
        val code = c.responseCode
        val text = runCatching { (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
        return code to text
        } finally {
            c.disconnect()
        }
    }

    /**
     * PUT a file to the contents API, streamed: the JSON body is written piece by
     * piece with the file base64-encoded on the fly, so a 20 MB zip never sits in
     * memory (the unit gives MMI only 128 MB).
     */
    private fun putFile(context: Context, url: String, file: File, replaces: String?): Int {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
        c.requestMethod = "PUT"
        c.doOutput = true
        c.connectTimeout = 20_000
        c.readTimeout = 180_000
        c.setRequestProperty("Authorization", "Bearer " + TokenVault.get(context).orEmpty())
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("Content-Type", "application/json")
        // GitHub replaces a file only when told which version ([replaces]) it is.
        val old = replaces?.let { "\"sha\":\"$it\"," }.orEmpty()
        val head = "{\"message\":\"MMI unit data: ${file.name}\",$old\"content\":\"".toByteArray()
        val tail = "\"}".toByteArray()
        // Exact length: base64 of n bytes is 4 * ceil(n / 3) characters.
        c.setFixedLengthStreamingMode(head.size + 4L * ((file.length() + 2) / 3) + tail.size)
        c.outputStream.use { out ->
            out.write(head)
            val b64 = android.util.Base64OutputStream(out, android.util.Base64.NO_WRAP or android.util.Base64.NO_CLOSE)
            file.inputStream().use { it.copyTo(b64, 48 * 1024) }
            b64.close()
            out.write(tail)
        }
        return c.responseCode
        } finally {
            c.disconnect()
        }
    }

    /** MMI's report files (car-message log with the map readings first), without the car-app zips. */
    private fun reportFiles(context: Context): List<File> =
        CarAppsExport.dir(context).listFiles { f -> f.isFile && f.length() > 0 && !f.name.startsWith("mmi-car-apps") }
            ?.sortedWith(compareBy({ it.name != "mmi-twlog.txt" }, { it.name })).orEmpty()
}
