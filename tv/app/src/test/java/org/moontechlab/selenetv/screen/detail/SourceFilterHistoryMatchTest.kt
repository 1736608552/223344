package org.moontechlab.selenetv.screen.detail

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.moontechlab.selenetv.model.SearchResult

/**
 * v2.9.10 回归：历史 / 收藏入口的标题匹配必须是「宽松但不串片」。
 *
 * 实机现场（车机 / TV，2026-12-07）
 * ---------------------------------------------------------------------------
 * 从「历史记录」点开《盗墓笔记之怒海潜沙&秦岭神树》：
 *   · 播放源骨架屏转圈，`已检 12/21 站 · 命中 0 源`
 *   · 没有 hero 大海报，只剩右侧小竖图 + 空白渐变背景
 * 从「搜索」「剧集」点开同一部剧：秒出源、秒出大海报。
 *
 * 根因
 * ---------------------------------------------------------------------------
 * 播放记录里 `title` 存的是 **hero（豆瓣/TMDB）标题**（`PlayerLaunch.title`
 * = `state.heroInfo.title`），而采集站 `vod_name` 是另一套命名：
 *   记录：盗墓笔记之怒海潜沙&秦岭神树
 *   站点：怒海潜沙&秦岭神树
 * `SourceFilter.matchesByTitleYear` 归一化后**要求严格相等** → 站点返回的
 * 每一条都被丢弃 → `命中 0 源`；顺带 tier2（>=2 个源认同同一 doubanId）
 * 也不成立 → 拿不到豆瓣/TMDB 剧照 → 大海报消失。
 *
 * 本测试钉住三件事：
 *  1. 别名/前缀差异必须命中（否则历史页永远 0 源）
 *  2. 多段标题（& / ：/ 之）必须命中
 *  3. 短前缀包含关系**不得**命中（「龙餐馆」⊂「欢迎光临龙餐馆」比 0.43，
 *     这是历史上真实串过片的案例），年份不一致也不得命中
 */
class SourceFilterHistoryMatchTest {

    private fun result(title: String, year: String = "2019") = SearchResult(
        id = "1",
        title = title,
        source = "test",
        sourceName = "测试源",
        year = year,
    )

    @Test
    fun `副标题缺失 - 采集站省略前缀也要命中`() {
        // 记录里的 hero 标题带「盗墓笔记之」前缀，站点普遍不带
        assertTrue(
            SourceFilter.matchesHistory(
                result("怒海潜沙&秦岭神树"),
                "盗墓笔记之怒海潜沙&秦岭神树",
                "2019",
            )
        )
    }

    @Test
    fun `多段标题 - 分隔符切段后共同段命中`() {
        assertTrue(
            SourceFilter.matchesHistory(
                result("怒海潜沙&秦岭神树"),
                "盗墓笔记之怒海潜沙＆秦岭神树",
                "2019",
            )
        )
    }

    @Test
    fun `严格相等仍然命中`() {
        assertTrue(
            SourceFilter.matchesHistory(
                result("盗墓笔记之怒海潜沙&秦岭神树"),
                "盗墓笔记之怒海潜沙&秦岭神树",
                "2019",
            )
        )
    }

    @Test
    fun `第一季标记仍然等价`() {
        // 年份必须一致：matchesHistory 的年份校验优先于标题判据，
        // 年份不同时提前返回 false，会掩盖真正要测的「第一季」等价规则。
        assertTrue(
            SourceFilter.matchesHistory(
                result("海贼王真人版", "2023"),
                "海贼王(真人版) 第一季",
                "2023",
            )
        )
    }

    @Test
    fun `短前缀包含不得命中 - 龙餐馆历史串片案例`() {
        // 「龙餐馆」(3) ⊂ 「欢迎光临龙餐馆」(7)，长度比 0.43 < 0.6，必须拒绝。
        // 年份故意给成一致，确保是长度比判据在起作用、而不是年份把它挡掉。
        assertFalse(
            SourceFilter.matchesHistory(result("龙餐馆", "2024"), "欢迎光临龙餐馆", "2024")
        )
    }

    @Test
    fun `年份冲突不得命中`() {
        assertFalse(
            SourceFilter.matchesHistory(
                result("怒海潜沙&秦岭神树", "2024"),
                "盗墓笔记之怒海潜沙&秦岭神树",
                "2019",
            )
        )
    }

    @Test
    fun `无关标题不得命中`() {
        assertFalse(
            SourceFilter.matchesHistory(result("扫黑风暴"), "龙餐馆", "2021")
        )
    }

    @Test
    fun `同系列不同部不得命中 - 重启 vs 怒海潜沙`() {
        // 共同段有 2 个（盗墓笔记 / 秦岭神树），但彼此都不是对方的子集：
        // 一边多「怒海潜沙&」，一边多「重启」→ 必须拒绝（两段硬断点）。
        assertFalse(
            SourceFilter.matchesHistory(
                result("盗墓笔记之重启&秦岭神树", "2020"),
                "盗墓笔记之怒海潜沙&秦岭神树",
                "2020",
            )
        )
    }
}
