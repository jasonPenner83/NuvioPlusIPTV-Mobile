package com.nuvio.app.features.settings

import androidx.compose.foundation.lazy.LazyListScope

// Play Store builds don't include the Android Auto car app.
internal val androidAutoFlavorAvailable: Boolean = false

internal fun LazyListScope.androidAutoFlavorSettingsContent(isTablet: Boolean) = Unit
