package com.nuvio.app.features.settings

import androidx.compose.foundation.lazy.LazyListScope

internal actual val androidAutoSettingsAvailable: Boolean = false

internal actual fun LazyListScope.androidAutoSettingsContent(isTablet: Boolean) = Unit
