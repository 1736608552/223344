// tv/app/src/main/java/org/moontechlab/selenetv/proxy/ShortFormPolicy.kt
//
// 短剧豁免策略 —— TV 端判定，与 Dart 端 lib/services/shortform_policy.dart 逐条对齐。
//
// 两端必须同口径，否则同一个源在手机走代理、在 TV 走直连，
// 「哪个端快」的对比就失去意义。
//
// 核心结论（为什么红果短剧不该加速）
// ---------------------------------------------------------------------------
//   · 字节自家 CDN（火山引擎）实测 2–8 MB/s，单连接就够 4K 播放，
//     多连接叠加没有增量收益
//   · 单集 60–120 秒、4–8 个分片，用户常看 30 秒就退出 →
//     预取窗口 6 片有一半注定被丢弃，纯浪费 CPU 与流量
//   · query 带 x-expires / x-signature，任何 URL 改写都可能破签名 → 403
//   · TV 盒子单核性能弱，32MB 池的内存抖动比省下的带宽更伤体验
//
// 判定结果三档
// ---------------------------------------------------------------------------
//   NONE        走代理（默认，采集站/中小 CDN）
//   DIRECT      不进代理，302 交还播放器（红果/签名源）
//   PASSTHROUGH 进代理但不改写 URL 结构（灰区，保留 header 注入能力）

package org.moontechlab.selenetv.proxy

import java.net.URI
import java.net.URLDecoder

enum class ExemptAction { NONE, DIRECT, PASSTHROUGH }

data class ShortFormVerdict(
    val action: ExemptAction,
    val reasons: List<String>,
    val score: Double
) {
    val exempt: Boolean get() = action != ExemptAction.NONE
    val direct: Boolean get() = action == ExemptAction.DIRECT
    val passthrough: Boolean get() = action == ExemptAction.PASSTHROUGH

    override fun toString(): String =
        "ShortFormVerdict(${action.name}, score=${"%.1f".format(score)}, " +
            "reasons=${if (reasons.isEmpty()) "-" else reasons.joinToString("+")})"
}

object ShortFormPolicy {

    /** 总开关。置 false 时全部走代理，用于 A/B 对比实测。 */
    @Volatile
    var enabled: Boolean = true

    /** 评分阈值。≥ 该值即豁免。2.0 = host 命中 或 签名命中，任一条单独成立。 */
    @Volatile
    var threshold: Double = 2.0

    /**
     * 豁免域名后缀。匹配：host == 后缀 或 host.endsWith("." + 后缀)
     *
     * ★ 这是起点不是定稿。红果短剧的实际分片域名请按抓包增删。
     *   只填确认过「不需要代理」的域名，多填一个就少一个加速对象。
     */
    @JvmField
    val exemptHostSuffixes: MutableList<String> = mutableListOf(
        // 字节系 CDN（红果短剧 / 番茄短剧 / 抖音系分发）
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
        // 短剧内容站
        "fanqienovel.com",
        "fanqieapi.com",
        // 自己抓到的红果域名补在这里
    )

    /**
     * 强签名参数：确定是 CDN 签名方案的一部分，命中即证明「URL 被改写必 403」。
     * 单独 +2.0，直接判 DIRECT。
     */
    @JvmField
    val strongSignedParams: Set<String> = hashSetOf(
        "x-expires", "x-signature", "x-quality",              // 火山引擎（红果/番茄）
        "x-amz-signature", "x-amz-credential", "x-amz-date", "x-amz-expires", // S3
        "auth_key", "authkey",                                 // nginx secure_link
        "signature", "sign", "sig",
        "hdnts", "hdntl", "hdnea",                             // Akamai
        "wssecret", "wstime", "txsecret", "txtime"             // 腾讯云
    )

    /**
     * 弱参数：可能是签名，也可能只是防缓存时间戳/分桶号。
     * 大量采集站用 `?t=<毫秒>` 或 `?n=1` 做 cache buster —— 把它们当签名，
     * 会把需要加速的源全部误判成豁免，等于把加速功能关掉。
     * 所以只给 +0.5，单独不足以过阈值，需与内容特征叠加。
     */
    @JvmField
    val weakSignedParams: Set<String> = hashSetOf(
        "token", "access_token", "expires", "expire",
        "t", "e", "key", "k", "n", "uid", "os", "platform"
    )

    /** 源名称/ID 含这些词 → 直接判短剧源。 */
    @JvmField
    val shortFormMarkers: List<String> = listOf(
        "短剧", "红果", "番茄", "hongguo", "fanqie", "duanju", "shortplay", "short_play"
    )

    // ------------------------------------------------------------------ 判定

    fun judge(
        url: String,
        playlist: String? = null,
        sourceName: String? = null,
        sourceId: String? = null
    ): ShortFormVerdict {
        if (!enabled) return ShortFormVerdict(ExemptAction.NONE, emptyList(), 0.0)

        var score = 0.0
        val reasons = ArrayList<String>(4)
        var action = ExemptAction.NONE

        val uri = runCatching { URI(url) }.getOrNull()
        val host = uri?.host?.lowercase() ?: ""

        // ---- 1. host 后缀
        val hitSuffix = matchHost(host)
        if (hitSuffix != null) {
            score += 2.0
            reasons.add("host:$hitSuffix")
            action = ExemptAction.DIRECT
        }

        // ---- 2. 签名参数（强/弱两档）
        val strong = firstParam(uri, strongSignedParams)
        if (strong != null) {
            score += 2.0
            reasons.add("signed:$strong")
            action = ExemptAction.DIRECT
        }
        val weak = firstParam(uri, weakSignedParams)
        if (weak != null && strong == null) {
            score += 0.5
            reasons.add("tokenish:$weak")
        }

        // ---- 3. 内容特征
        val facts = playlist?.let { PlaylistFacts.parse(it) }
        if (facts != null && facts.isShortForm) {
            score += 1.5
            reasons.add("content:${facts.targetDuration}s×${facts.segmentCount}")
            if (action == ExemptAction.NONE && score >= threshold) {
                action = ExemptAction.PASSTHROUGH
            }
        }

        // ---- 4. 源名标记
        val label = "${sourceName.orEmpty()} ${sourceId.orEmpty()}".lowercase()
        for (m in shortFormMarkers) {
            if (label.contains(m.lowercase())) {
                score += 2.0
                reasons.add("source:$m")
                action = ExemptAction.DIRECT
                break
            }
        }

        // ---- 5. 单文件 mp4 + host 命中
        val path = uri?.path?.lowercase() ?: ""
        if (path.endsWith(".mp4") && hitSuffix != null) {
            score += 0.5
            reasons.add("singlefile:mp4")
        }

        if (action == ExemptAction.NONE && score >= threshold) {
            action = ExemptAction.PASSTHROUGH
        }
        if (score < threshold) {
            // 分数不足阈值时不允许保留任何豁免档位
            if (action != ExemptAction.NONE) action = ExemptAction.NONE
        }

        return ShortFormVerdict(action, reasons, score)
    }

    private fun matchHost(host: String): String? {
        if (host.isEmpty()) return null
        for (s in exemptHostSuffixes) {
            val suffix = s.lowercase()
            if (host == suffix || host.endsWith(".$suffix")) return suffix
        }
        return null
    }

    private fun firstParam(uri: URI?, names: Set<String>): String? {
        val q = uri?.rawQuery ?: return null
        if (q.isEmpty()) return null
        for (seg in q.split('&')) {
            if (seg.isEmpty()) continue
            val i = seg.indexOf('=')
            val rawKey = if (i < 0) seg else seg.substring(0, i)
            val key = runCatching {
                URLDecoder.decode(rawKey.replace("+", "%2B"), "UTF-8")
            }.getOrDefault(rawKey).lowercase()
            if (names.contains(key)) return key
        }
        return null
    }

    // ------------------------------------------------------------------ 内容特征

    class PlaylistFacts(
        val targetDuration: Int,
        val segmentCount: Int,
        val totalSeconds: Int
    ) {
        /** 短剧单集：分片短、片数少、总时长不到 4 分钟。 */
        val isShortForm: Boolean
            get() = targetDuration > 0 &&
                targetDuration <= 3 &&
                segmentCount > 0 &&
                segmentCount <= 30 &&
                totalSeconds <= 240

        companion object {
            private const val TARGET_PREFIX = "#EXT-X-TARGETDURATION:"

            fun parse(text: String): PlaylistFacts {
                var target = 0
                var segs = 0
                var total = 0.0
                for (raw in text.lineSequence()) {
                    val line = raw.trim()
                    if (line.isEmpty()) continue
                    when {
                        line.startsWith(TARGET_PREFIX) ->
                            target = line.substring(TARGET_PREFIX.length).trim()
                                .toIntOrNull() ?: 0

                        line.startsWith("#EXTINF:") ->
                            total += line.substring(8).split(',').first().trim()
                                .toDoubleOrNull() ?: 0.0

                        !line.startsWith("#") -> segs++
                    }
                }
                if (total == 0.0 && target > 0 && segs > 0) {
                    total = (target * segs).toDouble()
                }
                return PlaylistFacts(target, segs, total.toInt())
            }
        }
    }
}
