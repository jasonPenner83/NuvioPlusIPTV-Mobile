package com.nuvio.app.features.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.nuvio.app.car.CarVideoSettings
import com.nuvio.app.car.CarVideoSettings.SYNC_STEP_MS

internal val androidAutoFlavorAvailable: Boolean = true

private const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"
private const val PLAY_STORE_PACKAGE = "com.android.vending"

internal fun LazyListScope.androidAutoFlavorSettingsContent(isTablet: Boolean) {
    item { CarScreenSection(isTablet) }
    item { PassengerSection(isTablet) }
    item { SetupSection(isTablet) }
}

@Composable
private fun rememberCarSettings(): Context {
    val context = LocalContext.current.applicationContext
    remember(context) { CarVideoSettings.load(context) }
    return context
}

@Composable
private fun CarScreenSection(isTablet: Boolean) {
    val context = rememberCarSettings()
    var size by remember { mutableStateOf(CarVideoSettings.sizeMode) }
    var quality by remember { mutableStateOf(CarVideoSettings.maxQuality) }
    var delay by remember { mutableIntStateOf(CarVideoSettings.audioDelayMs) }

    SettingsSection(title = "On the car screen", isTablet = isTablet) {
        SettingsGroup(isTablet = isTablet) {
            SettingsChipRow(
                title = "Picture size",
                description = "How video fits the car screen.",
                footer = size.detail,
                isTablet = isTablet,
            ) {
                CarVideoSettings.SizeMode.entries.forEach { mode ->
                    FilterChip(
                        selected = size == mode,
                        onClick = {
                            CarVideoSettings.setSizeMode(context, mode)
                            size = mode
                        },
                        label = { Text(mode.label) },
                    )
                }
            }
            SettingsGroupDivider(isTablet = isTablet)
            SettingsChipRow(
                title = "Highest stream quality",
                description = "Sharper streams are hidden in the car's stream list. Most car screens are smaller than 720p.",
                isTablet = isTablet,
            ) {
                CarVideoSettings.MaxQuality.entries.forEach { option ->
                    FilterChip(
                        selected = quality == option,
                        onClick = {
                            CarVideoSettings.setMaxQuality(context, option)
                            quality = option
                        },
                        label = { Text(option.label) },
                    )
                }
            }
            SettingsGroupDivider(isTablet = isTablet)
            fun setDelay(value: Int) {
                CarVideoSettings.setAudioDelay(context, value)
                delay = CarVideoSettings.audioDelayMs
            }
            SettingsChipRow(
                title = "Sound comes after the picture",
                description = "Lips move before you hear the words. Common on wireless Android Auto. Pick how far to hold the picture back.",
                footer = CarVideoSettings.describeSync(delay),
                isTablet = isTablet,
            ) {
                CarVideoSettings.SOUND_LATE_PRESETS.forEach { ms ->
                    FilterChip(
                        selected = delay == ms,
                        onClick = { setDelay(ms) },
                        label = { Text("$ms ms") },
                    )
                }
            }
            SettingsGroupDivider(isTablet = isTablet)
            SettingsChipRow(
                title = "Sound comes before the picture",
                description = "You hear the words before the lips move. Pick how far to move the picture earlier.",
                isTablet = isTablet,
            ) {
                CarVideoSettings.SOUND_EARLY_PRESETS.forEach { ms ->
                    FilterChip(
                        selected = delay == -ms,
                        onClick = { setDelay(-ms) },
                        label = { Text("$ms ms") },
                    )
                }
            }
            SettingsGroupDivider(isTablet = isTablet)
            SettingsChipRow(
                title = "Fine tune sound sync",
                description = "Nudge the offset in small steps, or go back to no adjustment.",
                isTablet = isTablet,
            ) {
                OutlinedButton(onClick = { setDelay(delay - SYNC_STEP_MS) }) { Text("− $SYNC_STEP_MS ms") }
                OutlinedButton(onClick = { setDelay(delay + SYNC_STEP_MS) }) { Text("+ $SYNC_STEP_MS ms") }
                OutlinedButton(onClick = { setDelay(0) }) { Text("In sync") }
            }
        }
        Note("You can also change these on the car: tap the sliders button while a video plays, then Sound sync.")
    }
}

@Composable
private fun PassengerSection(isTablet: Boolean) {
    val context = rememberCarSettings()
    var page by remember { mutableStateOf(CarVideoSettings.passengerPageEnabled) }
    var dlna by remember { mutableStateOf(CarVideoSettings.dlnaEnabled) }

    SettingsSection(title = "Passengers", isTablet = isTablet) {
        SettingsGroup(isTablet = isTablet) {
            SettingsSwitchRow(
                title = "Passenger web page",
                description = "Anyone on the same Wi-Fi can open the address shown on the car and send a link to play.",
                checked = page,
                isTablet = isTablet,
                onCheckedChange = {
                    CarVideoSettings.setPassengerPageEnabled(context, it)
                    page = it
                },
            )
            SettingsGroupDivider(isTablet = isTablet)
            SettingsSwitchRow(
                title = "Cast receiver (DLNA)",
                description = "The car shows up as \"Nuvio Auto\" in apps like Web Video Caster or BubbleUPnP.",
                checked = dlna,
                isTablet = isTablet,
                onCheckedChange = {
                    CarVideoSettings.setDlnaEnabled(context, it)
                    dlna = it
                },
            )
        }
        Note("Changes apply the next time Nuvio Auto opens on the car. \"Play on car\" in the share menu always works.")
    }
}

@Composable
private fun SetupSection(isTablet: Boolean) {
    val context = LocalContext.current
    val installer = remember { installerOf(context) }
    val playInstalled = installer == PLAY_STORE_PACKAGE

    SettingsSection(title = "Setup", isTablet = isTablet) {
        SettingsGroup(isTablet = isTablet) {
            SettingsNavigationRow(
                title = if (playInstalled) "Install method: OK" else "Install method: needs KingInstaller",
                description = if (playInstalled) {
                    "Android Auto will list Nuvio Auto."
                } else {
                    "Android Auto only lists sideloaded car apps installed with a Play Store installer record. Reinstall this APK with KingInstaller (Shizuku method), and install updates the same way."
                },
                isTablet = isTablet,
                onClick = {},
            )
            SettingsGroupDivider(isTablet = isTablet)
            SettingsNavigationRow(
                title = "Android Auto app settings",
                description = "In Android Auto, tap the version number 10 times, then turn on Developer settings > Unknown sources.",
                isTablet = isTablet,
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ANDROID_AUTO_PACKAGE, null))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                },
            )
        }
        Note("Video is covered while the car is moving and comes back when you stop. The sound keeps playing.")
    }
}

@Composable
private fun Note(text: String) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, end = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(text = text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun installerOf(context: Context): String? = runCatching {
    val pm = context.packageManager
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        pm.getInstallSourceInfo(context.packageName).installingPackageName
    } else {
        @Suppress("DEPRECATION")
        pm.getInstallerPackageName(context.packageName)
    }
}.getOrNull()
