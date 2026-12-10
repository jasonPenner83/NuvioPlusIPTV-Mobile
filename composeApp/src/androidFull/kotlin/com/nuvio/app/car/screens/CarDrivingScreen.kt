package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.model.Action
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import com.nuvio.app.car.CarDrivingStatus
import com.nuvio.app.car.CarPlayer
import kotlinx.coroutines.launch

/** Full-screen cover shown over the video while the car is moving. Sound keeps playing. */
internal class CarDrivingScreen(
    carContext: CarContext,
    private val player: CarPlayer,
) : NuvioCarScreen(carContext) {
    private var lastPlaying: Boolean? = null

    init {
        scope.launch {
            CarDrivingStatus.text.collect { invalidateSoon(minIntervalMs = 3_000L) }
        }
        scope.launch {
            player.state.collect { state ->
                if (state.isPlaying != lastPlaying || state.title != null) {
                    lastPlaying = state.isPlaying
                    invalidateSoon(minIntervalMs = 1_000L)
                }
            }
        }
    }

    override fun onGetTemplate(): Template {
        val state = player.state.value
        val playing = state.isPlaying
        val status = CarDrivingStatus.text.value
        return MessageTemplate.Builder(
            "Video pauses while driving. The sound keeps playing, and the picture comes back when you stop." +
                if (status.isNotBlank()) "\n\n$status" else "",
        )
            .setTitle(state.title ?: "Nuvio Auto")
            .addAction(
                Action.Builder()
                    .setTitle(if (playing) "Pause" else "Play")
                    .setOnClickListener { player.togglePlayPause() }
                    .build(),
            )
            .addAction(
                Action.Builder()
                    .setTitle("Stop")
                    .setOnClickListener { player.stop() }
                    .build(),
            )
            .build()
    }
}
