package com.nuvio.app.features.livetv

import com.nuvio.app.features.livetv.cast.liveCastItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveTvCastTest {
    private fun item(url: String, type: String? = "hls", isProtected: Boolean = false, subtitle: String? = "Now", logo: String? = null) =
        liveCastItem(url, type, isProtected, "Channel", subtitle, logo)

    @Test
    fun sendsAChannelOnTheHomeNetwork() {
        val sent = assertNotNull(item("http://192.168.1.20:7000/live/3/index.m3u8?res=720p"))
        assertEquals("http://192.168.1.20:7000/live/3/index.m3u8?res=720p", sent.url)
        assertTrue(sent.hls)
        assertFalse(assertNotNull(item("https://user:pass@tv.example/1.ts", type = null)).hls)
    }

    @Test
    fun leavesOutLinksTheDeviceCannotOpen() {
        listOf("http://127.0.0.1:8080/a.m3u8", "http://LOCALHOST/a.m3u8", "http://x@localhost:9/a.m3u8", "http://[::1]:80/a.m3u8",
            "rtsp://192.168.1.20/a", "file:///a.m3u8", "http:///a.m3u8", "").forEach { assertNull(item(it), it) }
        assertNull(item("http://192.168.1.20/a.mpd", type = "dash"))
        assertNull(item("http://192.168.1.20/a.m3u8", isProtected = true))
    }

    @Test
    fun keepsOnlyDetailsTheDeviceCanShow() {
        val sent = assertNotNull(item("http://192.168.1.20/a.m3u8", subtitle = " ", logo = "file:///logo.png"))
        assertNull(sent.subtitle)
        assertNull(sent.logo)
        assertEquals("https://x/logo.png", item("http://192.168.1.20/a.m3u8", logo = "https://x/logo.png")?.logo)
    }
}
