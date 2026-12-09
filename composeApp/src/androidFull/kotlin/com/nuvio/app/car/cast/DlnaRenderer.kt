package com.nuvio.app.car.cast

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import co.touchlab.kermit.Logger
import com.nuvio.app.car.CarPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/**
 * A minimal UPnP/DLNA MediaRenderer, so passenger phones can cast from apps that support DLNA
 * (Web Video Caster, BubbleUPnP, LocalCast, and many video sites through those apps).
 *
 * It answers SSDP discovery on 239.255.255.250:1900, serves the device and service descriptions,
 * and handles the AVTransport, RenderingControl and ConnectionManager SOAP actions that
 * controllers use. Media goes to the car [CarPlayer]. It runs only while the car session is alive.
 */
internal class DlnaRenderer(
    private val context: Context,
    private val player: CarPlayer,
    private val port: Int = DEFAULT_PORT,
) {
    private val log = Logger.withTag("NuvioDlna")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uuid: String = stableUuid(context)
    private var httpSocket: ServerSocket? = null
    private var ssdpSocket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val jobs = mutableListOf<Job>()

    @Volatile private var currentUri: String = ""
    @Volatile private var currentMetadata: String = ""
    @Volatile private var currentTitle: String = ""
    @Volatile private var stoppedByController = true

    fun start() {
        if (jobs.isNotEmpty()) return
        multicastLock = runCatching {
            (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createMulticastLock("nuvio-dlna").apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }.onFailure { log.w(it) { "No multicast lock" } }.getOrNull()
        jobs += scope.launch { runHttp() }
        jobs += scope.launch { runSsdp() }
        jobs += scope.launch {
            while (isActive) {
                notifyAll("ssdp:alive")
                delay(60_000)
            }
        }
    }

    fun stop() {
        runCatching { runBlocking { withContext(Dispatchers.IO) { notifyAll("ssdp:byebye") } } }
        jobs.forEach(Job::cancel)
        jobs.clear()
        runCatching { httpSocket?.close() }
        runCatching { ssdpSocket?.close() }
        httpSocket = null
        ssdpSocket = null
        runCatching { multicastLock?.release() }
        multicastLock = null
        scope.cancel()
    }

    // ---------------------------------------------------------------- SSDP

    private fun runSsdp() {
        try {
            val socket = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(SSDP_PORT))
            }
            ssdpSocket = socket
            val group = InetAddress.getByName(SSDP_ADDRESS)
            joinOnAllInterfaces(socket, group)
            val buffer = ByteArray(2048)
            while (scope.isActive) {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                if (!text.startsWith("M-SEARCH", ignoreCase = true)) continue
                val st = headerValue(text, "ST") ?: continue
                val targets = searchTargets().filter { (target, _) ->
                    st == "ssdp:all" || st.equals(target, ignoreCase = true)
                }
                if (targets.isEmpty()) continue
                val host = localAddressFor(packet.address) ?: continue
                targets.forEach { (target, usn) ->
                    val response = "HTTP/1.1 200 OK\r\n" +
                        "CACHE-CONTROL: max-age=1800\r\n" +
                        "EXT:\r\n" +
                        "LOCATION: http://$host:$port/dlna/desc.xml\r\n" +
                        "SERVER: Android/${Build.VERSION.RELEASE} UPnP/1.0 NuvioCar/1.0\r\n" +
                        "ST: $target\r\n" +
                        "USN: $usn\r\n" +
                        "Content-Length: 0\r\n\r\n"
                    val bytes = response.toByteArray(Charsets.UTF_8)
                    socket.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
                }
            }
        } catch (error: Exception) {
            if (scope.isActive) log.w(error) { "SSDP stopped" }
        }
    }

    private fun joinOnAllInterfaces(socket: MulticastSocket, group: InetAddress) {
        var joined = false
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && it.supportsMulticast() }
            .filter { nif -> nif.inetAddresses.toList().any { it is Inet4Address } }
            .forEach { nif ->
                runCatching {
                    socket.joinGroup(InetSocketAddress(group, SSDP_PORT), nif)
                    joined = true
                }
            }
        if (!joined) {
            @Suppress("DEPRECATION")
            socket.joinGroup(group)
        }
    }

    private fun notifyAll(nts: String) {
        val group = InetAddress.getByName(SSDP_ADDRESS)
        CarCastWebServer.localIpv4Addresses().forEach { host ->
            runCatching {
                MulticastSocket(InetSocketAddress(InetAddress.getByName(host), 0)).use { socket ->
                    searchTargets().forEach { (target, usn) ->
                        val message = "NOTIFY * HTTP/1.1\r\n" +
                            "HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n" +
                            "CACHE-CONTROL: max-age=1800\r\n" +
                            "LOCATION: http://$host:$port/dlna/desc.xml\r\n" +
                            "NT: $target\r\n" +
                            "NTS: $nts\r\n" +
                            "SERVER: Android/${Build.VERSION.RELEASE} UPnP/1.0 NuvioCar/1.0\r\n" +
                            "USN: $usn\r\n\r\n"
                        val bytes = message.toByteArray(Charsets.UTF_8)
                        socket.send(DatagramPacket(bytes, bytes.size, group, SSDP_PORT))
                    }
                }
            }
        }
    }

    private fun searchTargets(): List<Pair<String, String>> = listOf(
        "upnp:rootdevice" to "uuid:$uuid::upnp:rootdevice",
        "uuid:$uuid" to "uuid:$uuid",
        DEVICE_TYPE to "uuid:$uuid::$DEVICE_TYPE",
        AVT_TYPE to "uuid:$uuid::$AVT_TYPE",
        RC_TYPE to "uuid:$uuid::$RC_TYPE",
        CM_TYPE to "uuid:$uuid::$CM_TYPE",
    )

    /** Our IPv4 address on the same subnet as [peer], or the first local one. */
    private fun localAddressFor(peer: InetAddress): String? {
        val all = CarCastWebServer.localIpv4Addresses()
        val peerParts = peer.hostAddress.orEmpty().split('.')
        return all.firstOrNull { it.split('.').take(3) == peerParts.take(3) } ?: all.firstOrNull()
    }

    // ---------------------------------------------------------------- HTTP / SOAP

    private suspend fun runHttp() {
        try {
            val server = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            httpSocket = server
            log.i { "DLNA renderer on port $port" }
            while (scope.isActive) {
                val client = server.accept()
                scope.launch { runCatching { handle(client) }.onFailure { log.d(it) { "DLNA request failed" } } }
            }
        } catch (error: Exception) {
            if (scope.isActive) log.w(error) { "DLNA HTTP stopped" }
        }
    }

    private suspend fun handle(client: Socket) {
        client.use { socket -> handleRequest(socket) }
    }

    private suspend fun handleRequest(socket: Socket) {
        socket.soTimeout = 10_000
        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = input.readHttpLine() ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val path = parts[1].substringBefore('?')
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = input.readHttpLine() ?: break
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (length in 1..MAX_BODY) {
            val bytes = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(bytes, read, length - read)
                if (n < 0) break
                read += n
            }
            String(bytes, 0, read, Charsets.UTF_8)
        } else ""
        val out = socket.getOutputStream()
        when {
            method == "GET" && path == "/dlna/desc.xml" -> respond(out, 200, XML, deviceDescription())
            method == "GET" && path == "/dlna/AVTransport.xml" -> respond(out, 200, XML, AVT_SCPD)
            method == "GET" && path == "/dlna/RenderingControl.xml" -> respond(out, 200, XML, RC_SCPD)
            method == "GET" && path == "/dlna/ConnectionManager.xml" -> respond(out, 200, XML, CM_SCPD)
            method == "SUBSCRIBE" && path.startsWith("/dlna/evt/") -> respond(
                out, 200, null, "",
                extra = mapOf("SID" to "uuid:${UUID.randomUUID()}", "TIMEOUT" to "Second-1800"),
            )
            method == "UNSUBSCRIBE" && path.startsWith("/dlna/evt/") -> respond(out, 200, null, "")
            method == "POST" && path.startsWith("/dlna/ctl/") -> {
                val action = headers["soapaction"].orEmpty().trim('"').substringAfterLast('#')
                val service = when (path) {
                    "/dlna/ctl/avt" -> AVT_TYPE
                    "/dlna/ctl/rc" -> RC_TYPE
                    else -> CM_TYPE
                }
                val result = runCatching { soap(service, action, body) }
                    .getOrElse { error ->
                        log.w(error) { "SOAP $action failed" }
                        null
                    }
                if (result == null) {
                    respond(out, 500, XML, soapFault())
                } else {
                    respond(out, 200, XML, soapEnvelope(service, action, result))
                }
            }
            else -> respond(out, 404, "text/plain", "Not found")
        }
    }

    /** Returns the response arguments for [action], or null for an unsupported action. */
    private suspend fun soap(service: String, action: String, body: String): Map<String, String>? {
        return when (service) {
            AVT_TYPE -> when (action) {
                "SetAVTransportURI" -> {
                    currentUri = arg(body, "CurrentURI").orEmpty()
                    currentMetadata = arg(body, "CurrentURIMetaData").orEmpty()
                    currentTitle = didlTitle(currentMetadata) ?: currentUri.substringAfterLast('/').substringBefore('?')
                    // Most controllers send Play next; some (and some users) expect play to start now.
                    startCurrent()
                    emptyMap()
                }
                "SetNextAVTransportURI" -> emptyMap()
                "Play" -> {
                    onMain {
                        if (player.hasActivePlayer && !stoppedByController) player.setPlaying(true) else startCurrentNow()
                    }
                    emptyMap()
                }
                "Pause" -> { onMain { player.setPlaying(false) }; emptyMap() }
                "Stop" -> {
                    stoppedByController = true
                    onMain { player.stop() }
                    emptyMap()
                }
                "Seek" -> {
                    val target = arg(body, "Target").orEmpty()
                    parseTime(target)?.let { ms -> onMain { player.seekTo(ms) } }
                    emptyMap()
                }
                "GetTransportInfo" -> {
                    val state = player.state.value
                    val transport = when {
                        !state.isActive -> if (currentUri.isEmpty()) "NO_MEDIA_PRESENT" else "STOPPED"
                        state.isBuffering -> "TRANSITIONING"
                        state.isPlaying -> "PLAYING"
                        else -> "PAUSED_PLAYBACK"
                    }
                    mapOf(
                        "CurrentTransportState" to transport,
                        "CurrentTransportStatus" to if (state.error != null) "ERROR_OCCURRED" else "OK",
                        "CurrentSpeed" to "1",
                    )
                }
                "GetPositionInfo" -> {
                    val state = player.state.value
                    mapOf(
                        "Track" to if (currentUri.isEmpty()) "0" else "1",
                        "TrackDuration" to formatTime(state.durationMs),
                        "TrackMetaData" to currentMetadata,
                        "TrackURI" to currentUri,
                        "RelTime" to formatTime(state.positionMs),
                        "AbsTime" to formatTime(state.positionMs),
                        "RelCount" to "2147483647",
                        "AbsCount" to "2147483647",
                    )
                }
                "GetMediaInfo" -> mapOf(
                    "NrTracks" to if (currentUri.isEmpty()) "0" else "1",
                    "MediaDuration" to formatTime(player.state.value.durationMs),
                    "CurrentURI" to currentUri,
                    "CurrentURIMetaData" to currentMetadata,
                    "NextURI" to "",
                    "NextURIMetaData" to "",
                    "PlayMedium" to "NETWORK",
                    "RecordMedium" to "NOT_IMPLEMENTED",
                    "WriteStatus" to "NOT_IMPLEMENTED",
                )
                "GetTransportSettings" -> mapOf("PlayMode" to "NORMAL", "RecQualityMode" to "NOT_IMPLEMENTED")
                "GetDeviceCapabilities" -> mapOf(
                    "PlayMedia" to "NETWORK",
                    "RecMedia" to "NOT_IMPLEMENTED",
                    "RecQualityModes" to "NOT_IMPLEMENTED",
                )
                "GetCurrentTransportActions" -> mapOf("Actions" to "Play,Pause,Stop,Seek")
                else -> null
            }
            RC_TYPE -> when (action) {
                "GetVolume" -> mapOf("CurrentVolume" to "50")
                "SetVolume" -> emptyMap()
                "GetMute" -> mapOf("CurrentMute" to "0")
                "SetMute" -> emptyMap()
                "ListPresets" -> mapOf("CurrentPresetNameList" to "FactoryDefaults")
                "SelectPreset" -> emptyMap()
                else -> null
            }
            else -> when (action) {
                "GetProtocolInfo" -> mapOf("Source" to "", "Sink" to SINK_PROTOCOLS)
                "GetCurrentConnectionIDs" -> mapOf("ConnectionIDs" to "0")
                "GetCurrentConnectionInfo" -> mapOf(
                    "RcsID" to "0",
                    "AVTransportID" to "0",
                    "ProtocolInfo" to "",
                    "PeerConnectionManager" to "",
                    "PeerConnectionID" to "-1",
                    "Direction" to "Input",
                    "Status" to "OK",
                )
                else -> null
            }
        }
    }

    private suspend fun startCurrent() {
        onMain { startCurrentNow() }
    }

    private fun startCurrentNow() {
        val uri = currentUri
        if (uri.isBlank()) return
        stoppedByController = false
        val title = currentTitle.ifBlank { "Cast" }
        player.play(url = uri, headers = emptyMap(), title = title, subtitle = "Cast from a phone")
    }

    private suspend fun onMain(block: () -> Unit) = withContext(Dispatchers.Main.immediate) { block() }

    // ---------------------------------------------------------------- helpers

    private fun deviceDescription(): String = """<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:dlna="urn:schemas-dlna-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <device>
    <deviceType>$DEVICE_TYPE</deviceType>
    <friendlyName>Nuvio Auto</friendlyName>
    <manufacturer>Nuvio Auto</manufacturer>
    <modelName>Nuvio Auto Screen</modelName>
    <modelNumber>1</modelNumber>
    <UDN>uuid:$uuid</UDN>
    <dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>
    <serviceList>
      <service>
        <serviceType>$AVT_TYPE</serviceType>
        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
        <SCPDURL>/dlna/AVTransport.xml</SCPDURL>
        <controlURL>/dlna/ctl/avt</controlURL>
        <eventSubURL>/dlna/evt/avt</eventSubURL>
      </service>
      <service>
        <serviceType>$RC_TYPE</serviceType>
        <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
        <SCPDURL>/dlna/RenderingControl.xml</SCPDURL>
        <controlURL>/dlna/ctl/rc</controlURL>
        <eventSubURL>/dlna/evt/rc</eventSubURL>
      </service>
      <service>
        <serviceType>$CM_TYPE</serviceType>
        <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
        <SCPDURL>/dlna/ConnectionManager.xml</SCPDURL>
        <controlURL>/dlna/ctl/cm</controlURL>
        <eventSubURL>/dlna/evt/cm</eventSubURL>
      </service>
    </serviceList>
  </device>
</root>"""

    private fun soapEnvelope(service: String, action: String, args: Map<String, String>): String = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""")
        append("""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>""")
        append("<u:${action}Response xmlns:u=\"$service\">")
        args.forEach { (k, v) -> append("<$k>").append(xmlEscape(v)).append("</$k>") }
        append("</u:${action}Response></s:Body></s:Envelope>")
    }

    private fun soapFault(): String =
        """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>401</errorCode><errorDescription>Invalid Action</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>"""

    private fun respond(out: OutputStream, code: Int, type: String?, body: String, extra: Map<String, String> = emptyMap()) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (code) { 200 -> "OK"; 404 -> "Not Found"; else -> "Internal Server Error" }
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            if (type != null) append("Content-Type: $type\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Server: Android/${Build.VERSION.RELEASE} UPnP/1.0 NuvioCar/1.0\r\n")
            extra.forEach { (k, v) -> append("$k: $v\r\n") }
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun BufferedInputStream.readHttpLine(): String? {
        val buffer = StringBuilder()
        while (true) {
            val b = read()
            if (b < 0) return if (buffer.isEmpty()) null else buffer.toString()
            if (b == '\n'.code) return buffer.toString().trimEnd('\r')
            if (buffer.length > 8_192) return null
            buffer.append(b.toChar())
        }
    }

    companion object {
        const val DEFAULT_PORT = 49_152
        private const val SSDP_ADDRESS = "239.255.255.250"
        private const val SSDP_PORT = 1900
        private const val MAX_BODY = 256 * 1024
        private const val XML = "text/xml; charset=\"utf-8\""
        private const val DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1"
        private const val AVT_TYPE = "urn:schemas-upnp-org:service:AVTransport:1"
        private const val RC_TYPE = "urn:schemas-upnp-org:service:RenderingControl:1"
        private const val CM_TYPE = "urn:schemas-upnp-org:service:ConnectionManager:1"

        private const val SINK_PROTOCOLS =
            "http-get:*:video/mp4:*,http-get:*:video/x-matroska:*,http-get:*:video/webm:*," +
                "http-get:*:video/quicktime:*,http-get:*:video/x-msvideo:*,http-get:*:video/mp2t:*," +
                "http-get:*:application/vnd.apple.mpegurl:*,http-get:*:application/x-mpegURL:*," +
                "http-get:*:application/dash+xml:*,http-get:*:audio/mpeg:*,http-get:*:audio/mp4:*," +
                "http-get:*:video/*:*,http-get:*:audio/*:*,http-get:*:*:*"

        private fun stableUuid(context: Context): String {
            val prefs = context.getSharedPreferences("nuvio_car_dlna", Context.MODE_PRIVATE)
            return prefs.getString("uuid", null) ?: UUID.randomUUID().toString().also {
                prefs.edit().putString("uuid", it).apply()
            }
        }

        internal fun headerValue(message: String, name: String): String? =
            message.lineSequence()
                .firstOrNull { it.substringBefore(':').trim().equals(name, ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()

        internal fun arg(body: String, name: String): String? =
            Regex("<(?:[A-Za-z0-9_]+:)?$name(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_]+:)?$name>", RegexOption.DOT_MATCHES_ALL)
                .find(body)?.groupValues?.get(1)?.let(::xmlUnescape)

        internal fun didlTitle(metadata: String): String? =
            Regex("<dc:title>(.*?)</dc:title>", RegexOption.DOT_MATCHES_ALL)
                .find(metadata)?.groupValues?.get(1)?.let(::xmlUnescape)?.trim()?.takeIf { it.isNotEmpty() }

        internal fun parseTime(value: String): Long? {
            val parts = value.trim().split(':')
            if (parts.size != 3) return null
            val h = parts[0].toLongOrNull() ?: return null
            val m = parts[1].toLongOrNull() ?: return null
            val s = parts[2].toDoubleOrNull() ?: return null
            return (h * 3600 + m * 60) * 1000 + (s * 1000).toLong()
        }

        internal fun formatTime(ms: Long): String {
            val total = (ms / 1000).coerceAtLeast(0)
            return "%d:%02d:%02d".format(total / 3600, (total % 3600) / 60, total % 60)
        }

        internal fun xmlEscape(value: String): String = value
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")

        internal fun xmlUnescape(value: String): String = value
            .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&amp;", "&")

        private fun scpd(actions: String, variables: String): String =
            """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
<specVersion><major>1</major><minor>0</minor></specVersion>
<actionList>$actions</actionList>
<serviceStateTable>$variables</serviceStateTable>
</scpd>"""

        private fun action(name: String, vararg args: Triple<String, String, String>): String = buildString {
            append("<action><name>$name</name><argumentList>")
            args.forEach { (argName, dir, variable) ->
                append("<argument><name>$argName</name><direction>$dir</direction><relatedStateVariable>$variable</relatedStateVariable></argument>")
            }
            append("</argumentList></action>")
        }

        private fun inArg(name: String, variable: String) = Triple(name, "in", variable)
        private fun outArg(name: String, variable: String) = Triple(name, "out", variable)

        private fun variable(name: String, type: String, events: Boolean = false, allowed: List<String> = emptyList()): String =
            buildString {
                append("<stateVariable sendEvents=\"${if (events) "yes" else "no"}\"><name>$name</name><dataType>$type</dataType>")
                if (allowed.isNotEmpty()) {
                    append("<allowedValueList>")
                    allowed.forEach { append("<allowedValue>$it</allowedValue>") }
                    append("</allowedValueList>")
                }
                append("</stateVariable>")
            }

        private val INSTANCE = inArg("InstanceID", "A_ARG_TYPE_InstanceID")

        private val AVT_SCPD = scpd(
            action("SetAVTransportURI", INSTANCE, inArg("CurrentURI", "AVTransportURI"), inArg("CurrentURIMetaData", "AVTransportURIMetaData")) +
                action("SetNextAVTransportURI", INSTANCE, inArg("NextURI", "NextAVTransportURI"), inArg("NextURIMetaData", "NextAVTransportURIMetaData")) +
                action("Play", INSTANCE, inArg("Speed", "TransportPlaySpeed")) +
                action("Pause", INSTANCE) +
                action("Stop", INSTANCE) +
                action("Seek", INSTANCE, inArg("Unit", "A_ARG_TYPE_SeekMode"), inArg("Target", "A_ARG_TYPE_SeekTarget")) +
                action(
                    "GetTransportInfo", INSTANCE,
                    outArg("CurrentTransportState", "TransportState"),
                    outArg("CurrentTransportStatus", "TransportStatus"),
                    outArg("CurrentSpeed", "TransportPlaySpeed"),
                ) +
                action(
                    "GetPositionInfo", INSTANCE,
                    outArg("Track", "CurrentTrack"),
                    outArg("TrackDuration", "CurrentTrackDuration"),
                    outArg("TrackMetaData", "CurrentTrackMetaData"),
                    outArg("TrackURI", "CurrentTrackURI"),
                    outArg("RelTime", "RelativeTimePosition"),
                    outArg("AbsTime", "AbsoluteTimePosition"),
                    outArg("RelCount", "RelativeCounterPosition"),
                    outArg("AbsCount", "AbsoluteCounterPosition"),
                ) +
                action(
                    "GetMediaInfo", INSTANCE,
                    outArg("NrTracks", "NumberOfTracks"),
                    outArg("MediaDuration", "CurrentMediaDuration"),
                    outArg("CurrentURI", "AVTransportURI"),
                    outArg("CurrentURIMetaData", "AVTransportURIMetaData"),
                    outArg("NextURI", "NextAVTransportURI"),
                    outArg("NextURIMetaData", "NextAVTransportURIMetaData"),
                    outArg("PlayMedium", "PlaybackStorageMedium"),
                    outArg("RecordMedium", "RecordStorageMedium"),
                    outArg("WriteStatus", "RecordMediumWriteStatus"),
                ) +
                action("GetTransportSettings", INSTANCE, outArg("PlayMode", "CurrentPlayMode"), outArg("RecQualityMode", "CurrentRecordQualityMode")) +
                action(
                    "GetDeviceCapabilities", INSTANCE,
                    outArg("PlayMedia", "PossiblePlaybackStorageMedia"),
                    outArg("RecMedia", "PossibleRecordStorageMedia"),
                    outArg("RecQualityModes", "PossibleRecordQualityModes"),
                ) +
                action("GetCurrentTransportActions", INSTANCE, outArg("Actions", "CurrentTransportActions")),
            variable("A_ARG_TYPE_InstanceID", "ui4") +
                variable("AVTransportURI", "string") + variable("AVTransportURIMetaData", "string") +
                variable("NextAVTransportURI", "string") + variable("NextAVTransportURIMetaData", "string") +
                variable("TransportPlaySpeed", "string", allowed = listOf("1")) +
                variable("A_ARG_TYPE_SeekMode", "string", allowed = listOf("REL_TIME", "ABS_TIME", "TRACK_NR")) +
                variable("A_ARG_TYPE_SeekTarget", "string") +
                variable("TransportState", "string", allowed = listOf("STOPPED", "PLAYING", "PAUSED_PLAYBACK", "TRANSITIONING", "NO_MEDIA_PRESENT")) +
                variable("TransportStatus", "string", allowed = listOf("OK", "ERROR_OCCURRED")) +
                variable("CurrentTrack", "ui4") + variable("CurrentTrackDuration", "string") +
                variable("CurrentTrackMetaData", "string") + variable("CurrentTrackURI", "string") +
                variable("RelativeTimePosition", "string") + variable("AbsoluteTimePosition", "string") +
                variable("RelativeCounterPosition", "i4") + variable("AbsoluteCounterPosition", "i4") +
                variable("NumberOfTracks", "ui4") + variable("CurrentMediaDuration", "string") +
                variable("PlaybackStorageMedium", "string") + variable("RecordStorageMedium", "string") +
                variable("RecordMediumWriteStatus", "string") + variable("CurrentPlayMode", "string", allowed = listOf("NORMAL")) +
                variable("CurrentRecordQualityMode", "string") + variable("PossiblePlaybackStorageMedia", "string") +
                variable("PossibleRecordStorageMedia", "string") + variable("PossibleRecordQualityModes", "string") +
                variable("CurrentTransportActions", "string") + variable("LastChange", "string", events = true),
        )

        private val RC_SCPD = scpd(
            action("GetVolume", INSTANCE, inArg("Channel", "A_ARG_TYPE_Channel"), outArg("CurrentVolume", "Volume")) +
                action("SetVolume", INSTANCE, inArg("Channel", "A_ARG_TYPE_Channel"), inArg("DesiredVolume", "Volume")) +
                action("GetMute", INSTANCE, inArg("Channel", "A_ARG_TYPE_Channel"), outArg("CurrentMute", "Mute")) +
                action("SetMute", INSTANCE, inArg("Channel", "A_ARG_TYPE_Channel"), inArg("DesiredMute", "Mute")) +
                action("ListPresets", INSTANCE, outArg("CurrentPresetNameList", "PresetNameList")) +
                action("SelectPreset", INSTANCE, inArg("PresetName", "A_ARG_TYPE_PresetName")),
            variable("A_ARG_TYPE_InstanceID", "ui4") +
                variable("A_ARG_TYPE_Channel", "string", allowed = listOf("Master")) +
                variable("Volume", "ui2") + variable("Mute", "boolean") +
                variable("PresetNameList", "string") +
                variable("A_ARG_TYPE_PresetName", "string", allowed = listOf("FactoryDefaults")) +
                variable("LastChange", "string", events = true),
        )

        private val CM_SCPD = scpd(
            action("GetProtocolInfo", outArg("Source", "SourceProtocolInfo"), outArg("Sink", "SinkProtocolInfo")) +
                action("GetCurrentConnectionIDs", outArg("ConnectionIDs", "CurrentConnectionIDs")) +
                action(
                    "GetCurrentConnectionInfo",
                    inArg("ConnectionID", "A_ARG_TYPE_ConnectionID"),
                    outArg("RcsID", "A_ARG_TYPE_RcsID"),
                    outArg("AVTransportID", "A_ARG_TYPE_AVTransportID"),
                    outArg("ProtocolInfo", "A_ARG_TYPE_ProtocolInfo"),
                    outArg("PeerConnectionManager", "A_ARG_TYPE_ConnectionManager"),
                    outArg("PeerConnectionID", "A_ARG_TYPE_ConnectionID"),
                    outArg("Direction", "A_ARG_TYPE_Direction"),
                    outArg("Status", "A_ARG_TYPE_ConnectionStatus"),
                ),
            variable("SourceProtocolInfo", "string", events = true) +
                variable("SinkProtocolInfo", "string", events = true) +
                variable("CurrentConnectionIDs", "string", events = true) +
                variable("A_ARG_TYPE_ConnectionID", "i4") + variable("A_ARG_TYPE_RcsID", "i4") +
                variable("A_ARG_TYPE_AVTransportID", "i4") + variable("A_ARG_TYPE_ProtocolInfo", "string") +
                variable("A_ARG_TYPE_ConnectionManager", "string") +
                variable("A_ARG_TYPE_Direction", "string", allowed = listOf("Input", "Output")) +
                variable("A_ARG_TYPE_ConnectionStatus", "string", allowed = listOf("OK", "ContentFormatMismatch", "InsufficientBandwidth", "UnreliableChannel", "Unknown")),
        )
    }
}
