// tv/app/src/main/java/org/moontechlab/selenetv/proxy/UaPool.kt
//
// TV 端统一 UA 池。替换 FastStreamProxy 里的 WHITELIST_USER_AGENTS
// 与 getRandomWhitelistUa()，并让 SpeedTestService / StreamUrlResolver 共用。
//
// 解决的问题（按严重度）
// ---------------------------------------------------------------------------
// 1) 三处身份不一致 —— 这是 TV 端最贵的 bug：
//      SpeedTestService.UA        = 桌面 Chrome/91   （测速）
//      StreamUrlResolver.BROWSER_UA = 桌面 Chrome/122（解析播放页）
//      FastStreamProxy            = 白名单池随机     （真正播放）
//    于是「测速快的源」= 「桌面 UA 不被限速的源」，
//    「能播的源」  = 「白名单 UA 被放行的源」，两者不是同一个集合。
//    好源被判超时（SpeedTestState.FAILED），差源被排到前面。
//    StreamUrlResolver 的注释已经承认了这一点：
//      「有些源对 UA / Referer 敏感，本机校验拿不到播放列表，
//        但代理层（白名单 UA 伪装 + 防盗链 Referer）能正常拉」
//    —— 既然知道，就应该在解析阶段直接换 UA，而不是靠 guessed 兜底。
//
// 2) 随机 UA 破坏会话连续性：
//      getRandomWhitelistUa() 用 SecureRandom，每请求一个。
//      同一集 400 片轮换 4 个身份；若源把 UA 纳入 token 计算，
//      或 WAF 对「同连接 UA 突变」打异常分 → 偶发 403 / 偶发卡。
//    改为 FNV-1a(host) 稳定绑定。
//
// 3) 失败无升级：某个 UA 在某个源上被拉黑后永远失败。
//    改为连续 2 次失败切下一个，成功后清零，override 可持久化。

package org.moontechlab.selenetv.proxy

import java.net.URI
import java.util.concurrent.ConcurrentHashMap

object UaPool {

    data class Entry(val id: String, val ua: String, val note: String)

    /** 与 Dart 端 UaPool.whitelist 顺序 1:1。 */
    val whitelist: List<Entry> = listOf(
        Entry(
            "quark",
            "Mozilla/5.0 (Linux; Android 14; 22081212C Build/UP1A.231005.007); " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.260 " +
                "Mobile Safari/537.36 Quark/7.4.3.700",
            "夸克浏览器 + Redmi K50 至尊版"
        ),
        Entry(
            "huawei_browser",
            "Mozilla/5.0 (Linux; Android 12; JY-960 Build/SP1.210811.001) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/88.0.4324.93 " +
                "HuaweiBrowser/12.0.1.302 Mobile Safari/537.36",
            "华为浏览器 12.0.1.302 + JY-960"
        ),
        Entry(
            "xiaomi",
            "Mozilla/5.0 (Linux; Android 13; 23049RAD8C Build/TKQ1.221114.001) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.6099.230 " +
                "Mobile Safari/537.36",
            "小米 13"
        ),
        Entry(
            "harmony",
            "Mozilla/5.0 (Linux; Android 12; HarmonyOS; NOH-AN00) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/99.0.4844.88 " +
                "Mobile Safari/537.36",
            "鸿蒙 + 华为 Mate40 Pro"
        )
    )

    val desktop = Entry(
        "desktop",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/147.0.7727.139 Safari/537.36",
        "桌面 Chrome 147（回退）"
    )

    private const val PROMOTE_AFTER = 2

    private val override = ConcurrentHashMap<String, String>()
    private val fails = ConcurrentHashMap<String, Int>()

    // ------------------------------------------------------------ 绑定

    private fun fnv1a(s: String): Int {
        var h = 0x811c9dc5.toInt()
        for (ch in s) {
            h = h xor ch.code
            h *= 0x01000193
        }
        return h and 0x7FFFFFFF
    }

    fun hostOf(url: String): String =
        runCatching { URI(url).host ?: "" }.getOrDefault("").lowercase()

    fun entryForHost(host: String): Entry {
        val h = host.lowercase()
        override[h]?.let { id ->
            whitelist.firstOrNull { it.id == id }?.let { return it }
            if (id == desktop.id) return desktop
        }
        if (h.isEmpty()) return whitelist[0]
        return whitelist[fnv1a(h) % whitelist.size]
    }

    fun forHost(host: String): String = entryForHost(host).ua

    fun idOf(ua: String): String? =
        whitelist.firstOrNull { it.ua == ua }?.id ?: if (ua == desktop.ua) desktop.id else null

    // ------------------------------------------------------------ 反馈

    fun reportSuccess(host: String, ua: String) {
        val id = idOf(ua) ?: return
        fails.remove("${host.lowercase()}|$id")
    }

    fun reportFailure(host: String, ua: String) {
        val h = host.lowercase()
        val id = idOf(ua) ?: return
        val key = "$h|$id"
        // v2.9.22: ConcurrentHashMap#merge 是 Java 8 / API 24 才有的方法，
        //   在 minSdk=23 的设备上会抛 NoSuchMethodError（Error 而非 Exception，抓不住）。
        //   这里用最朴素的读改写替代；失败计数不需要严格原子性。
        fails[key] = (fails[key] ?: 0) + 1
        if ((fails[key] ?: 0) < PROMOTE_AFTER) return
        fails.remove(key)
        val idx = whitelist.indexOfFirst { it.id == id }
        if (idx < 0) return
        override[h] = if (idx + 1 < whitelist.size) whitelist[idx + 1].id else desktop.id
    }

    // ------------------------------------------------------------ 请求头

    /** 测速 / 解析 / 播放三条链路统一入口。 */
    fun headers(url: String): Map<String, String> {
        val u = runCatching { URI(url) }.getOrNull()
        val host = u?.host?.lowercase() ?: ""
        val out = LinkedHashMap<String, String>()
        out["User-Agent"] = forHost(host)
        if (u?.scheme != null && u.host != null) {
            out["Referer"] = "${u.scheme}://${u.host}/"
        }
        out["Accept"] = "*/*"
        out["Accept-Language"] = "zh-CN,zh;q=0.9,en;q=0.8"
        return out
    }

    // ------------------------------------------------------------ 持久化

    /** 交给调用方存进 DataStore / SharedPreferences。 */
    fun dump(): Map<String, String> = HashMap(override)

    fun restore(m: Map<String, String>) {
        override.clear()
        m.forEach { (k, v) -> override[k.lowercase()] = v }
    }

    fun snapshot(): String = buildString {
        append("whitelist=")
        append(whitelist.joinToString(",") { it.id })
        override.forEach { (k, v) -> append("\n$k -> $v") }
    }

    fun reset() {
        override.clear()
        fails.clear()
    }
}

// ============================================================================
// 接入改动（三处，每处 1-3 行）
// ============================================================================
//
// 【1】FastStreamProxy.kt
//   删掉 WHITELIST_USER_AGENTS / mUaRandom / getRandomWhitelistUa()
//
//   - conn.setRequestProperty("User-Agent", getRandomWhitelistUa())
//   - conn.setRequestProperty("Referer", "${url.protocol}://${url.host}/")
//   + UaPool.headers(curUrl).forEach { (k, v) -> conn.setRequestProperty(k, v) }
//
//   streamAndCacheSegment 与 fetchBytes 两处同样处理。
//   注意 Referer 必须跟着 curUrl 走（现在已经是），不要在重定向后丢。
//
// 【2】SpeedTestService.kt
//   删掉 private const val UA = "...Chrome/91...".toInt()
//
//   - private fun request(url: String): Request = Request.Builder()
//   -     .url(url).header("User-Agent", UA)...
//   + private fun request(url: String): Request {
//   +     val b = Request.Builder().url(url)
//   +     UaPool.headers(url).forEach { (k, v) -> b.header(k, v) }
//   +     return b.build()
//   + }
//
//   ★ 这一步是收益最大的一步：测速从此测的是「播放实际会走的那条通道」。
//
//   失败回调里补 UaPool.reportFailure：
//     override fun onFailure(call: Call, e: IOException) {
//         UaPool.reportFailure(call.request.url.host, call.request.header("User-Agent") ?: "")
//         ...
//     }
//
// 【3】StreamUrlResolver.kt
//   删掉 BROWSER_UA，fetch() 里同样改成 UaPool.headers(url)。
//   这样在解析阶段就能拿到 #EXTM3U，不用走 "guessed" 兜底。
//   同时 parseSegments 里对 master playlist 的处理保持不动（另一条 P0）。
