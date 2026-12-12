package com.nuvio.app.car.cast

import co.touchlab.kermit.Logger
import com.nuvio.app.features.trailer.TrailerPlaybackResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.net.URI

/** Something to play on the car screen, already resolved to media URLs. */
data class CarCastItem(
    val videoUrl: String,
    val audioUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val title: String,
    val subtitle: String? = null,
)

/** Remote commands from the passenger page. */
enum class CarCastCommand { TOGGLE_PAUSE, STOP, BACK, FORWARD }

/**
 * Receives "play this on the car" requests from the share sheet and the passenger web page.
 * Links are resolved here (YouTube → stream URLs). The car session, when running, picks the
 * result up from [pending]; if the car isn't connected yet, it plays when it connects.
 */
object CarCastHub {
    private val log = Logger.withTag("NuvioCarCast")
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _pending = MutableStateFlow<CarCastItem?>(null)
    val pending: StateFlow<CarCastItem?> = _pending.asStateFlow()

    private val _commands = MutableStateFlow<Pair<Long, CarCastCommand>?>(null)
    val commands: StateFlow<Pair<Long, CarCastCommand>?> = _commands.asStateFlow()

    /** Set by the car session so senders can tell whether the car is connected. */
    @Volatile
    var carConnected: Boolean = false

    /** Where passengers open the "send to car" page, while Nuvio Auto runs (empty if off). */
    @Volatile var passengerAddresses: List<String> = emptyList()

    /** Updated by the car session for the passenger page's "now playing" line. */
    @Volatile
    var nowPlaying: String? = null

    sealed interface Result {
        data class Queued(val title: String, val carConnected: Boolean) : Result
        data class Rejected(val reason: String) : Result
    }

    /** Resolves [text] (a URL, or shared text that contains one) and queues it for the car. */
    suspend fun submit(text: String, sender: String?): Result {
        val link = extractLink(text) ?: return Result.Rejected("No link found in what was shared.")
        val item = try {
            resolve(link, sender)
        } catch (error: Exception) {
            log.w(error) { "Couldn't resolve $link" }
            null
        } ?: return Result.Rejected(
            "Can't play that link. YouTube links and direct video links (mp4, m3u8, mkv…) work.",
        )
        _pending.value = item
        return Result.Queued(item.title, carConnected)
    }

    fun command(command: CarCastCommand) {
        _commands.value = System.nanoTime() to command
    }

    /** Called by the car once it has started playing [item]. */
    fun consume(item: CarCastItem) {
        if (_pending.value == item) _pending.value = null
    }

    internal fun extractLink(text: String): String? =
        LINK_REGEX.find(text.trim())?.value?.trimEnd('.', ',', ')', ']', '"', '\'')

    private suspend fun resolve(link: String, sender: String?): CarCastItem? = withContext(Dispatchers.IO) {
        val uri = runCatching { URI(link) }.getOrNull() ?: return@withContext null
        val host = uri.host?.lowercase().orEmpty()
        val from = sender?.takeIf { it.isNotBlank() }?.let { "Sent by $it" }
        if (isYouTubeHost(host)) {
            val source = TrailerPlaybackResolver.resolveFromYouTubeUrl(link)
                ?: return@withContext TrailerPlaybackResolver.resolveSingleUrlFromYouTubeUrl(link)
                    ?.let { CarCastItem(videoUrl = it, title = "YouTube", subtitle = from) }
            return@withContext CarCastItem(
                videoUrl = source.videoUrl,
                audioUrl = source.audioUrl,
                title = "YouTube",
                subtitle = from,
            )
        }
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return@withContext null
        if (!looksLikeMedia(uri)) return@withContext null
        val name = uri.path.substringAfterLast('/').substringBeforeLast('.').ifBlank { host }
        CarCastItem(videoUrl = link, title = name, subtitle = from)
    }

    private fun isYouTubeHost(host: String): Boolean =
        host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com")

    /** A path with a media extension, or a HEAD/GET whose content type is video or a playlist. */
    private fun looksLikeMedia(uri: URI): Boolean {
        val path = uri.path.orEmpty().lowercase()
        if (MEDIA_EXTENSIONS.any { path.endsWith(it) }) return true
        return runCatching {
            val connection = uri.toURL().openConnection() as java.net.HttpURLConnection
            connection.instanceFollowRedirects = true
            connection.requestMethod = "GET"
            connection.setRequestProperty("Range", "bytes=0-0")
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            try {
                val type = connection.contentType?.lowercase().orEmpty()
                type.startsWith("video/") || type.startsWith("audio/") ||
                    type.contains("mpegurl") || type.contains("dash+xml") || type == "application/octet-stream"
            } finally {
                connection.disconnect()
            }
        }.getOrDefault(false)
    }

    private val LINK_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    private val MEDIA_EXTENSIONS = listOf(
        ".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi", ".ts", ".m3u8", ".mpd", ".mp3", ".m4a",
    )
}
