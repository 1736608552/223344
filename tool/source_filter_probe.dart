// v2.9.11 回归：手机端「选源」档位不能少于 TV。
//
// 事故背景（用户原话：「手机端怎么就3个源tv端有好多源」，附两张选源页截图）：
//   同一部《盗墓笔记之怒海潜沙&秦岭神树》，手机端「选源播放」只列出 3 个源，
//   TV 端十几个。
//
//   根因不是源清单不同（两端都读同一份 21 源），而是判据档位不同：
//     · 手机端只有 resultMatchesQueryStrict 一档（归一化全等 + 合法版本前后缀）
//     · TV 端有 SourceFilter.matchesContent（doubanId 三路）+
//       matchesHistory（互相包含且长度比≥0.6 / 分段子集）
//
//   豆瓣标题带系列前缀「盗墓笔记之」，采集站 vod_name 省略成「怒海潜沙&秦岭神树」。
//   「盗墓笔记之」不在合法版本前缀白名单里 → 18 个源全被丢掉；
//   又因 `strict.length >= 3` 直接返回，连多数年份重算都不跑 → 永远 3 个。
//
// 本探针把三档选择（SearchResultRanker.pickPlayableSources）钉成断言：
//   A. 豆瓣 ID 命中时，21 源必须全给（不能只剩 3）
//   B. 没有 doubanId 时，宽松档也要把 18 个捞回来
//   C. 宽松档必须仍然挡住「各有一段不同 / 短标题衍生 / 跨季 / 跨年」的串片
//
// 运行：dart run tool/source_filter_probe.dart
//
// 注意 import 必须走 package: 路径 —— search_result_ranker.dart 内部就是用
// `package:luna_tv/models/search_result.dart` 引模型的；若这里用相对路径
// `../lib/models/search_result.dart`，同一个类会被当成两个库，类型不兼容。

import 'dart:io';

import 'package:luna_tv/models/search_result.dart';
import 'package:luna_tv/services/search_result_ranker.dart';

int _pass = 0, _fail = 0;
void _log(String s) => stderr.writeln(s);

void _check(String name, bool ok, String detail) {
  if (ok) {
    _pass++;
    _log('  PASS  $name  ($detail)');
  } else {
    _fail++;
    _log('  FAIL  $name  ($detail)');
  }
}

SearchResult _r({
  required String title,
  String source = 'S1',
  String year = '2019',
  int? doubanId,
  int eps = 40,
}) =>
    SearchResult(
      id: 'id_${source}_${title.hashCode}',
      title: title,
      poster: '',
      episodes: List<String>.generate(eps, (i) => '${i + 1}'),
      episodesTitles: const <String>[],
      source: source,
      sourceName: source,
      year: year,
      doubanId: doubanId,
    );

List<String> _sources(List<SearchResult> list) =>
    list.map((e) => e.source).toList();

/// 21 源仿真：3 个标题与豆瓣名一字不差，18 个省略了「盗墓笔记之」前缀。
/// 与线上实测的源名一致（jsonplayer_jx / ucyy_acc / bf_line 恰好全等）。
List<SearchResult> _realWorld({
  int? doubanId,
  bool idOnExactOnly = false,
}) {
  const exact = '盗墓笔记之怒海潜沙&秦岭神树';
  const short = '怒海潜沙&秦岭神树';
  const exactKeys = ['jsonplayer_jx', 'ucyy_acc', 'bf_line'];
  final out = <SearchResult>[];
  for (var i = 0; i < 21; i++) {
    final isExact = i < exactKeys.length;
    final key = isExact ? exactKeys[i] : 'src$i';
    out.add(_r(
      title: isExact ? exact : short,
      source: key,
      year: '2019',
      doubanId: isExact || !idOnExactOnly ? doubanId : null,
    ));
  }
  return out;
}

void main() {
  const q = '盗墓笔记之怒海潜沙&秦岭神树';

  _log('== A. 豆瓣入口（doubanId 有值）==');
  {
    final raw = _realWorld(doubanId: 66666);
    final picked = SearchResultRanker.pickPlayableSources(
      raw: raw,
      query: q,
      expectedYear: '2019',
      doubanId: '66666',
    );
    _check('A1. 21 源全给，不能只剩 3', picked.length == 21, '${picked.length}');
    _check(
        'A2. 三条全等源都在',
        _sources(picked)
            .toSet()
            .containsAll(['jsonplayer_jx', 'ucyy_acc', 'bf_line']),
        '${picked.length}');
  }

  _log('== B. 采集站没填 douban_id（历史 / 部分源）==');
  {
    final raw = _realWorld(doubanId: null);
    final picked = SearchResultRanker.pickPlayableSources(
      raw: raw,
      query: q,
      expectedYear: '2019',
      doubanId: '66666',
    );
    _check('B1. 宽松档捞回 21 源', picked.length == 21, '${picked.length}');
  }

  _log('== C. 只有三条全等源带 id，其余 18 条不带 ==');
  {
    final raw = _realWorld(doubanId: 66666, idOnExactOnly: true);
    final picked = SearchResultRanker.pickPlayableSources(
      raw: raw,
      query: q,
      expectedYear: '2019',
      doubanId: '66666',
    );
    _check('C1. 逐条并集：带 id 的 3 条 + 不带的 18 条 = 21',
        picked.length == 21, '${picked.length}');
  }

  _log('== D. 修复前基线（严格档单独跑）==');
  {
    final raw = _realWorld(doubanId: 66666);
    final strictOnly = raw
        .where((r) =>
            SearchResultRanker.resultMatchesQueryStrict(r, q, '2019'))
        .toList();
    _check('D1. 严格档只剩 3 条（复现用户截图）',
        strictOnly.length == 3, '${strictOnly.length}');
  }

  _log('== E. 宽松档不许串片 ==');
  void dropOne(String name, String query, SearchResult candidate,
      {String expectedYear = ''}) {
    final picked = SearchResultRanker.pickPlayableSources(
      raw: [candidate],
      query: query,
      expectedYear: expectedYear,
    );
    _check(name, picked.isEmpty, '${picked.length}');
  }

  dropOne('E1. 「重启」不吞「重启之极海听雷」', '重启',
      _r(title: '重启之极海听雷', year: '2020'));
  dropOne('E2. 「龙餐馆」不吞「欢迎光临龙餐馆」', '龙餐馆',
      _r(title: '欢迎光临龙餐馆', year: ''));
  dropOne('E3. 「斗罗大陆」不吞「斗罗大陆2绝世唐门」', '斗罗大陆',
      _r(title: '斗罗大陆2绝世唐门', year: ''));
  dropOne('E4. 怒海潜沙不吞「盗墓笔记之重启&秦岭神树」', q,
      _r(title: '盗墓笔记之重启&秦岭神树', year: '2019'));
  dropOne('E5. 第一季入口不吞第二季', '海贼王 第一季',
      _r(title: '海贼王 第二季', year: ''));
  dropOne('E6. 无季入口不吞第二季（第X季不再算合法后缀）', '庆余年',
      _r(title: '庆余年 第二季', year: ''));
  dropOne('E7. 年份不同必拒', '庆余年', _r(title: '庆余年', year: '2024'),
      expectedYear: '2019');
  dropOne('E8. 集数为 0 的源直接剔', q, _r(title: q, year: '2019', eps: 0));

  _log('== F. 该收的必须收 ==');
  {
    final picked = SearchResultRanker.pickPlayableSources(
      raw: [_r(title: '怒海潜沙&秦岭神树', year: '2019')],
      query: q,
      expectedYear: '2019',
    );
    _check('F1. 前缀缺失仍收', picked.length == 1, '${picked.length}');
  }
  {
    // 采集站误填 douban_id，但标题一字不差 → 严格档救回，不许误杀
    final picked = SearchResultRanker.pickPlayableSources(
      raw: [
        _r(title: q, year: '2019', doubanId: 999),
        _r(title: q, year: '2019', source: 'S2', doubanId: 66666),
        _r(title: q, year: '2019', source: 'S3', doubanId: 66666),
      ],
      query: q,
      expectedYear: '2019',
      doubanId: '66666',
    );
    _check('F2. douban_id 不符但标题全等 → 不误杀', picked.length == 3,
        '${picked.length}');
  }
  {
    // douban_id 不符且标题只是宽松匹配 → 必须拒（防串片）
    final picked = SearchResultRanker.pickPlayableSources(
      raw: [
        _r(title: '怒海潜沙&秦岭神树', year: '2019', doubanId: 999, source: 'X'),
        _r(title: q, year: '2019', doubanId: 66666, source: 'Y'),
        _r(title: q, year: '2019', doubanId: 66666, source: 'Z'),
        _r(title: q, year: '2019', doubanId: 66666, source: 'W'),
      ],
      query: q,
      expectedYear: '2019',
      doubanId: '66666',
    );
    _check('F3. douban_id 不符 + 仅宽松匹配 → 剔除',
        !_sources(picked).contains('X'), '${_sources(picked)}');
  }
  {
    // 宽松档命中不足 3 时退回严格档，避免单条误匹配
    final picked = SearchResultRanker.pickPlayableSources(
      raw: [_r(title: q, year: '2019')],
      query: q,
      expectedYear: '2019',
    );
    _check('F4. 单源场景正常返回', picked.length == 1, '${picked.length}');
  }

  _log('== G. 判据底层 ==');
  _check('G1. strict 仍拒「怒海潜沙&秦岭神树」',
      !SearchResultRanker.resultMatchesQueryStrict(
          _r(title: '怒海潜沙&秦岭神树'), q, '2019'),
      'false');
  _check('G2. loose 收「怒海潜沙&秦岭神树」',
      SearchResultRanker.resultMatchesLoose(
          _r(title: '怒海潜沙&秦岭神树'), q, '2019'),
      'true');
  _check('G3. loose 仍要求年份相等',
      !SearchResultRanker.resultMatchesLoose(
          _r(title: q, year: '2015'), q, '2019'),
      'false');

  _log('\npassed=$_pass failed=$_fail');
  exit(_fail == 0 ? 0 : 1);
}
