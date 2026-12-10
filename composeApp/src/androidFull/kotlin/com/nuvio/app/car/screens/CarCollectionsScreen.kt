package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SectionedItemList
import androidx.car.app.model.Template
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.collection.Collection
import com.nuvio.app.features.collection.CollectionRepository
import com.nuvio.app.features.collection.FolderDetailRepository
import com.nuvio.app.features.home.MetaPreview
import kotlinx.coroutines.launch

/** Folders the user can open from their collections, flattened for the car. */
internal object CarCollections {
    fun load(): List<Collection> {
        CollectionRepository.initialize()
        return CollectionRepository.collections.value.filter { it.folders.isNotEmpty() }
    }
}

/**
 * The user's collections (the same ones as on the phone's home). Each collection is a section
 * and its folders are the rows, so a folder is one tap away.
 */
class CarCollectionsScreen(
    carContext: CarContext,
    private val player: CarPlayer,
) : NuvioCarScreen(carContext) {
    private var collections: List<Collection> = CarCollections.load()

    init {
        scope.launch {
            CollectionRepository.collections.collect {
                val next = CarCollections.load()
                if (next != collections) {
                    collections = next
                    invalidateSoon()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onGetTemplate(): Template {
        val builder = ListTemplate.Builder()
            .setTitle("Collections")
            .setHeaderAction(Action.BACK)
        if (collections.isEmpty()) {
            return builder.setSingleList(
                ItemList.Builder()
                    .setNoItemsMessage("No collections yet. Make one in Nuvio on your phone.")
                    .build(),
            ).build()
        }
        var budget = listLimit()
        if (collections.size == 1) {
            val only = collections.first()
            val list = ItemList.Builder()
            only.folders.take(budget).forEach { list.addItem(folderRow(only, it.id, it.title)) }
            return builder.setTitle(only.title.ifBlank { "Collections" }).setSingleList(list.build()).build()
        }
        collections.forEach { collection ->
            if (budget <= 0) return@forEach
            val list = ItemList.Builder()
            collection.folders.take(budget).forEach { folder ->
                list.addItem(folderRow(collection, folder.id, folder.title))
                budget--
            }
            builder.addSectionedList(SectionedItemList.create(list.build(), collection.title.ifBlank { "Collection" }))
        }
        return builder.build()
    }

    private fun folderRow(collection: Collection, folderId: String, title: String): Row =
        Row.Builder()
            .setTitle(title.ifBlank { "Folder" }.carLine(60))
            .setBrowsable(true)
            .setOnClickListener {
                screenManager.push(CarCollectionFolderScreen(carContext, player, collection.id, folderId, title))
            }
            .build()
}

/** Everything in one collection folder (all its sources merged), with posters. */
class CarCollectionFolderScreen(
    carContext: CarContext,
    private val player: CarPlayer,
    collectionId: String,
    folderId: String,
    private val title: String,
) : NuvioCarScreen(carContext) {
    private var items: List<MetaPreview> = emptyList()
    private var loading = true
    private var error: String? = null

    init {
        scope.launch {
            AddonRepository.awaitManifestsLoaded()
            FolderDetailRepository.initialize(collectionId, folderId)
            FolderDetailRepository.uiState.collect { state ->
                val sourceTabs = state.tabs.filter { !it.isAllTab }
                val merged = state.tabs.firstOrNull { it.isAllTab }?.items?.takeIf { it.isNotEmpty() }
                    ?: sourceTabs.flatMap { it.items }.distinctBy { it.type + ":" + it.id }
                val stillLoading = state.tabs.isEmpty() && state.isLoading || sourceTabs.any { it.isLoading }
                val nextError = sourceTabs.mapNotNull { it.error }.firstOrNull()
                    ?: if (state.folder == null && !state.isLoading) "This folder couldn't be opened." else null
                val changed = merged.map { it.id } != items.map { it.id } || stillLoading != loading || nextError != error
                items = merged
                loading = stillLoading && merged.isEmpty()
                error = nextError
                if (changed) {
                    invalidateSoon()
                    loadPosters(merged.take(listLimit()))
                }
            }
        }
    }

    private fun loadPosters(visible: List<MetaPreview>) {
        scope.launch {
            visible.forEach { item ->
                if (CarImages.cached(item.poster) == null && CarImages.load(carContext, item.poster) != null) {
                    invalidateSoon()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onGetTemplate(): Template {
        val builder = ListTemplate.Builder()
            .setTitle(title.ifBlank { "Collection" })
            .setHeaderAction(Action.BACK)
        if (loading) return builder.setLoading(true).build()
        val list = ItemList.Builder().setNoItemsMessage(error ?: "Nothing in this folder.")
        items.take(listLimit()).forEach { item ->
            list.addItem(metaRow(carContext, item) { openMeta(screenManager, carContext, player, item) })
        }
        return builder.setSingleList(list.build()).build()
    }
}
