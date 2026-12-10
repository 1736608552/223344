package org.moontechlab.selenetv.screen.detail

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.9.29 回归：锚点（入口 source+id）必须先自证片名，再落地。
 *
 * 现场（TV，2026-12-10 13:29 起，logcat `-s DetailAnchor`）
 * ---------------------------------------------------------------------------
 * ```
 * 历史入口锚定 doubanId=36455035（source=ukuapi88 id=69775 vod=ONE DAY 平安夜的风波）
 * tier2 改判为锚点 doubanId=36455035（原为 37925780）
 * doubanId=36455035（来源：锚点）与入口标题「提欧奥特曼」不符，已丢弃 hero
 * ```
 * 三例同构：
 *   入口「提欧奥特曼」      → ukuapi88/69775  → vod「ONE DAY 平安夜的风波」
 *   入口「武林外传动画版」  → lzi/88438      → vod「为爱所困」
 *   入口「家业」            → huyaapi/109047 → vod「星际杀手」
 *
 * 根因
 * ---------------------------------------------------------------------------
 * `anchorDoubanId` 落地时**不校验片名**，随即无条件覆盖 tier2 投票结果
 * （日志第二行「原为 37925780」就是被顶掉的投票值）。覆盖完之后 5B 才做末端自证，
 * 发现不对 → `details = null`。净效果：从「可能正确的海报」退化成「没有海报」。
 *
 * 另一处漏点是末端自证用的 `titleOverlaps`（裸 `contains`）：
 * `"九门2026".contains("九门")` 为 true，于是「九门 → 九门2026」这种近名错配会**被放行**，
 * 错海报直接上屏 —— 这是 v2.9.28 实测里「小概率仍串」的来源。
 *
 * 本测试钉住三件事
 * ---------------------------------------------------------------------------
 *  1. 三例现场数据在 [SourceFilter.titlesLookSame] 下必须全部为 false
 *  2. 近名带后缀（九门 / 九门2026）、2 字包含（九门 / 老九门）必须为 false
 *  3. 合法差异（前后缀省略、季标记）必须为 true —— 修复不能把正常记录一起杀掉
 *  4. 反向自证：裸 `contains` 口径确实会放行「九门2026」，钉死旧行为
 */
class AnchorSelfProofTest {

    // ── 1. 三例现场 ────────────────────────────────────────────────────────────

    @Test
    fun `现场一：提欧奥特曼 vs ONE DAY 平安夜的风波`() {
        assertFalse(
            SourceFilter.titlesLookSame("提欧奥特曼", "ONE DAY 平安夜的风波"),
        )
    }

    @Test
    fun `现场二：武林外传动画版 vs 为爱所困`() {
        assertFalse(SourceFilter.titlesLookSame("武林外传动画版", "为爱所困"))
    }

    @Test
    fun `现场三：家业 vs 星际杀手`() {
        assertFalse(SourceFilter.titlesLookSame("家业", "星际杀手"))
    }

    // ── 2. 近名 / 短标题 ──────────────────────────────────────────────────────

    @Test
    fun `九门 与 九门2026 不是同一部 —— 裸 contains 会放行，这正是 v2-9-28 的漏点`() {
        // titlesLookSame 拦得住（短方 2 字 + 分段无交集）
        assertFalse(SourceFilter.titlesLookSame("九门", "九门2026"))
        // 旧口径（titleOverlaps 的裸 contains）确实放行 —— 钉死旧行为
        assertTrue("九门2026".contains("九门"))
    }

    @Test
    fun `九门 与 老九门 不是同一部`() {
        assertFalse(SourceFilter.titlesLookSame("九门", "老九门"))
    }

    @Test
    fun `龙餐馆 与 欢迎光临龙餐馆 长度比不足，不是同一部`() {
        assertFalse(SourceFilter.titlesLookSame("龙餐馆", "欢迎光临龙餐馆"))
    }

    // ── 3. 合法差异必须放行 ──────────────────────────────────────────────────

    @Test
    fun `采集站省略系列前缀仍判同一部`() {
        assertTrue(
            SourceFilter.titlesLookSame(
                "盗墓笔记之怒海潜沙&秦岭神树",
                "怒海潜沙&秦岭神树",
            ),
        )
    }

    @Test
    fun `第一季标记与全角空格归一后判同一部`() {
        assertTrue(SourceFilter.titlesLookSame("九门 第一季", "九门"))
    }

    @Test
    fun `完全同名判同一部`() {
        assertTrue(SourceFilter.titlesLookSame("提欧奥特曼", "提欧奥特曼"))
    }

    // ── 4. 空值安全 ──────────────────────────────────────────────────────────

    @Test
    fun `任一边为空一律不认，不允许空串放行`() {
        assertFalse(SourceFilter.titlesLookSame("", "九门"))
        assertFalse(SourceFilter.titlesLookSame("九门", ""))
        assertFalse(SourceFilter.titlesLookSame("   ", "九门"))
    }
}
