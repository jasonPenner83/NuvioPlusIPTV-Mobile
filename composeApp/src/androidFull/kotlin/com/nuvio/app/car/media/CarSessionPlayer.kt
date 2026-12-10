package com.nuvio.app.car.media

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi

/**
 * The player Android Auto's media controls talk to. It wraps the car player's ExoPlayer (or an
 * idle one), always offers next/previous (channel change on Live TV, skip on videos), and turns
 * "play this item" from Android Auto's media browser into a Nuvio channel start.
 */
@OptIn(UnstableApi::class)
internal class CarSessionPlayer(
    player: Player,
    private val actions: Actions,
) : ForwardingPlayer(player) {
    interface Actions {
        fun next()
        fun previous()
        fun playMediaId(mediaId: String)
    }

    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon()
            .addAll(
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
            )
            .build()

    override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)

    override fun seekToNext() = actions.next()
    override fun seekToNextMediaItem() = actions.next()
    override fun seekToPrevious() = actions.previous()
    override fun seekToPreviousMediaItem() = actions.previous()
    override fun hasNextMediaItem(): Boolean = true
    override fun hasPreviousMediaItem(): Boolean = true

    private fun route(items: List<MediaItem>) {
        items.firstOrNull()?.mediaId?.takeIf { it.isNotBlank() }?.let(actions::playMediaId)
    }

    override fun setMediaItem(mediaItem: MediaItem) = route(listOf(mediaItem))
    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) = route(listOf(mediaItem))
    override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) = route(listOf(mediaItem))
    override fun setMediaItems(mediaItems: MutableList<MediaItem>) = route(mediaItems)
    override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) = route(mediaItems)
    override fun setMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long) =
        route(mediaItems.drop(startIndex.coerceAtLeast(0)).ifEmpty { mediaItems })
    override fun addMediaItem(mediaItem: MediaItem) = route(listOf(mediaItem))
    override fun addMediaItem(index: Int, mediaItem: MediaItem) = route(listOf(mediaItem))
    override fun addMediaItems(mediaItems: MutableList<MediaItem>) = route(mediaItems)
    override fun addMediaItems(index: Int, mediaItems: MutableList<MediaItem>) = route(mediaItems)

    /** True if this wraps [player]. */
    fun wraps(player: Player): Boolean = wrappedPlayer === player
}
