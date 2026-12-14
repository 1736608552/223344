package org.moontechlab.selenetv.screen.detail

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.moontechlab.selenetv.model.SearchResource
import org.moontechlab.selenetv.model.SearchResult
import org.moontechlab.selenetv.model.isShortDramaResource
import org.moontechlab.selenetv.model.isShortDramaSourceKey
import org.moontechlab.selenetv.model.isStrictShortDramaSource

/**
 * 常规影视（剧集/电影/动漫/综艺）搜源短剧隔离回归测试。
 *
 * 钉住两条底线：
 *  1. 红果/短剧专源、以及 CMS 返回的短剧分类（typeName = 短剧/微短剧）必须被拦截；
 *  2. 吸取 v2.9.41 教训：综合站正常影视（classType 含「短剧」「反转爽剧」、或站点名含综合词汇）绝不误杀。
 */
class ShortDramaIsolationTest {

    private fun result(
        title: String = "九门",
        source: String = "lzzy",
        sourceName: String = "量子资源",
        typeName: String? = "国产剧",
        classType: String? = null,
        year: String = "2025",
        doubanId: Long? = 12345L,
    ) = SearchResult(
        id = "1",
        title = title,
        source = source,
        sourceName = sourceName,
        typeName = typeName,
        classType = classType,
        year = year,
        doubanId = doubanId,
        episodes = listOf("https://example.com/1.m3u8"),
    )

    @Test
    fun `资源站判定识别专源且不误杀综合站`() {
        assertTrue(isShortDramaResource(SearchResource(key = "hongguo", name = "精品短剧", api = "https://a", from = "shortdrama")))
        assertTrue(isShortDramaResource(SearchResource(key = "sd_custom", name = "天天短剧", api = "https://b")))
        assertFalse(isShortDramaResource(SearchResource(key = "lzzy", name = "量子影视(电影电视剧短剧)", api = "https://c")))
    }

    @Test
    fun `精确拦截红果与CMS短剧分类条目`() {
        assertTrue(result(source = "hongguo", sourceName = "精品短剧", typeName = "短剧").isStrictShortDramaSource)
        assertTrue(result(source = "shortdrama", sourceName = "独立源", typeName = null).isStrictShortDramaSource)
        assertTrue(result(source = "ukzy", sourceName = "UK资源", typeName = "微短剧").isStrictShortDramaSource)
        assertTrue(result(source = "snzy", sourceName = "新浪资源", typeName = "爽文短剧").isStrictShortDramaSource)
    }

    @Test
    fun `不误杀classType含题材标签的常规影视`() {
        val dramaWithTag = result(typeName = "国产剧", classType = "剧情,反转爽剧,短剧,现代都市")
        val anime = result(title = "凡人修仙传", typeName = "国产动漫", classType = "奇幻,短剧")
        val variety = result(title = "奔跑吧", typeName = "大陆综艺", classType = "真人秀")
        val movie = result(title = "流浪地球", typeName = "科幻片", classType = "科幻")

        assertFalse(dramaWithTag.isStrictShortDramaSource)
        assertFalse(anime.isStrictShortDramaSource)
        assertFalse(variety.isStrictShortDramaSource)
        assertFalse(movie.isStrictShortDramaSource)
    }

    @Test
    fun `常规详情过滤与历史投票池排除短剧源`() {
        val normal = result(source = "lzzy", typeName = "国产剧", doubanId = 12345L)
        val hongguo = result(source = "hongguo", sourceName = "精品短剧", typeName = "短剧", doubanId = null)
        val cmsShort = result(source = "bfzy", sourceName = "暴风资源", typeName = "短剧", doubanId = 99999L)

        // 常规入口在检查 isStrictShortDramaSource 后只留下 normal
        val accepted = listOf(normal, hongguo, cmsShort)
            .filter { !it.isStrictShortDramaSource && SourceFilter.matchesContent(it, "12345", "九门", "2025") }
        assertTrue(accepted.size == 1 && accepted.first().source == "lzzy")

        // 历史投票池也排除短剧源，防止同名短剧污染 doubanId 投票
        val pool = DetailSourceResolver.historyVotePool(
            results = listOf(normal, hongguo, cmsShort),
            source = "lzzy",
            id = "1",
            title = "九门",
            searchTitle = "九门",
            year = "2025",
        )
        assertTrue(pool.size == 1 && pool.first().source == "lzzy")
    }

    @Test
    fun `首页热门短剧与历史短剧入口不可被常规短剧隔离误伤`() {
        assertTrue(isShortDramaSourceKey("hongguo"))
        assertTrue(isShortDramaSourceKey("shortdrama"))
        assertTrue(isShortDramaSourceKey("__shortdrama__"))
        assertFalse(isShortDramaSourceKey("lzzy"))
        assertFalse(isShortDramaSourceKey("douban"))
    }
}
