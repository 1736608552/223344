// 回归探针：DoH 失败熔断/多 IP + 常规影视搜源短剧隔离（无 Flutter 依赖，dart run 直接运行）。
// 运行：dart run tool/doh_and_shortdrama_probe.dart

import 'dart:io';

import 'package:luna_tv/models/aggregated_search_result.dart';
import 'package:luna_tv/models/search_resource.dart';
import 'package:luna_tv/models/search_result.dart';
import 'package:luna_tv/services/doh_core.dart';
import 'package:luna_tv/services/search_result_ranker.dart';
import 'package:luna_tv/utils/short_drama_filter.dart';

int _pass = 0;
int _fail = 0;

void _check(String name, bool ok, String detail) {
  if (ok) {
    _pass++;
    stderr.writeln('  PASS  $name ($detail)');
  } else {
    _fail++;
    stderr.writeln('  FAIL  $name ($detail)');
  }
}

SearchResult _sr({
  required String title,
  required String source,
  String sourceName = '测试源',
  String? typeName,
  String? classType,
  String year = '2025',
  int? doubanId,
  int eps = 24,
}) {
  return SearchResult(
    id: 'id_${source}_${title.hashCode}',
    title: title,
    poster: '',
    episodes: List<String>.generate(eps, (i) => 'https://example.com/${i + 1}.m3u8'),
    episodesTitles: List<String>.generate(eps, (i) => '第${i + 1}集'),
    source: source,
    sourceName: sourceName,
    class_: classType,
    year: year,
    typeName: typeName,
    doubanId: doubanId,
  );
}

Future<void> _testDohCore() async {
  stderr.writeln('--- 1. DohCore 多 IP / 缓存 / 60s 失败熔断 ---');
  DohCore.clearCache();

  final t0 = DateTime(2026, 12, 14, 12, 0, 0);
  var fetchCount = 0;

  // 1) 多 IP 返回 + 缓存命中
  final ips1 = await DohCore.resolveHostAll(
    'api.example.com',
    enabled: true,
    providerId: 'ali',
    nowOverride: t0,
    fetcherOverride: (_, __) async {
      fetchCount++;
      return ['1.1.1.1', '2.2.2.2'];
    },
  );
  _check('多IP返回', ips1.length == 2 && ips1[0] == '1.1.1.1' && ips1[1] == '2.2.2.2', 'ips=$ips1');

  final ipsCached = await DohCore.resolveHostAll(
    'api.example.com',
    enabled: true,
    providerId: 'ali',
    nowOverride: t0.add(const Duration(seconds: 30)),
    fetcherOverride: (_, __) async {
      fetchCount++;
      return ['9.9.9.9'];
    },
  );
  _check('5分钟缓存命中', fetchCount == 1 && ipsCached.length == 2, 'fetchCount=$fetchCount');

  // 2) 失败触发 60s 熔断
  var failFetches = 0;
  final emptyOnErr = await DohCore.resolveHostAll(
    'bad1.example.com',
    enabled: true,
    providerId: 'ali',
    nowOverride: t0,
    fetcherOverride: (_, __) async {
      failFetches++;
      throw const SocketException('timeout');
    },
  );
  _check('DoH异常返回空列表并进入熔断', emptyOnErr.isEmpty && DohCore.isInCoolDown(now: t0.add(const Duration(seconds: 1))), 'failFetches=$failFetches');

  // 冷却期内新域名不再发网络请求
  await DohCore.resolveHostAll(
    'bad2.example.com',
    enabled: true,
    providerId: 'ali',
    nowOverride: t0.add(const Duration(seconds: 20)),
    fetcherOverride: (_, __) async {
      failFetches++;
      return ['3.3.3.3'];
    },
  );
  _check('60s熔断期内拦截后续DoH请求', failFetches == 1, 'failFetches=$failFetches');

  // 61s 后恢复并解除熔断
  final recovered = await DohCore.resolveHostAll(
    'good.example.com',
    enabled: true,
    providerId: 'ali',
    nowOverride: t0.add(const Duration(seconds: 61)),
    fetcherOverride: (_, __) async {
      failFetches++;
      return ['4.4.4.4'];
    },
  );
  _check('熔断到期后自动恢复', recovered.length == 1 && recovered.first == '4.4.4.4' && !DohCore.isInCoolDown(now: t0.add(const Duration(seconds: 61))), 'recovered=$recovered');

  // clearCache 重置熔断
  await DohCore.resolveHostAll(
    'bad3.example.com',
    enabled: true,
    providerId: 'ali',
    nowOverride: t0,
    fetcherOverride: (_, __) async => const [],
  );
  DohCore.clearCache();
  _check('clearCache清除熔断', !DohCore.isInCoolDown(now: t0), 'cleared');
}

void _testShortDramaIsolation() {
  stderr.writeln('--- 2. 短剧源精确隔离与综合站零误杀 ---');

  // 资源站判定
  final resHongguo = SearchResource(key: 'hongguo', name: '精品短剧', api: 'https://a', detail: '', from: 'shortdrama', disabled: false);
  final resDedicated = SearchResource(key: 'sd_zy', name: '某某免费短剧', api: 'https://b', detail: '', from: 'custom', disabled: false);
  final resGeneralWithTag = SearchResource(key: 'lzzy', name: '量子影视(电影电视剧短剧)', api: 'https://c', detail: '', from: 'custom', disabled: false);

  _check('识别hongguo专源', ShortDramaFilter.isShortDramaResource(resHongguo), 'key=hongguo');
  _check('识别独立短剧专源', ShortDramaFilter.isShortDramaResource(resDedicated), 'name=某某免费短剧');
  _check('不误杀名称含短剧的综合影视站', !ShortDramaFilter.isShortDramaResource(resGeneralWithTag), 'name=量子影视(电影电视剧短剧)');

  // 搜源混入场景：同一部《九门》，既有正常国产剧，也有红果短剧 & 综合站返回的短剧分类
  final normalDrama1 = _sr(title: '九门', source: 'lzzy', sourceName: '量子资源', typeName: '国产剧', classType: '剧情,反转爽剧,现代都市', doubanId: 12345);
  final normalDrama2 = _sr(title: '九门', source: 'bfzy', sourceName: '暴风资源', typeName: '大陆剧', classType: '古装,短剧', doubanId: 12345);
  final normalAnime = _sr(title: '凡人修仙传', source: 'bfzy', sourceName: '暴风资源', typeName: '国产动漫', classType: '动漫,奇幻', doubanId: 54321);
  final hongguoResult = _sr(title: '九门', source: 'hongguo', sourceName: '精品短剧', typeName: '短剧', eps: 80);
  final cmsShortResult = _sr(title: '九门', source: 'ukzy', sourceName: 'UK资源', typeName: '微短剧', eps: 60);
  final cmsShortExact = _sr(title: '九门', source: 'snzy', sourceName: '新浪资源', typeName: '短剧', eps: 50);

  _check('综合站含反转爽剧classType的国产剧放行', !ShortDramaFilter.isShortDramaResult(normalDrama1), 'typeName=国产剧');
  _check('综合站classType写短剧但typeName为大陆剧的常规剧放行', !ShortDramaFilter.isShortDramaResult(normalDrama2), 'typeName=大陆剧');
  _check('动漫放行', !ShortDramaFilter.isShortDramaResult(normalAnime), 'typeName=国产动漫');
  _check('红果短剧源拦截', ShortDramaFilter.isShortDramaResult(hongguoResult), 'source=hongguo');
  _check('CMS微短剧分类拦截', ShortDramaFilter.isShortDramaResult(cmsShortResult), 'typeName=微短剧');
  _check('CMS短剧分类拦截', ShortDramaFilter.isShortDramaResult(cmsShortExact), 'typeName=短剧');

  // pickPlayableSources 常规影片模式下严格剔除短剧源
  final picked = SearchResultRanker.pickPlayableSources(
    raw: [hongguoResult, cmsShortResult, cmsShortExact, normalDrama1, normalDrama2],
    query: '九门',
    expectedYear: '2025',
    doubanId: '12345',
    excludeShortDrama: true,
  );
  _check(
    'pickPlayableSources排除所有短剧且完整保留常规剧集',
    picked.length == 2 && picked.every((r) => r.source == 'lzzy' || r.source == 'bfzy'),
    'picked=${picked.map((e) => e.source).toList()}',
  );

  // 搜索聚合键：CMS 短剧与普通国产剧自动拆卡，不合进普通卡
  final aggNormal = AggregatedSearchResult.fromSearchResult(normalDrama1);
  final aggShort = AggregatedSearchResult.fromSearchResult(cmsShortExact);
  _check(
    '聚合键区分常规影视与CMS短剧',
    !aggNormal.key.endsWith(AggregatedSearchResult.shortDramaKeySuffix) &&
        aggShort.key.endsWith(AggregatedSearchResult.shortDramaKeySuffix),
    'normal=${aggNormal.key}, short=${aggShort.key}',
  );
}

Future<void> main() async {
  await _testDohCore();
  _testShortDramaIsolation();
  stderr.writeln('=== 总结: PASS=$_pass FAIL=$_fail ===');
  if (_fail > 0) exitCode = 1;
}
