package com.nuvio.app.features.livetv.cast

import kotlinx.coroutines.flow.StateFlow

/** A Chromecast (or other Google Cast device) found on the network. */
internal data class LiveCastDevice(val id: String, val name: String)

/** A channel handed to the Cast device, which opens [url] by itself: the phone only steers it. */
internal data class LiveCastItem(
    val url: String,
    val hls: Boolean,
    val title: String,
    val subtitle: String?,
    val logo: String?,
)

internal data class LiveCastState(
    /** Google Cast works on this phone (it needs Google Play services). */
    val available: Boolean = false,
    val devices: List<LiveCastDevice> = emptyList(),
    /** The device being connected to, by id. */
    val connectingId: String? = null,
    /** The name of the connected device; null when not casting. */
    val connectedTo: String? = null,
    val paused: Boolean = false,
    /** Set when the last connection attempt didn't work, until the next one. */
    val connectFailed: Boolean = false,
    /** The link the device couldn't play, until another is sent. */
    val failedUrl: String? = null,
)

/** Google Cast for Live TV. Main thread only. */
internal expect object LiveTvCast {
    val state: StateFlow<LiveCastState>

    /** Gets Cast ready, once; [state] says when it's available. */
    fun prepare()

    /** Looks for devices, while the device list is open. */
    fun startSearch()
    fun stopSearch()

    fun connect(deviceId: String)

    /** Plays [item] on the connected device, unless it's already playing there. */
    fun play(item: LiveCastItem)
    fun setPaused(paused: Boolean)
    fun changeVolume(delta: Double)

    /** Stops the picture on the device and disconnects. */
    fun disconnect()
}

/**
 * What to send to a Cast device for a live stream, or null when the device couldn't open it:
 * it fetches the link itself, so it can't use one that lives on this phone, needs a portal's
 * login or DRM keys, or isn't plain http(s).
 */
internal fun liveCastItem(
    url: String,
    streamType: String?,
    isProtected: Boolean,
    title: String,
    subtitle: String?,
    logo: String?,
): LiveCastItem? {
    if (isProtected || streamType == "dash") return null
    val scheme = url.substringBefore("://", "").lowercase()
    if (scheme != "http" && scheme != "https") return null
    val authority = url.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@')
    val host = if (authority.startsWith("[")) authority.substringAfter('[').substringBefore(']') else authority.substringBefore(':')
    if (host.isBlank() || host.equals("localhost", ignoreCase = true) || host.startsWith("127.") || host == "::1" || host == "0.0.0.0") return null
    return LiveCastItem(
        url = url,
        hls = streamType == "hls",
        title = title,
        subtitle = subtitle?.takeIf { it.isNotBlank() },
        logo = logo?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) },
    )
}
