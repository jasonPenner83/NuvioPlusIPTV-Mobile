package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.car.CarVideoSettings

/** Picture size (Fit / Fill / Stretch) and sound sync, changed while the video plays. */
class CarVideoSettingsScreen(
    carContext: CarContext,
    private val player: CarPlayer,
) : NuvioCarScreen(carContext) {

    init {
        CarVideoSettings.load(carContext)
        refreshOnReturn()
    }

    override fun onGetTemplate(): Template {
        val mode = CarVideoSettings.sizeMode
        val delay = CarVideoSettings.audioDelayMs
        val sizeText = if (player.sizeEffectUnavailable && mode != CarVideoSettings.SizeMode.STRETCH) {
            "This phone can't do ${mode.label}, so the picture is stretched"
        } else {
            mode.detail
        }
        val list = ItemList.Builder()
            .addItem(
                Row.Builder()
                    // Row titles stay fixed so each tap counts as a refresh, not a new screen.
                    .setTitle("Picture size")
                    .addText("${mode.label}: $sizeText")
                    .addText("Tap to switch Fit / Fill / Stretch")
                    .setOnClickListener {
                        val modes = CarVideoSettings.SizeMode.entries
                        CarVideoSettings.setSizeMode(carContext, modes[(mode.ordinal + 1) % modes.size])
                        player.applySizeMode()
                        invalidate()
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Highest stream quality")
                    .addText("${CarVideoSettings.maxQuality.label}: sharper streams are hidden in the stream list")
                    .setOnClickListener {
                        val options = CarVideoSettings.MaxQuality.entries
                        val current = CarVideoSettings.maxQuality
                        CarVideoSettings.setMaxQuality(carContext, options[(current.ordinal + 1) % options.size])
                        invalidate()
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Sound sync")
                    .addText(CarVideoSettings.describeSync(delay))
                    .addText("Sound after or before the picture, with set offsets")
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(CarSoundSyncScreen(carContext)) }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Home layout")
                    .addText(
                        when {
                            !carContext.supportsGrid() -> "List (this car doesn't support the grid)"
                            CarVideoSettings.gridHome -> "Grid. Tap for the list"
                            else -> "List. Tap for the grid"
                        },
                    )
                    .addText("Car API level ${carContext.apiLevel()}")
                    .setOnClickListener {
                        CarVideoSettings.setGridHome(carContext, !CarVideoSettings.gridHome)
                        invalidate()
                    }
                    .build(),
            )
        return ListTemplate.Builder()
            .setTitle("Picture and sound")
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }
}
