package org.moontechlab.lunatv

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import okhttp3.ConnectionSpec
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * v2.1.33: Image HTTP MethodChannel handler.
 *
 * 背景: dart:io 的 [io.HttpClient] 用 OpenSSL, 跟 CF edge zone
 *   (e.g., api.fn0.qzz.io) TLS 1.3 cipher 协商失败
 *   (SSLV3_ALERT_HANDSHAKE_FAILURE alert 40). dart:io 又**没有 public
 *   API 强制 TLS 版本** / 改 cipher 列表, **dart:io.SecureSocket.secure
 *   的 supportedProtocols 只给 ALPN (HTTP/2 vs HTTP/1.1), 不给 TLS
 *   版本** (这个参数 dart 3.4 后都限制成 List<String>), ProtocolVersion
 *   类在 Dart 3.4 都删了.
 *
 * 解法: 这个 channel 用 OkHttp (Android 系统库 Conscrypt/BoringSSL),
 *   可以强制 [ConnectionSpec.COMPATIBLE_TLS] (TLS 1.0+ 全开) 避开
 *   TLS 1.3 cipher 协商失败. cipher 列表跟所有 CF zone 都重叠.
 *
 *   优选 IP 也走这里: 之前 [_OptimizingHttpClient.getUrl] 改 URL.host
 *   为 IP + Host header 为原域名, **SNI 走的是 URL.host (IP) 不是
 *   原域名**, CF edge 用 SNI 路由 cert, 拿不到这个 SNI 的 cert
 *   → TLS 失败. 现在改用 OkHttp 的自定义 [okhttp3.Dns] 解析:
 *   overrideHost → overrideIp, **SNI 仍是原域名** → CF 路由到对的
 *   cert → TLS 成功.
 *
 * 影响范围: 只影响 [LunaImageHttp] 调的请求 (image 加载). 登录 / 测速
 *   / 视频 m3u8 探测 / video_proxy_server 都不走这里. 视频 m3u8 播放
 *   走原生 libmpv (C 库), 完全独立.
 */
class ImageHttpChannel(
    messenger: BinaryMessenger,
    context: Context,
) : MethodChannel.MethodCallHandler {

    companion object {
        const val CHANNEL = "org.moontechlab.lunatv/image_http"
        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private val SHORT_DRAMA_BYPASS_SUFFIXES = listOf(
            "hongguoduanju.com",
            "fanqienovel.com",
            "fanqieapi.com",
            "zjcdn.com",
            "douyinvod.com",
            "bytecdntp.com",
            "bytetos.com",
            "ibytedtos.com",
            "pstatp.com",
            "snssdk.com",
            "byteimg.com",
            "douyinpic.com",
            "douyinstatic.com",
        )
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dohCache = ConcurrentHashMap<String, Pair<List<InetAddress>, Long>>()

    private val bootstrapClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .writeTimeout(2500, TimeUnit.MILLISECONDS)
            .build()
    }

    private val mobileDohDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val prefs = appContext.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("flutter.doh_enabled", true)) {
                return Dns.SYSTEM.lookup(hostname)
            }
            val lower = hostname.lowercase()
            if (hostname == "localhost" ||
                hostname == "127.0.0.1" ||
                hostname.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) ||
                hostname.contains(":") ||
                SHORT_DRAMA_BYPASS_SUFFIXES.any { lower == it || lower.endsWith(".$it") }
            ) {
                return Dns.SYSTEM.lookup(hostname)
            }

            val providerId = prefs.getString("flutter.doh_provider", "ali") ?: "ali"
            val endpoint = when (providerId) {
                "dnspod" -> "https://doh.pub/resolve"
                "360" -> "https://doh.360.cn/resolve"
                "cloudflare" -> "https://cloudflare-dns.com/dns-query"
                "google" -> "https://dns.google/resolve"
                else -> "https://dns.alidns.com/resolve"
            }

            val cacheKey = "$providerId:$lower"
            val now = System.currentTimeMillis()
            dohCache[cacheKey]?.let { (addrs, exp) ->
                if (now < exp && addrs.isNotEmpty()) return addrs
            }

            val resolved = runCatching<List<InetAddress>> {
                val req = Request.Builder()
                    .url("$endpoint?name=$hostname&type=A")
                    .header("Accept", "application/dns-json")
                    .get()
                    .build()
                bootstrapClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList<InetAddress>()
                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) return@use emptyList<InetAddress>()
                    val answers = JSONObject(body).optJSONArray("Answer") ?: return@use emptyList<InetAddress>()
                    buildList<InetAddress> {
                        for (i in 0 until answers.length()) {
                            val item = answers.optJSONObject(i) ?: continue
                            if (item.optInt("type") == 1) {
                                val ip = item.optString("data").trim()
                                if (ip.isNotEmpty()) {
                                    runCatching { InetAddress.getByName(ip) }.getOrNull()?.let { add(it) }
                                }
                            }
                        }
                    }
                }
            }.getOrNull()

            if (!resolved.isNullOrEmpty()) {
                dohCache[cacheKey] = resolved to (now + CACHE_TTL_MS)
                return resolved
            }
            return Dns.SYSTEM.lookup(hostname)
        }
    }

    // OkHttp client:
    //   - maxRequestsPerHost = 24: 避免大量同源海报 (如 image.jinyingimage.com) 排队拥塞 (默认只有 5)
    //   - MODERN_TLS 优先: 现代 TLS 1.2/1.3 优先连接，避免 COMPATIBLE_TLS 导致的降级探测与握手往返延迟
    //   - COMPATIBLE_TLS fallback: TLS 1.0/1.1/1.2 全开, cipher 列表最宽, 避开 dart:io TLS 1.3 协商失败
    //   - followRedirects(true): TMDB image URL 经常有 redirect (image.tmdb.org/t/p/...)
    //   - 重试: 不在 OkHttp 层做, 让 Dart [LunaImageHttp] 决定是否 fallback
    private val client: OkHttpClient = OkHttpClient.Builder()
        .dns(mobileDohDns)
        .dispatcher(Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 24
        })
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .connectionSpecs(
            listOf(
                // 优先现代 TLS (1.2/1.3), 握手速度极快
                ConnectionSpec.MODERN_TLS,
                // Fallback: 强制兼容 TLS (1.0/1.1/1.2), 跟旧 server / CF zone 都兼容
                ConnectionSpec.COMPATIBLE_TLS,
            )
        )
        .build()

    init {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler(this)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "get" -> handleGet(call, result)
            "ping" -> {
                // 探活: 给 [image_url._probeWorkerHealth] 用
                result.success(mapOf("status" to "ok"))
            }
            else -> result.notImplemented()
        }
    }

    private fun handleGet(call: MethodCall, result: MethodChannel.Result) {
        val url = call.argument<String>("url")
        val headers = call.argument<Map<String, String>>("headers") ?: emptyMap()
        // 优选 IP: 可选. 如果 Dart 端把 url 已经改成 IP, 这俩是空.
        // 优先用 [overrideHost] + [overrideIp] (SNI 友好).
        val overrideHost = call.argument<String>("overrideHost")
        val overrideIp = call.argument<String>("overrideIp")

        if (url == null) {
            result.error("INVALID_ARG", "url is required", null)
            return
        }

        // 协议规范化 (兼容以 // 开头的无协议 CDN 链接)
        val normalizedUrl = if (url.trim().startsWith("//")) "https:${url.trim()}" else url.trim()

        // 解析 URL (容错优先，避免特殊字符导致图片加载被直接拦截)
        val parsed = parseUrl(normalizedUrl)
        if (parsed == null) {
            result.error("INVALID_URL", "cannot parse url: $normalizedUrl", null)
            return
        }
        val requestHost = parsed.host

        // 优选 IP 解析:
        //   - 如果 Dart 给了 overrideHost + overrideIp, 给这个 hostname
        //     强制解析到 overrideIp (OkHttp 自定义 Dns)
        //   - 否则走系统 DNS
        val customDns = if (overrideHost != null && overrideIp != null && overrideHost == requestHost) {
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (hostname.equals(overrideHost, ignoreCase = true)) {
                        return try {
                            listOf(InetAddress.getByName(overrideIp))
                        } catch (e: UnknownHostException) {
                            mobileDohDns.lookup(hostname)
                        }
                    }
                    return mobileDohDns.lookup(hostname)
                }
            }
        } else null

        val requestClient = if (customDns != null) {
            client.newBuilder().dns(customDns).build()
        } else client

        val request = try {
            val requestBuilder = Request.Builder()
                .url(normalizedUrl)
            // 加自定义 header (跳过 Host, OkHttp 不让 set)
            for ((k, v) in headers) {
                if (k.equals("Host", ignoreCase = true)) continue
                requestBuilder.addHeader(k, v)
            }
            requestBuilder.build()
        } catch (e: Exception) {
            result.error("INVALID_URL", e.message ?: "url build failed", null)
            return
        }

        // 异步跑 (OkHttp 自己有线程池, 不需要 new Thread)
        requestClient.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: IOException) {
                mainHandler.post {
                    result.error("HTTP_ERROR", e.message ?: "unknown", null)
                }
            }

            override fun onResponse(call: okhttp3.Call, response: Response) {
                try {
                    val statusCode = response.code
                    val bytes = response.body?.bytes()
                    mainHandler.post {
                        result.success(
                            mapOf(
                                "statusCode" to statusCode,
                                "body" to bytes
                            )
                        )
                    }
                } catch (e: Exception) {
                    mainHandler.post {
                        result.error("HTTP_ERROR", e.message ?: "unknown", null)
                    }
                } finally {
                    response.close()
                }
            }
        })
    }

    private data class ParsedUrl(
        val scheme: String,
        val host: String,
        val port: Int,
        val pathAndQuery: String
    )

    /**
     * 解析 url 成 (scheme, host, port, path?query). 优先使用 OkHttp 的 HttpUrl，
     * 完美兼容带 ~、:、% 及参数签名的各类 CDN 海报地址.
     */
    private fun parseUrl(url: String): ParsedUrl? {
        val httpUrl = url.toHttpUrlOrNull()
        if (httpUrl != null) {
            val scheme = httpUrl.scheme
            val host = httpUrl.host
            val port = httpUrl.port
            val pathAndQuery = httpUrl.encodedPath + if (httpUrl.encodedQuery != null) "?" + httpUrl.encodedQuery else ""
            return ParsedUrl(scheme, host, port, pathAndQuery)
        }
        return try {
            val uri = java.net.URI(url)
            val scheme = uri.scheme ?: return null
            val host = uri.host ?: return null
            val port = if (uri.port != -1) uri.port else if (scheme == "https") 443 else 80
            val pathAndQuery = buildString {
                append(uri.rawPath ?: "/")
                uri.rawQuery?.let { append("?"); append(it) }
            }
            ParsedUrl(scheme, host, port, pathAndQuery)
        } catch (e: Exception) {
            null
        }
    }
}
