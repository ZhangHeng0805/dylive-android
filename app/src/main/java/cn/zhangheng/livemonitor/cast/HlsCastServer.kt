package cn.zhangheng.livemonitor.cast

import cn.zhangheng.livemonitor.core.Http
import cn.zhangheng.livemonitor.core.quietly
import android.util.Log
import cn.zhangheng.livemonitor.resolve.DouyinResolver
import okhttp3.Request
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * 本机 HLS 中转，专给电视用的 m3u8。
 *
 * 为什么非要中转（实测小米电视 EA32 / hyperDLNA）：
 * 1. 抖音的 m3u8 是「3 个分片的滑动窗口 + 没有 ENDLIST」，电视拿到这种播放列表会拉一个分片就
 *    STOPPED；直连最低档也一样，跟分辨率无关。
 * 2. 把播放列表改写成 `#EXT-X-PLAYLIST-TYPE:EVENT` + `MEDIA-SEQUENCE` 逐片递增 + 只增不减，
 *    同一台电视就能一直播下去（实测 SD2 档连续拉了 7 个分片、状态保持 PLAYING）。
 * 顺带把上游的分片也代理一遍，电视只要访问手机这一个地址。
 */
object HlsCastServer {

    /** 播放列表里保留的分片数：窗口太长电视会把整段当"文件"播完就停（实测小米 EA32 约 60s 后 STOPPED） */
    private const val MAX_SEGMENTS = 8

    private val pool = Executors.newCachedThreadPool()
    private val lock = Any()

    /** 本地分片名 → #EXTINF 行（保持顺序，LinkedHashMap 天然按插入序） */
    private val segments = LinkedHashMap<String, String>()

    /** 本地分片名 → 真实地址：有的接口给相对名，有的直接给带域名和签名的完整 URL */
    private val segUrls = HashMap<String, String>()
    private var targetDuration = 6
    private var dropped = 0
    private var upstream = ""
    private var server: ServerSocket? = null
    private var port = 0
    private var ticking = false
    private var loggedSegs = -1

    /** 电视最后一次来拿分片的时间：判断"还在播"比读它的 TransportState 可靠（小米那台一直报 STOPPED） */
    @Volatile
    private var lastSegAt = 0L

    fun lastSegmentAt(): Long = lastSegAt

    private var requestCount = 0

    /** 起中转（端口随机），返回给电视的播放地址；拿不到局域网地址或端口被占就返回 null */
    fun start(m3u8: String): String? {
        stop()
        synchronized(lock) {
            upstream = m3u8
            segments.clear()
            segUrls.clear()
            dropped = 0
            targetDuration = 6
            loggedSegs = -1
            lastSegAt = 0L
            requestCount = 0
        }
        val ip = lanIp() ?: return null
        val s = runCatching { ServerSocket(0) }.getOrNull() ?: return null
        server = s
        port = s.localPort
        // 先把首片列表拿到手，免得电视来的时候列表还是空的
        refresh()
        Thread({ acceptLoop(s) }, "livemonitor-hls-cast").apply { isDaemon = true }.start()
        // 后台每 2 秒刷一次上游：不能等电视来请求才去拉，那样它每拉列表都要等上游好几秒
        ticking = true
        Thread({
            while (ticking) {
                quietly { Thread.sleep(2000) }
                if (!ticking) break
                refresh()
            }
        }, "livemonitor-hls-tick").apply { isDaemon = true }.start()
        return "http://$ip:$port/live.m3u8"
    }

    fun stop() {
        val s = server
        server = null
        port = 0
        ticking = false
        quietly { s?.close() }
    }

    // ---------------------------------------------------------------- 内部

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val client = runCatching { s.accept() }.getOrNull() ?: break
            pool.execute { serve(client) }
        }
    }

    private fun serve(client: Socket) {
        try {
            client.use { c ->
                c.soTimeout = 8000
                val input = c.getInputStream().bufferedReader()
                val requestLine = input.readLine() ?: return
                // 把请求头读干净，否则有些实现会因为半包卡住
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val path = requestLine.split(' ').getOrNull(1)?.substringBefore('?').orEmpty()
                // 每片一条会把运行日志刷爆，只报头几条和之后每 20 条一次的总览
                val n = synchronized(this) { ++requestCount }
                if (n <= 2 || n % 20 == 0) {
                    Log.i("LiveMonitor", "投屏中转：第 $n 次请求，${c.inetAddress?.hostAddress} $requestLine")
                }
                when {
                    path.endsWith("/live.m3u8") || path == "/live.m3u8" -> {
                        respond(c, "application/vnd.apple.mpegurl", playlist().toByteArray())
                    }
                    path.endsWith(".ts") -> {
                        val name = path.trimStart('/')
                        lastSegAt = System.currentTimeMillis()
                        val data = fetchSegment(name)
                        if (data == null) respondEmpty(c, 502) else respond(c, "video/MP2T", data)
                    }
                    else -> respondEmpty(c, 404)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun respond(c: Socket, type: String, body: ByteArray) {
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Connection: close\r\n\r\n"
        val out = c.getOutputStream()
        out.write(head.toByteArray())
        out.write(body)
        out.flush()
    }

    private fun respondEmpty(c: Socket, code: Int) {
        val head = "HTTP/1.1 $code Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        val out = c.getOutputStream()
        out.write(head.toByteArray())
        out.flush()
    }

    /** 拉一次上游播放列表，把新分片追加进累积列表 */
    private fun refresh() {
        val url = upstream
        if (url.isEmpty()) return
        val text = runCatching {
            val req = Request.Builder().url(url).header("User-Agent", DouyinResolver.UA).get().build()
            Http.client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        }.getOrNull()
        if (text == null) {
            Log.i("LiveMonitor", "投屏中转：上游播放列表没拉到（稍后重试）")
            return
        }
        val before: Int
        val base = url.substringBeforeLast('/', "")
        synchronized(lock) {
            before = segments.size
            var inf = "#EXTINF:4.000,"
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                when {
                    line.startsWith("#EXT-X-TARGETDURATION:") ->
                        targetDuration = line.substringAfter(':').toIntOrNull() ?: targetDuration
                    line.startsWith("#EXTINF") -> inf = line
                    line.isNotEmpty() && !line.startsWith("#") -> {
                        // 分片行有的接口是相对名，有的是带域名 + 签名的完整 URL：
                        // 完整 URL 不能直接塞进播放列表（电视会拼成 /http://…），换成稳定的短本地名
                        val local = if (line.startsWith("http")) "u${line.hashCode().toUInt().toString(16)}.ts" else line
                        if (!segments.containsKey(local)) {
                            segments[local] = inf
                            segUrls[local] = if (line.startsWith("http")) line else "$base/$line"
                        }
                    }
                }
            }
            while (segments.size > MAX_SEGMENTS) {
                val first = segments.keys.first()
                segments.remove(first)
                segUrls.remove(first)
                dropped++
            }
            // 分片数变化才打日志，免得每 2 秒刷一条
            if (segments.size != loggedSegs && segments.size != before) {
                loggedSegs = segments.size
                Log.i("LiveMonitor", "投屏中转：播放列表分片 ${segments.size} 个（已丢 $dropped）")
            }
        }
    }

    private fun playlist(): String = synchronized(lock) {
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        sb.append("#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-TARGETDURATION:").append(targetDuration).append('\n')
        sb.append("#EXT-X-PLAYLIST-TYPE:EVENT\n")
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(dropped).append('\n')
        segments.forEach { (name, inf) ->
            sb.append(inf).append('\n')
            sb.append(name).append('\n')
        }
        sb.toString()
    }

    private fun fetchSegment(name: String): ByteArray? {
        if (name.isEmpty()) return null
        val url = synchronized(lock) { segUrls[name] }
            ?: upstream.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let { "$it/$name" }
            ?: return null
        return runCatching {
            val req = Request.Builder().url(url).header("User-Agent", DouyinResolver.UA).get().build()
            Http.client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.bytes() else null
            }
        }.getOrNull()
    }

    /** 手机在局域网里的 IPv4：DLNA 只认同一个 Wi-Fi 下的地址 */
    private fun lanIp(): String? {
        val candidates = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
        }.getOrNull().orEmpty()
        var fallback: String? = null
        for (nic in candidates) {
            if (!runCatching { nic.isUp }.getOrDefault(false)) continue
            val wifi = nic.name.startsWith("wlan")
            for (addr in nic.inetAddresses.toList()) {
                if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                val ip = addr.hostAddress ?: continue
                if (wifi) return ip
                if (fallback == null) fallback = ip
            }
        }
        return fallback
    }
}
