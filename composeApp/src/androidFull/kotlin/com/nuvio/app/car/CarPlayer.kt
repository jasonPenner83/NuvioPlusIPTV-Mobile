package com.nuvio.app.car

import android.content.Context
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import co.touchlab.kermit.Logger
import com.nuvio.app.car.media.CarMediaHub
import com.nuvio.app.features.player.PlayerPlaybackNetworking
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.watchprogress.WatchProgressPlaybackSession
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class CarPlaybackState(
    val title: String? = null,
    val subtitle: String? = null,
    val isActive: Boolean = false,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val error: String? = null,
    val isLive: Boolean = false,
    /** Played to the end. */
    val isEnded: Boolean = false,
)

/**
 * Small ExoPlayer wrapper for the car. It plays one stream at a time and renders into whatever
 * [Surface] [CarVideoSurface] hands it. All calls must be made on the main thread.
 */
@OptIn(UnstableApi::class)
class CarPlayer(private val context: Context) {
    private val log = Logger.withTag("NuvioCarPlayer")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(CarPlaybackState())
    val state: StateFlow<CarPlaybackState> = _state.asStateFlow()

    private var player: ExoPlayer? = null
    private var surface: Surface? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var ticker: Job? = null
    // Letterboxing uses a Media3 effect (a GPU stage between decoder and surface). If it errors,
    // or no frame reaches the screen within a few seconds, it is turned off for the session and
    // the video plays stretched instead.
    private var effectsFailed = false
    private var firstFrameRendered = false
    private var frameWatchdog: Job? = null

    /** Called whenever the player becomes active or idle, so the surface can redraw. */
    var onActiveChanged: ((Boolean) -> Unit)? = null

    private val listener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            firstFrameRendered = true
            frameWatchdog?.cancel()
        }

        override fun onEvents(player: Player, events: Player.Events) {
            publish()
        }

        override fun onPlayerError(error: PlaybackException) {
            log.w(error) { "Car playback error" }
            if (!effectsFailed && error.errorCode in 7000..7999) {
                // 7xxx = video frame processing errors: the letterbox effect is not supported on
                // this phone. Retry without it (video will be stretched).
                effectsFailed = true
                scope.launch { retryCurrent() }
                return
            }
            _state.value = _state.value.copy(
                error = error.errorCodeName.removePrefix("ERROR_CODE_").replace('_', ' ').lowercase()
                    .replaceFirstChar { it.uppercase() },
                isPlaying = false,
                isBuffering = false,
            )
        }
    }

    private var currentUrl: String? = null
    private var currentAudioUrl: String? = null
    private var currentHeaders: Map<String, String> = emptyMap()
    // What the app's Continue watching should remember for this video (null for live TV).
    private var progressSession: WatchProgressPlaybackSession? = null
    private var currentArtwork: String? = null
    private var currentBingeGroup: String? = null

    /** What is playing, for Continue watching and "play next episode" (null for live TV). */
    val progressInfo: WatchProgressPlaybackSession? get() = progressSession

    /** The stream's binge group, so the next episode can pick a matching stream. */
    val bingeGroup: String? get() = currentBingeGroup

    fun play(
        url: String,
        headers: Map<String, String>,
        title: String,
        subtitle: String?,
        startPositionMs: Long = 0L,
        audioUrl: String? = null,
        progress: WatchProgressPlaybackSession? = null,
        artworkUrl: String? = null,
        bingeGroup: String? = null,
    ) {
        releasePlayer()
        progressSession = progress
        currentArtwork = artworkUrl
        currentBingeGroup = bingeGroup
        currentUrl = url
        currentAudioUrl = audioUrl
        currentHeaders = headers
        _state.value = CarPlaybackState(
            title = title,
            subtitle = subtitle,
            isActive = true,
            isBuffering = true,
        )
        CarVideoSettings.load(context)
        val renderersFactory = SyncedRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)
        val dataSourceFactory = PlayerPlaybackNetworking.createDataSourceFactory(context, headers)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        val exo = ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        exo.addListener(listener)
        // For adaptive streams (HLS/DASH, YouTube), don't fetch renditions sharper than the screen.
        if (surfaceWidth > 0 && surfaceHeight > 0) {
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setViewportSize(surfaceWidth, surfaceHeight, false)
                .build()
        }
        applyLetterbox(exo)
        surface?.let(exo::setVideoSurface)
        if (audioUrl.isNullOrBlank()) {
            exo.setMediaItem(CarMediaHub.mediaItem(url, title, subtitle, artworkUrl), startPositionMs)
        } else {
            // Separate video and audio tracks (e.g. YouTube adaptive formats).
            exo.setMediaSource(
                MergingMediaSource(
                    mediaSourceFactory.createMediaSource(CarMediaHub.mediaItem(url, title, subtitle, artworkUrl)),
                    mediaSourceFactory.createMediaSource(MediaItem.fromUri(audioUrl)),
                ),
                startPositionMs,
            )
        }
        exo.playWhenReady = true
        exo.prepare()
        player = exo
        // Let Android Auto know what's playing (taskbar card, steering-wheel buttons).
        CarMediaHub.attach(context, exo)
        firstFrameRendered = false
        startFrameWatchdog()
        startTicker()
        onActiveChanged?.invoke(true)
    }

    fun togglePlayPause() {
        val exo = player ?: return
        if (exo.playbackState == Player.STATE_ENDED) {
            exo.seekTo(0)
            exo.play()
        } else if (exo.isPlaying || exo.playWhenReady) {
            exo.pause()
        } else {
            exo.play()
        }
        publish()
    }

    fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 }
        var target = exo.currentPosition + deltaMs
        if (target < 0) target = 0
        if (duration != null && target > duration - 1_000) target = (duration - 1_000).coerceAtLeast(0)
        exo.seekTo(target)
        publish()
    }

    fun stop() {
        releasePlayer()
        currentUrl = null
        _state.value = CarPlaybackState()
        onActiveChanged?.invoke(false)
    }

    fun attachSurface(surface: Surface?, width: Int, height: Int) {
        this.surface = surface
        this.surfaceWidth = width
        this.surfaceHeight = height
        val exo = player ?: return
        if (surface == null) {
            exo.clearVideoSurface()
        } else {
            applyLetterbox(exo)
            exo.setVideoSurface(surface)
        }
    }

    fun detachSurface(surface: Surface?) {
        if (surface != null && this.surface !== surface) return
        player?.clearVideoSurface()
        this.surface = null
    }

    val hasActivePlayer: Boolean get() = player != null

    /** The URL of what is playing now, or null when idle. */
    val playingUrl: String? get() = currentUrl

    fun release() {
        releasePlayer()
        scope.cancel()
    }

    /**
     * MediaCodec stretches video to fill the surface. Scaling the frames to the surface size
     * with SCALE_TO_FIT keeps the aspect ratio and adds black bars instead.
     */
    private fun applyLetterbox(exo: ExoPlayer) {
        if (effectsFailed || surfaceWidth <= 0 || surfaceHeight <= 0) return
        val layout = when (CarVideoSettings.sizeMode) {
            CarVideoSettings.SizeMode.FIT -> Presentation.LAYOUT_SCALE_TO_FIT
            CarVideoSettings.SizeMode.FILL -> Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
            // Stretch is the plain path: no GPU stage, the surface scales the picture itself.
            CarVideoSettings.SizeMode.STRETCH -> return
        }
        runCatching {
            exo.setVideoEffects(listOf(Presentation.createForWidthAndHeight(surfaceWidth, surfaceHeight, layout)))
        }.onFailure { error ->
            log.w(error) { "Picture size effect unavailable, video will be stretched" }
            effectsFailed = true
        }
    }

    /** True if this phone couldn't run the Fit/Fill effect, so video is shown stretched. */
    val sizeEffectUnavailable: Boolean get() = effectsFailed

    /** Applies a new picture size by reopening the current video at the same position. */
    fun applySizeMode() {
        if (player == null) return
        retryCurrent()
    }

    /** Falls back to no letterbox if audio plays but no video frame ever reaches the surface. */
    private fun startFrameWatchdog() {
        frameWatchdog?.cancel()
        if (effectsFailed || CarVideoSettings.sizeMode == CarVideoSettings.SizeMode.STRETCH) return
        frameWatchdog = scope.launch {
            while (isActive) {
                delay(2_000)
                val exo = player ?: return@launch
                if (firstFrameRendered || surface == null) continue
                if (exo.videoFormat != null && exo.playbackState == Player.STATE_READY && exo.isPlaying && exo.currentPosition > 6_000) {
                    log.w { "No video frame with letterbox effect; retrying without it" }
                    effectsFailed = true
                    retryCurrent()
                    return@launch
                }
            }
        }
    }

    fun seekTo(positionMs: Long) {
        val exo = player ?: return
        exo.seekTo(positionMs.coerceAtLeast(0L))
        publish()
    }

    fun setPlaying(playing: Boolean) {
        val exo = player ?: return
        if (playing) exo.play() else exo.pause()
        publish()
    }

    private fun retryCurrent() {
        val url = currentUrl ?: return
        val snapshot = _state.value
        val position = player?.currentPosition ?: 0L
        play(url, currentHeaders, snapshot.title.orEmpty(), snapshot.subtitle, position, currentAudioUrl, progressSession, currentArtwork, currentBingeGroup)
    }

    private fun releasePlayer() {
        saveProgress()
        frameWatchdog?.cancel()
        ticker?.cancel()
        ticker = null
        player?.let { exo ->
            CarMediaHub.detach(exo)
            exo.removeListener(listener)
            exo.clearVideoSurface()
            exo.release()
        }
        player = null
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            var ticks = 0
            while (isActive) {
                publish()
                if (++ticks % PROGRESS_SAVE_TICKS == 0 && player?.isPlaying == true) saveProgress()
                delay(1_000)
            }
        }
    }

    /** Saves the position to the app's watch progress, so Continue watching picks it up. */
    private fun saveProgress() {
        val session = progressSession ?: return
        val exo = player ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return
        if (exo.isCurrentMediaItemLive) return
        val position = exo.currentPosition.coerceAtLeast(0L)
        if (position < MIN_PROGRESS_MS) return
        runCatching {
            WatchProgressRepository.upsertPlaybackProgress(
                session = session,
                snapshot = PlayerPlaybackSnapshot(
                    isLoading = false,
                    isOpening = false,
                    isPlaying = exo.isPlaying,
                    isEnded = exo.playbackState == Player.STATE_ENDED,
                    durationMs = duration,
                    positionMs = position,
                    isSeekable = true,
                ),
            )
        }.onFailure { log.w(it) { "Couldn't save watch progress" } }
    }

    private fun publish() {
        val exo = player ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
        _state.value = _state.value.copy(
            isActive = true,
            isPlaying = exo.isPlaying,
            isBuffering = exo.playbackState == Player.STATE_BUFFERING,
            positionMs = exo.currentPosition.coerceAtLeast(0L),
            durationMs = duration,
            isLive = exo.isCurrentMediaItemLive,
            isEnded = exo.playbackState == Player.STATE_ENDED,
            error = if (exo.playerError == null) null else _state.value.error,
        )
    }
}

private const val PROGRESS_SAVE_TICKS = 15
private const val MIN_PROGRESS_MS = 10_000L

internal fun formatCarTime(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
