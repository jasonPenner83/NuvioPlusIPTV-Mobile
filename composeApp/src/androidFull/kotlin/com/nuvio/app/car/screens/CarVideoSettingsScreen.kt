package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.car.CarVideoSettings
import com.nuvio.app.car.CarVideoSettings.SYNC_STEP_MS
import kotlin.math.abs

/** Picture size (Fit / Fill / Stretch) and sound sync, changed while the video plays. */
class CarVideoSettingsScreen(
    carContext: CarContext,
    private val player: CarPlayer,
) : NuvioCarScreen(carContext) {

    init {
        CarVideoSettings.load(carContext)
    }

    override fun onGetTemplate(): Template {
        val mode = CarVideoSettings.sizeMode
        val delay = CarVideoSettings.audioDelayMs
        val sizeText = if (player.sizeEffectUnavailable && mode != CarVideoSettings.SizeMode.STRETCH) {
            "This phone can't do ${mode.label}, so the picture is stretched"
        } else {
            mode.detail
        }
        val syncText = when {
            delay == 0 -> "In sync (no adjustment)"
            delay > 0 -> "Picture held back $delay ms"
            else -> "Picture moved ${abs(delay)} ms earlier"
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
                    .setTitle("Sound is late (lips move first)")
                    .addText("Hold the picture back $SYNC_STEP_MS ms more  •  $syncText")
                    .setOnClickListener {
                        CarVideoSettings.setAudioDelay(carContext, delay + SYNC_STEP_MS)
                        invalidate()
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Sound is early")
                    .addText("Hold the picture back $SYNC_STEP_MS ms less")
                    .setOnClickListener {
                        CarVideoSettings.setAudioDelay(carContext, delay - SYNC_STEP_MS)
                        invalidate()
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Reset sound sync")
                    .addText("Back to no adjustment")
                    .setOnClickListener {
                        CarVideoSettings.setAudioDelay(carContext, 0)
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
