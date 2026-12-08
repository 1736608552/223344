// tool/history_merge_probe.dart
//
// 手机端播放历史合并的回归探针（纯 Dart，不依赖 Flutter）。
//
//   dart tool/history_merge_probe.dart
//
// 验的是 v2.9.17 定的记录字段语义（与 TV 端 v2.9.10 起一致）：
//   · title       = 跨源稳定剧名（豆瓣/TMDB/聚合入口）→ 合并键
//   · searchTitle = 当前采集站 vod_name → 换源就变，专供历史→详情回查
//
// 覆盖的失败场景（都是线上真实出现过的）
// ---------------------------------------------------------------------------
//   1. 同一部剧在 3 个采集站播过 → 历史里必须有且只有 1 张卡
//   2. 那张卡的代表记录必须是**最近观看**的那条源（点开即续播）
//   3. 换源之后 title 不变 → 卡片数量不能从 1 变 2（v2.9.16 之前的裂卡）
//   4. 不同剧不能因为标题相近被合并
//   5. 两个都空标题的记录不能被合并成一张「无名卡」
//   6. 删除时必须拿到同组全部记录（只删代表会让卡片下次刷新复活）

import 'package:luna_tv/models/play_record.dart';
import 'package:luna_tv/utils/play_record_merge.dart';

int _passed = 0;
int _failed = 0;

void _check(String name, bool ok, [String extra = '']) {
  if (ok) {
    _passed++;
    print('  PASS  $name${extra.isEmpty ? '' : '  ($extra)'}');
  } else {
    _failed++;
    print('  FAIL  $name${extra.isEmpty ? '' : '  ($extra)'}');
  }
}

PlayRecord _rec({
  required String source,
  required String id,
  required String title,
  required String searchTitle,
  required int saveTime,
  int index = 1,
}) =>
    PlayRecord(
      id: id,
      source: source,
      title: title,
      sourceName: '源$source',
      year: '2024',
      cover: '',
      index: index,
      totalEpisodes: 24,
      playTime: 1000,
      totalTime: 2000,
      saveTime: saveTime,
      searchTitle: searchTitle,
    );

void main() {
  print('=== A. 新语义：一部剧多源 ===');
  {
    // 同一部剧（豆瓣标题「庆余年」）在 3 个采集站各播一次。
    // title 相同（hero），searchTitle 各不同（各站自己的 vod_name）。
    final all = <PlayRecord>[
      _rec(
        source: 'maota',
        id: '101',
        title: '庆余年',
        searchTitle: '庆余年 第二季',
        saveTime: 1730000000000,
      ),
      _rec(
        source: 'heimuer',
        id: '202',
        title: '庆余年',
        searchTitle: '庆余年2',
        saveTime: 1730000600000,
      ),
      _rec(
        source: 'lziapi',
        id: '303',
        title: '庆余年',
        searchTitle: '庆余年 第2季',
        saveTime: 1730001200000,
      ),
    ];
    final (out, map) = PlayRecordMerge.mergeByTitle(all);

    _check('A1 同剧 3 源合并为 1 条', out.length == 1, '${out.length}');
    _check('A2 代表是最近观看的源', out.first.source == 'lziapi', out.first.source);
    _check('A3 组内有全部 3 个源', map[PlayRecordMerge.groupKey(out.first)]?.length == 3,
        '${map[PlayRecordMerge.groupKey(out.first)]?.length}');
    _check(
      'A4 组内第一条也是最近的',
      map[PlayRecordMerge.groupKey(out.first)]!.first.source == 'lziapi',
      map[PlayRecordMerge.groupKey(out.first)]!.first.source,
    );
    _check('A5 合并键是 hero 标题', PlayRecordMerge.groupKey(all.first) == '庆余年',
        PlayRecordMerge.groupKey(all.first));
  }

  print('=== B. 换源后不裂卡 ===');
  {
    // 同一次观看，先看 maota，换源到 heimuer 后保存。
    // title 不变（hero），只有 searchTitle 变了 —— 旧实现会用 searchTitle 合并，
    // 于是两张卡；新实现必须 1 张。
    final before = _rec(
      source: 'maota',
      id: '101',
      title: '琅琊榜',
      searchTitle: '琅琊榜',
      saveTime: 1730000000000,
    );
    final after = _rec(
      source: 'heimuer',
      id: '202',
      title: '琅琊榜',
      searchTitle: '琅琊榜(2015)',
      saveTime: 1730000300000,
    );
    _check('B1 换源后仍合并为 1 条',
        PlayRecordMerge.mergeByTitle([before, after]).$1.length == 1);
    _check('B2 换源前的旧记录 searchTitle 与代表不同（证明合并键不是它）',
        before.searchTitle != after.searchTitle,
        '${before.searchTitle} vs ${after.searchTitle}');
  }

  print('=== C. 不误合并 ===');
  {
    final a = _rec(
      source: 's1',
      id: '1',
      title: '三体',
      searchTitle: '三体',
      saveTime: 1730000000000,
    );
    final b = _rec(
      source: 's2',
      id: '2',
      title: '三体 大结局',
      searchTitle: '三体 大结局',
      saveTime: 1730000100000,
    );
    _check('C1 不同标题不合并', PlayRecordMerge.mergeByTitle([a, b]).$1.length == 2);

    final a2 = _rec(
      source: 's1',
      id: '1',
      title: '漫长的季节',
      searchTitle: '漫长的季节',
      saveTime: 1730000000000,
    );
    final b2 = _rec(
      source: 's2',
      id: '2',
      title: ' 漫长的季节 ',
      searchTitle: '漫长的季节',
      saveTime: 1730000100000,
    );
    _check('C2 首尾空格归一后合并', PlayRecordMerge.mergeByTitle([a2, b2]).$1.length == 1);
  }

  print('=== D. 老记录兼容（v2.9.17 之前写入，title=采集站标题） ===');
  {
    // 老记录：title 与 searchTitle 都是采集站标题，且不同源不同名。
    // 这种情况合不上是**预期**（旧数据没有跨源信息），关键是别倒退：
    // 同源重复的老记录仍要合成一条。
    final oldA = _rec(
      source: 'maota',
      id: '1',
      title: '狂飙',
      searchTitle: '狂飙',
      saveTime: 1730000000000,
    );
    final oldB = _rec(
      source: 'heimuer',
      id: '2',
      title: '狂飙电视剧',
      searchTitle: '狂飙电视剧',
      saveTime: 1730000100000,
    );
    _check('D1 老记录跨源合不上（无跨源信息，预期）', PlayRecordMerge.mergeByTitle([oldA, oldB]).$1.length == 2);

    final oldA2 = _rec(
      source: 'maota',
      id: '1',
      title: '狂飙',
      searchTitle: '狂飙',
      saveTime: 1730000000000,
    );
    _check('D2 同源重复的老记录仍合并为 1 条',
        PlayRecordMerge.mergeByTitle([oldA, oldA2]).$1.length == 1);
  }

  print('=== E. 空标题不能乱合 ===');
  {
    final e1 = _rec(source: 's1', id: '1', title: '', searchTitle: '', saveTime: 1730000000000);
    final e2 = _rec(source: 's2', id: '2', title: '', searchTitle: '', saveTime: 1730000100000);
    _check('E1 两条全空标题不合并', PlayRecordMerge.mergeByTitle([e1, e2]).$1.length == 2);

    final e3 = _rec(source: 's1', id: '3', title: '', searchTitle: '隐秘的角落', saveTime: 1730000000000);
    final e4 = _rec(source: 's2', id: '4', title: '', searchTitle: '隐秘的角落', saveTime: 1730000100000);
    _check('E2 title 空时退回 searchTitle 合并', PlayRecordMerge.mergeByTitle([e3, e4]).$1.length == 1);
  }

  print('=== F. 删除要删整组 ===');
  {
    final all = <PlayRecord>[
      _rec(source: 's1', id: '1', title: '繁花', searchTitle: '繁花', saveTime: 1730000000000),
      _rec(source: 's2', id: '2', title: '繁花', searchTitle: '繁花 沪语版', saveTime: 1730000100000),
      _rec(source: 's3', id: '3', title: '繁花', searchTitle: '繁花', saveTime: 1730000200000),
      _rec(source: 's4', id: '4', title: '南来北往', searchTitle: '南来北往', saveTime: 1730000300000),
    ];
    // 代表取「繁花」组里最新的那条（s3），不能取整表第一条 —— 整表第一条是
    // 最近观看的「南来北往」。
    final rep = all.firstWhere((r) => r.title == '繁花' && r.source == 's3');
    final group = PlayRecordMerge.sameGroup(all, rep);
    _check('F1 sameGroup 取到同剧全部 3 条', group.length == 3, '${group.length}');
    _check('F2 不含别的剧', group.every((r) => r.title == '繁花'));

    final lonely = _rec(source: 's9', id: '9', title: '', searchTitle: '', saveTime: 1);
    _check('F3 空标题只删自己',
        PlayRecordMerge.sameGroup([lonely, all.first], lonely).length == 1);
  }

  print('=== G. 排序稳定 ===');
  {
    final all = <PlayRecord>[
      _rec(source: 'aaa', id: '1', title: 'A剧', searchTitle: 'A剧', saveTime: 1730000000000),
      _rec(source: 'bbb', id: '2', title: 'B剧', searchTitle: 'B剧', saveTime: 1730000000000),
    ];
    final out1 = PlayRecordMerge.mergeByTitle(all).$1;
    final out2 = PlayRecordMerge.mergeByTitle(all.reversed.toList()).$1;
    _check('G1 同时间戳两次调用顺序一致',
        out1.map((r) => r.source).join(',') == out2.map((r) => r.source).join(','),
        out1.map((r) => r.source).join(','));
  }

  print('');
  print('passed=$_passed failed=$_failed');
  if (_failed > 0) throw StateError('history merge probe failed');
}
