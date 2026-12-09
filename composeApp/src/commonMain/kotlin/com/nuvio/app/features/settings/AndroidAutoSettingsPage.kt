package com.nuvio.app.features.settings

import androidx.compose.foundation.lazy.LazyListScope

/** True where the Android Auto car app (Nuvio Auto) is built in: the Android `full` build. */
internal expect val androidAutoSettingsAvailable: Boolean

/** Settings > Android Auto: how Nuvio Auto behaves on the car screen, set up from the phone. */
internal expect fun LazyListScope.androidAutoSettingsContent(isTablet: Boolean)
