// v2.9.5 回归：手机端播放身份基线（UA / Referer）。
//
// 事故背景（用户侧原话：「2.8.26 为什么没问题」+「手机端还是看不了」）：
//   2.8.26 手机端是**纯直连 + 固定夸克 UA**，播放正常。
//   2.9.0 同时改了两件事：
//     a) 播放地址先进本地环回代理 /m（新链路）
//     b) exo_player_backend 的硬编码夸克 UA 换成 UaPool 的
//        `whitelist[fnv1a(host) % 4]` —— 同一批源里有 3/4 概率拿到非夸克身份
//   采集站的鉴权 / WAF 按 UA 白名单放行，非白名单身份拿不到 m3u8；
//   而 video_player 在 manifest 解析失败时**不抛异常**，只给空时间轴 ——
//   界面就是「黑屏 + 00:00 / 00:00」。
//
// 本探针把「2.8.26 的身份」钉成常量断言：只要默认身份漂移，CI 先红。
//
// 运行：dart run tool/ua_baseline_probe.dart
import 'dart:io';

import '../lib/services/ua_pool.dart';

/// v2.8.26 `exo_player_backend.open()` 里硬编码的那一条，逐字对照。
/// 改这里等于改播放身份 —— 必须先在真机验证过，再同步 TV 端 UaPool.kt。
const String kV2826QuarkUa = 'Mozilla/5.0 (Linux; Android 14; 22081212C '
    'Build/UP1A.231005.007); AppleWebKit/537.36 (KHTML, like Gecko) '
    'Chrome/131.0.6778.260 Mobile Safari/537.36 Quark/7.4.3.700';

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

void main() {
  UaPool.reset();

  _log('== A. 默认身份必须等于 v2.8.26 基线 ==');

  _check(
    'A1. whitelist[0] 逐字等于 2.8.26 硬编码串',
    UaPool.whitelist[0].ua == kV2826QuarkUa,
    'len=${UaPool.whitelist[0].ua.length}/${kV2826QuarkUa.length}',
  );

  // 真实采集源 host 样本（来自用户侧日记与咕噜源列表）。
  final hosts = <String>[
    'v6.ppqrrs.com',
    'v6.adfg8.vip',
    'yv14.qwe132456.cc',
    'hn.bfvvs.com',
    'v.gsuus.com',
    'api.guangsuapi.com',
    'v14.rstuuv.com',
    'cdn.example.net',
  ];
  var drifted = 0;
  for (final h in hosts) {
    if (UaPool.uaForHost(h) != kV2826QuarkUa) drifted++;
  }
  _check(
    'A2. ${hosts.length} 个 host 全部落到夸克（漂移 $drifted 个）',
    drifted == 0,
    'drifted=$drifted',
  );

  _check(
    'A3. 空 host 也落到夸克',
    UaPool.uaForHost('') == kV2826QuarkUa,
    'ok',
  );

  _check(
    'A4. 非法 URL 不抛异常且落到夸克',
    UaPool.uaForHost(UaPool.hostOf('::::not a url')) == kV2826QuarkUa,
    'ok',
  );

  _log('== B. 请求头组装 ==');

  final h = UaPool.headersFor('https://v6.adfg8.vip/20261207/abc/index.m3u8');
  _check('B1. User-Agent 存在', (h['User-Agent'] ?? '').isNotEmpty, h['User-Agent'] ?? '');
  _check('B2. User-Agent == 基线', h['User-Agent'] == kV2826QuarkUa, 'exact');
  _check('B3. Referer 只到 origin', h['Referer'] == 'https://v6.adfg8.vip/', h['Referer'] ?? '');
  _check('B4. Accept 通配', h['Accept'] == '*/*', h['Accept'] ?? '');

  final h2 = UaPool.headersFor(
    'https://cdn.example.net/x.m3u8',
    extra: const {'X-Test': '1'},
  );
  _check('B5. extra 可叠加', h2['X-Test'] == '1', h2['X-Test'] ?? '');

  _log('== C. 失败升级仍然可用（只去掉「开局随机」）==');

  final host = 'v6.ppqrrs.com';
  final before = UaPool.uaForHost(host);
  UaPool.reportFailure(host, before);
  _check('C1. 失败 1 次不切换', UaPool.uaForHost(host) == before, 'same');

  UaPool.reportFailure(host, before);
  final after = UaPool.uaForHost(host);
  _check('C2. 失败 2 次切换身份', after != before, 'switched');
  _check('C3. 切换后不再是基线串', after != kV2826QuarkUa, 'non-baseline');

  UaPool.reportSuccess(host, after);
  UaPool.reportFailure(host, after);
  _check('C4. 成功后计数清零', UaPool.uaForHost(host) == after, 'stays');

  _log('== D. 状态往返与复位 ==');

  final raw = UaPool.exportState();
  UaPool.reset();
  _check('D1. reset 后回到基线', UaPool.uaForHost(host) == kV2826QuarkUa, 'baseline');

  UaPool.importState(raw);
  _check('D2. importState 恢复 override', UaPool.uaForHost(host) == after, 'restored');

  UaPool.reset();
  _check('D3. 再 reset 归位', UaPool.uaForHost(host) == kV2826QuarkUa, 'baseline');

  _log('\npassed=$_pass failed=$_fail');
  exit(_fail == 0 ? 0 : 1);
}
