package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.annotation.OptIn
import androidx.car.app.annotations.ExperimentalCarApi
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarProgressBar
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridSection
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.SectionedItemList
import androidx.car.app.model.SectionedItemTemplate
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import com.nuvio.app.R
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.car.CarVideoSettings
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.library.LibrarySection
import kotlinx.coroutines.launch

/** Level agreed between this app and Android Auto on the phone (0 if unknown). */
internal fun CarContext.apiLevel(): Int = runCatching { carAppApiLevel }.getOrDefault(0)

/** Poster grids need SectionedItemTemplate, which hosts offer from Car API level 8. */
internal fun CarContext.supportsGrid(): Boolean = apiLevel() >= 8

/** Level 9 adds tile progress bars and trimming a grid's incomplete last row. */
internal fun CarContext.supportsLevel9(): Boolean = apiLevel() >= 9

/** Grid home is on when the host supports it and the driver hasn't switched it off. */
internal fun CarContext.useGridHome(): Boolean = CarVideoSettings.gridHome && supportsGrid()

/** Most items the host shows in one grid. */
internal fun CarContext.gridLimit(): Int =
    runCatching {
        getCarService(ConstraintManager::class.java)
            .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_GRID)
    }.getOrDefault(6).coerceIn(1, 100)

/**
 * Rough count of large tiles that fit across the car screen. Hosts don't report columns, and
 * sections can't scroll sideways (Car API 8), so this keeps a "one row" section to one row.
 */
internal fun CarContext.tilesPerRow(): Int =
    runCatching { resources.configuration.screenWidthDp }.getOrDefault(0)
        .let { if (it <= 0) 4 else it / 190 }
        .coerceIn(2, 6)

internal fun CarContext.carIcon(resId: Int): CarIcon =
    CarIcon.Builder(IconCompat.createWithResource(this, resId)).build()

/**
 * One poster tile; shows a film icon until the poster has loaded. [progress] (0..1) draws a
 * watch-progress bar on level 9 hosts, in place of the text line.
 */
@OptIn(markerClass = [ExperimentalCarApi::class])
internal fun CarContext.posterTile(
    title: String,
    text: String?,
    art: String?,
    placeholder: Int = R.drawable.car_ic_movie,
    progress: Float? = null,
    onClick: () -> Unit,
): GridItem {
    // A tile takes a text line or a progress bar, never both (car-app 1.9 throws on both).
    val showBar = progress != null && supportsLevel9()
    return GridItem.Builder()
        .setTitle(title.ifBlank { "Untitled" }.carLine(40))
        .apply {
            if (showBar) {
                setProgressBar(CarProgressBar.Builder(progress!!.coerceIn(0f, 1f)).build())
            } else {
                text?.takeIf { it.isNotBlank() }?.let { setText(it.carLine(40)) }
            }
        }
        .setImage(CarImages.cached(art) ?: carIcon(placeholder))
        .setOnClickListener(onClick)
        .build()
}

/** A shortcut tile (Live TV, Library ...). */
internal fun CarContext.shortcutTile(title: String, icon: Int, onClick: () -> Unit): GridItem =
    GridItem.Builder()
        .setTitle(title)
        .setImage(carIcon(icon))
        .setOnClickListener(onClick)
        .build()

/** [trimLastRow] is for the level 9 row trim, waiting on a usable car-app 1.9. */
@OptIn(markerClass = [ExperimentalCarApi::class])
internal fun CarContext.gridSection(
    title: String,
    items: List<GridItem>,
    size: Int = GridSection.ITEM_SIZE_LARGE,
    trimLastRow: Boolean = false,
): GridSection =
    GridSection.Builder()
        .setTitle(title)
        .setItemSize(size)
        .setItems(items)
        // car-app 1.8 has no setIncompleteLastRowStrategy; the 1.9 alpha that does produces an
        // APK Android won't install (blank android:process on CarAppMetadataHolderService).
        // Restore the trim once 1.9 ships a fixed release.
        .build()

internal fun gridHeader(title: String, vararg end: Action): Header =
    Header.Builder()
        .setTitle(title)
        .setStartHeaderAction(Action.BACK)
        .apply { end.forEach { addEndHeaderAction(it) } }
        .build()

internal fun LibraryItem.toMetaPreview(): MetaPreview =
    MetaPreview(
        id = id,
        type = type,
        name = name,
        poster = poster,
        banner = banner,
        logo = logo,
        posterShape = posterShape,
        description = description,
        releaseInfo = releaseInfo,
        imdbRating = imdbRating,
        genres = genres,
    )

/** Library: what you saved in Nuvio (or your Trakt/Simkl/MDBList lists), one row per section. */
class CarLibraryScreen(
    carContext: CarContext,
    private val player: CarPlayer,
) : NuvioCarScreen(carContext) {
    private var sections: List<LibrarySection>? = null

    init {
        refreshOnReturn()
        LibraryRepository.ensureLoaded()
        scope.launch {
            LibraryRepository.uiState.collect { state ->
                if (!state.isLoaded && state.sections.isEmpty()) return@collect
                val next = state.sections.filter { it.items.isNotEmpty() }
                if (next != sections) {
                    sections = next
                    invalidateSoon(minIntervalMs = 1_000L)
                    loadPosters(next)
                }
            }
        }
    }

    private suspend fun loadPosters(sections: List<LibrarySection>) {
        val per = if (carContext.supportsGrid()) carContext.gridLimit() else listLimit()
        sections.flatMap { it.items.take(per) }.forEach { item ->
            if (CarImages.cached(item.poster) == null && CarImages.load(carContext, item.poster) != null) {
                invalidateSoon()
            }
        }
    }

    private fun open(item: LibraryItem) = openMeta(screenManager, carContext, player, item.toMetaPreview())

    @Suppress("DEPRECATION")
    override fun onGetTemplate(): Template {
        val current = sections
        if (carContext.supportsGrid()) {
            val builder = SectionedItemTemplate.Builder().setHeader(gridHeader("Library"))
            if (current == null) return builder.setLoading(true).build()
            val per = carContext.gridLimit()
            current.forEach { section ->
                builder.addSection(
                    carContext.gridSection(
                        section.displayTitle,
                        section.items.take(per).map { item ->
                            carContext.posterTile(item.name, item.releaseInfo, item.poster) { open(item) }
                        },
                    ),
                )
            }
            if (current.isEmpty()) {
                builder.addSection(
                    GridSection.Builder()
                        .setNoItemsMessage("Your library is empty. Save titles in Nuvio on your phone.")
                        .build(),
                )
            }
            return builder.build()
        }
        val builder = ListTemplate.Builder().setTitle("Library").setHeaderAction(Action.BACK)
        if (current == null) return builder.setLoading(true).build()
        if (current.isEmpty()) {
            return builder.setSingleList(
                ItemList.Builder().setNoItemsMessage("Your library is empty. Save titles in Nuvio on your phone.").build(),
            ).build()
        }
        var room = listLimit()
        current.forEach { section ->
            if (room <= 0) return@forEach
            val list = ItemList.Builder()
            section.items.take(room).forEach { item ->
                list.addItem(metaRow(carContext, item.toMetaPreview()) { open(item) })
                room--
            }
            builder.addSectionedList(SectionedItemList.create(list.build(), section.displayTitle))
        }
        return builder.build()
    }
}
