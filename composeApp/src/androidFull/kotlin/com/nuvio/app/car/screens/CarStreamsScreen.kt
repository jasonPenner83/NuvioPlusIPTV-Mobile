package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.car.CarVideoSettings
import com.nuvio.app.car.guessStreamHeight
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.watchprogress.WatchProgressPlaybackSession
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.shouldTreatAsInProgressForContinueWatching
import com.nuvio.app.features.streams.StreamsRepository
import com.nuvio.app.features.streams.StreamsUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Lists streams from the user's addons (through the same StreamsRepository the phone uses) and
 * plays the one picked on the car surface.
 *
 * First milestone: direct HTTP(S) links, plus debrid links the app can resolve with the user's
 * debrid key. Torrent (P2P), YouTube and external-only streams are hidden for now.
 */
class CarStreamsScreen(
    carContext: CarContext,
    private val player: CarPlayer,
    private val type: String,
    private val videoId: String,
    private val parentMetaId: String,
    private val title: String,
    private val subtitle: String?,
    private val season: Int?,
    private val episode: Int?,
    private val poster: String? = null,
    /** Where to start; null means "resume from saved progress, if any". */
    private val startPositionMs: Long? = null,
) : NuvioCarScreen(carContext) {
    private var state: StreamsUiState? = null
    private var preparing: String? = null
    private val requestToken = StreamsRepository.requestToken(
        type = type,
        videoId = videoId,
        season = season,
        episode = episode,
        manualSelection = true,
    )

    init {
        CarVideoSettings.load(carContext)
        StreamsRepository.load(
            type = type,
            videoId = videoId,
            parentMetaId = parentMetaId,
            season = season,
            episode = episode,
            manualSelection = true,
        )
        scope.launch {
            StreamsRepository.uiState.collect { next ->
                if (next.requestToken != requestToken) return@collect
                state = next
                invalidateSoon()
            }
        }
    }

    private fun streamHeight(stream: StreamItem): Int? = guessStreamHeight(
        listOf(
            stream.clientResolve?.stream?.raw?.parsed?.resolution,
            stream.name,
            stream.title,
            stream.description,
            stream.behaviorHints.filename,
            stream.clientResolve?.filename,
        ),
    )

    private fun isCarPlayable(stream: StreamItem): Boolean =
        stream.playableDirectUrl != null || DirectDebridPlaybackResolver.shouldResolveToPlayableStream(stream)

    private fun play(stream: StreamItem) {
        if (preparing != null) return
        preparing = stream.streamLabel
        invalidate()
        scope.launch {
            try {
                val playable = if (stream.playableDirectUrl != null) {
                    stream
                } else {
                    when (val result = DirectDebridPlaybackResolver.resolveToPlayableStream(stream, season, episode)) {
                        is DirectDebridPlayableResult.Success -> result.stream
                        DirectDebridPlayableResult.NotCached -> fail("Not cached on your debrid service.")
                        DirectDebridPlayableResult.MissingApiKey -> fail("Add your debrid key in Nuvio on your phone.")
                        else -> fail("Couldn't prepare this stream.")
                    }
                } ?: return@launch
                val url = playable.playableDirectUrl ?: run {
                    fail("This stream has no playable link.")
                    return@launch
                }
                val headers = playable.behaviorHints.proxyHeaders?.request.orEmpty()
                player.play(
                    url = url,
                    headers = headers,
                    title = title,
                    subtitle = subtitle,
                    startPositionMs = resumePositionMs(),
                    progress = progressSession(playable),
                    artworkUrl = poster,
                )
                screenManager.popToRoot()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                fail(error.message ?: "Couldn't start this stream.")
            }
        }
    }

    private fun resumePositionMs(): Long {
        startPositionMs?.let { return it }
        val saved = runCatching {
            WatchProgressRepository.progressForVideo(
                videoId = videoId,
                parentMetaId = parentMetaId,
                seasonNumber = season,
                episodeNumber = episode,
            )
        }.getOrNull() ?: return 0L
        return if (saved.shouldTreatAsInProgressForContinueWatching()) saved.lastPositionMs else 0L
    }

    private fun progressSession(stream: StreamItem): WatchProgressPlaybackSession {
        val metaType = if (season != null || episode != null) "series" else type
        return WatchProgressPlaybackSession(
            profileId = ProfileRepository.activeProfileId,
            contentType = type,
            parentMetaId = parentMetaId,
            parentMetaType = metaType,
            videoId = videoId,
            title = title,
            poster = poster,
            seasonNumber = season,
            episodeNumber = episode,
            providerName = stream.addonName,
            lastStreamTitle = stream.name,
            lastStreamSubtitle = stream.description ?: stream.title,
        )
    }

    private fun fail(message: String): StreamItem? {
        preparing = null
        CarToast.makeText(carContext, message, CarToast.LENGTH_LONG).show()
        invalidate()
        return null
    }

    @Suppress("DEPRECATION")
    override fun onGetTemplate(): Template {
        val builder = ListTemplate.Builder()
            .setTitle(subtitle?.let { "$title · $it" } ?: title)
            .setHeaderAction(Action.BACK)
        val current = state
        val playable = current?.groups.orEmpty()
            .flatMap { group -> group.streams }
            .filter(::isCarPlayable)
        // Hide streams sharper than the car screen needs (they cost data for nothing). If that
        // would hide everything, show them all rather than an empty list.
        val maxHeight = CarVideoSettings.maxQuality.maxHeight
        val fitting = playable.filter { (streamHeight(it) ?: 0) <= maxHeight }
        val streams = fitting.ifEmpty { playable }
        if (preparing != null || current == null || (streams.isEmpty() && current.isAnyLoading)) {
            return builder.setLoading(true).build()
        }
        val hiddenCount = current.groups.sumOf { it.streams.size } - playable.size
        val emptyMessage = when {
            current.emptyStateReason != null && hiddenCount == 0 -> "No streams found. Check your addons on the phone."
            hiddenCount > 0 -> "Only torrent or external streams found. The car player needs direct or debrid links."
            else -> "No streams found."
        }
        val list = ItemList.Builder().setNoItemsMessage(emptyMessage)
        streams.take(listLimit()).forEach { stream ->
            val label = stream.name?.carLine(60)?.takeIf { it.isNotBlank() } ?: stream.addonName
            list.addItem(
                Row.Builder()
                    .setTitle(label)
                    .apply {
                        val detail = (stream.description ?: stream.title)?.carLine()
                        if (!detail.isNullOrBlank()) addText(detail)
                        val source = buildString {
                            append(stream.addonName)
                            if (stream.playableDirectUrl == null) append("  •  debrid")
                        }
                        addText(source)
                    }
                    .setOnClickListener { play(stream) }
                    .build(),
            )
        }
        return builder.setSingleList(list.build()).build()
    }
}
