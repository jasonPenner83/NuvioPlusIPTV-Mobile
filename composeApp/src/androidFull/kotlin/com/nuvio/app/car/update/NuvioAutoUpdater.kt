package com.nuvio.app.car.update

import android.content.Context
import android.content.pm.PackageManager
import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import rikka.shizuku.Shizuku
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Updates Nuvio Auto in place from the fork's nuvio-auto-latest release. The APK is installed
 * through Shizuku with `pm install -r -i com.android.vending`, so the app keeps its data (logins,
 * playlists) and keeps the Play Store installer record Android Auto needs to list it. That's the
 * same thing KingInstaller does, without uninstalling first.
 */
internal object NuvioAutoUpdater {
    private val log = Logger.withTag("NuvioAutoUpdater")
    private const val RELEASE_API =
        "https://api.github.com/repos/jasonPenner83/NuvioPlusIPTV-Mobile/releases/tags/nuvio-auto-latest"
    /** Nuvio Full Screen (its own install) updates from its own APK in the same release. */
    @Volatile var isFullScreenBuild = false
    private val ASSET_NAME get() = if (isFullScreenBuild) "Nuvio-Full-Screen.apk" else "Nuvio-Auto.apk"
    private const val PLAY_STORE = "com.android.vending"
    private const val SHIZUKU_REQUEST = 4711

    data class Release(val url: String, val sizeBytes: Long, val builtAtMs: Long)

    enum class ShizukuState { NOT_RUNNING, NEEDS_PERMISSION, READY }

    /** The newest published build, or an error. */
    suspend fun latest(): Result<Release> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(RELEASE_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "NuvioAuto")
            }
            try {
                check(conn.responseCode in 200..299) { "GitHub answered ${conn.responseCode}" }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val asset = Json.parseToJsonElement(body).jsonObject["assets"]!!.jsonArray
                    .map { it.jsonObject }
                    .first { it["name"]?.jsonPrimitive?.content == ASSET_NAME }
                Release(
                    url = asset["browser_download_url"]!!.jsonPrimitive.content,
                    sizeBytes = asset["size"]?.jsonPrimitive?.longOrNull ?: 0L,
                    builtAtMs = parseGitHubTime(asset["updated_at"]!!.jsonPrimitive.content),
                )
            } finally {
                conn.disconnect()
            }
        }
    }

    /** When this copy was installed or last updated. */
    fun installedAtMs(context: Context): Long = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    }.getOrDefault(0L)

    /** True if the release was built after this copy was installed (with a little slack). */
    fun isNewer(context: Context, release: Release): Boolean =
        release.builtAtMs > installedAtMs(context) + 60_000L

    fun shizukuState(): ShizukuState = runCatching {
        when {
            !Shizuku.pingBinder() || Shizuku.isPreV11() -> ShizukuState.NOT_RUNNING
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> ShizukuState.READY
            else -> ShizukuState.NEEDS_PERMISSION
        }
    }.getOrDefault(ShizukuState.NOT_RUNNING)

    /** Asks Shizuku for permission; [onResult] gets true when granted. */
    fun requestShizuku(onResult: (Boolean) -> Unit) {
        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                if (requestCode != SHIZUKU_REQUEST) return
                Shizuku.removeRequestPermissionResultListener(this)
                onResult(grantResult == PackageManager.PERMISSION_GRANTED)
            }
        }
        runCatching {
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(SHIZUKU_REQUEST)
        }.onFailure {
            log.w(it) { "Shizuku permission request failed" }
            onResult(false)
        }
    }

    /**
     * Downloads [release] and installs it over this copy. If it works, Android closes the app as
     * the update lands, so a success result may never be seen.
     */
    suspend fun downloadAndInstall(
        context: Context,
        release: Release,
        onProgress: (Float) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            check(shizukuState() == ShizukuState.READY) { "Shizuku isn't running or allowed" }
            val file = File(context.cacheDir, "nuvio-auto-update.apk")
            download(release, file, onProgress)
            val size = file.length()
            check(size > 1_000_000L) { "The download looks incomplete" }
            val process = newShizukuProcess(arrayOf("sh", "-c", "pm install -r -t -i $PLAY_STORE -S $size"))
            file.inputStream().use { input -> process.outputStream.use { input.copyTo(it) } }
            val out = process.inputStream.bufferedReader().use { it.readText() }
            val err = process.errorStream.bufferedReader().use { it.readText() }
            process.waitFor()
            file.delete()
            check(out.contains("Success")) { (err + out).trim().ifBlank { "pm install failed" } }
        }.onFailure { log.w(it) { "Update failed" } }
    }

    private fun download(release: Release, file: File, onProgress: (Float) -> Unit) {
        val conn = (URL(release.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "NuvioAuto")
        }
        try {
            check(conn.responseCode in 200..299) { "Download failed (${conn.responseCode})" }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.sizeBytes
            conn.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var done = 0L
                    var lastReported = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        if (total > 0) {
                            val percent = (done * 100 / total).toInt()
                            if (percent != lastReported) {
                                lastReported = percent
                                onProgress(done.toFloat() / total)
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Shizuku's newProcess is hidden in API 13; it still works and is what KingInstaller-style tools use. */
    private fun newShizukuProcess(cmd: Array<String>): Process {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java,
        )
        method.isAccessible = true
        return method.invoke(null, cmd, null, null) as Process
    }

    private fun parseGitHubTime(value: String): Long =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            .parse(value)?.time ?: 0L
}
