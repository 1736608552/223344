// tool/source_browser_meta_probe.dart
//
// 源浏览器分页元数据解析的回归探针（纯 Dart，不依赖 Flutter）。
//
//   dart tool/source_browser_meta_probe.dart
//
// 起因（v2.9.21，2026-12-09 现场）：
//   源「光速专线」的分类能正常出来（44 个），一点分类就报
//   「加载失败 (源 API 错误 / 网络不通)」。
//   实测该源 ?ac=videolist 的响应：
//     {"code":1,"page":"1","pagecount":126,"limit":"20","total":2510,...}
//   page / limit 是**字符串**，而 ?ac=list 的 page 是整数。
//   旧代码 `(json['page'] as num?)?.toInt() ?? 1` 对字符串抛 TypeError
//   （`as T?` 只放过 null），整页解析抛出 → 被上层 catch 吞成「网络不通」。
//
// 本探针钉住两件事：
//   1. 旧写法确实会对这类响应抛异常（根因，不许再改回去）
//   2. jsonInt/jsonDouble 对这些形态全部取到正确值，且永不抛

import 'package:luna_tv/utils/json_num.dart';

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

bool _throws(void Function() fn) {
  try {
    fn();
    return false;
  } catch (_) {
    return true;
  }
}

/// 旧实现的原样复刻：`(v as num?)?.toInt() ?? fallback`
int _legacyMetaInt(dynamic v, int fallback) => (v as num?)?.toInt() ?? fallback;

void main() {
  // ---- 1. 根因：旧写法对字符串型 page 抛异常 ----
  _check(
    '旧写法 `(v as num?)` 对 "1" 抛异常（根因）',
    _throws(() => _legacyMetaInt('1', 1)),
  );
  _check(
    '旧写法对整数 1 正常',
    _legacyMetaInt(1, 1) == 1,
  );
  _check(
    '旧写法对 null 用 fallback',
    _legacyMetaInt(null, 7) == 7,
  );

  // ---- 2. jsonInt 覆盖真实响应里的各种形态 ----
  _check('int 1 → 1', jsonInt(1, fallback: -1) == 1);
  _check('字符串 "1" → 1', jsonInt('1', fallback: -1) == 1);
  _check('字符串 "20" → 20', jsonInt('20', fallback: -1) == 20);
  _check('double 1.9 → 1', jsonInt(1.9, fallback: -1) == 1);
  _check('带空格 " 20 " → 20', jsonInt(' 20 ', fallback: -1) == 20);
  _check('千分位 "1,234" → 1234', jsonInt('1,234', fallback: -1) == 1234);
  _check('带单位 "20集" → 20', jsonInt('20集', fallback: -1) == 20);
  _check('中文前缀 "第1页" → 1', jsonInt('第1页', fallback: -1) == 1);
  _check('bool true → 1', jsonInt(true, fallback: -1) == 1);
  _check('null → fallback 20', jsonInt(null, fallback: 20) == 20);
  _check('空串 → fallback 20', jsonInt('', fallback: 20) == 20);
  _check('乱码 "abc" → fallback 3', jsonInt('abc', fallback: 3) == 3);

  // ---- 3. jsonDouble（TIDB / 弹幕推断的 confidence 同款坑）----
  _check('jsonDouble "0.85" → 0.85', (jsonDouble('0.85') - 0.85).abs() < 1e-9);
  _check('jsonDouble 0.6 → 0.6', (jsonDouble(0.6) - 0.6).abs() < 1e-9);
  _check('jsonDouble "60%" → 60', (jsonDouble('60%') - 60).abs() < 1e-9);
  _check('jsonDouble null → 0', jsonDouble(null) == 0);

  // ---- 4. 真实响应整体走一遍（光速专线 ?ac=videolist&t=25&pg=1）----
  const realPage = 1; // 注意：真实响应这里是字符串 "1"
  final raw = <String, dynamic>{
    'code': 1,
    'msg': '数据列表',
    'page': '1',
    'pagecount': 126,
    'limit': '20',
    'total': 2510,
  };
  final page = jsonInt(raw['page'], fallback: 1);
  final pageCount = jsonInt(raw['pagecount'], fallback: 1);
  final total = jsonInt(raw['total'], fallback: 0);
  final limit = jsonInt(raw['limit'], fallback: 20);
  _check('真实响应 page="1" → 1', page == realPage, 'page=$page');
  _check('真实响应 pagecount=126 → 126', pageCount == 126, 'pageCount=$pageCount');
  _check('真实响应 total=2510 → 2510', total == 2510, 'total=$total');
  _check('真实响应 limit="20" → 20', limit == 20, 'limit=$limit');
  _check('hasMore (page 1 < 126)', 1 < pageCount);

  print('');
  print('结果: $_passed passed, $_failed failed');
  if (_failed > 0) {
    throw StateError('$_failed 条断言失败');
  }
}
