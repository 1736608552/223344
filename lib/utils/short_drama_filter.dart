import 'package:luna_tv/models/search_resource.dart';
import 'package:luna_tv/models/search_result.dart';

/// 短剧源精确判定工具（与 TV 端 SearchResult.isStrictShortDramaSource 1:1 对齐）。
///
/// 吸取 v2.9.37/v2.9.41 教训：
///   - 绝不对 `class_` 题材串做宽匹配（综合站电视剧的 vod_class 常含各种网剧题材标签）
///   - 绝不对资源站名做 `contains('短剧')` 宽匹配（综合站名称可能附带“(电影电视剧短剧)”）
class ShortDramaFilter {
  ShortDramaFilter._();

  static const Set<String> _shortDramaKeys = {
    'hongguo',
    'shortdrama',
    '__shortdrama__',
    'duanju',
  };

  static const Set<String> _shortDramaExactNames = {
    '精品短剧',
    '红果短剧',
    '番茄短剧',
    '红果',
    '短剧',
  };

  static const List<String> _generalSiteHints = [
    '影视',
    '综合',
    '电影',
    '电视',
    '剧集',
    '动漫',
    '综艺',
    '全网',
  ];

  /// 判断来源标识（key）是否属于专用短剧源
  static bool isShortDramaSourceKey(String? source) {
    final s = (source ?? '').trim().toLowerCase();
    return _shortDramaKeys.contains(s);
  }

  /// 判断站点名称是否为专用短剧源名称
  static bool isDedicatedShortDramaName(String? raw) {
    final s = (raw ?? '').trim().toLowerCase();
    if (s.isEmpty) return false;
    if (_shortDramaExactNames.contains(s)) return true;
    for (final hint in _generalSiteHints) {
      if (s.contains(hint)) return false;
    }
    return s.endsWith('短剧');
  }

  /// 判断资源站配置本身是否为独立短剧源
  static bool isShortDramaResource(SearchResource resource) {
    if (isShortDramaSourceKey(resource.key)) return true;
    final from = resource.from.trim().toLowerCase();
    if (from == 'shortdrama' || from == 'hongguo') return true;
    return isDedicatedShortDramaName(resource.name);
  }

  /// 判断搜索结果条目是否来自短剧源或短剧栏目（仅检 source / sourceName / typeName，不看 class_）
  static bool isShortDramaResult(SearchResult result) {
    if (isShortDramaSourceKey(result.source)) return true;
    if (isDedicatedShortDramaName(result.sourceName)) return true;
    final tn = (result.typeName ?? '').trim().toLowerCase();
    return tn == '短剧' || tn.endsWith('短剧');
  }
}
