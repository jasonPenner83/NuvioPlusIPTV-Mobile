package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.home.MetaPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Episodes of one season, with header actions to step between seasons. Seasons are switched in
 * place instead of pushing a new screen, because hosts cap a task at five screens.
 */
class CarEpisodesScreen(
    carContext: CarContext,
    private val player: CarPlayer,
    private val item: MetaPreview,
) : NuvioCarScreen(carContext) {
    private var meta: MetaDetails? = null
    private var error: String? = null
    private var seasons: List<Int> = emptyList()
    private var seasonIndex = 0

    init {
        scope.launch {
            try {
                val loaded = MetaDetailsRepository.fetch(item.type, item.id)
                if (loaded == null) {
                    error = "Couldn't load episodes from your addons."
                } else {
                    meta = loaded
                    // Regular seasons in order, specials (season 0) last.
                    seasons = loaded.videos.mapNotNull { it.season }.distinct()
                        .sortedWith(compareBy<Int> { it == 0 }.thenBy { it })
                    if (seasons.isEmpty() && loaded.videos.isNotEmpty()) seasons = listOf(-1)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                error = failure.message ?: "Couldn't load episodes."
            }
            invalidate()
        }
    }

    private fun episodesFor(season: Int): List<MetaVideo> {
        val videos = meta?.videos.orEmpty()
        val inSeason = if (season == -1) videos else videos.filter { it.season == season }
        return inSeason.sortedWith(compareBy<MetaVideo> { it.episode ?: Int.MAX_VALUE }.thenBy { it.released })
    }

    private fun seasonLabel(season: Int): String = when (season) {
        -1 -> "Episodes"
        0 -> "Specials"
        else -> "Season $season"
    }

    @Suppress("DEPRECATION")
    override fun onGetTemplate(): Template {
        val currentSeason = seasons.getOrNull(seasonIndex)
        val title = buildString {
            append(item.name)
            if (currentSeason != null && seasons.size > 1) append(" · ").append(seasonLabel(currentSeason))
        }
        val builder = ListTemplate.Builder()
            .setTitle(title)
            .setHeaderAction(Action.BACK)
        if (meta == null && error == null) return builder.setLoading(true).build()

        if (seasons.size > 1) {
            // One titled action that cycles seasons (some hosts allow only one titled action).
            val nextIndex = (seasonIndex + 1) % seasons.size
            builder.setActionStrip(
                ActionStrip.Builder()
                    .addAction(
                        Action.Builder()
                            .setTitle("${seasonLabel(seasons[nextIndex])} ▶")
                            .setOnClickListener { seasonIndex = nextIndex; invalidate() }
                            .build(),
                    )
                    .build(),
            )
        }

        val list = ItemList.Builder().setNoItemsMessage(error ?: "No episodes listed.")
        if (currentSeason != null) {
            episodesFor(currentSeason).take(listLimit()).forEach { video ->
                val number = when {
                    video.season != null && video.episode != null -> "S${video.season}E${video.episode}"
                    video.episode != null -> "E${video.episode}"
                    else -> null
                }
                val rowTitle = listOfNotNull(number, video.title.takeIf { it.isNotBlank() }).joinToString("  ")
                list.addItem(
                    Row.Builder()
                        .setTitle(rowTitle.ifBlank { video.id })
                        .apply {
                            val sub = listOfNotNull(
                                video.released?.take(10),
                                video.runtime?.let { "$it min" },
                                if (!video.available) "Not released" else null,
                            ).joinToString("  •  ")
                            if (sub.isNotBlank()) addText(sub)
                            video.overview?.takeIf { it.isNotBlank() }?.let { addText(it.carLine()) }
                        }
                        .setOnClickListener {
                            screenManager.push(
                                CarStreamsScreen(
                                    carContext = carContext,
                                    player = player,
                                    type = item.type,
                                    videoId = video.id,
                                    parentMetaId = item.id,
                                    title = item.name,
                                    subtitle = rowTitle,
                                    season = video.season,
                                    episode = video.episode,
                                    poster = item.poster,
                                ),
                            )
                        }
                        .build(),
                )
            }
        }
        return builder.setSingleList(list.build()).build()
    }
}
