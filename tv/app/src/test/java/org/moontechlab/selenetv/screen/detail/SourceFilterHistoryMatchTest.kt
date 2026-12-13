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

    private fun result(title: String, year: String = "2019", doubanId: Long? = null) = SearchResult(
        id = "1",
        title = title,
        source = "test",
        sourceName = "测试源",
        year = year,
        doubanId = doubanId,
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

    // ===== v2.9.24：用户反馈「历史里点《九门》打开变成别的影片」 =====

    @Test
    fun `2 字标题不得被包含规则串片 - 九门 vs 老九门`() {
        // 「九门」(2) ⊂ 「老九门」(3)，长度比 20/18 → 旧规则通过，于是《老九门》的源
        // 被当成《九门》的源混进详情页，tier2 投票再把 hero 换成《老九门》。
        // 2 字标题没有省略前后缀的空间，必须严格相等。
        // 年份留空：很多聚合结果 year 为空，年份判据此时不生效，正好验证标题判据本身。
        assertFalse(
            SourceFilter.matchesHistory(result("老九门", ""), "九门", "")
        )
    }

    @Test
    fun `ID 不再参与判定 - 片名相同即命中 v2-9-31 回退`() {
        // v2.9.24 的「双方带 ID 只认 ID」因采集站 vod_douban_id 错填率高，
        // 把片名正确的源整批踢掉（电视实测只剩 4 源）。回退 22 版后
        // ID 不再看，九门 == 九门 照常命中。
        assertTrue(
            SourceFilter.matchesHistory(
                result("九门", "", doubanId = 111),
                "九门",
                "",
                anchorDoubanId = "222",
            )
        )
    }

    @Test
    fun `ID 不再救场 - 片名与年份不符仍拒绝 v2-9-31 回退`() {
        // 22 版语义：ID 只留给投票池用，源列表过滤不因 ID 相同而放宽。
        // 老九门2016(2016) vs 九门(2026)：年份冲突 + 2 字补丁，双重拒绝。
        assertFalse(
            SourceFilter.matchesHistory(
                result("老九门2016", "2016", doubanId = 222),
                "九门",
                "2026",
                anchorDoubanId = "222",
            )
        )
    }

    // ===== v2.9.32：21 条订阅源实测审计后的两条窄补丁 =====
    // 审计脚本对 20 站真实 API 数据逐条回放判定体，取证见
    // 云初令 9/9 全命中、庆余年 7/8、九门 3/9，三组零串剧。

    @Test
    fun `补丁A - 连载年份尾缀与开播年等价`() {
        // 实锤：魔都源《庆余年第一季》vod_year="2019–"（连载标记），
        // 旧版整串严格相等直接拒 —— 标题全对、就差一个破折号。
        assertTrue(
            SourceFilter.matchesHistory(
                result("庆余年第一季", "2019–"),
                "庆余年",
                "2019",
            )
        )
    }

    @Test
    fun `补丁A - 年份区间取开播年比较`() {
        // 「2019-2024」区间写法主年份是开播年 2019。
        assertTrue(
            SourceFilter.matchesHistory(
                result("怒海潜沙&秦岭神树", "2019-2024"),
                "盗墓笔记之怒海潜沙&秦岭神树",
                "2019",
            )
        )
        // 反向：锚 2024 时区间开播年 2019 不相等，仍然拒绝。
        assertFalse(
            SourceFilter.matchesHistory(
                result("怒海潜沙&秦岭神树", "2019-2024"),
                "盗墓笔记之怒海潜沙&秦岭神树",
                "2024",
            )
        )
    }

    @Test
    fun `补丁B - 标题拼接锚年写法命中 九门2026`() {
        // 实锤：红牛/金鹰/光速/豪华写成「九门(2026)」（归一化去括号后
        // 就是「九门」+「2026」拼接），非凡写成裸「九门2026」。
        // 条件三重：拼接精确等式 + 条目年份 4 位 + 与锚年一致。
        assertTrue(
            SourceFilter.matchesHistory(
                result("九门(2026)", "2026"),
                "九门",
                "2026",
            )
        )
        assertTrue(
            SourceFilter.matchesHistory(
                result("九门2026", "2026"),
                "九门",
                "2026",
            )
        )
    }

    @Test
    fun `补丁B反例 - 条目年份为空不得借拼接放行`() {
        // 空年份时 resultYear 为 null，拼接等价不成立 → 2 字补丁继续兜底。
        assertFalse(
            SourceFilter.matchesHistory(
                result("九门2026", ""),
                "九门",
                "2026",
            )
        )
    }

    @Test
    fun `补丁B反例 - 同名不同年仍拒绝`() {
        // 实锤：360/u酷88/非凡/魔都/豪华都有《九门》(2021)——真实存在的
        // 另一部同名剧。年份 2021 ≠ 锚年 2026，yearsCompatible 直接拒。
        assertFalse(
            SourceFilter.matchesHistory(
                result("九门(2021)", "2021"),
                "九门",
                "2026",
            )
        )
    }

    @Test
    fun `补丁B反例 - 真名带数字不满足拼接等式`() {
        // 「老九门」≠「九门」+「2026」，拼接等式不成立，年份空时 2 字补丁拒绝。
        assertFalse(
            SourceFilter.matchesHistory(
                result("老九门", ""),
                "九门",
                "2026",
            )
        )
    }

    // ===== v2.9.33：分类入口（剧集/电影/动漫/综艺 → Douban 入口）对齐宽判定 =====
    // 实锤：剧集分类点开《云初令》只剩 2 源 —— 9 站里红牛/金鹰/光速/豪华/最大新
    // 五站 vod_douban_id 填 0（占位），longOrNull 把 0 当真 ID，matchesContent
    // 里 "0" != "37069655" 走 else false 整批踢。解析层归一 + null 分支改宽判定。

    private fun doubanResult(title: String, year: String, doubanId: Long?) = result(title, year, doubanId)

    @Test
    fun `分类入口 - 站方未填ID按宽判定命中`() {
        // 解析层把 vod_douban_id=0 归一为 null 后，条目走 matchesHistory 宽判定：
        // 云初令(2026) + 锚 云初令(2026) → 严格相等命中。
        assertTrue(
            SourceFilter.matchesContent(
                doubanResult("云初令", "2026", null),
                "37069655", "云初令", "2026",
            )
        )
    }

    @Test
    fun `分类入口 - 豆瓣命名鸿沟宽判定命中`() {
        // 豆瓣《盗墓笔记之怒海潜沙&秦岭神树》vs 站上《怒海潜沙&秦岭神树》：
        // 旧 null 分支严格相等 → 0 源（历史入口 v2.9.10 炸过的同一现场），
        // 宽判定互相包含（比值 9/14 >= 0.6）→ 命中。
        assertTrue(
            SourceFilter.matchesContent(
                doubanResult("怒海潜沙&秦岭神树", "2019", null),
                "30189123", "盗墓笔记之怒海潜沙&秦岭神树", "2019",
            )
        )
    }

    @Test
    fun `分类入口 - 真ID相等强命中`() {
        // u酷88/非凡/魔都/360 填了 37069655 → ID 强命中，标题宽松校验过。
        assertTrue(
            SourceFilter.matchesContent(
                doubanResult("云初令", "2026", 37069655),
                "37069655", "云初令", "2026",
            )
        )
    }

    @Test
    fun `分类入口 - 错误ID仍拒绝`() {
        // 站方错填 ID（扫黑风暴错配龙餐馆类）→ ID 不等 + 标题/年份全不符 → 拒。
        assertFalse(
            SourceFilter.matchesContent(
                doubanResult("老九门2016", "2016", 222L),
                "37069655", "九门", "2026",
            )
        )
    }

    @Test
    fun `分类入口 - 宽判定反例仍拒绝`() {
        // null 分支走宽判定后，2 字补丁/年份闸门依然生效：
        // 站方未填 ID 的《老九门》不得借宽判定混进《九门》。
        assertFalse(
            SourceFilter.matchesContent(
                doubanResult("老九门", "", null),
                "37069655", "九门", "2026",
            )
        )
    }
}
