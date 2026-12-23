package com.nuvio.app.features.livetv.cast

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Google Cast is Android only here: never available, so no Cast button. */
internal actual object LiveTvCast {
    actual val state: StateFlow<LiveCastState> = MutableStateFlow(LiveCastState())

    actual fun prepare() = Unit
    actual fun startSearch() = Unit
    actual fun stopSearch() = Unit
    actual fun connect(deviceId: String) = Unit
    actual fun play(item: LiveCastItem) = Unit
    actual fun setPaused(paused: Boolean) = Unit
    actual fun changeVolume(delta: Double) = Unit
    actual fun disconnect() = Unit
}
