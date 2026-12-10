package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.ScreenManager
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.features.addons.AddonCatalog
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.ManagedAddon
import com.nuvio.app.features.catalog.fetchCatalogPage
import com.nuvio.app.features.home.MetaPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

data class CarCatalogEntry(
    val addonName: String,
    val manifestUrl: String,
    val catalog: AddonCatalog,
)

/** Catalogs from enabled addons that can be listed with no extra input (no search/genre). */
internal fun browsableCatalogs(addons: List<ManagedAddon>): List<CarCatalogEntry> =
    addons
        .filter { it.isActive }
        .flatMap { addon ->
            val manifest = addon.manifest ?: return@flatMap emptyList()
            manifest.catalogs
                .filter { catalog -> catalog.extra.none { it.isRequired } }
                .map { catalog -> CarCatalogEntry(addon.displayTitle, addon.manifestUrl, catalog) }
        }

internal fun prettyType(type: String): String = when (type.lowercase()) {
    "movie" -> "Movies"
    "series" -> "Series"
    "tv" -> "TV"
    "channel" -> "Channels"
    else -> type.replaceFirstChar { it.uppercase() }
}

/** Opens the next step for a catalog item: episodes for a series, streams for anything else. */
internal fun openMeta(screenManager: ScreenManager, carContext: CarContext, player: CarPlayer, item: MetaPreview) {
    if (item.type.equals("series", ignoreCase = true)) {
        screenManager.push(CarEpisodesScreen(carContext, player, item))
    } else {
        screenManager.push(
            CarStreamsScreen(
                carContext = carContext,
                player = player,
                type = item.type,
                videoId = item.id,
                parentMetaId = item.id,
                title = item.name,
                subtitle = item.releaseInfo,
                season = null,
                episode = null,
                poster = item.poster,
            ),
        )
    }
}

internal fun metaRow(
    carContext: CarContext,
    item: MetaPreview,
    onClick: () -> Unit,
): Row {
    val details = listOfNotNull(
        prettyType(item.type).removeSuffix("s").takeIf { item.type.isNotBlank() },
        item.releaseInfo,
        item.imdbRating?.let { "★ $it" },
    ).joinToString("  •  ")
    return Row.Builder()
        .setTitle(item.name.ifBlank { item.id })
        .apply {
            if (details.isNotBlank()) addText(details)
            item.description?.takeIf { it.isNotBlank() }?.let { addText(it.carLine()) }
            CarImages.cached(item.poster)?.let { setImage(it, Row.IMAGE_TYPE_LARGE) }
        }
        .setOnClickListener(onClick)
        .build()
}

/** Step 2: every browsable catalog from the user's addons. */
class CarCatalogsScreen(
    carContext: CarContext,
    private val player: CarPlayer,
) : NuvioCarScreen(carContext) {
    private var entries: List<CarCatalogEntry>? = null

    init {
        scope.launch {
            AddonRepository.awaitManifestsLoaded()
            AddonRepository.uiState.collect { state ->
                val next = browsableCatalogs(state.addons)
                if (next != entries) {
                    entries = next
                    invalidateSoon(minIntervalMs = 1_000L)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onGetTemplate(): Template {
        val builder = ListTemplate.Builder()
            .setTitle("Browse")
            .setHeaderAction(Action.BACK)
        val current = entries ?: return builder.setLoading(true).build()
        val list = ItemList.Builder()
            .setNoItemsMessage("No catalogs. Add addons in Nuvio on your phone.")
        val collections = CarCollections.load()
        if (collections.isNotEmpty()) {
            list.addItem(
                Row.Builder()
                    .setTitle("Collections")
                    .addText(collections.joinToString(", ") { it.title }.carLine())
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(CarCollectionsScreen(carContext, player)) }
                    .build(),
            )
        }
        current.take(listLimit() - if (collections.isNotEmpty()) 1 else 0).forEach { entry ->
            list.addItem(
                Row.Builder()
                    .setTitle(entry.catalog.name.ifBlank { entry.catalog.id })
                    .addText("${prettyType(entry.catalog.type)}  •  ${entry.addonName}")
                    .setBrowsable(true)
                    .setOnClickListener {
                        screenManager.push(CarCatalogItemsScreen(carContext, player, entry))
                    }
                    .build(),
            )
        }
        return builder.setSingleList(list.build()).build()
    }
}

/** Step 3: the items in one catalog, with posters. */
class CarCatalogItemsScreen(
    carContext: CarContext,
    private val player: CarPlayer,
    private val entry: CarCatalogEntry,
) : NuvioCarScreen(carContext) {
    private var items: List<MetaPreview>? = null
    private var error: String? = null

    init {
        scope.launch {
            try {
                val page = fetchCatalogPage(
                    manifestUrl = entry.manifestUrl,
                    type = entry.catalog.type,
                    catalogId = entry.catalog.id,
                    maxItems = listLimit(),
                )
                items = page.items
                invalidate()
                loadPosters(page.items.take(listLimit()))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                error = failure.message ?: "Could not load this catalog."
                invalidate()
            }
        }
    }

    private suspend fun loadPosters(visible: List<MetaPreview>) {
        visible.forEach { item ->
            if (CarImages.cached(item.poster) == null && CarImages.load(carContext, item.poster) != null) {
                invalidateSoon()
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onGetTemplate(): Template {
        val builder = ListTemplate.Builder()
            .setTitle(entry.catalog.name.ifBlank { prettyType(entry.catalog.type) })
            .setHeaderAction(Action.BACK)
        val current = items
        if (current == null && error == null) return builder.setLoading(true).build()
        val list = ItemList.Builder()
            .setNoItemsMessage(error ?: "Nothing here.")
        current.orEmpty().take(listLimit()).forEach { item ->
            list.addItem(metaRow(carContext, item) { openMeta(screenManager, carContext, player, item) })
        }
        return builder.setSingleList(list.build()).build()
    }
}
