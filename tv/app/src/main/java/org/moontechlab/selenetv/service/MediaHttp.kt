package org.moontechlab.selenetv.service

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 供 ExoPlayer 使用的 HTTP DataSource 工厂。
 * 与 ImageLoader / SearchService 一致，信任所有证书并跳过 hostname 校验，
 * 以适配用户自签名 / 自托管的视频源。
 */
object MediaHttp {

    private const val DEFAULT_LIVE_UA = "AptvPlayer/1.4.10"

    private val client: OkHttpClient by lazy { createUnsafeOkHttpClient(useDoh = true) }
    private val clientNoDoh: OkHttpClient by lazy { createUnsafeOkHttpClient(useDoh = false) }

    /** 供测速、API、代理等常规 HTTP 请求复用的客户端（挂载 DohDns、信任所有证书）。 */
    val httpClient: OkHttpClient get() = client

    /** 专供短剧等直连/字节系服务使用的客户端（信任所有证书，但不走 DoH，直接走系统 DNS）。 */
    val httpClientNoDoh: OkHttpClient get() = clientNoDoh

    /** ExoPlayer DefaultMediaSourceFactory 使用的 DataSource 工厂。 */
    val dataSourceFactory: DataSource.Factory by lazy {
        OkHttpDataSource.Factory(client)
    }

    /** 直播 UA 回退：源未配置 UA 时用 AptvPlayer 默认（与 LiveService 一致）。 */
    fun resolveLiveUa(userAgent: String): String = userAgent.ifBlank { DEFAULT_LIVE_UA }

    /** 带指定 UA 的 DataSource 工厂（直播源常需 UA，如 AptvPlayer）。 */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun dataSourceFactory(userAgent: String): DataSource.Factory =
        OkHttpDataSource.Factory(client).setUserAgent(resolveLiveUa(userAgent))

    /** 清理全局媒体网络连接池 (在系统睡眠唤醒时调用) */
    fun evictConnections() {
        try {
            client.connectionPool.evictAll()
        } catch (_: Throwable) {}
    }

    /** 通用文本 GET 请求（挂载 DohDns，复用共享连接池）。 */
    fun httpGetText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 10_000,
    ): Pair<Int, String> {
        val c = client.newBuilder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val reqBuilder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        c.newCall(reqBuilder.build()).execute().use { resp ->
            val bodyText = resp.body?.string().orEmpty()
            return resp.code to bodyText
        }
    }

    /** 带字节上限的 GET 请求（挂载 DohDns，防大文件 OOM，支持控制重定向）。 */
    fun httpGetBytesCapped(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 10_000,
        maxBytes: Int,
        followRedirects: Boolean = true,
        onExceedLimit: (Int) -> Throwable = { cap -> IllegalStateException("响应超过 ${cap / 1024} KB 上限") },
    ): Pair<Int, ByteArray> {
        val c = client.newBuilder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .build()
        val reqBuilder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        c.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) return resp.code to ByteArray(0)
            val stream = resp.body?.byteStream() ?: return resp.code to ByteArray(0)
            stream.use { input ->
                val bos = ByteArrayOutputStream()
                val tmp = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(tmp)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw onExceedLimit(maxBytes)
                    bos.write(tmp, 0, n)
                }
                return resp.code to bos.toByteArray()
            }
        }
    }

    private fun createUnsafeOkHttpClient(useDoh: Boolean): OkHttpClient {
        return try {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            })
            val ssl = SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
            OkHttpClient.Builder()
                .apply { if (useDoh) dns(DohDns) }
                .sslSocketFactory(ssl.socketFactory, trustAll[0] as X509TrustManager)
                .hostnameVerifier { _, _ -> true }
                .retryOnConnectionFailure(true)
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                .build()
        } catch (e: Exception) {
            OkHttpClient.Builder()
                .apply { if (useDoh) dns(DohDns) }
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
