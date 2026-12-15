package com.nuvio.app.car

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink

/** Picture size and audio sync choices for the car screen, kept on the phone. */
object CarVideoSettings {
    enum class SizeMode(val label: String, val detail: String) {
        FIT("Fit", "Whole picture, black bars"),
        FILL("Fill", "Fills the screen, trims the edges"),
        STRETCH("Stretch", "Fills the screen, slightly stretched"),
    }

    /** Streams above this height are hidden in the car stream list (the screen is 800x415). */
    enum class MaxQuality(val label: String, val maxHeight: Int) {
        P720("720p", 720),
        P1080("1080p", 1080),
        ANY("Any", Int.MAX_VALUE),
    }

    private const val PREFS = "nuvio_car_video"
    const val SYNC_STEP_MS = 50
    const val SYNC_LIMIT_MS = 1_000

    /** Ready-made offsets for sound that arrives after the picture (picture held back). */
    val SOUND_LATE_PRESETS = listOf(100, 200, 300, 400, 600, 800)

    /** Ready-made offsets for sound that arrives before the picture (picture moved earlier). */
    val SOUND_EARLY_PRESETS = listOf(50, 100, 150, 200, 300, 500)

    /** Plain words for an offset, as shown on the car and the phone. */
    fun describeSync(delayMs: Int): String = when {
        delayMs == 0 -> "In sync (no adjustment)"
        delayMs > 0 -> "Sound after picture: picture held back $delayMs ms"
        else -> "Sound before picture: picture moved ${-delayMs} ms earlier"
    }

    @Volatile var sizeMode: SizeMode = SizeMode.FIT
        private set

    /**
     * How long to hold the picture back, in ms, to match sound that arrives late (wireless
     * Android Auto adds audio delay). Negative values move the picture earlier.
     */
    @Volatile var audioDelayMs: Int = 0
        private set

    @Volatile var maxQuality: MaxQuality = MaxQuality.P1080
        private set

    /** Passenger web page (send links from any phone on the same Wi-Fi). */
    @Volatile var passengerPageEnabled: Boolean = true
        private set

    /** DLNA receiver, so passenger apps like Web Video Caster can cast to the car. */
    @Volatile var dlnaEnabled: Boolean = true
        private set

    /**
     * Show video when the car doesn't report its speed. Off by default (safe as shipped); for
     * setups where a proxy hides the speed from apps.
     */
    @Volatile var videoWithoutSpeed: Boolean = false
        private set

    /** Series: start the next episode when one ends. */
    @Volatile var autoPlayNext: Boolean = true
        private set

    /** Home page as a poster grid (needs Car API 8); off shows the plain list. */
    @Volatile var gridHome: Boolean = true
        private set

    private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sizeMode = runCatching { SizeMode.valueOf(p.getString("size", null) ?: "FIT") }.getOrDefault(SizeMode.FIT)
        audioDelayMs = p.getInt("delay", 0).coerceIn(-SYNC_LIMIT_MS, SYNC_LIMIT_MS)
        passengerPageEnabled = p.getBoolean("passenger_page", true)
        dlnaEnabled = p.getBoolean("dlna", true)
        videoWithoutSpeed = p.getBoolean("no_speed_ok", false)
        autoPlayNext = p.getBoolean("auto_next", true)
        gridHome = p.getBoolean("grid_home", true)
        maxQuality = runCatching { MaxQuality.valueOf(p.getString("maxq", null) ?: "P1080") }.getOrDefault(MaxQuality.P1080)
        loaded = true
    }

    fun setSizeMode(context: Context, mode: SizeMode) {
        sizeMode = mode
        save(context)
    }

    fun setAudioDelay(context: Context, delayMs: Int) {
        audioDelayMs = delayMs.coerceIn(-SYNC_LIMIT_MS, SYNC_LIMIT_MS)
        save(context)
    }

    fun setPassengerPageEnabled(context: Context, enabled: Boolean) {
        passengerPageEnabled = enabled
        save(context)
    }

    fun setDlnaEnabled(context: Context, enabled: Boolean) {
        dlnaEnabled = enabled
        save(context)
    }

    fun setVideoWithoutSpeed(context: Context, enabled: Boolean) {
        videoWithoutSpeed = enabled
        save(context)
    }

    fun setAutoPlayNext(context: Context, enabled: Boolean) {
        autoPlayNext = enabled
        save(context)
    }

    fun setGridHome(context: Context, enabled: Boolean) {
        gridHome = enabled
        save(context)
    }

    fun setMaxQuality(context: Context, quality: MaxQuality) {
        maxQuality = quality
        save(context)
    }

    private fun save(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("size", sizeMode.name)
            .putInt("delay", audioDelayMs)
            .putString("maxq", maxQuality.name)
            .putBoolean("passenger_page", passengerPageEnabled)
            .putBoolean("dlna", dlnaEnabled)
            .putBoolean("no_speed_ok", videoWithoutSpeed)
            .putBoolean("auto_next", autoPlayNext)
            .putBoolean("grid_home", gridHome)
            .apply()
    }
}

/** Best guess at a stream's video height from its name and file name, or null if unknown. */
internal fun guessStreamHeight(texts: List<String?>): Int? {
    val text = texts.filterNotNull().joinToString(" ").lowercase()
    return when {
        Regex("""\b(2160p|4k|uhd)\b""").containsMatchIn(text) -> 2160
        Regex("""\b1440p\b""").containsMatchIn(text) -> 1440
        Regex("""\b(1080p|1080i|fhd)\b""").containsMatchIn(text) -> 1080
        Regex("""\b720p\b""").containsMatchIn(text) -> 720
        Regex("""\b(576p|540p|480p|360p)\b""").containsMatchIn(text) -> 480
        else -> null
    }
}

/**
 * Renderers whose audio clock runs [CarVideoSettings.audioDelayMs] behind the real audio
 * position. Video frames are timed against that clock, so the picture is held back by the same
 * amount, which lines it up with sound that reaches the car late. Changes apply immediately.
 */
@OptIn(UnstableApi::class)
internal class SyncedRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink? {
        val base = super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams) ?: return null
        return object : ForwardingAudioSink(base) {
            override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
                val position = super.getCurrentPositionUs(sourceEnded)
                if (position == AudioSink.CURRENT_POSITION_NOT_SET) return position
                return (position - CarVideoSettings.audioDelayMs * 1_000L).coerceAtLeast(0L)
            }
        }
    }
}
