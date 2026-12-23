package com.nuvio.app.features.livetv.cast

import android.content.Context
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import co.touchlab.kermit.Logger
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.CastStatusCodes
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import com.nuvio.app.features.livetv.data.LiveTvFiles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal actual object LiveTvCast {
    private val log = Logger.withTag("LiveTvCast")
    private val _state = MutableStateFlow(LiveCastState())
    actual val state: StateFlow<LiveCastState> = _state.asStateFlow()

    private val selector = MediaRouteSelector.Builder()
        .addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID))
        .build()
    private var preparing = false
    private var castContext: CastContext? = null
    private var router: MediaRouter? = null
    private var searching = false
    private var session: CastSession? = null
    private var client: RemoteMediaClient? = null
    private var sent: LiveCastItem? = null
    /** [sent] once the device accepted it; until then its status is still about the previous channel. */
    private var loaded: LiveCastItem? = null

    actual fun prepare() {
        if (preparing || castContext != null) return
        val context: Context = LiveTvFiles.context ?: return
        preparing = true
        // Fails on phones without Google Play services: there's no Cast button then.
        runCatching {
            CastContext.getSharedInstance(context, ContextCompat.getMainExecutor(context))
                .addOnSuccessListener { cast ->
                    preparing = false
                    castContext = cast
                    router = MediaRouter.getInstance(context)
                    cast.sessionManager.addSessionManagerListener(sessions, CastSession::class.java)
                    _state.update { it.copy(available = true) }
                    cast.sessionManager.currentCastSession?.takeIf { it.isConnected }?.let(::connected)
                }
                .addOnFailureListener { e -> preparing = false; log.w(e) { "Google Cast isn't available" } }
        }.onFailure { e -> preparing = false; log.w(e) { "Google Cast isn't available" } }
    }

    // ---------------------------------------------------------------- devices

    private val routes = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = listDevices()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = listDevices()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = listDevices()
    }

    private fun castRoutes(): List<MediaRouter.RouteInfo> =
        router?.routes.orEmpty().filter { !it.isDefault && it.isEnabled && it.matchesSelector(selector) }

    private fun listDevices() {
        val found = castRoutes().map { LiveCastDevice(it.id, it.name) }.distinctBy { it.id }.sortedBy { it.name.lowercase() }
        _state.update { it.copy(devices = found) }
    }

    actual fun startSearch() {
        val r = router ?: return
        if (searching) return
        searching = true
        r.addCallback(selector, routes, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        listDevices()
    }

    actual fun stopSearch() {
        if (!searching) return
        searching = false
        router?.removeCallback(routes)
    }

    actual fun connect(deviceId: String) {
        val route = castRoutes().firstOrNull { it.id == deviceId } ?: return
        _state.update { it.copy(connectingId = deviceId, connectFailed = false, failedUrl = null) }
        // Google Cast sees the pick and starts the session.
        route.select()
    }

    // ---------------------------------------------------------------- session

    private val sessions = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) = Unit
        override fun onSessionStarted(session: CastSession, sessionId: String) = connected(session)
        override fun onSessionStartFailed(session: CastSession, error: Int) {
            log.w { "Couldn't connect to the Cast device: ${CastStatusCodes.getStatusCodeString(error)}" }
            disconnected(failed = true)
        }
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionEnded(session: CastSession, error: Int) = disconnected()
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = connected(session)
        override fun onSessionResumeFailed(session: CastSession, error: Int) = disconnected()
        // A short network drop: the device plays on, and Google Cast reconnects or ends the session.
        override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
    }

    private val playback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val c = client ?: return
            val failed = c.playerState == MediaStatus.PLAYER_STATE_IDLE && c.idleReason == MediaStatus.IDLE_REASON_ERROR
            if (failed) loaded?.let { failedToPlay(it) }
            _state.update { it.copy(paused = c.isPaused) }
        }
    }

    private fun connected(session: CastSession) {
        client?.unregisterCallback(playback)
        this.session = session
        client = session.remoteMediaClient?.also { it.registerCallback(playback) }
        _state.update {
            it.copy(
                connectingId = null, connectFailed = false,
                connectedTo = session.castDevice?.friendlyName?.takeIf { n -> n.isNotBlank() } ?: "Chromecast",
                paused = client?.isPaused == true,
            )
        }
    }

    private fun disconnected(failed: Boolean = false) {
        client?.unregisterCallback(playback)
        client = null
        session = null
        sent = null
        loaded = null
        _state.update { it.copy(connectingId = null, connectedTo = null, paused = false, connectFailed = failed, failedUrl = null) }
    }

    actual fun disconnect() {
        castContext?.sessionManager?.endCurrentSession(true)
    }

    // ---------------------------------------------------------------- playing

    actual fun play(item: LiveCastItem) {
        val c = client ?: return
        val active = c.playerState != MediaStatus.PLAYER_STATE_IDLE && c.playerState != MediaStatus.PLAYER_STATE_UNKNOWN
        if (active && c.mediaInfo?.contentId == item.url) {
            sent = item
            loaded = item
            return
        }
        sent = item
        loaded = null
        _state.update { it.copy(failedUrl = null) }
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_GENERIC).apply {
            putString(MediaMetadata.KEY_TITLE, item.title)
            item.subtitle?.let { putString(MediaMetadata.KEY_SUBTITLE, it) }
            item.logo?.let { addImage(WebImage(Uri.parse(it))) }
        }
        val media = MediaInfo.Builder(item.url)
            .setStreamType(MediaInfo.STREAM_TYPE_LIVE)
            .setContentType(if (item.hls) "application/x-mpegURL" else "video/mp2t")
            .setMetadata(metadata)
            .build()
        c.load(MediaLoadRequestData.Builder().setMediaInfo(media).setAutoplay(true).build()).setResultCallback { result ->
            val code = result.status.statusCode
            if (result.status.isSuccess && sent === item) loaded = item
            // Replaced: another channel was picked before this one started.
            if (!result.status.isSuccess && code != CastStatusCodes.REPLACED && code != CastStatusCodes.CANCELED) failedToPlay(item)
        }
    }

    private fun failedToPlay(item: LiveCastItem) {
        if (sent !== item || _state.value.failedUrl == item.url) return
        log.w { "The Cast device couldn't play the channel" }
        _state.update { it.copy(failedUrl = item.url) }
    }

    actual fun setPaused(paused: Boolean) {
        val c = client ?: return
        if (paused) c.pause() else c.play()
    }

    actual fun changeVolume(delta: Double) {
        val s = session ?: return
        // Throws when the connection just dropped.
        runCatching { s.volume = (s.volume + delta).coerceIn(0.0, 1.0) }
    }
}
