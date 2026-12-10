package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SectionedItemList
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import com.nuvio.app.R
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.car.formatCarTime
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.data.LiveTvRepository
import com.nuvio.app.features.livetv.model.ChannelPlacement
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.ondemand.OnDemandPlayback
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Landing page shown when Nuvio Auto opens: the last Live TV channel, Continue watching (the same
 * list as the phone's home), then shortcuts to Live TV, Collections and Browse. Back goes to the
 * video screen.
 */
class CarStartScreen(
    carContext: CarContext,
    private val player: CarPlayer,
) : NuvioCarScreen(carContext) {
    private var channels: List<LiveChannel> = emptyList()
    private var resume: List<WatchProgressEntry> = emptyList()

    init {
        refreshOnReturn()
        LiveTvRepository.ensureLoaded()
        WatchProgressRepository.ensureLoaded()
        scope.launch {
            // Channels change with the playlists and with the profile (each profile can hide playlists).
            combine(LiveTvRepository.displayChannels, LiveTvPreferences.userState) { _, _ -> }.collect {
                channels = CarLiveTv.channels()
                invalidateSoon()
            }
        }
        scope.launch {
            ProfileRepository.state.collect { invalidateSoon() }
        }
        scope.launch {
            WatchProgressRepository.uiState.collect {
                val next = continueWatching()
                if (next.map { it.videoId to it.lastPositionMs } != resume.map { it.videoId to it.lastPositionMs }) {
                    resume = next
                    invalidateSoon()
                    next.forEach { entry ->
                        val art = entry.carArt()
                        if (CarImages.cached(art) == null && CarImages.load(carContext, art) != null) invalidateSoon()
                    }
                }
            }
        }
    }

    /** Continue watching entries the car can play (addon titles, not IPTV On Demand ones). */
    private fun continueWatching(): List<WatchProgressEntry> =
        runCatching { WatchProgressRepository.continueWatching() }.getOrDefault(emptyList())
            .filterNot { it.videoId.startsWith("${OnDemandPlayback.PROVIDER_ID}:") }

    private fun lastChannel(): LiveChannel? {
        if (channels.isEmpty()) return null
        val user = LiveTvPreferences.userState.value
        val key = user.lastChannelKey ?: user.recent.firstOrNull() ?: return null
        val base = ChannelPlacement.baseKeyOf(key)
        return channels.firstOrNull { it.key == key } ?: channels.firstOrNull { ChannelPlacement.baseKeyOf(it.key) == base }
    }

    private fun playChannel(channel: LiveChannel) {
        // Play it inside its group, so the car's previous/next buttons flip through that group.
        val group = channels.filter { it.groupId == channel.groupId }.ifEmpty { listOf(channel) }
        CarTvPlayback.play(carContext, player, group, group.indexOf(channel).coerceAtLeast(0))
        screenManager.popToRoot()
    }

    private fun openEntry(entry: WatchProgressEntry) {
        val isEpisode = entry.seasonNumber != null && entry.episodeNumber != null
        val type = if (isEpisode) "series" else entry.parentMetaType.ifBlank { entry.contentType }
        screenManager.push(
            CarStreamsScreen(
                carContext = carContext,
                player = player,
                type = type,
                videoId = entry.videoId,
                parentMetaId = entry.parentMetaId,
                title = entry.title,
                subtitle = entry.episodeLabel(),
                season = entry.seasonNumber,
                episode = entry.episodeNumber,
                poster = entry.poster,
                startPositionMs = entry.lastPositionMs,
            ),
        )
    }

    @Suppress("DEPRECATION")
    override fun onGetTemplate(): Template {
        val limit = listLimit()
        val shortcuts = buildList {
            add(
                Row.Builder()
                    .setTitle("Live TV")
                    .addText(if (channels.isEmpty()) "Your IPTV channels" else "${channels.size} channels")
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(CarTvScreen(carContext, player)) }
                    .build(),
            )
            if (CarCollections.load().isNotEmpty()) {
                add(
                    Row.Builder()
                        .setTitle("Collections")
                        .setBrowsable(true)
                        .setOnClickListener { screenManager.push(CarCollectionsScreen(carContext, player)) }
                        .build(),
                )
            }
            add(
                Row.Builder()
                    .setTitle("Browse")
                    .addText("Catalogs from your addons")
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(CarCatalogsScreen(carContext, player)) }
                    .build(),
            )
        }

        val top = mutableListOf<Row>()
        lastChannel()?.let { channel ->
            top += Row.Builder()
                .setTitle("Last channel: ${channel.name}".carLine(60))
                .addText("Live TV  •  ${channel.group}".carLine())
                .setOnClickListener { playChannel(channel) }
                .build()
        }
        val room = (limit - shortcuts.size - top.size).coerceAtLeast(0)
        resume.take(room).forEach { entry ->
            top += Row.Builder()
                .setTitle(entry.title.ifBlank { "Untitled" }.carLine(60))
                .apply {
                    listOfNotNull(entry.episodeLabel(), entry.timeLeft()).joinToString("  •  ")
                        .takeIf { it.isNotBlank() }?.let { addText(it) }
                    CarImages.cached(entry.carArt())?.let { setImage(it, Row.IMAGE_TYPE_LARGE) }
                }
                .setOnClickListener { openEntry(entry) }
                .build()
        }

        val builder = ListTemplate.Builder()
            .setTitle(
                ProfileRepository.state.value.activeProfile?.name?.takeIf { it.isNotBlank() }
                    ?.let { "Nuvio Auto · $it" } ?: "Nuvio Auto",
            )
            .setHeaderAction(Action.BACK)
            .setActionStrip(
                ActionStrip.Builder()
                    .addAction(
                        Action.Builder()
                            .setIcon(icon(R.drawable.car_ic_search))
                            .setOnClickListener { screenManager.push(CarSearchScreen(carContext, player)) }
                            .build(),
                    )
                    .addAction(
                        Action.Builder()
                            .setIcon(icon(R.drawable.car_ic_settings))
                            .setOnClickListener { screenManager.push(CarSettingsScreen(carContext, player)) }
                            .build(),
                    )
                    .build(),
            )
        if (top.isEmpty()) {
            val list = ItemList.Builder()
            shortcuts.forEach { list.addItem(it) }
            return builder.setSingleList(list.build()).build()
        }
        val topList = ItemList.Builder().also { b -> top.forEach { b.addItem(it) } }.build()
        val shortcutList = ItemList.Builder().also { b -> shortcuts.forEach { b.addItem(it) } }.build()
        return builder
            .addSectionedList(SectionedItemList.create(topList, "Continue watching"))
            .addSectionedList(SectionedItemList.create(shortcutList, "Go to"))
            .build()
    }

    private fun icon(resId: Int): CarIcon =
        CarIcon.Builder(IconCompat.createWithResource(carContext, resId)).build()
}

private fun WatchProgressEntry.episodeLabel(): String? {
    val s = seasonNumber ?: return null
    val e = episodeNumber ?: return null
    return "S${s}E$e" + (episodeTitle?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
}

private fun WatchProgressEntry.timeLeft(): String? {
    if (durationMs <= 0L) return lastPositionMs.takeIf { it > 0 }?.let { "at ${formatCarTime(it)}" }
    val left = (durationMs - lastPositionMs).coerceAtLeast(0L)
    val minutes = (left / 60_000L).coerceAtLeast(1L)
    return "$minutes min left"
}

private fun WatchProgressEntry.carArt(): String? = poster ?: episodeThumbnail
