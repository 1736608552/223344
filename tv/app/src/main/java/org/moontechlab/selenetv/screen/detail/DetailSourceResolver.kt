package org.moontechlab.selenetv.screen.detail

import org.moontechlab.selenetv.model.SearchResult
import org.moontechlab.selenetv.model.aggregateSearchResults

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
     * 已展示源中出现次数最多的 doubanId（字符串），优先选 >= 2 次一致的，若无则回退单次有效值。无则 null。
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
