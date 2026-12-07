// lib/services/ua_pool.dart
// 手机端（Dart）统一 UA / Referer 层。与 TV 端 UaPool.kt 逐字对齐。
//
// 为什么必须补这一层
// ---------------------------------------------------------------------------
// TV 端 FastStreamProxy.kt 的字段注释写得很直白：
//
//   // 解密自咕噜咕噜官方核心库的白名单 UA 伪装库
//   // （华为、夸克、小米主流安卓内核，突破采集站 QoS 恶意限速）
//
// 手机端全链路没有这层。m3u8_service.dart 用桌面 Chrome/91，
// http_shared.dart 用桌面 Chrome/147，零移动端标识。
// 同一个源：TV 走白名单通道 2-5 MB/s，手机被 QoS 压到 200-400 KB/s。
// 这就是「TV 秒开、手机转圈」的架构性原因，不是网络差异。
//
// 三个设计决定（每条都对应 TV 端现有实现的一个缺陷）
// ---------------------------------------------------------------------------
// 1) 按 host 稳定绑定，不随机。
//    TV 端 getRandomWhitelistUa() 每次请求 SecureRandom 取一个，同一集
//    400 个分片可能轮换 4 个身份。若源把 UA 纳入签名，或 WAF 对
//    「同一连接 UA 突变」打异常分，表现就是偶发 403 / 偶发卡顿。
//    这里用 FNV-1a(host) % 4 固定绑定，同一域名永远同一身份。
//
// 2) 测速与播放必须同一 UA。
//    TV 端 SpeedTestService.UA 是 Chrome/91（桌面），而播放走白名单 UA。
//    测出来的是「被限速后的速度」，好源被判成慢源甚至 FAILED。
//    手机端接入本类后，TtfbProbe / _measureLatency / 正式播放共用
//    UaPool.headersFor()，三处身份一致。
//
// 3) 失败升级，不做随机跳。
//    同一 host + 同一 UA 连续 2 次失败（403/timeout/空 body），才切到池中
//    下一个 identity；成功一次即清零。升级后写进 override，跨会话保留。

import 'dart:convert';

class UaEntry {
  final String id;
  final String ua;
  final String note;
  const UaEntry(this.id, this.ua, this.note);
}

class UaPool {
  UaPool._();

  /// 与 TV 端 FastStreamProxy.WHITELIST_USER_AGENTS、手机端
  /// exo_player_backend.open() 的兜底 UA 逐字 1:1。
  /// 注：quark 那条原文是 `Build/UP1A.231005.007);`（带分号），两端都是这个值，
  ///    这里保持原样不改 —— 单边"修正"会让手机/TV 的 UA 分叉，
  ///    反而制造出第 8 个身份。要清理就两端同时改。
  static const List<UaEntry> whitelist = [
    UaEntry(
      'quark',
      'Mozilla/5.0 (Linux; Android 14; 22081212C Build/UP1A.231005.007); '
          'AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.260 '
          'Mobile Safari/537.36 Quark/7.4.3.700',
      '夸克浏览器 + Redmi K50 至尊版',
    ),
    UaEntry(
      'huawei_browser',
      'Mozilla/5.0 (Linux; Android 12; JY-960 Build/SP1.210811.001) '
          'AppleWebKit/537.36 (KHTML, like Gecko) Chrome/88.0.4324.93 '
          'HuaweiBrowser/12.0.1.302 Mobile Safari/537.36',
      '华为浏览器 12.0.1.302 + JY-960',
    ),
    UaEntry(
      'xiaomi',
      'Mozilla/5.0 (Linux; Android 13; 23049RAD8C Build/TKQ1.221114.001) '
          'AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.6099.230 '
          'Mobile Safari/537.36',
      '小米 13',
    ),
    UaEntry(
      'harmony',
      'Mozilla/5.0 (Linux; Android 12; HarmonyOS; NOH-AN00) '
          'AppleWebKit/537.36 (KHTML, like Gecko) Chrome/99.0.4844.88 '
          'Mobile Safari/537.36',
      '鸿蒙 + 华为 Mate40 Pro',
    ),
  ];

  /// 桌面回退。池中 4 个全部失败时才用；与 HttpShared.userAgent 保持一致，
  /// 避免两套桌面 UA 再次分叉。
  static const UaEntry desktop = UaEntry(
    'desktop',
    'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 '
        '(KHTML, like Gecko) Chrome/147.0.7727.139 Safari/537.36',
    '桌面 Chrome 147（回退）',
  );

  /// host(lowercase) -> 强制使用的 UA id。持久化后跨会话保留。
  static final Map<String, String> _override = {};

  /// "host|uaId" -> 连续失败次数。
  static final Map<String, int> _fails = {};

  static const int _promoteAfter = 2;

  // ---------------------------------------------------------------- 绑定

  static String hostOf(String url) {
    try {
      return (Uri.parse(url).host).toLowerCase();
    } catch (_) {
      return '';
    }
  }

  static String originOf(String url) {
    try {
      final u = Uri.parse(url);
      if (u.scheme.isEmpty || u.host.isEmpty) return '';
      return '${u.scheme}://${u.host}/';
    } catch (_) {
      return '';
    }
  }

  static UaEntry entryForHost(String host) {
    final h = host.toLowerCase();
    final forced = _override[h];
    if (forced != null) {
      for (final e in whitelist) {
        if (e.id == forced) return e;
      }
      if (forced == desktop.id) return desktop;
    }
    // ★ v2.9.5：默认身份回到夸克（= v2.8.26 硬编码的那一条）。
    //
    //   v2.9.0 改成 `whitelist[fnv1a(host) % 4]`，即同一批源里有 3/4 概率
    //   拿到非夸克身份。用户实测分叉点正好在这：「2.8.26 能播、2.9.x 黑屏
    //   00:00」。采集站的鉴权 / WAF 是按 **UA 白名单**放行的，夸克那条是
    //   咕噜官方核心里跑通的身份；开局随机换一条，命中拦截就是拿不到 m3u8，
    //   而 video_player 在 manifest 解析失败时**不抛异常**，只给空时间轴。
    //
    //   失败升级（reportFailure 连续 2 次）仍然能换身份 —— 保留升级能力，
    //   只去掉「开局随机」这个不确定源。定位问题需要的是一致性，不是分布。
    if (h.isEmpty) return whitelist[0];
    return whitelist[0];
  }

  static String uaForHost(String host) => entryForHost(host).ua;

  // ---------------------------------------------------------------- 反馈

  static void reportSuccess(String host, String ua) {
    final h = host.toLowerCase();
    final id = _idOf(ua);
    if (id == null) return;
    _fails.remove('$h|$id');
  }

  static void reportFailure(String host, String ua) {
    final h = host.toLowerCase();
    final id = _idOf(ua);
    if (id == null) return;

    final key = '$h|$id';
    final n = (_fails[key] ?? 0) + 1;
    if (n < _promoteAfter) {
      _fails[key] = n;
      return;
    }

    _fails.remove(key);
    final idx = whitelist.indexWhere((e) => e.id == id);
    if (idx < 0) return;
    // 4 个白名单轮完仍失败，落到桌面回退（有些源只认桌面 UA）
    final nextId = idx + 1 < whitelist.length
        ? whitelist[idx + 1].id
        : desktop.id;
    _override[h] = nextId;
  }

  static String? _idOf(String ua) {
    for (final e in whitelist) {
      if (e.ua == ua) return e.id;
    }
    if (ua == desktop.ua) return desktop.id;
    return null;
  }

  // ---------------------------------------------------------------- 请求头

  /// 所有出网请求统一走这里：测速、解析、分片下载、播放列表拉取。
  /// 保证同一 host 在三个链路上是同一个身份。
  static Map<String, String> headersFor(
    String url, {
    Map<String, String>? extra,
  }) {
    final host = hostOf(url);
    final headers = <String, String>{
      'User-Agent': uaForHost(host),
      'Accept': '*/*',
      'Accept-Language': 'zh-CN,zh;q=0.9,en;q=0.8',
    };
    final origin = originOf(url);
    if (origin.isNotEmpty) headers['Referer'] = origin;
    if (extra != null) headers.addAll(extra);
    return headers;
  }

  // ---------------------------------------------------------------- 持久化

  static String exportState() => jsonEncode({
        'v': 1,
        'override': _override,
        'fails': _fails,
      });

  static void importState(String raw) {
    try {
      final m = jsonDecode(raw);
      if (m is! Map) return;
      _override.clear();
      _fails.clear();
      final o = m['override'];
      if (o is Map) {
        o.forEach((k, v) {
          if (k is String && v is String) _override[k.toLowerCase()] = v;
        });
      }
      final f = m['fails'];
      if (f is Map) {
        f.forEach((k, v) {
          if (k is String && v is int) _fails[k] = v;
        });
      }
    } catch (_) {}
  }

  /// 接进项目后替换成 SharedPreferences 读写即可：
  ///   final sp = await SharedPreferences.getInstance();
  ///   UaPool.importState(sp.getString('ua_pool_v1') ?? '{}');
  ///   // 每次 reportFailure 后 sp.setString('ua_pool_v1', UaPool.exportState());
  static void reset() {
    _override.clear();
    _fails.clear();
  }

  static Map<String, String> snapshot() {
    final out = <String, String>{'__whitelist__': whitelist.map((e) => e.id).join(',')};
    _override.forEach((k, v) => out[k] = v);
    _fails.forEach((k, v) => out[k] = '$v');
    return out;
  }

  // ---------------------------------------------------------------- 自测

  static void selfTest() {
    reset();
    var ok = 0, bad = 0;

    void check(String name, bool cond) {
      print('${cond ? '[PASS]' : '[FAIL]'} $name');
      cond ? ok++ : bad++;
    }

    // 1) 稳定绑定：同 host 两次结果必须一致
    final a1 = uaForHost('v6.ppqrrs.com');
    final a2 = uaForHost('v6.ppqrrs.com');
    check('同 host 绑定稳定', a1 == a2);

    // 2) 默认身份：不同 host 必须**全部**落到夸克（v2.8.26 基线）
    final hosts = [
      'v6.ppqrrs.com', 'v6.adfg8.vip', 'yv14.qwe132456.cc',
      'hn.bfvvs.com', 'v.gsuus.com', 'api.guangsuapi.com',
      'v14.rstuuv.com', 'cdn.example.net',
    ];
    final seen = hosts.map(uaForHost).toSet();
    check('默认身份恒为夸克 (实际 ${seen.length} 种)', seen.length == 1);
    check('默认身份 == v2.8.26 硬编码串', seen.first == whitelist[0].ua);

    // 3) 连续失败 2 次后升级
    final host = 'v6.ppqrrs.com';
    final before = uaForHost(host);
    reportFailure(host, before);
    check('失败 1 次不切换', uaForHost(host) == before);
    reportFailure(host, before);
    final after = uaForHost(host);
    check('失败 2 次切换身份', after != before);
    print('        $before  ->  $after');

    // 4) 成功清零：再失败 1 次不应立即升级
    reportSuccess(host, after);
    reportFailure(host, after);
    check('成功后计数清零', uaForHost(host) == after);

    // 5) headers 完整性
    final h = headersFor('https://v6.adfg8.vip/20261207/abc/index.m3u8');
    check('headers 含 UA', (h['User-Agent'] ?? '').isNotEmpty);
    check('headers 含 Referer', h['Referer'] == 'https://v6.adfg8.vip/');
    check('Referer 不含路径', !(h['Referer'] ?? '').contains('/20261207'));

    // 6) 持久化往返
    final raw = exportState();
    reset();
    importState(raw);
    check('state 往返保留 override', uaForHost(host) == after);

    // 7) 空 host 不崩
    check('空 host 回退到池首', uaForHost('') == whitelist[0].ua);

    print('\n$ok passed, $bad failed');
    if (bad > 0) throw StateError('UaPool self-test failed');
  }
}

void main(List<String> args) {
  if (args.contains('--self-test') || args.isEmpty) {
    UaPool.selfTest();
    return;
  }
  for (final u in args) {
    final e = UaPool.entryForHost(UaPool.hostOf(u));
    print('$u\n  -> ${e.id}  (${e.note})');
  }
}
