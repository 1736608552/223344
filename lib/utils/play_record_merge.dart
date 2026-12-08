import 'package:luna_tv/models/play_record.dart';

/// 播放记录的**展示合并**（手机端）。
///
/// 与 TV 端 `util/PlayRecordMerge.kt`（v2.9.16）是**同一套规则**，两端必须
/// 完全一致：同一份云端历史在两端的卡片数量、代表源、删除范围都要一样。
///
/// ## 为什么合并键是 `title` 而不是 `searchTitle`
///
/// v2.9.17 起两端记录字段语义统一（对齐 TV 自 v2.9.10 的写法）：
///
/// | 字段 | 含义 | 是否随换源变化 |
/// |---|---|---|
/// | `title` | 跨源稳定的剧名：豆瓣 / TMDB / 聚合卡片标题（hero） | **不变** ✅ |
/// | `searchTitle` | 当前采集站的 `vod_name` | 换源就变 |
///
/// 所以：
///   · 合并键 → `title`（跨源稳定，一部剧一张卡）
///   · 历史 → 详情回查 → `searchTitle`（必须能定位到「某个采集站的某个 vod_id」）
///
/// 反过来（用 `searchTitle` 合并）会造成「换过源的剧永远合不上」——这正是
/// v2.9.16 之前手机端的历史问题：同一部剧在几个站各播一次就有几张卡。
class PlayRecordMerge {
  /// 无标题记录的键前缀。不能直接用 `source+id` 当键：真实剧名恰好叫
  /// `xx+yy` 时会被误合并。
  static const String _noTitlePrefix = '#noTitle:';

  /// 合并键：`title` → `searchTitle` → `source+id`。
  ///
  /// 三级兜底的原因：老记录（v2.9.17 之前写入）的 `title` 是采集站标题、
  /// `searchTitle` 也是采集站标题，两个都空的情况只出现在极早期的脏数据里，
  /// 用 `source+id` 让它独立成卡，绝不把一堆空标题合成一张。
  static String groupKey(PlayRecord r) {
    final t = r.title.trim();
    if (t.isNotEmpty) return t;
    final s = r.searchTitle.trim();
    if (s.isNotEmpty) return s;
    return '$_noTitlePrefix${r.source}+${r.id}';
  }

  /// 按剧合并。
  ///
  /// 返回 `(去重后的列表, 剧名 → 同组全部记录)`：
  ///   · 去重列表每组只留 `saveTime` 最新那条（= 最近观看的源，点开就是它）
  ///   · 整个列表按 `saveTime` 降序（最近看的排前面）
  ///   · 时间戳相同时保留**原始顺序**，避免两次刷新之间列表抖动，
  ///     把遥控器焦点弹回第一张卡（TV v2.9.16 踩过这个坑）
  static (List<PlayRecord>, Map<String, List<PlayRecord>>) mergeByTitle(
      List<PlayRecord> records) {
    final grouped = <String, List<PlayRecord>>{};
    for (final r in records) {
      grouped.putIfAbsent(groupKey(r), () => <PlayRecord>[]).add(r);
    }

    final out = <PlayRecord>[];
    final map = <String, List<PlayRecord>>{};
    grouped.forEach((key, list) {
      final sorted = _stableSortBySaveTimeDesc(list);
      out.add(sorted.first);
      map[key] = sorted;
    });

    out.sort((a, b) {
      final c = b.saveTime.compareTo(a.saveTime);
      if (c != 0) return c;
      // 同一毫秒：按 source+id 定序，保证两次渲染顺序一致
      return '${a.source}+${a.id}'.compareTo('${b.source}+${b.id}');
    });
    return (out, map);
  }

  /// 同组全部记录 —— 删除时用。
  ///
  /// 只删代表那一条是不够的：同组其它源还在库里，下次刷新卡片会原样回来，
  /// 用户会以为「删不掉」。所以删除 = 这部剧从历史消失。
  static List<PlayRecord> sameGroup(List<PlayRecord> all, PlayRecord rep) {
    final key = groupKey(rep);
    return all.where((r) => groupKey(r) == key).toList();
  }

  /// Dart 的 `List.sort` 不保证稳定，用下标做第二排序键手动稳住。
  static List<PlayRecord> _stableSortBySaveTimeDesc(List<PlayRecord> list) {
    final indexed = List.generate(list.length, (i) => (i, list[i]));
    indexed.sort((a, b) {
      final c = b.$2.saveTime.compareTo(a.$2.saveTime);
      return c != 0 ? c : a.$1.compareTo(b.$1);
    });
    return indexed.map((e) => e.$2).toList();
  }
}
