package org.moontechlab.selenetv.screen.detail

import org.moontechlab.selenetv.model.SearchResult
import org.moontechlab.selenetv.model.normalizeTitleForMatch
import org.moontechlab.selenetv.model.titlesMatch

/**
 * 详情页源筛选规则：
 * 1. 强匹配：result.doubanId == route.doubanId
 * 2. 弱匹配兜底：result 没带 doubanId 时，v2.9.33 起与历史入口同口径走 [matchesHistory] 宽判定
 *    （此前是标题严格相等 + 年份兼容；分类入口锚标题来自豆瓣，严格相等会被命名鸿沟踢成 0 源）
 * 3. 明确不匹配：result 带 doubanId 但与 route 不等 → 拒绝
 *    （解析层已把采集站占位值 vod_douban_id=0 归一为 null，不会再误入此分支）
 */
object SourceFilter {
    fun yearsCompatible(yA: String, yB: String): Boolean {
        val a = yA.trim()
        val b = yB.trim()
        if (a.isEmpty() || a.equals("unknown", ignoreCase = true) || a == "未知") return true
        if (b.isEmpty() || b.equals("unknown", ignoreCase = true) || b == "未知") return true
        // v2.9.32 补丁 A（实机取证：魔都源《庆余年第一季》vod_year="2019–"）：
        // 采集中标记连载会用「2019–」「2019-」「2019-2024」等带尾缀写法，
        // 旧版整串严格相等把这些源全拒。取**首个 4 位数字**比较：
        //  - 「2019–」vs「2019」→ 命中（开播年一致，就是同一部）
        //  - 「2019-2024」vs「2019」→ 命中（区间写法主年份是开播年）
        //  - 「2019」vs「2024」→ 仍然拒绝（闸门不放松）
        val na = Regex("\\d{4}").find(a)?.value ?: a
        val nb = Regex("\\d{4}").find(b)?.value ?: b
        return na == nb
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
                // v2.9.33：对齐历史入口的宽判定（此前是 titlesMatch 严格相等 + yearsCompatible）。
                // 分类入口（剧集/电影/动漫/综艺 → DetailEntry.Douban）的锚标题同样来自豆瓣，
                // 「豆瓣命名 vs 采集站命名」的鸿沟与入口无关 —— 豆瓣《盗墓笔记之怒海潜沙&秦岭神树》
                // vs 站上《怒海潜沙&秦岭神树》严格相等会把这类剧整批踢成 0 源（历史入口
                // v2.9.10 炸过的同一现场）。宽判定自带年份闸门 + 2 字补丁 + 补丁 A/B
                // （20 站真实数据审计三组零串剧），比旧的严格相等只宽不松错。
                matchesHistory(result, title, year)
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
     * v2.9.31 回退到 v2.9.22 判定体（用户实测「热门剧只剩 4 个源，肯定不止」）：
     *  - v2.9.24 的「双方都带豆瓣 ID 时只认 ID、不等直接拒绝」是源列表变窄的
     *    直接原因 —— 采集站 `vod_douban_id` 填写率低且错误率高（新片尤其），
     *    一旦锚点 ID 存在，所有「ID 不等」的源被整批踢掉，连片名正确的也不放过。
     *  - v2.9.29 的 [titlesLookSame]（2 字标题严格相等）比 22 版的「包含+长度比」
     *    更严，2 字短名剧会漏源。
     *  - 回退后源列表恢复 22 版的宽判定；防串剧职责由三处保留的闸门承担：
     *    投票池 tier2 仍用 [titlesLookSame]、锚点先自证再落点、5B 末端 hero 自证。
     *  - **唯一保留的 v2.9.24 补丁**（B 方案，用户认可）：短方 ≤ 2 字时只认严格相等，
     *    挡住「九门 ⊂ 老九门」这一类现场炸过的串片；≥3 字标题不受影响。
     *  - [anchorDoubanId] 参数保留（调用方签名不动），本函数不再读取它。
     *
     * v2.9.32（21 条订阅源实测审计后追加两条窄补丁，均针对实测漏源实锤）：
     *  - 补丁 A（[yearsCompatible]）：年份取首个 4 位数字比较，修
     *    「2019–」连载尾缀被严格相等拒掉的漏源（魔都《庆余年第一季》实锤）。
     *  - 补丁 B（本函数）：「长方 == 短方 + 锚年」精确拼接且条目年份与锚年一致
     *    时放行，修「九门(2026)」/「九门2026」写法分裂漏源（红牛/金鹰/光速/
     *    豪华/非凡 5 站实锤）。注：22 版与 v2.9.29 对这种写法同样拒绝，
     *    这是历史共同行为，非 v2.9.31 回退引入。
     */
    fun matchesHistory(
        result: SearchResult,
        title: String,
        year: String,
        /** v2.9.31 起不再参与判定，仅为调用方签名兼容保留。 */
        @Suppress("UNUSED_PARAMETER") anchorDoubanId: String? = null,
    ): Boolean {
        // ===== v2.9.31：判定体逐字回退 v2.9.22（851931d），仅保留一条 v2.9.24 补丁 =====
        if (!yearsCompatible(result.year, year)) return false
        val a = normalizeTitleForMatch(result.title)
        val b = normalizeTitleForMatch(title)
        if (a.isEmpty() || b.isEmpty()) return false
        if (titlesMatch(result.title, title)) return true

        val shorter = if (a.length <= b.length) a else b
        val longer = if (a.length <= b.length) b else a
        // v2.9.32 补丁 B（实机取证：红牛/金鹰/光速/豪华/非凡把《九门》写成
        // 「九门(2026)」「九门2026」，归一化去括号后就是「九门」+ 锚年拼接）：
        // 窄等价规则 —— 仅当「长方 == 短方 + 锚年」**精确拼接**且条目年份与
        // 锚年一致（均取 4 位数字）时放行。三重保险：
        //  - 拼接内容必须是锚年本身，「斗罗大陆2」这类真名带数字的不满足拼接等式；
        //  - 条目年份为空时**不放行**（防止空年份钻空子，yearDigits 为 null）；
        //  - 条目年份与锚年不同时开头 yearsCompatible 已拒（老九门2016 等实锤）。
        // 放在 2 字补丁之前：2 字剧名正是这种写法的重灾区。
        val anchorYear = Regex("\\d{4}").find(year.trim())?.value
        val resultYear = Regex("\\d{4}").find(result.year.trim())?.value
        if (anchorYear != null && anchorYear == resultYear && longer == shorter + anchorYear) return true
        // B 方案补丁（保留自 v2.9.24，用户认可）：短方 ≤ 2 字时只认严格相等。
        // 「九门」(2) ⊂ 「老九门」(3) 比值 20>=18 会通过下方包含规则 —— 这是
        // 2026-12 现场炸过的串片案例，2 字标题没有省略前后缀的空间。
        // ≥3 字标题完全按 22 版规则走，源量与 22 版一致。
        if (shorter.length <= 2) return false
        if (longer.contains(shorter) && shorter.length * 10 >= longer.length * 6) return true

        val segsA = splitTitleSegments(a)
        val segsB = splitTitleSegments(b)
        val common = segsA.intersect(segsB).size
        val subset = segsA.containsAll(segsB) || segsB.containsAll(segsA)
        return subset && common >= 2
    }

    /**
     * 纯标题的「同一部片」判据：不含年份、不含 doubanId，只回答「这两个片名是不是同一部」。
     *
     * v2.9.31 起 [matchesHistory] 已回退 22 版宽判定、不再走本函数；
     * 本函数继续服务于**身份判定**两处：投票池 tier2（DetailSourceResolver）与
     * 锚点自证（DetailScreen）—— 这两处是防串剧的闸门，不随源列表一起放宽。
     *
     * 分级（比 22 版源列表判定更严）：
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
