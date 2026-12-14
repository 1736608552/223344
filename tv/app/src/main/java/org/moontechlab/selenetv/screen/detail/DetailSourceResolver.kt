package org.moontechlab.selenetv.screen.detail

import org.moontechlab.selenetv.model.SearchResult
import org.moontechlab.selenetv.model.aggregateSearchResults
import org.moontechlab.selenetv.model.isStrictShortDramaSource

/**
 * 详情页源列表的纯逻辑辅助。
 */
object DetailSourceResolver {
    /**
     * 用与搜索页相同的聚合口径，返回 originalResults 中含有 source+id 的那个聚合组的源列表。
     * 找不到返回 null。
     */
    fun historyGroupSources(
        raw: List<SearchResult>,
        source: String,
        id: String,
    ): List<SearchResult>? {
        val group = aggregateSearchResults(raw).firstOrNull { g ->
            g.originalResults.any { it.source == source && it.id == id }
        }
        return group?.originalResults?.toList()
    }

    /**
     * 历史 / 收藏入口的**投票池**：只保留「可证明是同一部片」的搜索结果。
     *
     * 为什么需要它（v2.9.28 现场：历史里点《九门》打开变成别的影片）
     * ------------------------------------------------------------------
     * [tier2DoubanId] 选的是「票数最高的 doubanId」，它要求输入**必须是同一部片的源集合**。
     * 历史入口的 rawResults 却是「标题搜索返回的全集」（几十个站的结果），混进同名片/近名片是常态。
     *
     * 上游 v1.4.6 靠两道闸门挡住误判：
     *   ① `filter { it.value >= 2 }` —— 硬门槛，没有单票 fallback；
     *   ② 展示源收敛到 `historyGroupSources` 聚合组。
     * v2.8.16（8e8d272）为修「历史页转圈」同时做了两件事：加 `delay(2500)` 超时兜底、
     * 给 tier2 加「无 >=2 票时退回单票最高」的 fallback。前者已独立解决转圈，后者多余且有害 ——
     * 门槛被拆掉后，池子里只要**任意一条**来自别的片的结果带了 doubanId，它就能当选 hero。
     *
     * 判据与源列表刻意不同层
     * ------------------------------------------------------------------
     *   源列表（[SourceFilter.matchesHistory]）要「宽」：宁可多列几个源让用户自己挑，不能漏源；
     *   身份投票（本函数）要「严」：宁可不投票、不显示豆瓣 hero，也不能投出别的片。
     * 故这里只认两条硬证据：
     *   1. `source+id` 完全命中 —— 播放记录里存的就是「哪个源的第几号片」；
     *   2. 标题严格等价（[titlesMatch]，已抹平「第一季」）—— 不做包含、不做分词，
     *      「九门」与「老九门」在这里**不等价**（包含匹配是源的筛选用法，不能用来定身份）。
     * 年份只用于「靠标题推断」的那条路径加固：`source+id` 命中时年份不参与否决
     * （记录里存的 source+id 就是身份本身，标题和年份都可能有历史偏差）。
     *
     * @param results 标题搜索返回的全部结果
     * @param searchTitle 记录里存的搜索关键词（可能与展示标题不同）
     */
    fun historyVotePool(
        results: List<SearchResult>,
        source: String,
        id: String,
        title: String,
        searchTitle: String,
        year: String,
    ): List<SearchResult> {
        val entryKey = "$source+$id"
        return results.filter { r ->
            if (r.isStrictShortDramaSource) return@filter false
            // 片名必须能自证是同一部 —— source+id 也不例外（v2.9.29）。
            //   采集站的 id 会复用/漂移：「ukuapi88/69775」直取回来的是「ONE DAY 平安夜的风波」，
            //   而入口是「提欧奥特曼」。这种条目带着**错片的 doubanId**，
            //   旧逻辑靠 `sourceKey == entryKey` 无条件放行，一旦它靠单票 fallback 当选，
            //   hero 就会挂上别的片（5B 自证再把它丢掉 → 从「有正确海报」退化成「没有海报」）。
            //   判据与展示源派生、锚点自证共用 SourceFilter.titlesLookSame。
            val looksLikeEntry = SourceFilter.titlesLookSame(r.title, title) ||
                (searchTitle.isNotBlank() && SourceFilter.titlesLookSame(r.title, searchTitle))
            if (!looksLikeEntry) return@filter false
            // 片名已自证，source+id 命中时年份不参与否决：记录里的年份可能有历史偏差。
            if (sourceKey(r) == entryKey) return@filter true
            // 靠标题推断同一部时才用年份加固；口径复用源列表（空 / "未知" / "unknown" 不否决）
            SourceFilter.yearsCompatible(r.year, year)
        }
    }

    /**
     * 已展示源中出现次数最多的 doubanId（字符串），优先选 >= 2 次一致的，若无则回退单次有效值。无则 null。
     *
     * 注意：单票 fallback 只对**已收敛的池**（[historyVotePool]）安全。直接把标题搜索全集
     * 丢进来会让异质片的单票 doubanId 当选，见 [historyVotePool] 的注释。
     */
    fun tier2DoubanId(sources: List<SearchResult>): String? {
        val counts = sources.mapNotNull { it.doubanId?.takeIf { id -> id > 0 } }
            .groupingBy { it }
            .eachCount()
        val strong = counts.filter { it.value >= 2 }.maxByOrNull { it.value }?.key
        val fallback = counts.maxByOrNull { it.value }?.key
        return (strong ?: fallback)?.toString()
    }
}
