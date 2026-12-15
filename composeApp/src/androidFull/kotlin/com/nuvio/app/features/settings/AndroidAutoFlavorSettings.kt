package com.nuvio.app.features.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.nuvio.app.car.CarDrivingGuard
import com.nuvio.app.car.CarVideoSettings
import com.nuvio.app.car.update.NuvioAutoUpdater
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import com.nuvio.app.car.CarVideoSettings.SYNC_STEP_MS

internal val androidAutoFlavorAvailable: Boolean = true

private const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"
private const val PLAY_STORE_PACKAGE = "com.android.vending"

internal fun LazyListScope.androidAutoFlavorSettingsContent(isTablet: Boolean) {
    item { CarScreenSection(isTablet) }
    item { DrivingSection(isTablet) }
    item { PassengerSection(isTablet) }
    item { UpdateSection(isTablet) }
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
    var autoNext by remember { mutableStateOf(CarVideoSettings.autoPlayNext) }
    var gridHome by remember { mutableStateOf(CarVideoSettings.gridHome) }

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
            SettingsSwitchRow(
                title = "Play next episode",
                description = "When an episode ends, start the next one with a matching stream (same release or addon when possible).",
                checked = autoNext,
                isTablet = isTablet,
                onCheckedChange = {
                    CarVideoSettings.setAutoPlayNext(context, it)
                    autoNext = it
                },
            )
            SettingsGroupDivider(isTablet = isTablet)
            SettingsSwitchRow(
                title = "Poster grid home",
                description = "Show the car's home page as a grid: Continue watching, shortcuts, then your home rows. Off shows a plain list. Cars older than Android Auto Car API 8 always get the list.",
                checked = gridHome,
                isTablet = isTablet,
                onCheckedChange = {
                    CarVideoSettings.setGridHome(context, it)
                    gridHome = it
                },
            )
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
private fun DrivingSection(isTablet: Boolean) {
    val context = rememberCarSettings()
    fun granted() = ContextCompat.checkSelfPermission(context, CarDrivingGuard.SPEED_PERMISSION) ==
        PackageManager.PERMISSION_GRANTED
    var speedAllowed by remember { mutableStateOf(granted()) }
    var noSpeedOk by remember { mutableStateOf(CarVideoSettings.videoWithoutSpeed) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        speedAllowed = ok || granted()
        if (!speedAllowed) {
            // Denied for good: send them to the app's permission page.
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    SettingsSection(title = "Video while driving", isTablet = isTablet) {
        SettingsGroup(isTablet = isTablet) {
            SettingsNavigationRow(
                title = if (speedAllowed) "Car speed permission: allowed" else "Car speed permission: tap to allow",
                description = if (speedAllowed) {
                    "Video shows when the car reports it's stopped and is covered when it's moving."
                } else {
                    "Without it the car can't tell Nuvio Auto it's parked, so video stays covered."
                },
                isTablet = isTablet,
                onClick = { if (!speedAllowed) launcher.launch(CarDrivingGuard.SPEED_PERMISSION) },
            )
            SettingsGroupDivider(isTablet = isTablet)
            SettingsSwitchRow(
                title = "Show video when the car doesn't report its speed",
                description = "Off is the safe default. Turn on only if your setup hides the speed from apps and you only watch when parked.",
                checked = noSpeedOk,
                isTablet = isTablet,
                onCheckedChange = {
                    CarVideoSettings.setVideoWithoutSpeed(context, it)
                    noSpeedOk = it
                },
            )
        }
        Note("Changes apply the next time Nuvio Auto opens on the car.")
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
        val live = com.nuvio.app.car.cast.CarCastHub.passengerAddresses
        Note(
            if (page && live.isNotEmpty()) {
                "Passenger page now: " + live.joinToString(" or ") + " (open it on a phone on the same Wi-Fi). \"Play on car\" in the share menu always works."
            } else {
                "The passenger page runs while Nuvio Auto is open on the car; its address shows here and in the car's Settings. Changes apply the next time Nuvio Auto opens. \"Play on car\" in the share menu always works."
            },
        )
    }
}

@Composable
private fun UpdateSection(isTablet: Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var release by remember { mutableStateOf<NuvioAutoUpdater.Release?>(null) }
    var status by remember { mutableStateOf("Updates install over this copy, so your logins and playlists stay.") }
    var busy by remember { mutableStateOf(false) }
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }

    fun check() {
        busy = true
        status = "Checking…"
        scope.launch {
            NuvioAutoUpdater.latest()
                .onSuccess { latest ->
                    release = latest
                    val built = dateFormat.format(Date(latest.builtAtMs))
                    status = if (NuvioAutoUpdater.isNewer(context, latest)) {
                        "New build from $built is ready to install."
                    } else {
                        "You have the latest build ($built)."
                    }
                }
                .onFailure { status = "Couldn't check: ${it.message}" }
            busy = false
        }
    }

    fun install(latest: NuvioAutoUpdater.Release) {
        when (NuvioAutoUpdater.shizukuState()) {
            NuvioAutoUpdater.ShizukuState.NOT_RUNNING -> {
                status = "Start Shizuku first (the same one KingInstaller uses), then tap again."
                return
            }
            NuvioAutoUpdater.ShizukuState.NEEDS_PERMISSION -> {
                NuvioAutoUpdater.requestShizuku { ok ->
                    status = if (ok) "Shizuku allowed. Tap Update now again." else "Shizuku permission was denied."
                }
                return
            }
            NuvioAutoUpdater.ShizukuState.READY -> Unit
        }
        busy = true
        status = "Downloading…"
        scope.launch {
            NuvioAutoUpdater.downloadAndInstall(context, latest) { fraction ->
                scope.launch { status = "Downloading… ${(fraction * 100).toInt()}%" }
            }
                .onSuccess { status = "Installed. Nuvio will restart." }
                .onFailure { status = "Update failed: ${it.message}" }
            busy = false
        }
    }

    SettingsSection(title = "Updates", isTablet = isTablet) {
        SettingsGroup(isTablet = isTablet) {
            SettingsChipRow(
                title = "Update Nuvio Auto",
                description = "Installs the newest build through Shizuku with a Play Store installer record, like KingInstaller. No uninstall, nothing to re-enter.",
                footer = status,
                isTablet = isTablet,
            ) {
                OutlinedButton(enabled = !busy, onClick = { check() }) { Text("Check for update") }
                val latest = release
                if (latest != null && NuvioAutoUpdater.isNewer(context, latest)) {
                    OutlinedButton(enabled = !busy, onClick = { install(latest) }) { Text("Update now") }
                }
            }
        }
        Note("Nuvio closes while the update installs. Open it again afterwards.")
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
