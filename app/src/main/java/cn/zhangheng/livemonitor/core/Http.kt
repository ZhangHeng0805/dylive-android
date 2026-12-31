package cn.zhangheng.livemonitor.core

import cn.zhangheng.livemonitor.App
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 把 cookie（主要是 ttwid / msToken）落盘，重启后复用，避免每次都重新握手。
 */
class PersistentCookieJar(private val file: File) : CookieJar {

    private val map = LinkedHashMap<String, Cookie>()

    init {
        load()
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        cookies.forEach { map[key(it)] = it }
        persist()
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> =
        map.values.filter { runCatching { it.matches(url) }.getOrDefault(false) }

    fun has(name: String): Boolean = map.values.any { it.name == name }

    fun dumpNames(): String = map.values.joinToString(",") { it.name }

    private fun key(c: Cookie) = "${c.domain}|${c.path}|${c.name}"

    private fun load() {
        if (!file.exists()) return
        quietly {
            val arr = JSONArray(file.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val b = Cookie.Builder()
                    .domain(o.getString("domain"))
                    .path(o.getString("path"))
                    .name(o.getString("name"))
                    .value(o.getString("value"))
                if (o.optLong("expiresAt", 0L) > 0L) b.expiresAt(o.optLong("expiresAt"))
                if (o.optBoolean("secure")) b.secure()
                if (o.optBoolean("httpOnly")) b.httpOnly()
                val c = b.build()
                map[key(c)] = c
            }
        }
    }

    private fun persist() {
        quietly {
            val arr = JSONArray()
            map.values.forEach { c ->
                arr.put(
                    JSONObject().apply {
                        put("domain", c.domain)
                        put("path", c.path)
                        put("name", c.name)
                        put("value", c.value)
                        put("expiresAt", c.expiresAt)
                        put("secure", c.secure)
                        put("httpOnly", c.httpOnly)
                    }
                )
            }
            file.parentFile?.mkdirs()
            file.writeText(arr.toString())
        }
    }
}

object Http {

    /** 普通请求（解析、轮询） */
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .cookieJar(PersistentCookieJar(File(App.ctx().filesDir, "cookies.json")))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** 拉流专用：读超时 30s，用来判断"断流"（正常 flv 秒级就有数据） */
    val mediaClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
