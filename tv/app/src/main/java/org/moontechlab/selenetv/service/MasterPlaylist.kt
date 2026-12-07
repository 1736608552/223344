// tv/app/src/main/java/org/moontechlab/selenetv/service/MasterPlaylist.kt
//
// 修 tv-audit.md 的 P0-3：SpeedTestService 对 master playlist 测「文本下载速度」。
//
// 原实现（SpeedTestService.kt）
// ---------------------------------------------------------------------------
//   private fun parseSegments(content: String, baseUrl: String) =
//       content.lineSequence()
//           .filter { it.isNotEmpty() && !it.startsWith("#") }   // ← 不区分 master / media
//
// master playlist 里不带 '#' 的行是**variant 的 m3u8 地址**，不是分片。
// 于是：
//   · 512KB 预算一个也读不满（文本通常 3–8KB），speedKbps 算出无意义的极小值
//   · parseResolutionWidth 又能从同一行读到 RESOLUTION
//   → 「画质对、速度错」，分数一半正确一半是垃圾
//
// 手机端 m3u8_service.dart 至少写了 master 判断，TV 端没有。这是两端唯一
// 方向相反的一条：手机端漏了「分片过滤」，TV 端漏了「master 展开」。
//
// 修法：测速前先把 master 展开成真正含分片的 media playlist。
// 只展开两层（master → variant → media），再深就是异常源，直接放弃。

package org.moontechlab.selenetv.service

import okhttp3.OkHttpClient
import okhttp3.Request
import org.moontechlab.selenetv.proxy.UaPool
import java.util.concurrent.TimeUnit

object MasterPlaylist {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    data class Variant(
        val url: String,
        val bandwidth: Int,
        val width: Int,
        val height: Int
    ) {
        /** 面积优先，分辨率相同再比带宽 —— 与 HlsBestVariant 的判定口径保持一致。 */
        val score: Long get() = width.toLong() * height.toLong() * 1000L + bandwidth
    }

    fun isMaster(text: String): Boolean =
        text.contains("#EXT-X-STREAM-INF")

    fun isMedia(text: String): Boolean =
        text.contains("#EXTINF") || text.contains("#EXT-X-TARGETDURATION")

    /** 解析 master 的全部 variant，保持文件中出现顺序。 */
    fun variants(text: String, baseUrl: String): List<Variant> {
        val out = ArrayList<Variant>(4)
        var pending: Variant? = null
        var bw = 0
        var w = 0
        var h = 0

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = line.substring("#EXT-X-STREAM-INF:".length)
                bw = attr(attrs, "BANDWIDTH")?.toIntOrNull() ?: 0
                val res = attr(attrs, "RESOLUTION")
                if (res != null) {
                    val parts = res.lowercase().split('x')
                    if (parts.size == 2) {
                        w = parts[0].trim().toIntOrNull() ?: 0
                        h = parts[1].trim().toIntOrNull() ?: 0
                    }
                } else {
                    w = 0
                    h = 0
                }
                pending = Variant("", bw, w, h)
                continue
            }

            if (line.startsWith("#")) continue

            val p = pending
            if (p != null) {
                val abs = runCatching { java.net.URI(baseUrl).resolve(line).toString() }.getOrNull()
                if (abs != null) out.add(p.copy(url = abs))
                pending = null
            }
        }
        return out
    }

    /** 取最高档 variant 的绝对地址；不是 master 时返回 null。 */
    fun bestVariant(text: String, baseUrl: String): String? =
        variants(text, baseUrl).maxByOrNull { it.score }?.url

    /**
     * 把任意一个 m3u8 地址解析成「真正含分片的 media playlist 地址」。
     *
     * 测速必须调用这个，而不是直接对传入地址发请求 —— 否则测的是文本下载速度。
     *
     * @return null 表示解析失败（网络、403、内容不是 m3u8），调用方应判 FAILED
     */
    fun resolvePlayable(url: String): String? {
        var current = url
        // 最多展开两层：master → variant → media
        repeat(2) { depth ->
            val text = fetch(current) ?: return null
            if (!text.contains("#EXTM3U")) return null

            if (isMedia(text) && !isMaster(text)) {
                return current  // 已经是 media playlist
            }
            if (isMaster(text)) {
                val next = bestVariant(text, current) ?: return null
                current = next
                return@repeat
            }
            // 既不是 master 也不是 media：疑似单文件直链分片，原样返回
            if (depth == 0) return current
            return null
        }
        // 展开完两层仍是 master → 异常源
        return null
    }

    private fun fetch(url: String): String? {
        return try {
            val b = Request.Builder().url(url)
            // ★ 测速链路的 UA 必须与播放链路一致，否则测的是「桌面 UA 被限速的通道」
            UaPool.headers(url).forEach { (k, v) -> b.header(k, v) }
            b.header("Accept-Encoding", "identity")
            http.newCall(b.build()).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun attr(attrs: String, key: String): String? {
        // 简易属性解析，够处理 BANDWIDTH / RESOLUTION / CODECS
        val idx = attrs.indexOf("$key=")
        if (idx < 0) return null
        var rest = attrs.substring(idx + key.length + 1)
        if (rest.startsWith("\"")) {
            rest = rest.substring(1)
            val end = rest.indexOf('"')
            return if (end >= 0) rest.substring(0, end) else rest
        }
        val end = rest.indexOf(',')
        return if (end >= 0) rest.substring(0, end).trim() else rest.trim()
    }
}

// ============================================================================
// SpeedTestService 接入改动（三处）
// ============================================================================
//
// 【1】测速入口：先展开 master，再测分片
//
//   - private fun measure(source: Source) {
//   -     val resp = request(source.url).execute()
//   -     val content = resp.body?.string()
//   -     val segments = parseSegments(content, source.url)   // ← 对 master 就是错的
//   + private fun measure(source: Source) {
//   +     // 1) 展开到 media playlist
//   +     val mediaUrl = MasterPlaylist.resolvePlayable(source.url) ?: run {
//   +         state.postValue(SpeedTestState.FAILED(source.id))
//   +         return
//   +     }
//   +     // 2) 只对这种媒体清单里的真实分片测速
//   +     val resp = request(mediaUrl).execute()
//   +     val content = resp.body?.string() ?: return
//   +     val segments = parseSegments(content, mediaUrl)
//
// 【2】parseSegments 加一道防御（万一 mediaUrl 仍是 master，别再测文本）
//
//   + if (MasterPlaylist.isMaster(content)) {
//   +     // 理论上不该到这里；到了说明源返回二阶 master，判失败而不是测文本
//   +     state.postValue(SpeedTestState.FAILED(source.id))
//   +     return
//   + }
//
// 【3】UA 统一（与本文件同一条链路）
//
//   - private const val UA = "Mozilla/5.0 ... Chrome/91.0.4472.124 ..."
//   - private fun request(url: String) = Request.Builder().url(url).header("User-Agent", UA).build()
//   + private fun request(url: String): Request {
//   +     val b = Request.Builder().url(url)
//   +     UaPool.headers(url).forEach { (k, v) -> b.header(k, v) }
//   +     b.header("Accept-Encoding", "identity")
//   +     return b.build()
//   + }
//
//   并在失败回调补：
//   + UaPool.reportFailure(call.request.url.host, call.request.header("User-Agent").orEmpty())
//
// 效果：测速结论从「桌面 UA 通道的成绩」变为「播放实际会走的通道的成绩」，
//      好源不再被误判 FAILED，慢源不再被排到前面。
