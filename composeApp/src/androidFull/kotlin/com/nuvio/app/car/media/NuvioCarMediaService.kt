package com.nuvio.app.car.media

import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.nuvio.app.car.CarAppData
import com.nuvio.app.features.livetv.data.LiveTvRepository

/**
 * Android Auto's view of Nuvio Auto as a media app. Its session follows whatever the car player
 * is playing (an idle player when nothing is), and its browse tree lists favorite and recent
 * Live TV channels for audio-only listening.
 */
@OptIn(UnstableApi::class)
class NuvioCarMediaService : MediaLibraryService() {
    private lateinit var idle: ExoPlayer
    private var session: MediaLibrarySession? = null

    override fun onCreate() {
        super.onCreate()
        runCatching { CarAppData.ensureReady(applicationContext) }
        idle = ExoPlayer.Builder(this).build()
        session = MediaLibrarySession.Builder(this, CarSessionPlayer(idle, CarMediaHub), Callback()).build()
        CarMediaHub.onServiceCreated(this)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    /** Points the session at [player] (the car player's ExoPlayer, wrapped). */
    internal fun usePlayer(player: CarSessionPlayer) {
        session?.player = player
    }

    /** The car player is about to release [exo]: fall back to the idle player. */
    internal fun releasePlayer(exo: Player) {
        val s = session ?: return
        val current = s.player as? CarSessionPlayer
        if (current == null || current.wraps(exo)) s.player = CarSessionPlayer(idle, CarMediaHub)
    }

    override fun onDestroy() {
        CarMediaHub.onServiceDestroyed(this)
        session?.release()
        session = null
        idle.release()
        super.onDestroy()
    }

    private inner class Callback : MediaLibrarySession.Callback {
        private val root = MediaItem.Builder()
            .setMediaId(ROOT_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Live TV")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_TV_CHANNELS)
                    .build(),
            )
            .build()

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(LibraryResult.ofItem(root, params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            if (parentId != ROOT_ID) return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(), params))
            runCatching { LiveTvRepository.ensureLoaded() }
            val items = CarMediaHub.browseChannels().map(CarMediaHub::channelItem)
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val item = CarMediaHub.browseChannels().map(CarMediaHub::channelItem).firstOrNull { it.mediaId == mediaId }
            return Futures.immediateFuture(
                if (item != null) LibraryResult.ofItem(item, null) else LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE),
            )
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            // CarSessionPlayer turns these into a channel start by media id.
            return Futures.immediateFuture(mediaItems)
        }
    }

    private companion object {
        const val ROOT_ID = "nuvio-root"
    }
}
