package org.moontechlab.selenetv.service

import android.util.Log
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.net.UnknownHostException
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

    // v2.9.42 失败熔断：一次 DoH 解析失败（超时 / 非 2xx / 空 Answer）后，
    //   冷却 60s 内所有域名直接走系统 DNS。没有熔断时，「21 个采集站域名缓存全 miss
    //   + 当前网络对 DoH 不通」就是 21 次串行的建连超时，首搜直接卡死几十秒 ——
    //   这正是用户「一直这样很久才出源」的一部分。
    @Volatile private var coolDownUntilMs = 0L
    private const val COOL_DOWN_MS = 60_000L

    // 独立 bootstrap 客户端（不挂载 DohDns，避免递归解析 DoH 自身域名）
    private val bootstrapClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .writeTimeout(1500, TimeUnit.MILLISECONDS)
            .callTimeout(1500, TimeUnit.MILLISECONDS)
            .build()
    }

    val fallbackDns: Dns by lazy {
        FallbackDohDns(
            systemLookup = { host -> Dns.SYSTEM.lookup(host) },
            dohLookup = { provider, host -> queryDoh(provider, host) },
            isGlobalDohEnabled = { AppDataService.isDohEnabled() },
            preferredProvider = { DohProvider.fromId(AppDataService.getDohProvider()) },
        )
    }

    fun clearCache() {
        cache.clear()
        coolDownUntilMs = 0L
        (fallbackDns as? FallbackDohDns)?.clearCache()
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

        val provider = DohProvider.fromId(AppDataService.getDohProvider())
        val cacheKey = "${provider.id}:$hostname"
        val now = System.currentTimeMillis()
        cache[cacheKey]?.let { entry ->
            if (now < entry.expireAtMs && entry.addresses.isNotEmpty()) {
                return entry.addresses
            }
        }

        // 熔断窗口内：不再尝试 DoH，直接交回系统 DNS
        if (now < coolDownUntilMs) {
            return Dns.SYSTEM.lookup(hostname)
        }

        val resolved = runCatching { queryDoh(provider, hostname) }.getOrNull()
        if (!resolved.isNullOrEmpty()) {
            cache[cacheKey] = CacheEntry(resolved, now + CACHE_TTL_MS)
            coolDownUntilMs = 0L // 解析成功，解除熔断
            return resolved
        }

        // 解析失败：开启熔断，后续域名 60s 内不再各白等一次超时
        coolDownUntilMs = System.currentTimeMillis() + COOL_DOWN_MS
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

/**
 * 异常回落 DoH 解析器（纯 JVM 可测，供红果短剧等原生接口链路使用）：
 * - 当全局 DoH 开启时，优先走 DoH，失败回退系统 DNS；
 * - 当全局 DoH 关闭时，优先走系统 DNS（零额外开销）；仅当系统 DNS 抛异常、返回空或命中 0.0.0.0/127.0.0.1 屏蔽地址时，
 *   自动触发 DoH 救援（优先使用当前配置节点，依次回落 ALI -> DNSPOD），并带 5 分钟缓存与 60 秒熔断。
 */
internal class FallbackDohDns(
    private val systemLookup: (String) -> List<InetAddress>,
    private val dohLookup: (DohProvider, String) -> List<InetAddress>,
    private val isGlobalDohEnabled: () -> Boolean,
    private val preferredProvider: () -> DohProvider,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) : Dns {
    private data class CacheEntry(
        val addresses: List<InetAddress>,
        val expireAtMs: Long,
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    @Volatile
    private var coolDownUntilMs = 0L

    fun clearCache() {
        cache.clear()
        coolDownUntilMs = 0L
    }

    override fun lookup(hostname: String): List<InetAddress> {
        if (isLiteralOrLocal(hostname)) {
            return systemLookup(hostname)
        }
        val primary = preferredProvider()
        if (isGlobalDohEnabled()) {
            val doh = tryDohWithFailover(primary, hostname)
            if (doh.isNotEmpty()) return doh
            return systemLookup(hostname)
        }

        var systemError: Throwable? = null
        val systemAddrs = try {
            systemLookup(hostname).filter { !it.isAnyLocalAddress && !it.isLoopbackAddress }
        } catch (t: Throwable) {
            systemError = t
            emptyList()
        }
        if (systemAddrs.isNotEmpty()) {
            return systemAddrs
        }

        val rescued = tryDohWithFailover(primary, hostname)
        if (rescued.isNotEmpty()) {
            return rescued
        }

        throw (systemError as? UnknownHostException
            ?: UnknownHostException("Unable to resolve host \"$hostname\"").apply {
                if (systemError != null) initCause(systemError)
            })
    }

    private fun tryDohWithFailover(primary: DohProvider, hostname: String): List<InetAddress> {
        val now = nowMs()
        val cacheKey = "${primary.id}:$hostname"
        cache[cacheKey]?.let { entry ->
            if (now < entry.expireAtMs && entry.addresses.isNotEmpty()) {
                return entry.addresses
            }
        }
        if (now < coolDownUntilMs) {
            return emptyList()
        }
        val candidates = listOf(primary, DohProvider.ALI, DohProvider.DNSPOD).distinct()
        for (provider in candidates) {
            val resolved = runCatching { dohLookup(provider, hostname) }
                .getOrNull()
                ?.filter { !it.isAnyLocalAddress && !it.isLoopbackAddress }
                .orEmpty()
            if (resolved.isNotEmpty()) {
                cache[cacheKey] = CacheEntry(resolved, now + CACHE_TTL_MS)
                coolDownUntilMs = 0L
                return resolved
            }
        }
        coolDownUntilMs = nowMs() + COOL_DOWN_MS
        return emptyList()
    }

    private fun isLiteralOrLocal(hostname: String): Boolean {
        return hostname == "localhost" ||
            hostname == "127.0.0.1" ||
            hostname.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) ||
            hostname.contains(":")
    }

    companion object {
        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private const val COOL_DOWN_MS = 60_000L
    }
}
