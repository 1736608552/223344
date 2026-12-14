package org.moontechlab.selenetv.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 搜索结果数据模型
 */
@Serializable
data class SearchResult(
    val id: String = "",
    val title: String = "",
    val poster: String = "",
    val episodes: List<String> = emptyList(),
    @SerialName("episodes_titles")
    val episodesTitles: List<String> = emptyList(),
    val source: String = "",
    @SerialName("source_name")
    val sourceName: String = "",
    @SerialName("class")
    val classType: String? = null,
    val year: String = "",
    val desc: String? = null,
    @SerialName("type_name")
    val typeName: String? = null,
    @SerialName("douban_id")
    val doubanId: Long? = null
)

val SearchResult.isShortDrama: Boolean
    get() = source == "hongguo" || source == "shortdrama" || typeName == "短剧" || sourceName.contains("精品短剧")

private val SHORT_DRAMA_KEYS = setOf("hongguo", "shortdrama", "__shortdrama__", "duanju")
private val SHORT_DRAMA_EXACT_NAMES = setOf("精品短剧", "红果短剧", "番茄短剧", "红果", "短剧")
private val GENERAL_SITE_HINTS = listOf("影视", "综合", "电影", "电视", "剧集", "动漫", "综艺", "全网")

/**
 * 判断 source key 是否属于专用短剧源标识。
 */
fun isShortDramaSourceKey(source: String?): Boolean =
    source.orEmpty().trim().lowercase() in SHORT_DRAMA_KEYS

/**
 * 精准判断站点名是否为专用短剧源名（避免把「某某影视(电影电视剧短剧)」这类综合站误判为短剧专源）。
 */
fun isDedicatedShortDramaName(raw: String?): Boolean {
    val s = raw.orEmpty().trim().lowercase()
    if (s.isEmpty()) return false
    if (s in SHORT_DRAMA_EXACT_NAMES) return true
    if (GENERAL_SITE_HINTS.any { s.contains(it) }) return false
    return s.endsWith("短剧")
}

/**
 * 判断资源站配置本身是否为独立短剧源。
 */
fun isShortDramaResource(resource: SearchResource): Boolean {
    val k = resource.key.trim().lowercase()
    val f = resource.from.orEmpty().trim().lowercase()
    if (k in SHORT_DRAMA_KEYS || f == "shortdrama" || f == "hongguo") return true
    return isDedicatedShortDramaName(resource.name)
}

/**
 * 精准判断搜索结果是否来自短剧源或短剧栏目（仅检 source / sourceName / typeName，不看 classType 题材串）。
 */
val SearchResult.isStrictShortDramaSource: Boolean
    get() {
        val s = source.trim().lowercase()
        if (s in SHORT_DRAMA_KEYS) return true
        if (isDedicatedShortDramaName(sourceName)) return true
        val tn = typeName.orEmpty().trim().lowercase()
        return tn == "短剧" || tn.endsWith("短剧")
    }

/**
 * 聚合搜索结果
 * 将相同标题、年份、类型的结果聚合到一起
 */
data class AggregatedSearchResult(
    val key: String,
    val title: String,
    val year: String,
    val type: String,  // "movie" 或 "tv"
    val cover: String,
    val episodeCounts: MutableMap<String, Int> = mutableMapOf(),  // 源名称 -> 集数
    val doubanIds: MutableMap<Long, Int> = mutableMapOf(),        // 豆瓣ID -> 出现次数
    val sourceNames: MutableList<String> = mutableListOf(),       // 所有来源
    val originalResults: MutableList<SearchResult> = mutableListOf()  // 原始结果
) {
    /**
     * 获取众数集数（出现最多的集数）
     */
    fun getModeEpisodeCount(): Int {
        if (episodeCounts.isEmpty()) return 1
        return episodeCounts.values
            .groupingBy { it }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key ?: 1
    }
    
    /**
     * 获取最可能的豆瓣 ID（出现次数最多的）
     */
    fun getBestDoubanId(): Long? {
        return doubanIds.maxByOrNull { it.value }?.key
    }
    
    /**
     * 转换为 VideoInfo 用于显示
     */
    fun toVideoInfo(): VideoInfo {
        val isShortDrama = originalResults.any { it.source == "hongguo" || it.source == "shortdrama" || it.sourceName.contains("精品短剧") }
        return VideoInfo(
            id = key,
            source = if (isShortDrama) "hongguo" else (originalResults.firstOrNull()?.source ?: ""),
            title = title,
            sourceName = if (isShortDrama) "精品短剧" else sourceNames.joinToString(", "),
            year = year,
            cover = cover,
            index = 0,
            totalEpisodes = getModeEpisodeCount(),
            playTime = 0,
            totalTime = 0,
            saveTime = System.currentTimeMillis(),
            searchTitle = title,
            doubanId = getBestDoubanId()?.toString()
        )
    }
}

/**
 * 标题匹配归一化：删去全部空白字符（含半角/全角空格）与括号符号后比较。
 * 使「钢铁侠」与「钢铁 侠」视为同一标题；
 * 也使「海贼王(真人版)」与「海贼王 真人版」视为同一标题 ——
 * 豆瓣标题习惯给副标题加括号，采集站习惯用空格或不加，不归一化会导致
 * 「豆瓣能搜到、点进去 0 个源」。所有标题相等判断都应走这里。
 */
fun normalizeTitleForMatch(title: String): String =
    title.replace(Regex("[\\s\\u3000]+"), "")
        .replace(Regex("[()（）\\[\\]【】｛｝{}]"), "")

/**
 * 抹掉「第一季」标记。
 *
 * 惯例：采集站里没有季数标注的条目就是第一季（如豆瓣「海贼王(真人版) 第一季」
 * 对应站上「海贼王 真人版」）。若不做这层等价，「第一季」三个字会直接导致 0 个源。
 * 第二季及以后**必须**保留季数，否则会把不同季的源串到一起。
 * 入参须是已经过 [normalizeTitleForMatch] 的字符串（无空格、无括号）。
 */
fun stripFirstSeasonMark(normalizedTitle: String): String =
    normalizedTitle
        .replace(Regex("第[1一]季"), "")
        .replace(Regex("(?i)season1(?![0-9])"), "")

/**
 * 两个标题归一化后是否相同（「第一季」与无季标注等价，第二季起严格区分）。
 */
fun titlesMatch(a: String, b: String): Boolean =
    stripFirstSeasonMark(normalizeTitleForMatch(a)) ==
        stripFirstSeasonMark(normalizeTitleForMatch(b))

/**
 * 生成聚合键
 */
fun SearchResult.generateAggregateKey(): String {
    if (isStrictShortDramaSource) {
        return "${normalizeTitleForMatch(title)}_shortdrama"
    }
    val episodeCount = episodes.size.coerceAtLeast(1)
    val type = if (episodeCount > 1) "tv" else "movie"
    // 标题去空格后参与聚合键，使仅空格不同的标题聚合到同一组（展示仍用原始标题）
    return "${normalizeTitleForMatch(title)}_${year}_$type"
}

/**
 * 聚合搜索结果
 */
fun aggregateSearchResults(results: List<SearchResult>): List<AggregatedSearchResult> {
    val aggregatedMap = mutableMapOf<String, AggregatedSearchResult>()
    
    for (result in results) {
        val key = result.generateAggregateKey()
        val episodeCount = result.episodes.size.coerceAtLeast(1)
        val type = if (episodeCount > 1) "tv" else "movie"
        
        val aggregated = aggregatedMap.getOrPut(key) {
            AggregatedSearchResult(
                key = key,
                title = result.title,
                year = result.year,
                type = type,
                cover = result.poster
            )
        }
        
        // 更新集数统计
        aggregated.episodeCounts[result.sourceName] = episodeCount
        
        // 更新豆瓣 ID 统计
        result.doubanId?.let { id ->
            aggregated.doubanIds[id] = (aggregated.doubanIds[id] ?: 0) + 1
        }
        
        // 添加来源（去重）
        if (result.sourceName !in aggregated.sourceNames) {
            aggregated.sourceNames.add(result.sourceName)
        }
        
        // 保存原始结果
        aggregated.originalResults.add(result)
        
        // 更新封面（优先使用有豆瓣 ID 的结果的封面）
        if (result.doubanId != null && aggregated.cover.isEmpty()) {
            aggregatedMap[key] = aggregated.copy(cover = result.poster)
        }
    }
    
    return aggregatedMap.values.toList()
}

/**
 * 将搜索结果转换为 VideoInfo
 */
fun SearchResult.toVideoInfo(): VideoInfo {
    return VideoInfo(
        id = id,
        source = source,
        title = title,
        sourceName = sourceName,
        year = year,
        cover = poster,
        index = 0,
        totalEpisodes = episodes.size.coerceAtLeast(1),
        playTime = 0,
        totalTime = 0,
        saveTime = System.currentTimeMillis(),
        searchTitle = title,
        doubanId = doubanId?.toString(),
        episodesTitles = episodesTitles
    )
}
