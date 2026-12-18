package com.nuvio.app.car.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import co.touchlab.kermit.Logger
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.car.screens.CarLiveTv
import com.nuvio.app.car.screens.CarTvPlayback
import com.nuvio.app.features.livetv.model.LiveChannel

/**
 * Connects the car player to Android Auto's media system, so Android Auto knows what's playing:
 * the taskbar's now-playing card, steering-wheel buttons, and an audio-only "Nuvio Auto" entry in
 * Android Auto's media apps that lists favorite and recent Live TV channels.
 */
@OptIn(UnstableApi::class)
internal object CarMediaHub : CarSessionPlayer.Actions {
    private val log = Logger.withTag("NuvioCarMedia")
    const val TV_PREFIX = "tv:"

    private var appContext: Context? = null
    private var service: NuvioCarMediaService? = null

    /** The car screen's player while Nuvio Auto is open on the car. */
    var carPlayer: CarPlayer? = null

    /** Used when a channel is started from the media entry with the car screen closed (audio only). */
    private var fallbackPlayer: CarPlayer? = null

    /** The ExoPlayer the car player is using now, if any. */
    private var currentExo: Player? = null

    fun register(context: Context, player: CarPlayer) {
        appContext = context.applicationContext
        carPlayer = player
    }

    fun unregister(player: CarPlayer) {
        if (carPlayer === player) carPlayer = null
    }

    internal fun onServiceCreated(s: NuvioCarMediaService) {
        service = s
        appContext = s.applicationContext
        currentExo?.let { s.usePlayer(CarSessionPlayer(it, this)) }
    }

    internal fun onServiceDestroyed(s: NuvioCarMediaService) {
        if (service === s) service = null
        fallbackPlayer?.release()
        fallbackPlayer = null
    }

    /** Called by [CarPlayer] when it starts a new ExoPlayer. */
    fun attach(context: Context, exo: Player) {
        appContext = context.applicationContext
        currentExo = exo
        val s = service
        if (s != null) {
            s.usePlayer(CarSessionPlayer(exo, this))
        } else {
            // Starting the service lets Android Auto find the session and show it in the taskbar.
            runCatching {
                context.startService(Intent(context, NuvioCarMediaService::class.java))
            }.onFailure { log.w(it) { "Couldn't start the media service" } }
        }
    }

    /** Called by [CarPlayer] just before it releases [exo]. */
    fun detach(exo: Player) {
        if (currentExo === exo) currentExo = null
        service?.releasePlayer(exo)
    }

    /** Media item for an ExoPlayer, carrying what Android Auto shows. */
    fun mediaItem(url: String, title: String, subtitle: String?, artworkUrl: String?): MediaItem =
        MediaItem.Builder()
            .setUri(url)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setDisplayTitle(title)
                    .setArtist(subtitle)
                    .setSubtitle(subtitle)
                    .setArtworkUri(artworkUrl?.takeIf { it.isNotBlank() }?.let(Uri::parse))
                    .build(),
            )
            .build()

    private fun player(): CarPlayer? {
        carPlayer?.let { return it }
        val ctx = appContext ?: return null
        return fallbackPlayer ?: CarPlayer(ctx).also { fallbackPlayer = it }
    }

    override fun next() = step(1)

    override fun previous() = step(-1)

    private fun step(delta: Int) {
        val p = carPlayer ?: fallbackPlayer ?: return
        val ctx = appContext ?: return
        if (CarTvPlayback.isCurrent(p)) CarTvPlayback.step(ctx, p, delta) else p.seekBy(if (delta > 0) 30_000L else -15_000L)
    }

    override fun playMediaId(mediaId: String) {
        if (!mediaId.startsWith(TV_PREFIX)) return
        val key = mediaId.removePrefix(TV_PREFIX)
        val channels = CarLiveTv.channels()
        val channel = channels.firstOrNull { it.key == key } ?: return
        val group = channels.filter { it.groupId == channel.groupId }.ifEmpty { listOf(channel) }
        val p = player() ?: return
        CarTvPlayback.play(appContext ?: return, p, group, group.indexOf(channel).coerceAtLeast(0))
    }

    /** Channels offered in Android Auto's media browser: favorites first, then recents. */
    fun browseChannels(): List<LiveChannel> {
        val channels = CarLiveTv.channels()
        return (CarLiveTv.favorites(channels) + CarLiveTv.recents(channels)).distinctBy { it.key }.take(40)
    }

    fun channelItem(channel: LiveChannel): MediaItem =
        MediaItem.Builder()
            .setMediaId(TV_PREFIX + channel.key)
            .setUri(channel.url)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(channel.name)
                    .setSubtitle(channel.group)
                    .setArtist(channel.group)
                    .setArtworkUri(channel.logo?.takeIf { it.isNotBlank() }?.let(Uri::parse))
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_TV_CHANNEL)
                    .build(),
            )
            .build()
}
