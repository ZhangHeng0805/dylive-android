package cn.zhangheng.livemonitor.cast

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import cn.zhangheng.livemonitor.core.Http
import cn.zhangheng.livemonitor.core.quietly
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

/**
 * 局域网里的一个可投屏设备（DLNA/UPnP 的 MediaRenderer）。
 *
 * 国产电视/投影/盒子（小米、华为、海信、创维、当贝这些）基本都自带 DLNA 渲染器，
 * 走标准 AVTransport 服务就能推流；不依赖 Google Cast，所以不受「国内电视没有 Cast」的限制。
 */
data class Renderer(
    val name: String,
    val model: String,
    val location: String,
    val controlUrl: String
) {
    /** 名称 + 型号，界面上用来区分同一家的电视和盒子 */
    val label: String get() = if (model.isBlank() || model.equals(name, true)) name else "$name（$model）"
}

/**
 * 极简 DLNA 投屏：SSDP 找设备 → 读设备描述拿 AVTransport 控制地址 → SOAP 推流。
 *
 * 为什么能推抖音的直播流：实测抖音的 hls 播放列表和 ts 分片在**不带 UA/Referer/cookie**
 * 的情况下也能直接 200（电视自己去拉就行），而 flv 绝大多数电视不认，所以只推 hls 档位。
 */
object DlnaCaster {

    private const val SSDP_ADDR = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val ST_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
    private const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"

    /** 扫描局域网里的渲染器：发几次 M-SEARCH，收单播响应，再把描述 XML 读出来 */
    suspend fun discover(ctx: Context, timeoutMs: Long = 3000L): List<Renderer> =
        withContext(Dispatchers.IO) {
            val found = LinkedHashMap<String, Renderer>()
            // 很多机型默认过滤组播包，不持锁连响应都收不到
            val lock = runCatching {
                (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                    .createMulticastLock("livemonitor-dlna")
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }.getOrNull()
            try {
                DatagramSocket().use { sock ->
                    sock.reuseAddress = true
                    sock.broadcast = true
                    sock.soTimeout = 400
                    val msg = buildString {
                        append("M-SEARCH * HTTP/1.1\r\n")
                        append("HOST: ").append(SSDP_ADDR).append(':').append(SSDP_PORT).append("\r\n")
                        append("MAN: \"ssdp:discover\"\r\n")
                        append("MX: 2\r\n")
                        append("ST: ").append(ST_RENDERER).append("\r\n")
                        append("\r\n")
                    }.toByteArray()
                    val target = InetAddress.getByName(SSDP_ADDR)
                    // 发两遍：UDP 丢包很常见，尤其是刚连上 Wi-Fi 的头几秒
                    repeat(2) {
                        quietly { sock.send(DatagramPacket(msg, msg.size, target, SSDP_PORT)) }
                    }
                    val deadline = System.currentTimeMillis() + timeoutMs
                    val buf = ByteArray(4096)
                    while (System.currentTimeMillis() < deadline) {
                        val packet = DatagramPacket(buf, buf.size)
                        try {
                            sock.receive(packet)
                        } catch (_: SocketTimeoutException) {
                            continue
                        }
                        val text = String(packet.data, 0, packet.length)
                        val location = header(text, "LOCATION") ?: continue
                        if (found.containsKey(location)) continue
                        val r = describe(location) ?: continue
                        found[location] = r
                    }
                }
            } finally {
                quietly { lock?.release() }
            }
            found.values.sortedBy { it.name }
        }

    /**
     * 把 hls 地址推给电视并开始播放。
     *
     * 顺序很关键：**先发空 metadata**。实测小米电视（EA32 / hyperDLNA）只认这种：
     * 带 DIDL-Lite 的请求它照样回 200，但会把 URI 直接丢掉（GetMediaInfo 里 CurrentURI 为空、
     * NrTracks=0，随后 STOPPED）。所以不能只看返回码，必须回读一次 CurrentURI 确认真的记住了，
     * 不认再换带 DIDL 的形式试一次（少数设备反过来只认 DIDL）。
     */
    suspend fun cast(r: Renderer, url: String, title: String): Boolean {
        for (meta in listOf("", didl(url, title))) {
            soap(
                r, "SetAVTransportURI",
                "<InstanceID>0</InstanceID><CurrentURI>${esc(url)}</CurrentURI>" +
                    "<CurrentURIMetaData>${esc(meta)}</CurrentURIMetaData>"
            )
            if (currentUri(r) == url) {
                soap(r, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")
                return true
            }
        }
        return false
    }

    /** 设备当前记住的 URI；拿不到（或设备不实现）就是 null */
    suspend fun currentUri(r: Renderer): String? {
        val xml = call(r, "GetMediaInfo", "<InstanceID>0</InstanceID>") ?: return null
        return Regex("<CurrentURI>([^<]*)</CurrentURI>").find(xml)?.groupValues?.get(1)?.let { unesc(it) }
    }

    /** 设备播放状态：PLAYING / STOPPED / TRANSITIONING…；用来判断推过去后电视是不是真在播 */
    suspend fun transportState(r: Renderer): String? {
        val xml = call(r, "GetTransportInfo", "<InstanceID>0</InstanceID>") ?: return null
        // 各家字段名不一样：标准是 CurrentTransportState，个别实现是 TransportState
        return Regex("<CurrentTransportState>([^<]*)</CurrentTransportState>").find(xml)?.groupValues?.get(1)
            ?: Regex("<TransportState>([^<]*)</TransportState>").find(xml)?.groupValues?.get(1)
    }

    suspend fun play(r: Renderer): Boolean =
        soap(r, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")

    suspend fun pause(r: Renderer): Boolean =
        soap(r, "Pause", "<InstanceID>0</InstanceID>")

    suspend fun stop(r: Renderer): Boolean =
        soap(r, "Stop", "<InstanceID>0</InstanceID>")

    /**
     * 退出播放页时用：不等结果、也不受页面协程作用域取消影响
     * （作用域一取消，电视那边就会一直播着，用户只能拿遥控器关）。
     */
    fun stopAway(r: Renderer) {
        Thread {
            val stopped = runBlocking { runCatching { stop(r) }.getOrDefault(false) }
            Log.i("LiveMonitor", "退出播放页停止投屏 ${r.name}：${if (stopped) "ok" else "fail"}")
        }.apply { isDaemon = true }.start()
    }

    // ---------------------------------------------------------------- 内部

    private fun header(text: String, name: String): String? =
        text.lineSequence()
            .firstOrNull { it.startsWith("$name:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    /** 读设备描述 XML，拿 friendlyName/modelName 和 AVTransport 的 controlURL */
    private fun describe(location: String): Renderer? = runCatching {
        val req = Request.Builder().url(location).get().build()
        Http.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val xml = resp.body?.string().orEmpty()
            val doc = DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(InputSource(StringReader(xml)))
            val name = doc.getElementsByTagName("friendlyName").item(0)?.textContent?.trim().orEmpty()
            val model = doc.getElementsByTagName("modelName").item(0)?.textContent?.trim().orEmpty()
            val services = doc.getElementsByTagName("service")
            var control = ""
            for (i in 0 until services.length) {
                val svc = services.item(i) as? Element ?: continue
                val type = childText(svc, "serviceType")
                if (!type.contains("AVTransport:")) continue
                control = childText(svc, "controlURL")
                if (control.isNotBlank()) break
            }
            // controlURL 常是相对路径，按描述文档的地址补成绝对地址
            val abs = if (control.isBlank()) "" else runCatching {
                URI(location).resolve(control).toString()
            }.getOrDefault("")
            if (abs.isBlank()) return null
            Renderer(
                name = name.ifBlank { "DLNA 设备" },
                model = model,
                location = location,
                controlUrl = abs
            )
        }
    }.getOrNull()

    private fun childText(parent: Element, tag: String): String =
        parent.getElementsByTagName(tag).item(0)?.textContent?.trim().orEmpty()

    private suspend fun soap(r: Renderer, action: String, body: String): Boolean =
        call(r, action, body) != null

    /** 发一条 SOAP 动作，成功返回响应 XML，失败返回 null */
    private suspend fun call(r: Renderer, action: String, body: String): String? =
        withContext(Dispatchers.IO) {
            val env = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body><u:$action xmlns:u=\"$AVT\">$body</u:$action></s:Body></s:Envelope>"
            val req = Request.Builder()
                .url(r.controlUrl)
                .header("SOAPACTION", "\"$AVT#$action\"")
                .header("Content-Type", "text/xml; charset=\"utf-8\"")
                .post(env.toRequestBody("text/xml; charset=\"utf-8\"".toMediaType()))
                .build()
            runCatching {
                Http.client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else null
                }
            }.getOrNull()
        }

    /** DIDL-Lite 元数据：hls 用 application/vnd.apple.mpegurl，小米/华为这些都认 */
    private fun didl(url: String, title: String): String =
        "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\"" +
            " xmlns:dc=\"http://purl.org/dc/elements/1.1/\"" +
            " xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
            "<dc:title>${esc(title)}</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"http-get:*:application/vnd.apple.mpegurl:*\">${esc(url)}</res>" +
            "</item></DIDL-Lite>"

    private fun esc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun unesc(s: String): String = s
        .replace("&apos;", "'")
        .replace("&quot;", "\"")
        .replace("&gt;", ">")
        .replace("&lt;", "<")
        .replace("&amp;", "&")
}
