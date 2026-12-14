package org.moontechlab.lunatv

import android.content.Context
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 手机端 Android 原生通道 DoH 解析器（供 [ImageHttpChannel] 使用）。
 * 直接读取 Flutter SharedPreferences 持久化配置（`flutter.doh_enabled` / `flutter.doh_provider`），
 * 具备 5 分钟缓存、1.5s 快速超时与 60 秒失败熔断能力，与 Dart 侧和 TV 端对齐。
 */
class MobileDohDns(context: Context?) : Dns {

    companion object {
        private const val PREFS_NAME = "FlutterSharedPreferences"
        private const val KEY_ENABLED = "flutter.doh_enabled"
        private const val KEY_PROVIDER = "flutter.doh_provider"
        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private const val COOL_DOWN_MS = 60_000L

        private val ENDPOINTS = mapOf(
            "ali" to "https://dns.alidns.com/resolve",
            "dnspod" to "https://doh.pub/resolve",
            "360" to "https://doh.360.cn/resolve",
            "cloudflare" to "https://cloudflare-dns.com/dns-query",
            "google" to "https://dns.google/resolve",
        )

        private val bootstrapClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(1500, TimeUnit.MILLISECONDS)
                .readTimeout(1500, TimeUnit.MILLISECONDS)
                .writeTimeout(1500, TimeUnit.MILLISECONDS)
                .callTimeout(1500, TimeUnit.MILLISECONDS)
                .build()
        }
    }

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val expireAtMs: Long,
    )

    private val appContext: Context? = context?.applicationContext
    private val cache = ConcurrentHashMap<String, CacheEntry>()

    @Volatile
    private var coolDownUntilMs = 0L

    @Volatile
    private var lastProviderId = "ali"

    private fun readConfig(): Pair<Boolean, String> {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?: return true to "ali"
        val enabled = prefs.getBoolean(KEY_ENABLED, true)
        val provider = prefs.getString(KEY_PROVIDER, "ali")?.takeIf { it.isNotBlank() } ?: "ali"
        return enabled to provider
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val (enabled, providerId) = readConfig()
        if (!enabled) {
            return Dns.SYSTEM.lookup(hostname)
        }
        if (hostname == "localhost" ||
            hostname == "127.0.0.1" ||
            hostname.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) ||
            hostname.contains(":")
        ) {
            return Dns.SYSTEM.lookup(hostname)
        }

        if (providerId != lastProviderId) {
            lastProviderId = providerId
            coolDownUntilMs = 0L
        }

        val cacheKey = "$providerId:$hostname"
        val now = System.currentTimeMillis()
        cache[cacheKey]?.let { entry ->
            if (now < entry.expireAtMs && entry.addresses.isNotEmpty()) {
                return entry.addresses
            }
        }

        if (now < coolDownUntilMs) {
            return Dns.SYSTEM.lookup(hostname)
        }

        val endpoint = ENDPOINTS[providerId] ?: ENDPOINTS.getValue("ali")
        val resolved = runCatching { queryDoh(endpoint, hostname) }.getOrNull()
        if (!resolved.isNullOrEmpty()) {
            cache[cacheKey] = CacheEntry(resolved, now + CACHE_TTL_MS)
            coolDownUntilMs = 0L
            return resolved
        }

        coolDownUntilMs = System.currentTimeMillis() + COOL_DOWN_MS
        return Dns.SYSTEM.lookup(hostname)
    }

    private fun queryDoh(endpoint: String, hostname: String): List<InetAddress> {
        val url = "$endpoint?name=$hostname&type=A"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .get()
            .build()
        bootstrapClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) return emptyList()
            val answers = JSONObject(body).optJSONArray("Answer") ?: return emptyList()
            val result = mutableListOf<InetAddress>()
            for (i in 0 until answers.length()) {
                val item = answers.optJSONObject(i) ?: continue
                if (item.optInt("type") == 1) {
                    val ip = item.optString("data").trim()
                    if (ip.isNotEmpty()) {
                        runCatching { InetAddress.getByName(ip) }.getOrNull()?.let { result.add(it) }
                    }
                }
            }
            return result
        }
    }
}
