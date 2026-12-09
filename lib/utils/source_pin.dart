import 'package:luna_tv/models/search_result.dart';

/// 入口「确定源」判定与选择（纯函数，可离线断言）。
///
/// ## 为什么需要它
///
/// 播放页有两种入口：
///
/// | 入口 | 携带的信息 | 打开方式 |
/// |---|---|---|
/// | 详情页 / 剧集列表 | 一个 `SearchResult`，含确定的 `source + id` | 直接选中该条 → **永远是同一部片** |
/// | 历史 / 收藏 / 继续观看 | `PlayRecord`，只有 `title`（hero）+ `searchTitle`（采集站标题） | 拿标题**重新跨源搜索** → 可能落到别的片 |
///
/// 用户报的「历史里点《九门》打开变成别的影片、从剧集里打开却是对的」，根因就在第二行：
///
/// 1. `bySource` 是按 `source` 聚合的，同一采集站里若同时命中《九门》《老九门》《九门提督》，
///    只有「集数最多的那条」留下来 —— 可能不是用户点的那部；
/// 2. 原采集站本次搜索没命中（改过名 / 挂了 / 限流）时，代码回退成 `mergedNow.first`，
///    那是「本次搜到的第一个源」，与用户点的片毫无关系；
/// 3. 标题过滤（`SearchResultRanker.pickPlayableSources`）按 `searchTitle` 算相似度，
///    采集站改过名后会把自己的正确结果过滤掉，只留下标题长得像的其他片子。
///
/// 修法不是调阈值，而是**把入口自带的 source + id 钉死**：先直取这一条，它不参与标题过滤、
/// 同源聚合时无条件胜出、自动选中时必须 id 也对上。只有直取失败（源真的不可用）才退回标题搜索，
/// 并且要留下日志，让「回退到了别的片」这件事可追溯，而不是静默发生。
class SourcePin {
  /// 入口携带的信息是否足以钉死一条源。
  ///
  /// `douban` / `bangumi` 是内容库条目（没有采集站 vod_id），短剧走红果直连，
  /// 这三类都不该进跨源搜索，也就不存在「钉死某条采集源」。
  static bool canPin(String source, String id) {
    final s = source.trim();
    final i = id.trim();
    if (s.isEmpty || i.isEmpty) return false;
    if (s == 'douban' || s == 'bangumi') return false;
    if (s == 'hongguo' || s == 'shortdrama' || s == '__shortdrama__') return false;
    return true;
  }

  /// 这一条是否就是入口钉死的那一条（source 与 id 都必须相同）。
  static bool isPinned(SearchResult r, String? source, String? id) {
    if (source == null || id == null) return false;
    if (source.isEmpty || id.isEmpty) return false;
    return r.source == source && r.id == id;
  }

  /// 在候选里挑出钉死的那条。
  ///
  /// **只对上 source、id 不同的一律不认** —— 那正是「同一采集站里的另一部片」，
  /// 也正是用户报的错片形态。所以这里传入 id 时绝不退让成「同 source 的第一条」。
  static SearchResult? pick(List<SearchResult> list, String? source, String? id) {
    if (source == null || source.isEmpty) return null;
    for (final r in list) {
      if (r.source != source) continue;
      if (id != null && id.isNotEmpty && r.id != id) continue;
      return r;
    }
    return null;
  }
}
