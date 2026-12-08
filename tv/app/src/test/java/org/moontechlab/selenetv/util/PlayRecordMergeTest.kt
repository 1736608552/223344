package org.moontechlab.selenetv.util

import org.moontechlab.selenetv.model.PlayRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「继续观看」按影片合并的回归测试（v2.9.16）。
 *
 * 现场：TV 端「继续观看」横轴上同一部剧重复出现 4~5 次。原因不是记录写重了，
 * 而是存储键是 source+id —— 一部剧在几个采集站各播一次就有几条记录，
 * 手机端渲染层按影片合并（history_grid.dart 的 _dedupeByMovie），TV 端没有。
 */
class PlayRecordMergeTest {

    private fun rec(
        source: String,
        id: String,
        title: String,
        searchTitle: String = "",
        saveTime: Long = 1_000L,
        index: Int = 1,
    ) = PlayRecord(
        id = id,
        source = source,
        title = title,
        sourceName = source,
        year = "2020",
        cover = "",
        index = index,
        totalEpisodes = 24,
        playTime = 100,
        totalTime = 2000,
        saveTime = saveTime,
        searchTitle = searchTitle,
    )

    // ---- A 组：同一部剧多源 → 一条，且取 saveTime 最新的那条当代表
    @Test
    fun `多源同剧合并为一条并取最新`() {
        val list = listOf(
            rec("moontv", "100", "盗墓笔记之怒海潜沙", "怒海潜沙&秦岭神树", saveTime = 100, index = 3),
            rec("hongguo", "777", "盗墓笔记之怒海潜沙", "怒海潜沙&秦岭神树", saveTime = 300, index = 7),
            rec("libvio", "42", "盗墓笔记之怒海潜沙", "怒海潜沙&秦岭神树", saveTime = 200, index = 5),
        )
        val out = PlayRecordMerge.mergeByTitle(list)
        assertEquals(1, out.size)
        assertEquals("hongguo", out[0].source)
        assertEquals(7, out[0].index) // 进度必须跟着最新的那条走
    }

    // ---- B 组：不同剧不能合并（同名不同剧靠 title 区分，不同 title 各自保留）
    @Test
    fun `不同剧各自保留`() {
        val list = listOf(
            rec("moontv", "1", "开端", saveTime = 10),
            rec("moontv", "2", "狂飙", saveTime = 20),
        )
        assertEquals(2, PlayRecordMerge.mergeByTitle(list).size)
    }

    // ---- C 组：title 空的老记录退回 searchTitle 合并
    @Test
    fun `title 为空时用 searchTitle 合并`() {
        val list = listOf(
            rec("moontv", "1", "", "庆余年", saveTime = 10),
            rec("hongguo", "9", "", "庆余年", saveTime = 20),
        )
        val out = PlayRecordMerge.mergeByTitle(list)
        assertEquals(1, out.size)
        assertEquals("hongguo", out[0].source)
    }

    // ---- D 组：两个标题都空 → 不误合并（各自一条）
    @Test
    fun `两个标题都空不合并`() {
        val list = listOf(
            rec("moontv", "1", "", "", saveTime = 10),
            rec("moontv", "2", "", "", saveTime = 20),
        )
        assertEquals(2, PlayRecordMerge.mergeByTitle(list).size)
    }

    // ---- E 组：尾部空格不影响合并（采集站标题常带空格）
    @Test
    fun `尾部空格归一`() {
        val list = listOf(
            rec("a", "1", "狂飙 ", saveTime = 10),
            rec("b", "2", " 狂飙", saveTime = 20),
        )
        val out = PlayRecordMerge.mergeByTitle(list)
        assertEquals(1, out.size)
        assertEquals(20L, out[0].saveTime)
    }

    // ---- F 组：结果按 saveTime 降序（最近看的排最前）
    @Test
    fun `结果按最近观看排序`() {
        val list = listOf(
            rec("a", "1", "A", saveTime = 100),
            rec("a", "2", "B", saveTime = 300),
            rec("a", "3", "C", saveTime = 200),
        )
        val out = PlayRecordMerge.mergeByTitle(list)
        assertEquals(listOf("B", "C", "A"), out.map { it.title })
    }

    // ---- G 组：删除要按组删干净（否则只删一张卡，刷新后卡片回来）
    @Test
    fun `同组记录全部返回用于删除`() {
        val list = listOf(
            rec("moontv", "100", "狂飙", saveTime = 100),
            rec("hongguo", "777", "狂飙", saveTime = 200),
            rec("libvio", "42", "狂飙", saveTime = 300),
            rec("moontv", "9", "开端", saveTime = 400),
        )
        val victims = PlayRecordMerge.sameGroup(list, "狂飙", "狂飙", "hongguo", "777")
        assertEquals(3, victims.size)
        assertTrue(victims.all { it.title == "狂飙" })
        // 不误伤别的剧
        assertTrue(victims.none { it.title == "开端" })
    }

    // ---- H 组：同 saveTime 不抖动（保留先出现的，避免列表反复重排抢焦点）
    @Test
    fun `同时间戳保持稳定`() {
        val list = listOf(
            rec("a", "1", "狂飙", saveTime = 100, index = 5),
            rec("b", "2", "狂飙", saveTime = 100, index = 9),
        )
        val out = PlayRecordMerge.mergeByTitle(list)
        assertEquals(1, out.size)
        assertEquals(5, out[0].index)
    }
}
