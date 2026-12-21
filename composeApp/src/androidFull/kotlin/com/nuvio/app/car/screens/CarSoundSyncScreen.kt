package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import com.nuvio.app.car.CarVideoSettings
import com.nuvio.app.car.CarVideoSettings.SYNC_STEP_MS

/**
 * Sound sync menu: pick whether the sound comes after or before the picture, then a ready-made
 * offset, or nudge it in small steps. Changes apply to the playing video right away.
 */
class CarSoundSyncScreen(carContext: CarContext) : NuvioCarScreen(carContext) {
    init {
        CarVideoSettings.load(carContext)
        refreshOnReturn()
    }

    override fun onGetTemplate(): Template {
        val delay = CarVideoSettings.audioDelayMs
        val list = ItemList.Builder()
            // Row titles stay fixed so each tap counts as a refresh, not a new screen.
            .addItem(
                Row.Builder()
                    .setTitle("Sound comes after the picture")
                    .addText(if (delay > 0) "Now: picture held back $delay ms" else "Lips move before you hear the words")
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(CarSoundSyncPresetsScreen(carContext, soundLate = true)) }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Sound comes before the picture")
                    .addText(if (delay < 0) "Now: picture moved ${-delay} ms earlier" else "You hear the words before the lips move")
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(CarSoundSyncPresetsScreen(carContext, soundLate = false)) }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Nudge: hold picture back $SYNC_STEP_MS ms more")
                    .addText(CarVideoSettings.describeSync(delay))
                    .setOnClickListener {
                        CarVideoSettings.setAudioDelay(carContext, delay + SYNC_STEP_MS)
                        invalidate()
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Nudge: hold picture back $SYNC_STEP_MS ms less")
                    .setOnClickListener {
                        CarVideoSettings.setAudioDelay(carContext, delay - SYNC_STEP_MS)
                        invalidate()
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("In sync (no adjustment)")
                    .addText(if (delay == 0) "✓ Current" else "Clear the offset")
                    .setOnClickListener {
                        CarVideoSettings.setAudioDelay(carContext, 0)
                        invalidate()
                    }
                    .build(),
            )
        return ListTemplate.Builder()
            .setTitle("Sound sync")
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }
}

/** Ready-made offsets for one direction. Tapping one applies it and keeps the menu open. */
class CarSoundSyncPresetsScreen(
    carContext: CarContext,
    private val soundLate: Boolean,
) : NuvioCarScreen(carContext) {
    override fun onGetTemplate(): Template {
        val delay = CarVideoSettings.audioDelayMs
        val presets = if (soundLate) CarVideoSettings.SOUND_LATE_PRESETS else CarVideoSettings.SOUND_EARLY_PRESETS
        val list = ItemList.Builder()
        presets.take(listLimit()).forEach { ms ->
            val value = if (soundLate) ms else -ms
            list.addItem(
                Row.Builder()
                    .setTitle("$ms ms")
                    .addText(
                        when {
                            delay == value -> "✓ Current"
                            soundLate -> "Hold the picture back $ms ms"
                            else -> "Move the picture $ms ms earlier"
                        },
                    )
                    .setOnClickListener {
                        CarVideoSettings.setAudioDelay(carContext, value)
                        invalidate()
                    }
                    .build(),
            )
        }
        return ListTemplate.Builder()
            .setTitle(if (soundLate) "Sound after picture" else "Sound before picture")
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }
}
