package org.moontechlab.selenetv.screen.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.moontechlab.selenetv.model.SearchResult

/**
 * v2.9.28 回归：历史 / 收藏入口的 hero 身份投票，必须在**收敛后的池**里进行。
 *
 * 现场（TV，2026-12-10，用户反馈）
 * ---------------------------------------------------------------------------
 * 「历史里面《九门》打开后变成其他影片了，但是剧集里面打开是对的。」
 *
 * 根因
 * ---------------------------------------------------------------------------
 * `tier2DoubanId(rawResults)` 选的是「票数最高的 doubanId」，而 History 入口的
 * rawResults 是**标题搜索返回的全集**（几十个站），混进同名片/近名片是常态。
 *
 * 上游 v1.4.6 有硬门槛 `filter { it.value >= 2 }`（无单票 fallback），
 * v2.8.16（8e8d272）为修「历史页转圈」把它改成 `strong ?: fallback` —— 门槛被拆。
 * 于是全集里只要**任意一条**异质片的结果带了 doubanId，它就能当选 hero。
 * 剧集入口走 SearchAggregate 快照（`agg.originalResults`，池子天然同组），所以不串。
 *
 * 本测试钉住四件事
 * ---------------------------------------------------------------------------
 *  1. 收敛池只收「source+id 命中」或「标题严格等价（且年份不冲突）」的结果
 *  2. 「九门」与「老九门」在定身份时**不等价**（包含匹配只属于源列表，不属于身份判定）
 *  3. 收敛后，异质片的高票 doubanId 不参与投票，同名池的 ID 胜出
 *  4. 收敛前（全集直投）确实会投给异质片 —— 钉死旧行为，防止「修复被悄悄回退后测试仍然绿」
 */
class HistoryVotePoolTest {

    private fun r(
        source: String,
        id: String,
        title: String,
        year: String = "2024",
        doubanId: Long? = null,
    ) = SearchResult(
        id = id,
        title = title,
        source = source,
        sourceName = source,
        year = year,
        doubanId = doubanId,
    )

    private fun pool(
        results: List<SearchResult>,
        source: String = "srcA",
        id: String = "100",
        title: String = "九门",
        searchTitle: String = "九门",
        year: String = "2024",
    ) = DetailSourceResolver.historyVotePool(
        results = results,
        source = source,
        id = id,
        title = title,
        searchTitle = searchTitle,
        year = year,
    )

    @Test
    fun `入口 source+id 命中且片名可自证时无条件入池，年份不否决`() {
        // source+id 就是身份，年份可能有历史偏差 → 不参与否决；但片名要能自证同一部。
        val entry = r("srcA", "100", "九门", year = "1999", doubanId = 111)
        val got = pool(listOf(entry), year = "2024")
        assertEquals(1, got.size)
        assertEquals("srcA+100", sourceKey(got[0]))
    }

    @Test
    fun `入口 source+id 命中但片名不符时不得入池（v2.9.29）`() {
        // 现场日志（v2.9.28 装包，2026-12-10 13:29）：
        //   入口「提欧奥特曼」 → ukuapi88/69775 → 直取返回「ONE DAY 平安夜的风波」
        // 这条 source+id 带着**错片的 doubanId**（36455035），旧逻辑无条件入池，
        // 单票 fallback 会让它当选 hero → 5B 自证失败 → hero 全丢。
        // 正确做法是：片名对不上就整条丢掉，改走标题匹配。
        val wrong = r("srcA", "100", "ONE DAY 平安夜的风波", year = "2024", doubanId = 36455035)
        assertTrue(
            pool(listOf(wrong), title = "提欧奥特曼", searchTitle = "提欧奥特曼").isEmpty(),
        )
    }

    @Test
    fun `近名带后缀的片也不得靠 source+id 混进投票池 —— 九门 与 九门2026`() {
        // v2.9.28 的漏点：source+id 短路 + 裸 contains，会把「九门2026」当成「九门」。
        //   若这条恰好是记录里的 source+id，错 doubanId 直接进池并单票当选。
        val suffix = r("srcA", "100", "九门2026", year = "2024", doubanId = 8888)
        assertTrue(pool(listOf(suffix), title = "九门", searchTitle = "九门").isEmpty())
    }

    @Test
    fun `标题严格等价入池`() {
        val same = r("srcB", "200", "九门", year = "2024", doubanId = 222)
        val got = pool(listOf(same))
        assertEquals(1, got.size)
        assertEquals("srcB+200", sourceKey(got[0]))
    }

    @Test
    fun `两字包含不得用于定身份 —— 九门 与 老九门 不等价`() {
        val other = r("srcC", "300", "老九门", year = "2024", doubanId = 333)
        // v2.9.24 已把这条规则加进源列表（matchesHistory 拒绝），但当时的投票池没同步 ——
        //   源列表干净了、hero 却还能被《老九门》的 doubanId 顶掉，这就是本次串剧的形态。
        assertFalse(SourceFilter.matchesHistory(other, "九门", "2024"))
        assertTrue(pool(listOf(other)).isEmpty())
    }

    @Test
    fun `未知年份不做否决`() {
        val unknown = r("srcI", "900", "九门", year = "未知", doubanId = 999)
        assertEquals(1, pool(listOf(unknown), year = "2024").size)
    }

    @Test
    fun `年份冲突不入池`() {
        val sameTitleOtherYear = r("srcD", "400", "九门", year = "1998", doubanId = 444)
        assertTrue(pool(listOf(sameTitleOtherYear), year = "2024").isEmpty())
    }

    @Test
    fun `年份任一方为空时不做否决`() {
        val unknownYear = r("srcE", "500", "九门", year = "", doubanId = 555)
        assertEquals(1, pool(listOf(unknownYear), year = "2024").size)
        val entryYearBlank = r("srcF", "600", "九门", year = "2024", doubanId = 666)
        assertEquals(1, pool(listOf(entryYearBlank), year = "").size)
    }

    @Test
    fun `无关片不入池`() {
        val unrelated = r("srcG", "700", "扫黑风暴", year = "2024", doubanId = 777)
        assertTrue(pool(listOf(unrelated)).isEmpty())
    }

    @Test
    fun `searchTitle 也参与标题匹配`() {
        // 记录里 title 存的是 hero 标题，searchTitle 才是采集站命名
        val bySearchTitle = r("srcH", "800", "九门", year = "2024", doubanId = 888)
        val got = pool(
            listOf(bySearchTitle),
            title = "九门之湘西密藏",
            searchTitle = "九门",
        )
        assertEquals(1, got.size)
    }

    @Test
    fun `收敛后投票：异质片五票不参与，同名池的 ID 胜出`() {
        val results = listOf(
            r("srcA", "100", "九门", year = "2024", doubanId = 9001),
            r("srcB", "200", "九门", year = "2024", doubanId = 9001),
            // 异质片：名字相近、源更多、doubanId 填得更齐
            r("bad1", "901", "老九门", year = "2016", doubanId = 6666),
            r("bad2", "902", "老九门", year = "2016", doubanId = 6666),
            r("bad3", "903", "老九门", year = "2016", doubanId = 6666),
            r("bad4", "904", "老九门", year = "2016", doubanId = 6666),
            r("bad5", "905", "老九门", year = "2016", doubanId = 6666),
        )
        assertEquals("9001", DetailSourceResolver.tier2DoubanId(pool(results)))
    }

    @Test
    fun `旧行为自证：全集直投会把 hero 送给异质片`() {
        val results = listOf(
            r("srcA", "100", "九门", year = "2024"),
            r("bad1", "901", "老九门", year = "2016", doubanId = 6666),
            r("bad2", "902", "老九门", year = "2016", doubanId = 6666),
        )
        // 不收敛 → 异质片 2 票 strong 胜出（这就是串剧）
        assertEquals("6666", DetailSourceResolver.tier2DoubanId(results))
        // 收敛 → 只剩入口那条且它没有 doubanId → 不投票，hero 用源自身信息
        assertNull(DetailSourceResolver.tier2DoubanId(pool(results)))
    }

    @Test
    fun `池内全员无有效 doubanId 时返回 null`() {
        val results = listOf(
            r("srcA", "100", "九门", year = "2024"),
            r("srcB", "200", "九门", year = "2024"),
        )
        assertNull(DetailSourceResolver.tier2DoubanId(pool(results)))
        assertFalse(pool(results).isEmpty())
    }
}
