package com.nuvio.app.car.screens

import android.content.Context
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.data.LiveTvRepository
import com.nuvio.app.features.livetv.model.ChannelPlacement
import com.nuvio.app.features.livetv.model.LiveChannel
import com.nuvio.app.features.livetv.stalker.StalkerGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The car's Live TV reads the same channels, groups, favorites and guide as the phone's Live TV
 * (Nuvio + IPTV's LiveTvRepository), so there is nothing to set up separately for the car.
 */
internal object CarLiveTv {
    /** Visible channels: hidden channels, groups and playlists are left out, like on the phone. */
    fun channels(): List<LiveChannel> {
        val user = LiveTvPreferences.userState.value
        return LiveTvRepository.displayChannels.value.filter { channel ->
            channel.key !in user.hiddenChannels &&
                channel.groupId !in user.hiddenGroups &&
                channel.sourceId !in user.hiddenPlaylists
        }
    }

    data class Group(val id: String, val name: String, val channels: List<LiveChannel>)

    fun groups(channels: List<LiveChannel>): List<Group> =
        channels.groupBy { it.groupId }.map { (id, list) -> Group(id, list.first().group, list) }

    private fun byBaseKey(keys: List<String>, channels: List<LiveChannel>): List<LiveChannel> {
        val map = LinkedHashMap<String, LiveChannel>()
        channels.forEach { map.putIfAbsent(ChannelPlacement.baseKeyOf(it.key), it) }
        return keys.mapNotNull { map[ChannelPlacement.baseKeyOf(it)] }
    }

    fun favorites(channels: List<LiveChannel>): List<LiveChannel> =
        byBaseKey(LiveTvPreferences.userState.value.favorites, channels)

    fun recents(channels: List<LiveChannel>): List<LiveChannel> =
        byBaseKey(LiveTvPreferences.userState.value.recent, channels)

    fun search(query: String, channels: List<LiveChannel>, limit: Int): List<LiveChannel> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val starts = channels.filter { it.name.lowercase().startsWith(q) }
        val contains = channels.filter { !it.name.lowercase().startsWith(q) && it.name.lowercase().contains(q) }
        return (starts + contains).take(limit)
    }

    /** "On now" titles from the phone's guide, keyed by channel key. */
    fun onNow(channels: List<LiveChannel>): Map<String, String> =
        runCatching {
            LiveTvRepository.nowNext(channels.map { it.key })
                .mapNotNull { (key, nn) -> nn.now?.title?.takeIf { it.isNotBlank() }?.let { key to it } }
                .toMap()
        }.getOrDefault(emptyMap())
}

/**
 * Remembers which channel list a live channel was started from, so the car's previous/next
 * buttons can change channel instead of seeking.
 */
internal object CarTvPlayback {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var channels: List<LiveChannel> = emptyList()
    private var index: Int = -1
    private var playingUrl: String? = null
    private var job: Job? = null

    fun play(context: Context, player: CarPlayer, list: List<LiveChannel>, position: Int) {
        val channel = list.getOrNull(position) ?: return
        channels = list
        index = position
        job?.cancel()
        job = scope.launch {
            try {
                var url = channel.url
                var headers = channel.headers
                val stalker = channel.stalker
                if (stalker != null) {
                    // Portal channels get a fresh stream link each time they start.
                    val resolved = StalkerGateway.resolve(channel.sourceId, stalker)
                    url = resolved.url
                    headers = resolved.headers
                }
                if (channel.drm != null) {
                    CarToast.makeText(context as? CarContext ?: return@launch, "Protected (DRM) channels can't play on the car yet.", CarToast.LENGTH_LONG).show()
                    return@launch
                }
                playingUrl = url
                player.play(
                    url = url,
                    headers = headers,
                    title = channel.name,
                    subtitle = "Live TV  •  ${channel.group}",
                    artworkUrl = channel.logo,
                )
                LiveTvPreferences.recordWatched(channel.key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                (context as? CarContext)?.let {
                    CarToast.makeText(it, "Couldn't start ${channel.name}: ${e.message ?: "error"}", CarToast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** True while the player is showing a channel started from the TV screens. */
    fun isCurrent(player: CarPlayer): Boolean =
        playingUrl != null && player.playingUrl == playingUrl

    fun step(context: Context, player: CarPlayer, delta: Int) {
        if (channels.isEmpty()) return
        val next = ((index + delta) % channels.size + channels.size) % channels.size
        play(context, player, channels, next)
    }
}

/**
 * Splits a long list into pages that fit the host's row limit. The first page has a "Next" row,
 * middle pages have "Previous" and "Next", so every page holds the same number of rows.
 */
private class Pager(private val pageSizeProvider: () -> Int) {
    var page = 0

    private fun limit() = pageSizeProvider().coerceAtLeast(3)

    private fun start(p: Int, limit: Int) = if (p == 0) 0 else (limit - 1) + (p - 1) * (limit - 2)

    fun visibleRange(total: Int): IntRange {
        val limit = limit()
        if (total <= limit) return 0 until total
        val from = start(page, limit).coerceAtMost(total)
        val size = if (page == 0) limit - 1 else limit - 2
        // The last page may fit one more row, since it has no "Next" row.
        val end = if (total - from <= size + 1) total else from + size
        return from until end
    }

    fun <T> build(
        items: List<T>,
        list: ItemList.Builder,
        onChange: () -> Unit,
        row: (index: Int, item: T) -> Row,
    ) {
        val limit = limit()
        if (items.size <= limit) {
            page = 0
            items.forEachIndexed { i, item -> list.addItem(row(i, item)) }
            return
        }
        if (start(page, limit) >= items.size) page = 0
        val range = visibleRange(items.size)
        if (page > 0) {
            list.addItem(
                Row.Builder()
                    .setTitle("◂ Previous")
                    .addText("Back to ${start(page - 1, limit) + 1}–${range.first} of ${items.size}")
                    .setOnClickListener { page -= 1; onChange() }
                    .build(),
            )
        }
        for (i in range) list.addItem(row(i, items[i]))
        if (range.last + 1 < items.size) {
            list.addItem(
                Row.Builder()
                    .setTitle("Next ▸")
                    .addText("Showing ${range.first + 1}–${range.last + 1} of ${items.size}")
                    .setOnClickListener { page += 1; onChange() }
                    .build(),
            )
        }
    }
}

/** TV root: search, favorites, recently watched, and the playlist groups. */
internal class CarTvScreen(
    carContext: CarContext,
    private val player: CarPlayer,
) : NuvioCarScreen(carContext) {
    private var channels: List<LiveChannel> = emptyList()
    private var fixedRows = 0
    private val groupPager = Pager { listLimit() - fixedRows }

    init {
        LiveTvRepository.ensureLoaded()
        scope.launch {
            // Channels change with the playlists and with the profile (each profile can hide playlists).
            combine(LiveTvRepository.displayChannels, LiveTvPreferences.userState) { _, _ -> }.collect {
                channels = CarLiveTv.channels()
                invalidateSoon()
            }
        }
    }

    override fun onGetTemplate(): Template {
        val builder = ListTemplate.Builder()
            .setTitle("Live TV")
            .setHeaderAction(Action.BACK)
            .setActionStrip(
                ActionStrip.Builder()
                    .addAction(
                        Action.Builder()
                            .setTitle("Refresh")
                            .setOnClickListener {
                                LiveTvRepository.refreshAll(force = true)
                                CarToast.makeText(carContext, "Updating your playlists…", CarToast.LENGTH_SHORT).show()
                            }
                            .build(),
                    )
                    .build(),
            )
        val status = LiveTvRepository.status.value
        if (channels.isEmpty() && status.loading) return builder.setLoading(true).build()
        val list = ItemList.Builder()
        if (channels.isEmpty()) {
            list.setNoItemsMessage(
                status.error?.let { "Couldn't load channels: $it".carLine(140) }
                    ?: "No Live TV channels. Add a playlist in Live TV on your phone.",
            )
            return builder.setSingleList(list.build()).build()
        }

        val fixed = mutableListOf<Row>()
        fixed += Row.Builder()
            .setTitle("Search channels")
            .addText("${channels.size} channels")
            .setBrowsable(true)
            .setOnClickListener { screenManager.push(CarTvSearchScreen(carContext, player)) }
            .build()
        val favorites = CarLiveTv.favorites(channels)
        if (favorites.isNotEmpty()) {
            fixed += Row.Builder()
                .setTitle("Favorites")
                .addText(favorites.take(3).joinToString(", ") { it.name }.carLine())
                .setBrowsable(true)
                .setOnClickListener { screenManager.push(CarTvChannelsScreen(carContext, player, "Favorites", favorites)) }
                .build()
        }
        val recents = CarLiveTv.recents(channels)
        if (recents.isNotEmpty()) {
            fixed += Row.Builder()
                .setTitle("Recently watched")
                .addText(recents.take(3).joinToString(", ") { it.name }.carLine())
                .setBrowsable(true)
                .setOnClickListener { screenManager.push(CarTvChannelsScreen(carContext, player, "Recently watched", recents)) }
                .build()
        }
        fixed.forEach(list::addItem)
        fixedRows = fixed.size
        groupPager.build(CarLiveTv.groups(channels), list, onChange = { invalidate() }) { _, group ->
            Row.Builder()
                .setTitle(group.name.carLine(60))
                .addText("${group.channels.size} channels")
                .setBrowsable(true)
                .setOnClickListener {
                    screenManager.push(CarTvChannelsScreen(carContext, player, group.name, group.channels))
                }
                .build()
        }
        return builder.setSingleList(list.build()).build()
    }
}

/** Channels in one group, favorites or recents, with logos and what's on now. */
internal class CarTvChannelsScreen(
    carContext: CarContext,
    private val player: CarPlayer,
    private val title: String,
    private val channels: List<LiveChannel>,
) : NuvioCarScreen(carContext) {
    private val pager = Pager(::listLimit)
    private var onNow: Map<String, String> = emptyMap()
    private var detailJob: Job? = null

    init {
        loadDetails()
        // Keep "on now" current while the list is open.
        scope.launch {
            while (true) {
                delay(60_000)
                refreshOnNow()
            }
        }
    }

    private fun refreshOnNow() {
        val visible = pager.visibleRange(channels.size).mapNotNull(channels::getOrNull)
        val next = CarLiveTv.onNow(visible)
        if (next != onNow) {
            onNow = next
            invalidateSoon()
        }
    }

    private fun loadDetails() {
        detailJob?.cancel()
        refreshOnNow()
        val visible = pager.visibleRange(channels.size).mapNotNull(channels::getOrNull)
        detailJob = scope.launch {
            var changed = false
            visible.forEach { channel ->
                val logo = channel.logo ?: channel.logoBackup
                if (CarImages.cached(logo) == null && CarImages.load(carContext, logo) != null) changed = true
            }
            if (changed) invalidateSoon()
        }
    }

    override fun onGetTemplate(): Template {
        val list = ItemList.Builder().setNoItemsMessage("No channels here.")
        pager.build(channels, list, onChange = {
            invalidate()
            loadDetails()
        }) { index, channel ->
            Row.Builder()
                .setTitle(channel.name.carLine(60))
                .apply {
                    onNow[channel.key]?.let { addText("On now: $it".carLine()) }
                    CarImages.cached(channel.logo ?: channel.logoBackup)?.let { setImage(it, Row.IMAGE_TYPE_LARGE) }
                }
                .setOnClickListener {
                    CarTvPlayback.play(carContext, player, channels, index)
                    screenManager.popToRoot()
                }
                .build()
        }
        return ListTemplate.Builder()
            .setTitle(title.carLine(40))
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }
}

/** Channel search by name over the phone's Live TV channels. */
internal class CarTvSearchScreen(
    carContext: CarContext,
    private val player: CarPlayer,
) : NuvioCarScreen(carContext) {
    private var results: List<LiveChannel> = emptyList()
    private var query = ""

    private val callback = object : SearchTemplate.SearchCallback {
        override fun onSearchTextChanged(searchText: String) {
            query = searchText
        }

        override fun onSearchSubmitted(searchText: String) {
            query = searchText
            results = CarLiveTv.search(searchText, CarLiveTv.channels(), limit = listLimit())
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        if (query.isNotBlank()) list.setNoItemsMessage("No channels match \"${query.trim()}\".")
        results.forEachIndexed { index, channel ->
            list.addItem(
                Row.Builder()
                    .setTitle(channel.name.carLine(60))
                    .addText(channel.group.carLine())
                    .setOnClickListener {
                        CarTvPlayback.play(carContext, player, results, index)
                        screenManager.popToRoot()
                    }
                    .build(),
            )
        }
        return SearchTemplate.Builder(callback)
            .setHeaderAction(Action.BACK)
            .setSearchHint("Channel name")
            .setInitialSearchText(query)
            .setShowKeyboardByDefault(query.isBlank())
            .setItemList(list.build())
            .build()
    }
}
