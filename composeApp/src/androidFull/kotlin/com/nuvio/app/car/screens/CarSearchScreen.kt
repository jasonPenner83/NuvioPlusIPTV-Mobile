package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.catalog.fetchCatalogPage
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.home.stableKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Searches every addon catalog that accepts a `search` extra, the same way the phone's search
 * does, and lists the merged results. Results appear when the query is submitted, so typing on
 * the car keyboard (or by voice) does not fire a request per letter.
 */
class CarSearchScreen(
    carContext: CarContext,
    private val player: CarPlayer,
) : NuvioCarScreen(carContext) {
    private var query: String = ""
    private var results: List<MetaPreview>? = null
    private var loading = false
    private var searchJob: Job? = null

    private val callback = object : SearchTemplate.SearchCallback {
        override fun onSearchTextChanged(searchText: String) {
            query = searchText
        }

        override fun onSearchSubmitted(searchText: String) {
            query = searchText
            runSearch(searchText)
        }
    }

    private fun runSearch(text: String) {
        val trimmed = text.trim()
        searchJob?.cancel()
        if (trimmed.isEmpty()) {
            results = null
            loading = false
            invalidate()
            return
        }
        loading = true
        invalidate()
        searchJob = scope.launch {
            AddonRepository.awaitManifestsLoaded()
            val targets = AddonRepository.uiState.value.addons
                .filter { it.isActive }
                .flatMap { addon ->
                    val manifest = addon.manifest ?: return@flatMap emptyList()
                    manifest.catalogs
                        .filter { catalog -> catalog.extra.any { it.name.equals("search", ignoreCase = true) } }
                        .map { catalog -> addon.manifestUrl to catalog }
                }
            val pages = targets.map { (manifestUrl, catalog) ->
                async {
                    withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                        runCatching {
                            fetchCatalogPage(
                                manifestUrl = manifestUrl,
                                type = catalog.type,
                                catalogId = catalog.id,
                                search = trimmed,
                                maxItems = 20,
                            ).items
                        }.getOrNull()
                    }.orEmpty()
                }
            }.awaitAll()
            // Interleave so one addon's movies don't push every series off the list.
            val merged = mutableListOf<MetaPreview>()
            val seen = mutableSetOf<String>()
            val maxLen = pages.maxOfOrNull { it.size } ?: 0
            for (index in 0 until maxLen) {
                pages.forEach { page ->
                    page.getOrNull(index)?.let { item -> if (seen.add(item.stableKey())) merged += item }
                }
            }
            results = merged
            loading = false
            invalidate()
            merged.take(listLimit()).forEach { item ->
                if (CarImages.cached(item.poster) == null && CarImages.load(carContext, item.poster) != null) {
                    invalidateSoon()
                }
            }
        }
    }

    override fun onGetTemplate(): Template {
        val builder = SearchTemplate.Builder(callback)
            .setHeaderAction(Action.BACK)
            .setSearchHint("Movies and shows")
            .setInitialSearchText(query)
            .setShowKeyboardByDefault(results == null && !loading)
        if (loading) return builder.setLoading(true).build()
        val current = results ?: return builder.build()
        val list = ItemList.Builder().setNoItemsMessage("No results for \"${query.trim()}\".")
        current.take(listLimit()).forEach { item ->
            list.addItem(metaRow(carContext, item) { openMeta(screenManager, carContext, player, item) })
        }
        return builder.setItemList(list.build()).build()
    }

    private companion object {
        const val SEARCH_TIMEOUT_MS = 12_000L
    }
}
