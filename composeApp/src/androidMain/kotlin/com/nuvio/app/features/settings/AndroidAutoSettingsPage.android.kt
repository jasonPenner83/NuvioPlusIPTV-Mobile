package com.nuvio.app.features.settings

import androidx.compose.foundation.lazy.LazyListScope

// The car app only exists in the `full` flavor; androidFull and androidPlaystore each provide
// androidAutoFlavorAvailable / androidAutoFlavorSettingsContent.
internal actual val androidAutoSettingsAvailable: Boolean get() = androidAutoFlavorAvailable

internal actual fun LazyListScope.androidAutoSettingsContent(isTablet: Boolean) =
    androidAutoFlavorSettingsContent(isTablet)
