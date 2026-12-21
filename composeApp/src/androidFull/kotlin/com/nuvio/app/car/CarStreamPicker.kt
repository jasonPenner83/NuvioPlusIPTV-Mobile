package com.nuvio.app.car

import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamsRepository
import com.nuvio.app.features.streams.StreamsUiState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Stream checks and resolving shared by the car's stream list and "play next episode". */
internal object CarStreamPicker {
    fun height(stream: StreamItem): Int? = guessStreamHeight(
        listOf(
            stream.clientResolve?.stream?.raw?.parsed?.resolution,
            stream.name,
            stream.title,
            stream.description,
            stream.behaviorHints.filename,
            stream.clientResolve?.filename,
        ),
    )

    fun isCarPlayable(stream: StreamItem): Boolean =
        stream.playableDirectUrl != null || DirectDebridPlaybackResolver.shouldResolveToPlayableStream(stream)

    /** Car-playable streams, sharper-than-allowed ones dropped unless nothing else is left. */
    fun usable(state: StreamsUiState): List<StreamItem> {
        val playable = state.groups.flatMap { it.streams }.filter(::isCarPlayable)
        val maxHeight = CarVideoSettings.maxQuality.maxHeight
        return playable.filter { (height(it) ?: 0) <= maxHeight }.ifEmpty { playable }
    }

    sealed interface Resolved {
        data class Ok(val stream: StreamItem, val url: String, val headers: Map<String, String>) : Resolved
        data class Failed(val message: String) : Resolved
    }

    /** Turns a list entry into something the car player can open (resolving debrid links). */
    suspend fun resolve(stream: StreamItem, season: Int?, episode: Int?): Resolved {
        val playable = if (stream.playableDirectUrl != null) {
            stream
        } else {
            when (val result = DirectDebridPlaybackResolver.resolveToPlayableStream(stream, season, episode)) {
                is DirectDebridPlayableResult.Success -> result.stream
                DirectDebridPlayableResult.NotCached -> return Resolved.Failed("Not cached on your debrid service.")
                DirectDebridPlayableResult.MissingApiKey -> return Resolved.Failed("Add your debrid key in Nuvio on your phone.")
                else -> return Resolved.Failed("Couldn't prepare this stream.")
            }
        }
        val url = playable.playableDirectUrl ?: return Resolved.Failed("This stream has no playable link.")
        return Resolved.Ok(playable, url, playable.behaviorHints.proxyHeaders?.request.orEmpty())
    }

    /** The episode after S[season]E[episode], skipping specials, or null at the end. */
    suspend fun nextEpisode(type: String, parentMetaId: String, season: Int, episode: Int): MetaVideo? {
        val meta = MetaDetailsRepository.fetch(type, parentMetaId) ?: return null
        val ordered = meta.videos
            .filter { (it.season ?: 0) > 0 && it.episode != null }
            .sortedWith(compareBy<MetaVideo> { it.season }.thenBy { it.episode })
        val index = ordered.indexOfFirst { it.season == season && it.episode == episode }
        if (index < 0) return null
        return ordered.getOrNull(index + 1)?.takeIf { it.available }
    }

    /**
     * Loads streams for an episode and picks one: the same binge group as the last episode if an
     * addon offers it (same release/quality), else the same addon, else the first usable one.
     */
    suspend fun pickForEpisode(
        type: String,
        videoId: String,
        parentMetaId: String,
        season: Int?,
        episode: Int?,
        bingeGroup: String?,
        addonName: String?,
        timeoutMs: Long = 25_000L,
    ): StreamItem? {
        val token = StreamsRepository.requestToken(type, videoId, season, episode, manualSelection = true)
        StreamsRepository.load(type, videoId, parentMetaId, season, episode, manualSelection = true)
        fun choose(state: StreamsUiState): StreamItem? {
            val streams = usable(state)
            return bingeGroup?.let { g -> streams.firstOrNull { it.behaviorHints.bingeGroup == g } }
                ?: if (state.isAnyLoading) null
                else addonName?.let { a -> streams.firstOrNull { it.addonName == a } } ?: streams.firstOrNull()
        }
        val done = withTimeoutOrNull(timeoutMs) {
            StreamsRepository.uiState.first { it.requestToken == token && choose(it) != null || (it.requestToken == token && !it.isAnyLoading && it.groups.isNotEmpty()) }
        }
        val state = done ?: StreamsRepository.uiState.value.takeIf { it.requestToken == token } ?: return null
        return choose(state) ?: usable(state).firstOrNull()
    }
}
