// lib/services/shortform_policy.dart
//
// 短剧豁免策略 —— 手机端 / TV 端共用同一套判定口径（Kotlin 侧见 ShortFormPolicy.kt）。
//
// 为什么需要这一层
// ---------------------------------------------------------------------------
// 「加速」不是免费的。本地环回代理的收益来自三件事：多连接叠配额、边下边推、
// 内存预取。这三件都有成本（CPU、内存、一次额外的回环跳转），而成本能否被
// 收益覆盖，取决于源的实际情况：
//
//   · 红果短剧 / 番茄短剧走字节自家 CDN（火山引擎），实测 2–8 MB/s，
//     单集 60–120 秒、4–8 个分片，用户往往是「看了 30 秒就滑走」。
//     这种情况代理是纯负收益：
//       - 预取 6 片 = 用户可能只看 1 片，浪费 5 片的流量与 CPU
//       - 签名 URL（x-expires / x-signature）一旦被改写或补 header 就可能 403
//       - TV 盒子的单核性能扛不住 base64 编解码 + 32MB 池的内存抖动
//
//   · 采集站 / 中小 CDN 的源，单连接被 QoS 压到 200–400 KB/s，
//     分片 6 秒 1–3 MB，不代理必然转圈。
//
// 所以正确做法不是「全开」或「全关」，而是**按源分级**。本文件负责判定，
// 代理层只执行判定结果。
//
// 三条判定理由（按优先级）
// ---------------------------------------------------------------------------
// 1) host 白名单（score +2，单独即可豁免）
//    用户自己维护的域名后缀表。红果短剧的分片域名请按实际抓包填，
//    这里给的默认值是字节系 CDN 的常见后缀，不是猜测的精确域名。
//
// 2) 签名参数（score +2，单独即可豁免）
//    火焰 / 腾讯 / 华为云的 CDN 签名全部在 query 里。任何「重写 URL」
//    的动作都可能破坏签名（顺序、编码、多余参数），而签名失效一律 403。
//    命中这一条时，即使 host 不在白名单也必须豁免。
//
// 3) 内容特征（score +1.5，需与 1 或 2 叠加才够阈值）
//    TARGETDURATION ≤ 3 且分片数 ≤ 30 且总时长 ≤ 240s → 短剧单集形态。
//    这类内容分片少、单集短，预取窗口的边际收益趋近于 0。
//
// 判定结果分两档，不要混用
// ---------------------------------------------------------------------------
//   direct      —— 完全不进代理，302 到原始 URL 交还播放器。
//                  用于红果这类「有自家鉴权链路、代理反而添乱」的源。
//   passthrough —— 进代理但**只透传、不改写播放列表**。
//                  用于「host 像 CDN 但又不确定签名会不会被 header 影响」的灰区；
//                  保留 UA/Referer 注入能力，但不碰 URL 结构。
//
// 注意：豁免 ≠ 不给 headers。防盗链源即使豁免也需要正确的 UA/Referer，
// 这两个概念在调用方必须分开处理（见 fast_proxy_server.dart 的 exempt 分支）。

import 'dart:convert';

enum ExemptAction { none, direct, passthrough }

class ShortFormVerdict {
  final ExemptAction action;

  /// 判定理由，用于日志与线上排查，例如 ['host:douyinvod.com', 'signed:x-expires']
  final List<String> reasons;

  /// 0–5。阈值见 ShortFormPolicy.threshold。
  final double score;

  const ShortFormVerdict(this.action, this.reasons, this.score);

  bool get exempt => action != ExemptAction.none;
  bool get direct => action == ExemptAction.direct;
  bool get passthrough => action == ExemptAction.passthrough;

  @override
  String toString() =>
      'ShortFormVerdict(${action.name}, score=${score.toStringAsFixed(1)}, '
      'reasons=${reasons.isEmpty ? "-" : reasons.join("+")})';
}

class ShortFormPolicy {
  ShortFormPolicy._();

  /// 总开关。置 false 时全部走代理（用于 A/B 对比实测）。
  static bool enabled = true;

  /// 评分阈值。≥ 该值即豁免。
  /// 2.0 的含义：host 命中 或 签名命中，任一条单独成立就豁免。
  static double threshold = 2.0;

  /// 豁免域名后缀。匹配规则：host == 后缀 或 host.endsWith('.后缀')
  ///
  /// ★ 这一份是**起点**，不是定稿。红果短剧的分片域名请按实际抓包增删，
  ///   抓法：播放时看 ExoPlayer 的请求日志，或 `ua-probe.sh` 的同源探测。
  ///   只填你确认过「不需要代理」的域名，多填一个就少一个加速对象。
  static final List<String> exemptHostSuffixes = <String>[
    // 字节系 CDN（红果短剧 / 番茄短剧 / 抖音系分发）
    'zjcdn.com',
    'douyinvod.com',
    'bytecdntp.com',
    'bytetos.com',
    'ibytedtos.com',
    'pstatp.com',
    'snssdk.com',
    'byteimg.com',
    'douyinpic.com',
    'douyinstatic.com',
    // 短剧内容站
    'fanqienovel.com',
    'fanqieapi.com',
    // 你自己抓到的红果域名加在这里，保持一条一行
  ];

  /// 强签名参数：确定是 CDN 签名方案的一部分，命中即证明「URL 被改写必 403」。
  /// 这类命中单独 +2.0，直接判 DIRECT。
  static const Set<String> strongSignedParams = <String>{
    'x-expires', 'x-signature', 'x-quality', // 火山引擎（红果/番茄）
    'x-amz-signature', 'x-amz-credential', 'x-amz-date', 'x-amz-expires', // S3
    'auth_key', 'authkey', // nginx secure_link
    'signature', 'sign', 'sig',
    'hdnts', 'hdntl', 'hdnea', // Akamai
    'wssecret', 'wstime', 'txsecret', 'txtime', // 腾讯云
  };

  /// 弱参数：可能是签名，也可能只是防缓存的时间戳/分桶号。
  /// 大量采集站用 `?t=<毫秒>` 或 `?n=1` 做 cache buster，把它们当签名
  /// 会把需要加速的源全部误判成豁免 —— 那等于把加速功能关掉。
  /// 所以只给 +0.5，单独不足以过阈值，需与内容特征叠加。
  static const Set<String> weakSignedParams = <String>{
    'token', 'access_token', 'expires', 'expire',
    't', 'e', 'key', 'k', 'n', 'uid', 'os', 'platform',
  };

  /// source 名称/ID 里出现这些词 → 直接判短剧源。
  static const List<String> shortFormMarkers = <String>[
    '短剧', '红果', '番茄', 'hongguo', 'fanqie', 'duanju', 'shortplay', 'short_play',
  ];

  // ------------------------------------------------------------------ 判定

  /// [url]      待判定地址（m3u8 或分片均可）
  /// [playlist] 若已拿到播放列表正文，传入可提高判定准确度
  /// [sourceName] / [sourceId] 该源在你配置里的 name / key
  static ShortFormVerdict judge({
    required String url,
    String? playlist,
    String? sourceName,
    String? sourceId,
  }) {
    if (!enabled) {
      return const ShortFormVerdict(ExemptAction.none, <String>[], 0);
    }

    double score = 0;
    final reasons = <String>[];
    ExemptAction action = ExemptAction.none;

    final uri = Uri.tryParse(url);

    // ---- 1. host 后缀
    final host = (uri?.host ?? '').toLowerCase();
    final hitSuffix = _matchHost(host);
    if (hitSuffix != null) {
      score += 2;
      reasons.add('host:$hitSuffix');
      action = ExemptAction.direct;
    }

    // ---- 2. 签名参数（强/弱两档）
    final strong = _firstParam(uri, strongSignedParams);
    if (strong != null) {
      score += 2;
      reasons.add('signed:$strong');
      // 强签名命中时一律 direct：任何改写（含把 URL 包一层本地路径）都等于换了个 URL
      action = ExemptAction.direct;
    }
    final weak = _firstParam(uri, weakSignedParams);
    if (weak != null && strong == null) {
      score += 0.5;
      reasons.add('tokenish:$weak');
    }

    // ---- 3. 内容特征
    final facts = playlist == null
        ? null
        : _PlaylistFacts.parse(playlist);
    if (facts != null && facts.isShortForm) {
      score += 1.5;
      reasons.add('content:${facts.targetDuration}s×${facts.segmentCount}');
      // 单独内容特征不构成豁免，只把灰区推到阈值以上
      if (action == ExemptAction.none && score >= threshold) {
        action = ExemptAction.passthrough;
      }
    }

    // ---- 4. 源名标记
    final label = '${sourceName ?? ''} ${sourceId ?? ''}'.toLowerCase();
    for (final m in shortFormMarkers) {
      if (label.contains(m.toLowerCase())) {
        score += 2;
        reasons.add('source:$m');
        action = ExemptAction.direct;
        break;
      }
    }

    // ---- 5. 单文件 mp4 + host 命中 → 一定是短剧/正片直出
    final path = (uri?.path ?? '').toLowerCase();
    if (path.endsWith('.mp4') && hitSuffix != null) {
      score += 0.5;
      reasons.add('singlefile:mp4');
    }

    if (action == ExemptAction.none && score >= threshold) {
      action = ExemptAction.passthrough;
    }
    if (score < threshold && action != ExemptAction.none && reasons.isEmpty) {
      action = ExemptAction.none;
    }

    return ShortFormVerdict(action, reasons, score);
  }

  /// 供代理层在做 header 注入前调用：豁免的源仍然要 headers，只是不重写 URL。
  static bool shouldInjectHeaders(String url) {
    // 目前两档豁免都需要 headers（防盗链与 UA 分级都在应用层），
    // 所以恒 true。保留这个函数是为了以后接入「连 headers 都不能加」的源。
    return true;
  }

  static String? _matchHost(String host) {
    if (host.isEmpty) return null;
    for (final s in exemptHostSuffixes) {
      final suffix = s.toLowerCase();
      if (host == suffix || host.endsWith('.$suffix')) return suffix;
    }
    return null;
  }

  static String? _firstParam(Uri? uri, Set<String> names) {
    if (uri == null) return null;
    for (final k in uri.queryParameters.keys) {
      if (names.contains(k.toLowerCase())) return k;
    }
    return null;
  }

  // ------------------------------------------------------------------ 自测

  static void selfTest() {
    var pass = 0, fail = 0;
    void check(String name, bool cond, [String extra = '']) {
      if (cond) {
        pass++;
        print('[PASS] $name');
      } else {
        fail++;
        print('[FAIL] $name  $extra');
      }
    }

    enabled = true;
    threshold = 2.0;

    var v = judge(url: 'https://v3-dy-o.zjcdn.com/abc/seg1.ts');
    check('字节 CDN 命中豁免', v.direct, '$v');

    v = judge(url: 'https://v6.ppqrrs.com/20261207/x/index.m3u8');
    check('普通采集站不豁免', !v.exempt, '$v');

    v = judge(url: 'https://v6.ppqrrs.com/a/index.m3u8?x-expires=1&x-signature=aa');
    check('强签名参数单独即豁免', v.direct, '$v');

    v = judge(url: 'https://v6.ppqrrs.com/a/index.m3u8?t=1700000000&n=3');
    check('弱参数(t/n)不单独豁免', !v.exempt, '$v');

    const shortPlaylist = '#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n'
        '#EXTINF:2.0,\nseg1.ts\n#EXTINF:2.0,\nseg2.ts\n#EXT-X-ENDLIST\n';

    v = judge(
      url: 'https://v14.rstuuv.com/a/index.m3u8',
      playlist: shortPlaylist,
    );
    check('内容特征单独不豁免（1.5 < 2.0）', !v.exempt, '$v');

    v = judge(
      url: 'https://v14.rstuuv.com/a/index.m3u8?t=1700000000',
      playlist: shortPlaylist,
    );
    check('内容特征+弱参数 -> passthrough', v.passthrough, '$v');

    v = judge(
      url: 'https://cdn.example.net/a/index.m3u8',
      playlist: '#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\n'
          'a.ts\n#EXTINF:6,\nb.ts\n#EXTINF:6,\nc.ts\n#EXTINF:6,\nd.ts\n'
          '#EXTINF:6,\ne.ts\n#EXTINF:6,\nf.ts\n#EXT-X-ENDLIST\n',
    );
    check('正常 6s 分片不豁免', !v.exempt, '$v');

    v = judge(
      url: 'https://whatever.com/x.m3u8',
      sourceName: '🌸红果短剧',
    );
    check('源名含红果即豁免', v.direct, '$v');

    v = judge(url: 'https://v3-dy-o.zjcdn.com/a/b.mp4');
    check('host 命中 + mp4', v.direct, '$v');

    enabled = false;
    v = judge(url: 'https://v3-dy-o.zjcdn.com/abc/seg1.ts');
    check('总开关关闭后全部走代理', !v.exempt, '$v');
    enabled = true;

    // 短剧事实解析边界
    const facts = _PlaylistFacts(0, 0, 0);
    check('空播放列表不被误判', !facts.isShortForm);

    print('\n$pass passed, $fail failed');
    if (fail > 0) throw StateError('ShortFormPolicy self-test failed');
  }
}

class _PlaylistFacts {
  final int targetDuration;
  final int segmentCount;
  final int totalSeconds;
  const _PlaylistFacts(this.targetDuration, this.segmentCount, this.totalSeconds);

  /// 短剧单集形态：分片短、片数少、总时长不到 4 分钟。
  bool get isShortForm =>
      targetDuration > 0 &&
      targetDuration <= 3 &&
      segmentCount > 0 &&
      segmentCount <= 30 &&
      totalSeconds <= 240;

  static _PlaylistFacts parse(String text) {
    var target = 0;
    var segs = 0;
    var total = 0.0;
    for (final raw in const LineSplitter().convert(text)) {
      final line = raw.trim();
      if (line.isEmpty) continue;
      if (line.startsWith('#EXT-X-TARGETDURATION:')) {
        target = int.tryParse(
                line.substring('#EXT-X-TARGETDURATION:'.length).trim()) ??
            0;
      } else if (line.startsWith('#EXTINF:')) {
        final v = line.substring(8).split(',').first.trim();
        total += double.tryParse(v) ?? 0;
      } else if (!line.startsWith('#')) {
        segs++;
      }
    }
    // 没有 EXTINF 的清单用 targetDuration × 片数估算
    if (total == 0 && target > 0 && segs > 0) {
      total = (target * segs).toDouble();
    }
    return _PlaylistFacts(target, segs, total.round());
  }
}

void main(List<String> args) {
  if (args.contains('--self-test') || args.isEmpty) {
    ShortFormPolicy.selfTest();
    return;
  }
  for (final u in args) {
    print('$u\n  -> ${ShortFormPolicy.judge(url: u)}');
  }
}
