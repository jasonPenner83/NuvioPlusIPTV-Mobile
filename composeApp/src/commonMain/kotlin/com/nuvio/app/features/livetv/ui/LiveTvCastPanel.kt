package com.nuvio.app.features.livetv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.livetv.cast.LiveCastState
import com.nuvio.app.features.livetv.cast.LiveTvCast
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_close
import nuvio.composeapp.generated.resources.livetv_cast_connect_failed
import nuvio.composeapp.generated.resources.livetv_cast_play_failed
import nuvio.composeapp.generated.resources.livetv_cast_pause
import nuvio.composeapp.generated.resources.livetv_cast_playing_on
import nuvio.composeapp.generated.resources.livetv_cast_resume
import nuvio.composeapp.generated.resources.livetv_cast_searching
import nuvio.composeapp.generated.resources.livetv_cast_stop
import nuvio.composeapp.generated.resources.livetv_cast_title
import nuvio.composeapp.generated.resources.livetv_cast_volume_down
import nuvio.composeapp.generated.resources.livetv_cast_volume_up
import org.jetbrains.compose.resources.stringResource

private const val VOLUME_STEP = 0.05

/** The player's Cast panel: the devices to pick from, or the controls for the one that's playing. */
@Composable
internal fun LiveTvCastPanel(cast: LiveCastState, onClose: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    DisposableEffect(cast.available) {
        LiveTvCast.startSearch()
        onDispose { LiveTvCast.stopSearch() }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(start = NuvioTokens.Space.s14, end = NuvioTokens.Space.s8, bottom = NuvioTokens.Space.s6),
    ) {
        Text(
            cast.connectedTo?.let { stringResource(Res.string.livetv_cast_playing_on, it) } ?: stringResource(Res.string.livetv_cast_title),
            style = MaterialTheme.typography.titleMedium, color = tokens.colors.textPrimary, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier.size(34.dp).clip(CircleShape).background(tokens.colors.surface).clickable(onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Close, contentDescription = stringResource(Res.string.action_close), tint = tokens.colors.textPrimary, modifier = Modifier.size(NuvioTokens.Icon.sm))
        }
    }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = NuvioTokens.Space.s10, end = NuvioTokens.Space.s10, bottom = NuvioTokens.Space.s12),
        verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s6),
    ) {
        if (cast.connectedTo != null) {
            if (cast.failedUrl != null) CastNote(stringResource(Res.string.livetv_cast_play_failed))
            if (cast.paused) CastRow(Icons.Filled.PlayArrow, stringResource(Res.string.livetv_cast_resume)) { LiveTvCast.setPaused(false) }
            else CastRow(Icons.Filled.Pause, stringResource(Res.string.livetv_cast_pause)) { LiveTvCast.setPaused(true) }
            CastRow(Icons.AutoMirrored.Filled.VolumeUp, stringResource(Res.string.livetv_cast_volume_up)) { LiveTvCast.changeVolume(VOLUME_STEP) }
            CastRow(Icons.AutoMirrored.Filled.VolumeDown, stringResource(Res.string.livetv_cast_volume_down)) { LiveTvCast.changeVolume(-VOLUME_STEP) }
            CastRow(Icons.Filled.Stop, stringResource(Res.string.livetv_cast_stop)) { LiveTvCast.disconnect(); onClose() }
        } else {
            if (cast.connectFailed) CastNote(stringResource(Res.string.livetv_cast_connect_failed))
            cast.devices.forEach { d ->
                CastRow(Icons.Filled.Cast, d.name, busy = d.id == cast.connectingId) { LiveTvCast.connect(d.id) }
            }
            if (cast.devices.isEmpty()) CastNote(stringResource(Res.string.livetv_cast_searching))
        }
    }
}

@Composable
private fun CastNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.nuvio.colors.textSecondary, modifier = Modifier.padding(NuvioTokens.Space.s8))
}

@Composable
private fun CastRow(icon: ImageVector, label: String, busy: Boolean = false, onClick: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    val shape = RoundedCornerShape(NuvioTokens.Radius.lg)
    Row(
        modifier = Modifier.fillMaxWidth().clip(shape).background(tokens.colors.surface)
            .border(if (busy) 1.5.dp else 0.dp, if (busy) tokens.colors.accent else tokens.colors.surface, shape)
            .clickable(enabled = !busy, onClick = onClick)
            .padding(horizontal = NuvioTokens.Space.s14, vertical = NuvioTokens.Space.s12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s10),
    ) {
        Icon(icon, contentDescription = null, tint = tokens.colors.textPrimary, modifier = Modifier.size(NuvioTokens.Icon.md))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = tokens.colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (busy) CircularProgressIndicator(color = tokens.colors.accent, strokeWidth = 2.dp, modifier = Modifier.size(NuvioTokens.Icon.sm))
    }
}
