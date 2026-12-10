package org.moontechlab.selenetv.screen.detail

import org.moontechlab.selenetv.model.SearchResult
import org.moontechlab.selenetv.model.normalizeTitleForMatch
import org.moontechlab.selenetv.model.titlesMatch

/**
 * 详情页源筛选规则：
 * 1. 强匹配：result.doubanId == route.doubanId
 * 2. 弱匹配兜底：result 没带 doubanId 时，看 title 与 year
 * 3. 明确不匹配：result 带 doubanId 但与 route 不等 → 拒绝
 */
object SourceFilter {
    fun yearsCompatible(yA: String, yB: String): Boolean {
        val a = yA.trim()
        val b = yB.trim()
        if (a.isEmpty() || a.equals("unknown", ignoreCase = true) || a == "未知") return true
        if (b.isEmpty() || b.equals("unknown", ignoreCase = true) || b == "未知") return true
        return a == b
    }

    fun matchesContent(
        result: SearchResult,
        doubanId: String,
        title: String,
        year: String,
    ): Boolean {
        val resultDoubanId = result.doubanId?.toString()
        return when {
            resultDoubanId == doubanId -> {
                // 双重保险：doubanId 一致时仍需做标题宽松校验，防止采集站误填豆瓣 ID 导致串片（如把扫黑风暴错配给龙餐馆）
                titlesMatch(result.title, title) || 
                title.contains(result.title) || 
                result.title.contains(title)
            }
            resultDoubanId == null -> {
                val titleOk = titlesMatch(result.title, title)
                val yearOk = yearsCompatible(result.year, year)
                titleOk && yearOk
            }
            else -> false
        }
    }

    /**
     * 仅按标题/年份匹配（忽略 doubanId）。用于 bangumi / 继续播放 / 收藏夹入口。
     */
    fun matchesByTitleYear(
        result: SearchResult,
        title: String,
        year: String,
    ): Boolean {
        val titleOk = titlesMatch(result.title, title)
        val yearOk = yearsCompatible(result.year, year)
        return titleOk && yearOk
    }

    /**
     * 历史 / 收藏入口专用：标题宽松匹配（v2.9.10）。
     *
     * 背景：播放记录里存的是 **hero 标题**（豆瓣/TMDB 那一套），而采集站的 `vod_name`
     * 是另一套命名习惯 —— 前者常带系列前缀与副标题连接符，后者常省略：
     *   记录：`盗墓笔记之怒海潜沙&秦岭神树`  采集站：`怒海潜沙&秦岭神树`
     * 旧逻辑用 [matchesByTitleYear]（归一化后**严格相等**）过滤，于是从历史进入时
     * 「已检 12/21 站 · 命中 0 源」—— 站点明明返回了这部剧，全被过滤器丢掉；
     * 顺带连 tier2（>=2 个源认同同一 doubanId）也拿不到 → 没有 hero 剧照 →
     * 只剩小海报 + 空白背景。两个症状是同一个根因。
     *
     * 分级判据（全部要求年份兼容，防止「扫黑风暴」串到「扫黑风暴 2」）：
     *  1. 归一化后严格相等（含「第一季」等价）—— 最强
     *  2. 互相包含且长度比 >= 0.6 —— 修掉「前缀/副标题缺失」，同时把
     *     「龙餐馆」⊂「欢迎光临龙餐馆」（比 0.43）挡在外面
     *  3. 分隔符切段后**一方是另一方的子集**且共同段 >= 2 —— 修多段标题，
     *     且不允许「两边各有一段不同」：`盗墓笔记之怒海潜沙&秦岭神树` 与
     *     `盗墓笔记之重启&秦岭神树` 虽然共同段有 2 个，但彼此都不是子集 → 拒绝。
     *
     * 刻意**不**做「模糊相似度」：宁缺毋滥，串片的代价远大于少一个源；
     * 真正强匹配由调用方用 `source+id` 直接注入，不走本函数。
     *
     * v2.9.24 两处收紧（用户反馈「历史里点《九门》打开却是别的影片」）
     * ---------------------------------------------------------------------------
     * a) 包含规则加了 `shorter.length >= 3`。旧规则对 2 字标题是致命的：
     *    `九门`(2) ⊂ `老九门`(3)，长度比 2*10=20 >= 3*6=18 → 通过，于是
     *    《老九门》的源被当成《九门》的源混进详情页；再叠上 tier2 多数表决，
     *    hero 直接被换成《老九门》（豆瓣 ID 票数更多的一方赢），用户看到的就是
     *    「点开变成别的影片」。2 字标题没有「省略前后缀」的空间，必须严格相等。
     * b) 新增 [anchorDoubanId]：入口那条 source+id 直取回来的 `vod_douban_id`
     *    是「同一部片」的硬判据 —— 双方都带 ID 时**只认 ID**（相同放行、不同拒绝），
     *    不再让标题参与，从根本上杜绝同名不同片、前后缀相近的串片。
     */
    fun matchesHistory(
        result: SearchResult,
        title: String,
        year: String,
        /** 入口 source+id 直取到的豆瓣 ID；为空则退化为纯标题规则。 */
        anchorDoubanId: String? = null,
    ): Boolean {
        val resultDoubanId = result.doubanId?.toString()?.takeIf { it.isNotBlank() && it != "0" }
        val anchor = anchorDoubanId?.takeIf { it.isNotBlank() && it != "0" }
        // 双方都带豆瓣 ID：ID 就是身份，不必再看标题与年份（采集站命名差异不该影响判断）。
        if (anchor != null && resultDoubanId != null) return resultDoubanId == anchor
        if (!yearsCompatible(result.year, year)) return false
        return titlesLookSame(result.title, title)
    }

    /**
     * 纯标题的「同一部片」判据：不含年份、不含 doubanId，只回答「这两个片名是不是同一部」。
     *
     * [matchesHistory] 的标题部分统一走本函数；v2.9.29 起**锚点自证**（用入口 source+id
     * 直取返回的 `vod_name` 反验入口标题）也用它 —— 两处必须是同一口径，否则「源列表拦住、
     * 锚点放行」会在末端叠出一张错海报。
     *
     * 分级（与 [matchesHistory] 完全一致）：
     *  1. 归一化后严格相等（含「第一季」等价）；
     *  2. 互相包含且短方长度 >= 3、长度比 >= 0.6；
     *  3. 分隔符切段后一方是另一方的子集且共同段 >= 2。
     *
     * 刻意的**反例**（全部返回 false）：
     *  - `九门` vs `老九门`：短方 2 字，不做包含匹配；
     *  - `九门` vs `九门2026`：短方 2 字，且分段无交集（`九门2026` 不切段）；
     *  - `提欧奥特曼` vs `ONE DAY 平安夜的风波`：无交集；
     *  - `龙餐馆` vs `欢迎光临龙餐馆`：长度比 0.43 < 0.6。
     *
     * 正例（返回 true）：
     *  - `盗墓笔记之怒海潜沙&秦岭神树` vs `怒海潜沙&秦岭神树`：分段子集、共同段 2。
     */
    fun titlesLookSame(a: String, b: String): Boolean {
        val na = normalizeTitleForMatch(a)
        val nb = normalizeTitleForMatch(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (titlesMatch(a, b)) return true

        val shorter = if (na.length <= nb.length) na else nb
        val longer = if (na.length <= nb.length) nb else na
        // 2 字标题不做包含匹配：没有省略前后缀的空间，只会串片（九门 / 老九门）。
        if (shorter.length >= 3 &&
            longer.contains(shorter) &&
            shorter.length * 10 >= longer.length * 6
        ) return true

        val segsA = splitTitleSegments(na)
        val segsB = splitTitleSegments(nb)
        val common = segsA.intersect(segsB).size
        val subset = segsA.containsAll(segsB) || segsB.containsAll(segsA)
        return subset && common >= 2
    }

    /** 标题分段：按「&＆：:-－·｜|/，,」与「之」切，丢掉过短碎片。 */
    private fun splitTitleSegments(normalized: String): Set<String> =
        normalized.split('&', '＆', '：', ':', '-', '－', '·', '｜', '|', '/', '，', ',', '、', '之')
            .map { it.trim() }
            .filter { it.length >= 2 }
            .toSet()
}
