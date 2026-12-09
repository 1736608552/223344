// tool/history_open_pin_probe.dart
//
// 「历史入口打开错片」的回归探针（纯 Dart，不依赖 Flutter）。
//
//   dart run tool/history_open_pin_probe.dart
//
// 起因（v2.9.23，用户反馈）：
//   从「播放历史」点《九门》打开变成别的影片，但从「剧集」里打开是对的。
//
// 两条入口的区别只有一条：详情页/剧集列表手里是一个 `SearchResult`（含确定的 source + id），
// 历史手里只是一个 `PlayRecord`（只有标题）。旧实现拿标题重新跨源搜索，于是：
//   · 原采集站本次没命中（改名/限流/挂了）→ 回退 mergedNow.first，与用户点的片无关；
//   · 同一采集站同时命中《九门》《老九门》《九门提督》→ bySource 按 source 聚合，
//     只保留「集数最多的那条」，可能不是用户点的那部；
//   · 标题相似度过滤会把「采集站改过名的正确结果」过滤掉，只留下标题长得像的别的片。
//
// 本探针钉住 SourcePin 的三条硬规则：
//   1. canPin 必须排除 douban / bangumi / 红果短剧（它们没有采集站 vod_id）；
//   2. isPinned 必须 source 与 id 同时相等；
//   3. pick **绝不**把「只对上 source、id 不同」的条当成目标 —— 那正是错片的本体。

import 'package:luna_tv/models/search_result.dart';
import 'package:luna_tv/utils/source_pin.dart';

int _passed = 0;
int _failed = 0;

void _check(String name, bool ok, [String detail = '']) {
  if (ok) {
    _passed++;
    print('PASS  $name${detail.isEmpty ? '' : '  ($detail)'}');
  } else {
    _failed++;
    print('FAIL  $name${detail.isEmpty ? '' : '  ($detail)'}');
  }
}

SearchResult _r(String source, String id, String title, {int eps = 1}) => SearchResult(
      id: id,
      title: title,
      poster: '',
      episodes: List.generate(eps, (i) => '${i + 1}'),
      episodesTitles: const <String>[],
      source: source,
      sourceName: source,
      year: '2026',
    );

void main() {
  print('=== 1. canPin：哪些入口可以钉死一条源 ===');
  _check('空 source 不可钉', !SourcePin.canPin('', '1'));
  _check('空 id 不可钉', !SourcePin.canPin('src', ''));
  _check('纯空白不可钉', !SourcePin.canPin('  ', ' 1 '));
  _check('douban 不可钉', !SourcePin.canPin('douban', '1234567'));
  _check('bangumi 不可钉', !SourcePin.canPin('bangumi', '1234567'));
  _check('hongguo 不可钉（短剧直连）', !SourcePin.canPin('hongguo', '123'));
  _check('shortdrama 不可钉', !SourcePin.canPin('shortdrama', '123'));
  _check('__shortdrama__ 不可钉', !SourcePin.canPin('__shortdrama__', '123'));
  _check('采集站 source+id 可钉', SourcePin.canPin('guangsu', '9527'));

  print('');
  print('=== 2. isPinned：必须 source 与 id 同时相等 ===');
  final target = _r('guangsu', '9527', '九门');
  _check('完全相同 → true', SourcePin.isPinned(target, 'guangsu', '9527'));
  _check('同 source 不同 id → false', !SourcePin.isPinned(target, 'guangsu', '8888'));
  _check('同 id 不同 source → false', !SourcePin.isPinned(target, 'lizi', '9527'));
  _check('未钉（null）→ false', !SourcePin.isPinned(target, null, null));

  print('');
  print('=== 3. pick：只对上 source、id 不同的一律不认（错片根因） ===');
  final candidates = <SearchResult>[
    _r('guangsu', '8888', '老九门', eps: 48), // 同一采集站的另一部片，集数还更多
    _r('lizi', '1001', '九门', eps: 12),
    _r('guangsu', '9527', '九门', eps: 24), // 用户真正点的那条
  ];

  final hit = SourcePin.pick(candidates, 'guangsu', '9527');
  _check('命中用户点的那条（id=9527）', hit?.id == '9527', 'id=${hit?.id}');

  final wrong = SourcePin.pick(candidates, 'guangsu', '7777');
  _check('id 对不上时返回 null，不退让成同 source 的另一部',
      wrong == null, 'got=${wrong?.title}/${wrong?.id}');

  final bySourceOnly = SourcePin.pick(candidates, 'guangsu', null);
  _check('不传 id 时取同 source 第一条（仅用于无 id 的窄场景）',
      bySourceOnly?.source == 'guangsu');

  final absent = SourcePin.pick(candidates, 'missing', '9527');
  _check('原源本次没命中 → null（调用方必须走回退并留日志）', absent == null);

  _check('空 source → null', SourcePin.pick(candidates, '', '9527') == null);

  print('');
  print('=== 4. 回退场景：旧实现的 mergedNow.first vs 新实现 ===');
  // 原源本次搜索彻底没结果时，旧代码 `mergedNow.first` 会把「第一个到达的源」当目标 ——
  // 那与用户点的片毫无关系。新实现 pick 返回 null，调用方显式打日志再回退。
  final onlyOthers = <SearchResult>[
    _r('lizi', '1001', '九门', eps: 12),
    _r('kuaikan', '2002', '九门提督', eps: 30),
  ];
  final legacyFirst = onlyOthers.first;
  _check('旧行为(mergedNow.first)确实会落到别的片',
      legacyFirst.id != '9527', 'legacy=${legacyFirst.title}/${legacyFirst.id}');
  _check('新行为(SourcePin.pick)在同样输入下返回 null',
      SourcePin.pick(onlyOthers, 'guangsu', '9527') == null);

  print('');
  print('=== 5. 直取结果必须原样进候选（不参与标题过滤） ===');
  // 采集站把《九门》改成了《九门 2026》，与入口标题相似度低。
  // 旧流程里它会被 SearchResultRanker 的标题阈值过滤掉；钉死后它走 pinned 通道直达。
  final renamed = _r('guangsu', '9527', '九门 2026', eps: 24);
  _check('改名后 pid 仍可被识别', SourcePin.isPinned(renamed, 'guangsu', '9527'));
  _check('改名后仍能被 pick 选中',
      SourcePin.pick(<SearchResult>[renamed], 'guangsu', '9527')?.id == '9527');

  print('');
  print('结果: $_passed passed, $_failed failed');
  if (_failed > 0) {
    throw StateError('$_failed 条断言失败');
  }
}
