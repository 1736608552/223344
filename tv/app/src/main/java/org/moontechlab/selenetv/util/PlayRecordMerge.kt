package org.moontechlab.selenetv.util

import org.moontechlab.selenetv.model.PlayRecord

/**
 * 「继续观看」按影片合并（纯函数，可单测）。
 *
 * 为什么需要它
 * ---------------------------------------------------------------------------
 * 播放记录的存储键是 `source + id`（LocalStore 的 play_records 是 Map，
 * LocalUserDataRepository.upsertPlayRecord 用 `source+id` 拼 key）。
 * 这本身是对的 —— 每条记录必须能唯一定位到「某个采集站的某个 vod_id」，
 * 否则从历史点进去无法直取源、无法续播。
 *
 * 但**展示**不能直接用这个键：同一部剧在 3 个采集站各播一次，就落 3 条记录，
 * 「继续观看」横轴上同一部剧重复出现 3、4 次。手机端在渲染层解决了这件事
 * （`lib/widgets/history_grid.dart` 的 `_dedupeByMovie`，按影片分组、每组取
 * saveTime 最新那条当代表卡片），TV 端一直没做这一步 —— 这是「TV 端播放历史
 * 特别多」的直接原因，不是记录本身写重了。
 *
 * 为什么 TV 端用 title 而不是 searchTitle 当合并键
 * ---------------------------------------------------------------------------
 * 两个字段在不同端的含义正好相反（v2.9.10 起）：
 *
 *   手机端记录：title = 当前采集站标题（换源就变），
 *               searchTitle = 详情页带下来的稳定回查词
 *               → 用 searchTitle 合并
 *
 *   TV 端记录：  title = hero（豆瓣/TMDB）标题，跨源稳定，
 *               searchTitle = 当前采集站 vod_name（换源就变，专供历史→详情回查）
 *               → 用 title 合并
 *
 * 合并键必须是「跨源稳定的那个字段」，所以这里优先 title，title 为空的
 * 老记录退回 searchTitle，两者都空的按 source+id 各算一条（不误合并）。
 *
 * 语义边界
 * ---------------------------------------------------------------------------
 * 只合并展示，**不动存储**：详情页的「迁移记录」、续播进度、多源切换都依赖
 * 原始 source+id 键，删掉任何一条都会破坏续播。合并结果只是列表里的一张卡片。
 */
object PlayRecordMerge {

    /**
     * 合并键。title 优先（跨源稳定），其次 searchTitle，都空则退化为唯一键。
     *
     * 全部归一化到 trim：采集站常在标题尾部带空格 / 全角空格，
     * 不 trim 会让「同一部剧」因为一个尾随空格分成两组。
     */
    fun groupKey(title: String, searchTitle: String, source: String, id: String): String {
        val t = title.trim()
        if (t.isNotEmpty()) return "t:$t"
        val s = searchTitle.trim()
        if (s.isNotEmpty()) return "s:$s"
        // 两个标题都没有：不与他人合并（否则一堆空标题会被合成一条）
        return "k:$source+$id"
    }

    fun groupKey(record: PlayRecord): String =
        groupKey(record.title, record.searchTitle, record.source, record.id)

    /**
     * 按影片合并：同一组只留 saveTime 最新的一条，结果按 saveTime 降序。
     *
     * 稳定性：同 saveTime 时保留先出现的（`>=` 才替换），避免列表在两次
     * 刷新之间来回抖动 —— HomeTab 用 `newRecords != playRecords` 判断是否
     * 重新赋值，抖动会让 LazyRow 的 focusRestorer 把焦点弹回第一张卡片。
     */
    fun mergeByTitle(records: Collection<PlayRecord>): List<PlayRecord> {
        val best = LinkedHashMap<String, PlayRecord>()
        for (r in records) {
            val k = groupKey(r)
            val cur = best[k]
            if (cur == null || r.saveTime > cur.saveTime) best[k] = r
        }
        return best.values.sortedByDescending { it.saveTime }
    }

    /**
     * 与 [target] 同属「一部影片」的全部记录（含 target 自己）。
     *
     * 用于删除：用户看到的是一张「剧」的卡片，长按删除就应当把这部剧从
     * 历史里彻底去掉。只删一张卡对应的那一条，其余源的同名记录还在，
     * 下次刷新卡片又会回来 —— 那是比「多条历史」更糟的体验。
     */
    fun sameGroup(
        records: Collection<PlayRecord>,
        title: String,
        searchTitle: String,
        source: String,
        id: String,
    ): List<PlayRecord> {
        val key = groupKey(title, searchTitle, source, id)
        return records.filter { groupKey(it) == key }
    }
}
