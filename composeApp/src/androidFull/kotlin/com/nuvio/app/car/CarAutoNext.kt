package com.nuvio.app.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * When an episode plays to the end and "Play next episode" is on, finds the next episode, picks
 * a stream like the last one (same binge group or addon) and starts it.
 */
internal class CarAutoNext(
    private val carContext: CarContext,
    private val player: CarPlayer,
) {
    private val log = Logger.withTag("NuvioCarAutoNext")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var wasEnded = false

    fun start() {
        CarVideoSettings.load(carContext)
        scope.launch {
            player.state.collect { state ->
                val ended = state.isActive && state.isEnded
                if (ended && !wasEnded) onEnded()
                wasEnded = ended
            }
        }
    }

    private fun onEnded() {
        if (!CarVideoSettings.autoPlayNext) return
        val info = player.progressInfo ?: return
        val season = info.seasonNumber ?: return
        val episode = info.episodeNumber ?: return
        val bingeGroup = player.bingeGroup
        job?.cancel()
        job = scope.launch {
            try {
                val type = info.parentMetaType.ifBlank { "series" }
                val next = CarStreamPicker.nextEpisode(type, info.parentMetaId, season, episode)
                if (next == null) {
                    toast("That was the last episode.")
                    return@launch
                }
                val label = "S${next.season}E${next.episode}" + (next.title.takeIf { it.isNotBlank() }?.let { " $it" } ?: "")
                toast("Up next: $label")
                val stream = CarStreamPicker.pickForEpisode(
                    type = type,
                    videoId = next.id,
                    parentMetaId = info.parentMetaId,
                    season = next.season,
                    episode = next.episode,
                    bingeGroup = bingeGroup,
                    addonName = info.providerName,
                )
                if (stream == null) {
                    toast("No stream found for $label. Pick one from the episode list.")
                    return@launch
                }
                when (val r = CarStreamPicker.resolve(stream, next.season, next.episode)) {
                    is CarStreamPicker.Resolved.Failed -> toast("$label: ${r.message}")
                    is CarStreamPicker.Resolved.Ok -> player.play(
                        url = r.url,
                        headers = r.headers,
                        title = info.title,
                        subtitle = label,
                        startPositionMs = 0L,
                        progress = info.copy(
                            videoId = next.id,
                            seasonNumber = next.season,
                            episodeNumber = next.episode,
                            episodeTitle = next.title,
                            providerName = stream.addonName,
                            lastStreamTitle = stream.name,
                            lastStreamSubtitle = stream.description ?: stream.title,
                        ),
                        artworkUrl = info.poster,
                        bingeGroup = stream.behaviorHints.bingeGroup,
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                log.w(error) { "Next episode failed" }
                toast("Couldn't start the next episode.")
            }
        }
    }

    private fun toast(text: String) {
        runCatching { CarToast.makeText(carContext, text, CarToast.LENGTH_LONG).show() }
    }

    fun stop() {
        scope.cancel()
    }
}
