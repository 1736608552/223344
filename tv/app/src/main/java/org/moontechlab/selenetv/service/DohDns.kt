package org.moontechlab.selenetv.service

import android.util.Log
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * DoH (DNS over HTTPS) 服务商定义
 */
enum class DohProvider(
    val id: String,
    val displayName: String,
    val endpoint: String,
    val isJsonApi: Boolean = true
) {
    ALI("ali", "阿里云 DNS (国内推荐)", "https://dns.alidns.com/resolve", true),
    DNSPOD("dnspod", "腾讯云 DNSPod (国内推荐)", "https://doh.pub/resolve", true),
    DNS360("360", "360 安全 DNS", "https://doh.360.cn/resolve", true),
    CLOUDFLARE("cloudflare", "Cloudflare DNS", "https://cloudflare-dns.com/dns-query", true),
    GOOGLE("google", "Google DNS", "https://dns.google/resolve", true);

    companion object {
        fun fromId(id: String?): DohProvider {
            return entries.firstOrNull { it.id == id } ?: ALI
        }
    }
}

/**
 * TV/车机端通用 DoH 防污染 DNS 解析器（挂载到 OkHttpClient.Builder.dns(DohDns)）。
 * 开启时优先通过选定的 DoH 服务商解析 IPv4 地址并带 5 分钟内存缓存；
 * 解析失败或超时时自动平滑回退到系统默认 Dns.SYSTEM，绝不阻塞正常请求。
 */
object DohDns : Dns {
    private const val TAG = "DohDns"
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val expireAtMs: Long
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    // 独立 bootstrap 客户端（不挂载 DohDns，避免递归解析 DoH 自身域名）
    private val bootstrapClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .writeTimeout(2500, TimeUnit.MILLISECONDS)
            .build()
    }

    fun clearCache() {
        cache.clear()
    }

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
        "douyinstatic.com"
    )

    private fun isShortDramaBypassHost(hostname: String): Boolean {
        val h = hostname.lowercase()
        return SHORT_DRAMA_BYPASS_SUFFIXES.any { suffix ->
            h == suffix || h.endsWith(".$suffix")
        }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        if (!AppDataService.isDohEnabled()) {
            return Dns.SYSTEM.lookup(hostname)
        }
        // 本地回环、IP 字面量或内网地址直接走系统默认
        if (hostname == "localhost" ||
            hostname == "127.0.0.1" ||
            hostname.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) ||
            hostname.contains(":")
        ) {
            return Dns.SYSTEM.lookup(hostname)
        }
        // 短剧相关域名直接走系统默认 DNS，不经过 DoH
        if (isShortDramaBypassHost(hostname)) {
            return Dns.SYSTEM.lookup(hostname)
        }

        val provider = DohProvider.fromId(AppDataService.getDohProvider())
        val cacheKey = "${provider.id}:$hostname"
        val now = System.currentTimeMillis()
        cache[cacheKey]?.let { entry ->
            if (now < entry.expireAtMs && entry.addresses.isNotEmpty()) {
                return entry.addresses
            }
        }

        val resolved = runCatching { queryDoh(provider, hostname) }.getOrNull()
        if (!resolved.isNullOrEmpty()) {
            cache[cacheKey] = CacheEntry(resolved, now + CACHE_TTL_MS)
            return resolved
        }

        return Dns.SYSTEM.lookup(hostname)
    }

    private fun queryDoh(provider: DohProvider, hostname: String): List<InetAddress> {
        val url = "${provider.endpoint}?name=$hostname&type=A"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .get()
            .build()
        bootstrapClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) return emptyList()
            val root = JSONObject(body)
            val answers = root.optJSONArray("Answer") ?: return emptyList()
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
            if (result.isNotEmpty()) {
                Log.d(TAG, "DoH(${provider.id}) resolved $hostname -> ${result.firstOrNull()?.hostAddress}")
            }
            return result
        }
    }
}
