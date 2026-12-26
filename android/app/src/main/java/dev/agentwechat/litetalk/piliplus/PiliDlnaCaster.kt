package dev.agentwechat.litetalk.piliplus

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI

internal data class DlnaRendererDevice(
    val location: String,
    val friendlyName: String,
    val controlUrl: String,
)

/**
 * Pure-Kotlin LAN DLNA/UPnP discovery (SSDP `239.255.255.250:1900`) and
 * `AVTransport:1` SOAP control (`SetAVTransportURI` / `Play` / `Stop`).
 * Uses raw TCP sockets for LAN HTTP/1.1 requests so the app keeps
 * `android:usesCleartextTraffic="false"` enabled globally.
 */
internal object PiliDlnaCaster {
    private const val SSDP_ADDR = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val AV_TRANSPORT_SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"

    suspend fun discoverDevices(timeoutMs: Int = 2500): List<DlnaRendererDevice> = withContext(Dispatchers.IO) {
        val locations = LinkedHashSet<String>()
        val searchPayload = buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: $SSDP_ADDR:$SSDP_PORT\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: 2\r\n")
            append("ST: $AV_TRANSPORT_SERVICE\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)

        val socket = DatagramSocket()
        try {
            socket.soTimeout = 500
            val dest = InetAddress.getByName(SSDP_ADDR)
            val sendPacket = DatagramPacket(searchPayload, searchPayload.size, dest, SSDP_PORT)
            socket.send(sendPacket)

            val deadline = System.currentTimeMillis() + timeoutMs
            val recvBuf = ByteArray(4096)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val pkt = DatagramPacket(recvBuf, recvBuf.size)
                    socket.receive(pkt)
                    val resp = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    val locLine = resp.lineSequence().firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
                    val loc = locLine?.substringAfter(':')?.trim().orEmpty()
                    if (loc.startsWith("http://", ignoreCase = true) || loc.startsWith("https://", ignoreCase = true)) {
                        locations.add(loc)
                    }
                } catch (_: SocketTimeoutException) {
                    // Continue until deadline
                }
            }
        } catch (_: Throwable) {
            // Network/multicast unavailable
        } finally {
            runCatching { socket.close() }
        }

        locations.mapNotNull { loc -> runCatching { fetchDeviceDescription(loc) }.getOrNull() }
    }

    suspend fun castMedia(device: DlnaRendererDevice, mediaUrl: String, title: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val safeUrl = xmlEscape(mediaUrl)
                val safeTitle = xmlEscape(title.ifBlank { "PiliPlus Video" })
                val metadata = xmlEscape(
                    """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="0" parentID="-1" restricted="1"><dc:title>$safeTitle</dc:title><upnp:class>object.item.videoItem</upnp:class><res protocolInfo="http-get:*:video/mp4:*">$safeUrl</res></item></DIDL-Lite>""",
                )
                val setUriBody = """
                    |<?xml version="1.0" encoding="utf-8"?>
                    |<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
                    |<s:Body>
                    |<u:SetAVTransportURI xmlns:u="$AV_TRANSPORT_SERVICE">
                    |<InstanceID>0</InstanceID>
                    |<CurrentURI>$safeUrl</CurrentURI>
                    |<CurrentURIMetaData>$metadata</CurrentURIMetaData>
                    |</u:SetAVTransportURI>
                    |</s:Body>
                    |</s:Envelope>
                """.trimMargin()
                sendSoapAction(device.controlUrl, "SetAVTransportURI", setUriBody)

                val playBody = """
                    |<?xml version="1.0" encoding="utf-8"?>
                    |<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
                    |<s:Body>
                    |<u:Play xmlns:u="$AV_TRANSPORT_SERVICE">
                    |<InstanceID>0</InstanceID>
                    |<Speed>1</Speed>
                    |</u:Play>
                    |</s:Body>
                    |</s:Envelope>
                """.trimMargin()
                sendSoapAction(device.controlUrl, "Play", playBody)
            }
        }

    suspend fun stopPlayback(device: DlnaRendererDevice): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val stopBody = """
                |<?xml version="1.0" encoding="utf-8"?>
                |<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
                |<s:Body>
                |<u:Stop xmlns:u="$AV_TRANSPORT_SERVICE">
                |<InstanceID>0</InstanceID>
                |</u:Stop>
                |</s:Body>
                |</s:Envelope>
            """.trimMargin()
            sendSoapAction(device.controlUrl, "Stop", stopBody)
        }
    }

    private fun fetchDeviceDescription(location: String): DlnaRendererDevice? {
        val uri = URI(location)
        val xml = rawHttpExchange(
            uri = uri,
            method = "GET",
            headers = emptyMap(),
            body = ByteArray(0),
        )
        val name = extractTag(xml, "friendlyName").ifBlank { uri.host ?: "DLNA 投屏设备" }
        val serviceBlock = Regex("<service>.*?</service>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .findAll(xml)
            .map { it.value }
            .firstOrNull { it.contains("AVTransport", ignoreCase = true) }
            ?: return null
        val rawControl = extractTag(serviceBlock, "controlURL").trim()
        if (rawControl.isBlank()) return null
        val resolvedControl = uri.resolve(rawControl).toString()
        return DlnaRendererDevice(
            location = location,
            friendlyName = name,
            controlUrl = resolvedControl,
        )
    }

    private fun sendSoapAction(controlUrl: String, action: String, soapXml: String) {
        val uri = URI(controlUrl)
        val payload = soapXml.toByteArray(Charsets.UTF_8)
        rawHttpExchange(
            uri = uri,
            method = "POST",
            headers = mapOf(
                "Content-Type" to "text/xml; charset=\"utf-8\"",
                "SOAPACTION" to "\"$AV_TRANSPORT_SERVICE#$action\"",
            ),
            body = payload,
        )
    }

    private fun rawHttpExchange(
        uri: URI,
        method: String,
        headers: Map<String, String>,
        body: ByteArray,
    ): String {
        val host = uri.host ?: throw IOException("无效的 DLNA 设备地址")
        val port = if (uri.port > 0) uri.port else 80
        val path = buildString {
            append(uri.rawPath?.takeIf { it.isNotBlank() } ?: "/")
            if (!uri.rawQuery.isNullOrBlank()) {
                append('?')
                append(uri.rawQuery)
            }
        }
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(host, port), 3500)
            socket.soTimeout = 4500
            val reqHead = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: $host:$port\r\n")
                append("Connection: close\r\n")
                if (body.isNotEmpty()) {
                    append("Content-Length: ${body.size}\r\n")
                }
                headers.forEach { (k, v) -> append("$k: $v\r\n") }
                append("\r\n")
            }
            val out = socket.getOutputStream()
            out.write(reqHead.toByteArray(Charsets.US_ASCII))
            if (body.isNotEmpty()) out.write(body)
            out.flush()

            val respOut = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            val inp = socket.getInputStream()
            while (respOut.size() < 256 * 1024) {
                val n = inp.read(buf)
                if (n <= 0) break
                respOut.write(buf, 0, n)
            }
            val full = respOut.toString("UTF-8")
            val statusLine = full.substringBefore("\r\n")
            if (!statusLine.contains(" 200 ") && !statusLine.contains(" 202 ")) {
                throw IOException("DLNA 设备返回错误: $statusLine")
            }
            return full.substringAfter("\r\n\r\n", "")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun extractTag(xml: String, tag: String): String {
        val match = Regex("<$tag[^>]*>(.*?)</$tag>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .find(xml)
        return match?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    private fun xmlEscape(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
