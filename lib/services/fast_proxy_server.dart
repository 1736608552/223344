// lib/services/fast_proxy_server.dart
//
// 手机端本地环回加速代理（L1 代理 + L3 边下边推 + L4 预取池 + L5 列表重写）。
// 设计对标 tv/.../proxy/FastStreamProxy.kt，但修掉了它全部的已知缺陷。
//
// 为什么手机端需要这一层
// ---------------------------------------------------------------------------
// exo_player_backend.dart 的注释自己写着：
//   v2.3.0: 视频加速 (VideoProxyServer / CfOptimizer) 整个删了
//   v2.2.7 行为: ExoPlayer 直连 CDN, 无任何代理层
//
// 直连的代价是三件：
//   1) 单条 TCP 连接 → 中小 CDN 按连接限速（100–300 KB/s），没有并发叠加
//   2) ExoPlayer 默认缓冲 min 15s / max 50s → 首片必须整片到齐才开始解码
//   3) 每个分片都重新 DNS + TCP + TLS → 400 片累积白等数十秒
//
// 本类把这三点全部接管：6 路并发、首块即推、连接池复用。
//
// 与 TV 端的刻意差异（每一条都是 TV 端已有缺陷的修正）
// ---------------------------------------------------------------------------
//   · 端口 0 由系统分配，不用硬编码 28258  —— TV 端硬编码，第二次 start() 直接崩
//   · 随机 token 门禁                        —— 防其他 App 借用本代理做 SSRF
//   · 播放池 6 / 预取池 3 分离               —— TV 端共用一个池，预取把播放饿死
//   · 分片缓存只收「字节数等于完整长度」的   —— TV 端用 totalRead 判完整但只存前 12MB，命中后花屏
//   · 流式路径一律 chunked，绝不先声明长度   —— TV 端先 flush 了 Content-Length，中途断流播放器永久等待
//   · Range 从缓存切 206                     —— 拖进度条不整片回源
//   · 短剧豁免：302 交还播放器               —— 红果这类源代理是负收益
//
// 依赖：仅 dart:io / dart:async / dart:convert，零第三方包。
// 接入：见文件末尾的 INTEGRATION 段。

import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

import 'shortform_policy.dart';
import 'ua_pool.dart';

/// 代理层的一条诊断记录。
///
/// 为什么代理内部要自己留日志：v2.9.0/v2.9.1 出问题时，Diary 里只有
/// 「initialize 失败」这一句，看不出是哪个请求、哪个状态码、哪一跳挂的。
/// 用户能提供的唯一线索就是「没速度」「黑屏」，完全无法定位。
class ProxyLogEntry {
  ProxyLogEntry(this.at, this.level, this.event, this.detail);
  final DateTime at;
  final String level; // info / warn / error
  final String event;
  final String detail;

  String get hms =>
      '${at.hour.toString().padLeft(2, '0')}:'
      '${at.minute.toString().padLeft(2, '0')}:'
      '${at.second.toString().padLeft(2, '0')}';

  @override
  String toString() =>
      '$hms [$level] $event${detail.isEmpty ? '' : ' | $detail'}';
}

class FastProxyStats {
  int playlistRequests = 0;
  int segmentRequests = 0;
  int cacheHits = 0;
  int cacheMisses = 0;
  int bytesServed = 0;
  int bytesUpstream = 0;
  int prefetchTasks = 0;
  int prefetchBytes = 0;
  int exemptHits = 0;
  int errors = 0;
  int cacheBytes = 0;
  int cacheEntries = 0;

  /// ★ v2.9.14：错误必须按「谁的问题」分开计数。
  ///
  /// v2.9.13 及以前只有一个 `errors`，而熔断阈值就是拿它算的 ——
  /// 于是「源站 404」「玩家拖动进度条把在飞的分片请求掐断」这类
  /// **与代理无关**的事件也被当成代理故障，攒够 8 次就把代理整体关掉。
  /// 用户看到的就是「正常播放不卡、一快进就卡、还没速度」。
  int upstreamErrors = 0; // 上游 4xx/5xx、短包：源站的问题
  int clientAborts = 0; // 播放器主动断开（seek / 切源）：预期行为

  /// ★ v2.9.15：fail-open 次数 —— 代理「处理不了 / 不该处理」时 302 把
  /// 播放器交还上游的次数。这个数字应该等于「本该出现在日志里的 5xx」，
  /// 一个应该是 0 的开销计数器：出现了说明代理内部真的出了问题，
  /// 但用户那次播放没受影响（播放器直连拿到了数据）。
  int failOpens = 0;

  Map<String, dynamic> toJson() => <String, dynamic>{
    'playlist': playlistRequests,
    'segment': segmentRequests,
    'hit': cacheHits,
    'miss': cacheMisses,
    'hitRate': (cacheHits + cacheMisses) == 0
        ? 0.0
        : cacheHits / (cacheHits + cacheMisses),
    'outMB': bytesServed / 1048576,
    'upMB': bytesUpstream / 1048576,
    'savedMB': (bytesServed - bytesUpstream) / 1048576,
    'prefetchTasks': prefetchTasks,
    'prefetchMB': prefetchBytes / 1048576,
    'exempt': exemptHits,
    'errors': errors,
    'upstreamErrors': upstreamErrors,
    'clientAborts': clientAborts,
    'failOpen': failOpens,
    'cacheMB': cacheBytes / 1048576,
    'cacheEntries': cacheEntries,
  };
}

class FastProxyServer {
  FastProxyServer({
    this.cacheMaxBytes = 32 * 1024 * 1024,
    this.maxSegmentBytes = 12 * 1024 * 1024,
    this.preloadWindow = 6,
    this.preloadAhead = 6,
    this.playConcurrency = 6,
    this.prefetchConcurrency = 3,
    this.upstreamTimeout = const Duration(seconds: 12),
  });

  // ------------------------------------------------------------------ 参数

  /// 内存池上限。TV 盒子给 32MB，手机上 48MB 更从容（现代机型堆内可用 200MB+）。
  final int cacheMaxBytes;

  /// 单分片允许进池的最大字节数。超过则流式透传、不入池。
  /// 这个上限是必须的：TV 端缺少它（只截断到 12MB 却当成完整），导致花屏。
  final int maxSegmentBytes;

  /// 预取窗口：拿到播放列表后立刻并发拉前 N 片。
  final int preloadWindow;

  /// 滚动预取跨度：每播完一片，向后拉 N 片。
  /// 这是咕噜咕噜那套「播一片、拉六片」的滚轮，缺了它代理只在起播时有效，
  /// 播到第 7 片之后仍然逐片回源，转圈照旧。
  final int preloadAhead;

  /// 上游并发连接数。对应 TV 端的 newFixedThreadPool(6)。
  /// 这也是「多连接叠加配额」的来源 —— 单连接被限速 200KB/s，6 路就是 1.2MB/s。
  final int playConcurrency;

  /// 预取并发。必须小于播放并发，且用独立配额，否则播放请求会被预取饿死。
  final int prefetchConcurrency;

  final Duration upstreamTimeout;

  // ------------------------------------------------------------------ 内部状态

  static FastProxyServer? _instance;
  static FastProxyServer? get instance => _instance;

  HttpServer? _server;
  String _token = '';
  bool _running = false;

  // v2.9.1 —— 三个独立 HttpClient，这是「没速度」的根治点。
  //
  //   v2.9.0 只有一个 _client，且 maxConnectionsPerHost = 6。信号量虽然
  //   分成了 play(6)/prefetch(3)，但底层连接池只有 6 条。三者共用时，
  //   9 个在飞的请求抢 6 条 TCP，多出来的在 HttpClient 的 _connectionTarget
  //   队列里等「前一个下载完」。Dart 的排队不区分优先级 —— 预取占住的那几条
  //   连接要等整片下完（1-3MB）才释放，播放请求就干等，等满 upstreamTimeout
  //   直接抛 TimeoutException → 500 → 播放器表现为「点了没反应 / 一直转圈」。
  //
  //   连接池是 per-HttpClient 的，所以隔离连接池才是真隔离。三套：
  //     _playClient     6 条，只给播放器要的分片
  //     _prefetchClient 3 条，只给后台预取（被拉黑/变慢也影响不到播放）
  //     _metaClient     3 条，给 m3u8 / key（起播第一步，绝不能被分片挤掉）
  late final HttpClient _playClient = HttpClient()
    ..maxConnectionsPerHost = playConcurrency
    ..autoUncompress = false
    ..connectionTimeout = const Duration(seconds: 5)
    ..idleTimeout = const Duration(seconds: 60);

  late final HttpClient _prefetchClient = HttpClient()
    ..maxConnectionsPerHost = prefetchConcurrency
    ..autoUncompress = false
    ..connectionTimeout = const Duration(seconds: 5)
    ..idleTimeout = const Duration(seconds: 60);

  // ★ v2.9.2：meta 池必须开自动解压。
  //
  //   国内不少源站/CDN 对文本资源**无条件** gzip（不看 Accept-Encoding）。
  //   v2.9.0/v2.9.1 三个 client 全设 autoUncompress = false：
  //     · false → Dart 不发 Accept-Encoding，也**不会**解压响应
  //     · 源站照样回 Content-Encoding: gzip
  //     · _readAllText 拿到 gzip 二进制，utf8.decode(allowMalformed) 出一堆 U+FFFD
  //     · 重写后交给播放器的根本不是合法 m3u8
  //     · 播放器 manifest 解析失败 → duration = 0
  //     · 用户看到的就是「黑屏 + 00:00 / 00:00」
  //   meta 通道只承载 m3u8 / 密钥，没有 Range 语义负担，开解压是纯收益。
  late final HttpClient _metaClient = HttpClient()
    ..maxConnectionsPerHost = 3
    ..autoUncompress = true
    ..connectionTimeout = const Duration(seconds: 5)
    ..idleTimeout = const Duration(seconds: 60);

  late final _SegCache _cache = _SegCache(cacheMaxBytes);
  late final _Sem _playSem = _Sem(playConcurrency);
  late final _Sem _prefetchSem = _Sem(prefetchConcurrency);

  /// 正在预取中的 URL。没有它，每次播放命中都推进 6 片窗口，
  /// 同一片会被反复入队 —— 6 个并发播放请求就是 36 次重复下载。
  /// ★ v2.9.17：死 host 负缓存。
  ///
  ///   现场（用户 13:26–13:27 日记）：一条采集源的清单在 `v.gsuus.com`，
  ///   但分片全指向已停用的 `gs.gszyi.com`。每要一片就要付一次
  ///   `connectionTimeout`（5s）或 TLS 握手超时，才落到 fail-open。
  ///   528 片里只要有十几片指向这个死域名，用户就白等 1 分钟，
  ///   表现为「卡、没速度」，而日志里只有几条 SocketException。
  ///
  ///   同一个 host 连续失败达到阈值后判死 60 秒：期间该 host 的请求
  ///   直接 302（<1ms），不再等 connect 超时。到期自动重试。
  ///   host → 到期毫秒
  final Map<String, int> _deadHosts = <String, int>{};

  /// host → 连续连接层失败次数（成功即清零）
  final Map<String, int> _hostFails = <String, int>{};

  /// 连续几次连接层失败算「这个 host 死了」。取 3：单次抖动（弱网换 IP、
  /// CDN 边缘节点偶发拒绝）不该判死，3 次已经是稳定的不可达。
  static const int _deadHostFailThreshold = 3;

  /// 判死时长。60s 与熔断的基础冷却同量级：够跳过一个死域名的整段播放，
  /// 又不至于源站恢复后长时间不回来。
  static const int _deadHostTtlSec = 60;

  final Set<String> _prefetchInflight = <String>{};
  int _prefetchQueued = 0;

  /// ★ v2.9.14：预取「世代」。每次检测到跳片（拖动进度条 / 切集）就 +1，
  /// 排队中还没开跑的旧任务在拿到信号量后直接作废 —— 否则 seek 之后
  /// 后台还在拼命下载**旧位置**的 6 片（每片 1~3MB），把上行带宽吃干净，
  /// 播放器要的目标片反而排不到带宽。这就是「快进就卡、还没速度」。
  int _prefetchEpoch = 0;

  /// 每组的「上一片序号」，用来识别跳片。
  final Map<String, int> _lastServedIdx = <String, int>{};

  /// seek 之后的降档窗口：接下来 N 片只预取 2 片，把带宽让给播放请求。
  int _warmupLeft = 0;

  // ---------------------------------------------------------------- 熔断
  //
  // v2.9.0 的教训：代理层一旦在当前机型/当前源上水土不服，用户拿到的
  // 结果比 v2.8.26 的纯直连还差（「直接播放没速度」）。加速层永远只能是
  // 增益项，不能成为新的故障点。所以连续失败达到阈值就整体降级：
  // playlistUrlFor 返回 null → 后续全部直连，行为等同未接入代理。
  //
  // ★ v2.9.14：熔断口径重写。
  //
  //   线上日记（12:29）暴露了两个致命误判：
  //     1. 播放器重试一条**已失效的源地址**，源站连回 8 次 404 ——
  //        这 8 次全被算成代理失败 → 熔断 → 整场会话的加速被关掉，
  //        之后连正常的源也一律直连（日记里 proxied=false），
  //        顺序播放靠 ExoPlayer 缓冲掩盖得住，一 seek 立刻暴露：没速度、卡。
  //     2. 拖动进度条时播放器会主动掐断在飞的分片请求（Connection closed），
  //        旧实现也当成失败计分 —— 连续拖几下就能自己把代理拖进熔断。
  //
  //   现在只有**代理自身故障**才计分。v2.9.15 又把口径收窄了一步：
  //   「清单读取超时」「上游 socket 超时」也归上游（源站慢），只记
  //   upstreamErrors + fail-open 302 —— 因为「代理 12s 读不完」丢给播放器
  //   直连往往还能播，回 5xx 只会让它把好源判死。
  //   真正进熔断的只剩一类：代理自己的代码抛了非 I/O 异常。
  //
  //   ★ v2.9.15：所有失败路径都不再回 5xx，改为 302 交还上游（fail-open）。
  //   熔断因此从「第一反应」降级为「最后一道保险」：连续 8 次自身 bug
  //   才整场直连，而单次故障只影响那一个请求。
  //
  //   另外熔断不再是「进程级永久」：冷却到期自动半开试探，成功即恢复；
  //   反复失败则冷却翻倍（60s → 120s → 240s → 300s 封顶）。
  static const int _failThreshold = 8;
  static const int _cooldownBaseSec = 60;
  static const int _cooldownMaxSec = 300;
  int _consecutiveFailures = 0;
  bool _degraded = false;
  DateTime? _degradedAt;
  int _cooldownSec = _cooldownBaseSec;

  bool get degraded => _degraded;

  void _markOk() {
    _consecutiveFailures = 0;
    if (_degraded) {
      _degraded = false;
      _degradedAt = null;
      _cooldownSec = _cooldownBaseSec;
      _log('熔断恢复：代理已重新接管', level: 'info');
    }
  }

  /// 代理自身故障 —— 唯一会推进熔断计数的入口。
  void _markFail({String reason = ''}) {
    _consecutiveFailures++;
    if (_degraded || _consecutiveFailures < _failThreshold) return;
    _degraded = true;
    _degradedAt = DateTime.now();
    _cache.clear();
    _groups.clear();
    _prefetchInflight.clear();
    _prefetchQueued = 0;
    _log(
      '熔断：$_consecutiveFailures 次连续代理故障'
      '${reason.isEmpty ? '' : '($reason)'}，已降级为直连 $_cooldownSec 秒后自动试探',
      level: 'error',
    );
  }

  /// 上游 4xx/5xx / 短包：源站的问题，代理只是搬运工，不背这个锅。
  void _markUpstreamError() {
    stats.upstreamErrors++;
  }

  /// 播放器主动断开（seek / 切源 / 退出）：预期行为，绝不能计入熔断。
  void _markClientAbort() {
    stats.clientAborts++;
  }

  // ------------------------------------------------------- 死 host 负缓存

  /// 该 host 是否已在负缓存里（命中即短路，不再发起连接）。
  bool _hostShortCircuited(Uri target) {
    final until = _deadHosts[target.host];
    if (until == null) return false;
    if (DateTime.now().millisecondsSinceEpoch >= until) {
      _deadHosts.remove(target.host);
      _hostFails.remove(target.host);
      _log('host 负缓存到期，重新尝试', level: 'info', detail: target.host);
      return false;
    }
    return true;
  }

  /// 记一次「连接层失败」（DNS 失败 / connect 超时 / TLS 握手被掐）。
  /// 连续 [_deadHostFailThreshold] 次即判死 [_deadHostTtlSec] 秒。
  void _noteHostFailure(Uri target, Object e) {
    final n = (_hostFails[target.host] ?? 0) + 1;
    _hostFails[target.host] = n;
    if (n < _deadHostFailThreshold || _deadHosts.containsKey(target.host)) {
      return;
    }
    _deadHosts[target.host] =
        DateTime.now().millisecondsSinceEpoch + _deadHostTtlSec * 1000;
    _log(
      'host 连续 $n 次连接失败，判死 ${_deadHostTtlSec}s'
      '（期间该 host 直接 302，不再等连接超时）',
      level: 'warn',
      detail: '${target.host} | $e',
    );
  }

  /// 连接成功：清掉该 host 的失败计数与负缓存（源站恢复了就立刻回来）。
  void _noteHostOk(Uri target) {
    final hadFail = _hostFails.remove(target.host) != null;
    final wasDead = _deadHosts.remove(target.host) != null;
    if (wasDead) {
      _log('host 恢复，解除负缓存', level: 'info', detail: target.host);
    } else if (hadFail) {
      // 只清计数，不打扰日志（正常抖动）
    }
  }

  /// ★ v2.9.15：fail-open —— 代理不能或不该服务这个请求时，**302 把播放器
  /// 交还给上游原始地址**，而不是回 500 / 502 / 504。
  ///
  /// 为什么不回 5xx（这是 v2.9.0~v2.9.14 一直没想清楚的一点）：
  ///   播放器（ExoPlayer 的 LoadErrorHandlingPolicy / mpv）拿到 4xx-5xx 的
  ///   默认反应是「**这个源坏了**」—— 把整个 `MediaItem` 拉黑、换源、报错。
  ///   于是一次代理内部异常，会被放大成「这条本来好好的源失效了」：
  ///   用户看到换源、黑屏、或者干脆播放失败，而我们只是某个分片没接住。
  ///
  ///   302 是**逐请求**粒度的：这一片你去源站直连，下一片照样回来找代理，
  ///   代理恢复后自动重新接管。故障被限制在一次请求内，不外溢到整条源。
  ///
  ///   这条路径与 `ShortFormPolicy.judge` 的短剧豁免（302 直连字节 CDN）
  ///   完全同构 —— 那条已经在生产跑了几十个版本，播放器确实会跟随 302
  ///   并从 `Location` 取流，不是新机制。
  ///
  /// 返回 true  = 已回 302（播放器会直连）
  /// 返回 false = 响应头已经发出（边推边攒已开始），只能收尾，改不了状态码
  Future<bool> _failOpen(HttpRequest req, Uri? target) async {
    if (target == null) return false;
    try {
      final res = req.response;
      res.statusCode = HttpStatus.found;
      res.headers.set(HttpHeaders.locationHeader, target.toString());
      res.headers.set(HttpHeaders.cacheControlHeader, 'no-store');
      res.headers.set(HttpHeaders.connectionHeader, 'close');
      stats.failOpens++;
      await res.close();
      return true;
    } catch (_) {
      // 已经吐过字节了 —— statusCode 赋值会抛 StateError。收尾即可，
      // 播放器这边表现为一个截断的 200，它会重试；比卡死强。
      try {
        await req.response.close();
      } catch (_) {}
      return false;
    }
  }

  final FastProxyStats stats = FastProxyStats();

  // ------------------------------------------------------------ 诊断日志
  //
  // 环形缓冲 96 条，全在内存，不落盘。三条出口：
  //   · /__diag      纯文本，adb / curl 直接看
  //   · recentLogs() UI 诊断面板直接渲染
  //   · logSink      注入 DiaryService.add，汇进现有播放日记
  // 本文件保持零 Flutter 依赖（CI 用裸 dart 跑 smoke），所以用回调注入。
  static const int _logLimit = 96;
  final List<ProxyLogEntry> _logRing = <ProxyLogEntry>[];

  /// 注入点：`FastProxyServer.instance?.logSink = DiaryService.add;`
  void Function(String line)? logSink;

  /// 最近一次「拿到但不是 m3u8」的响应首段，排查登录墙 / 错误页用。
  String? _lastBadPlaylist;

  List<ProxyLogEntry> recentLogs({int limit = 32}) {
    final n = limit < 0
        ? 0
        : (limit > _logRing.length ? _logRing.length : limit);
    return _logRing.sublist(_logRing.length - n);
  }

  String recentLogText({int limit = 32}) =>
      recentLogs(limit: limit).map((e) => e.toString()).join('\n');

  void _log(String event, {String level = 'info', String detail = ''}) {
    final e = ProxyLogEntry(DateTime.now(), level, event, detail);
    _logRing.add(e);
    while (_logRing.length > _logLimit) {
      _logRing.removeAt(0);
    }
    final line = e.toString();
    stderr.writeln('[FastProxy] $line');
    // 日记回流不能影响播放：回调里抛异常就静默丢弃
    try {
      logSink?.call(line);
    } catch (_) {}
  }

  /// group -> 该组解析出的分片绝对 URL 列表，用于 idx 顺序预取。
  final Map<String, List<String>> _groups = <String, List<String>>{};

  int get port => _server?.port ?? 0;
  String get token => _token;
  bool get running => _running;

  // ------------------------------------------------------------------ 生命周期

  Future<int> start() async {
    if (_running) return port;

    _token = _randomToken();
    _server = await HttpServer.bind(
      InternetAddress.loopbackIPv4,
      0, // ← 系统分配，避免与 TV 端 28258 或系统端口冲突
      shared: false,
    );
    _server!.autoCompress = false; // 压缩会破坏 Range 语义
    _running = true;

    _server!.listen(
      _onRequest,
      onError: (Object e) {
        stats.errors++;
        _log('server error', level: 'error', detail: '$e');
      },
    );

    _instance = this;
    return port;
  }

  /// 进程内单例启动。main() 里 await 一次即可。
  ///   重复调用安全（已在跑就直接返回），绑定失败会抛出，由调用方决定是否降级直连。
  static Future<FastProxyServer> boot({
    int cacheMaxBytes = 32 * 1024 * 1024,
    int maxSegmentBytes = 12 * 1024 * 1024,
    int preloadWindow = 6,
    int playConcurrency = 6,
    int prefetchConcurrency = 3,
    Duration upstreamTimeout = const Duration(seconds: 12),
  }) async {
    final existing = _instance;
    if (existing != null && existing.running) return existing;

    final s = FastProxyServer(
      cacheMaxBytes: cacheMaxBytes,
      maxSegmentBytes: maxSegmentBytes,
      preloadWindow: preloadWindow,
      playConcurrency: playConcurrency,
      prefetchConcurrency: prefetchConcurrency,
      upstreamTimeout: upstreamTimeout,
    );
    await s.start();
    _instance = s;
    s._log(
      'listening 127.0.0.1:${s.port} '
      'cache=${cacheMaxBytes ~/ (1024 * 1024)}MB '
      'play=$playConcurrency prefetch=$prefetchConcurrency',
    );
    return s;
  }

  /// main() 里 `await FastProxyServer.boot()` 之后，播放链路自动接管；
  /// 要整体关掉（A/B 对照）只需把 [ShortFormPolicy.enabled] 之外再加一个开关，
  /// 最省的做法是给 boot() 传一个"不启动"，此时 instance 为 null → 全部直连。
  static Future<void> shutdown() async {
    final s = _instance;
    _instance = null;
    if (s != null) await s.stop();
  }

  Future<void> stop() async {
    _running = false;
    _groups.clear();
    _cache.clear();
    try {
      await _server?.close(force: true);
    } catch (_) {}
    _server = null;
    if (identical(_instance, this)) _instance = null;
  }

  static String _randomToken() {
    final r = Random.secure();
    final b = List<int>.generate(16, (_) => r.nextInt(256));
    return b.map((e) => e.toRadixString(16).padLeft(2, '0')).join();
  }

  // ------------------------------------------------------------------ 对外集成接口

  /// 把源站 m3u8 转成代理入口地址。
  ///
  /// 返回 null 表示「这个源应当直连」——调用方拿到 null 时：
  ///   · 用原始 URL 交给播放器
  ///   · 仍然通过 UaPool.headersFor(original) 注入 UA/Referer
  /// 这就是短剧豁免的落地方式：不代理，但依然给对的身份。
  String? playlistUrlFor(
    String original, {
    String? sourceName,
    String? sourceId,
  }) {
    if (!_running) return null;
    // 已熔断：冷却期内全部交还直连；冷却到期后半开试探一次
    if (_degraded) {
      final since = _degradedAt;
      final cooled = since == null ||
          DateTime.now().difference(since).inSeconds >= _cooldownSec;
      if (!cooled) return null;
      _degraded = false;
      _consecutiveFailures = 0;
      _cooldownSec = (_cooldownSec * 2).clamp(_cooldownBaseSec, _cooldownMaxSec);
      _log(
        '熔断冷却到期，半开试探（再次失败则冷却 ${_cooldownSec}s）',
        level: 'info',
      );
    }

    final v = ShortFormPolicy.judge(
      url: original,
      sourceName: sourceName,
      sourceId: sourceId,
    );
    if (v.direct) {
      stats.exemptHits++;
      return null;
    }

    // ★ v2.9.3 类型门禁：只有「像 HLS 清单」的地址才归代理管。
    //
    //   这是手机端「TV 能放、手机放不了」的主因。TV 的 getProxyUrl 一直有这道
    //   门禁（`.m3u8` / `/hls/` / `live=1`），手机侧漏了 —— 于是 mp4/flv/mkv
    //   这类直链媒体也被包成 /m 交给播放列表解析器：
    //      · 上游回给我的是几 MB 二进制，不是 #EXTM3U
    //      · 旧实现直接 502（或挂死在上游读取里），播放器黑屏且不会重试
    //      · 直连本可以正常播 —— 代理把一个能播的地址变没了
    //   采集源里 mp4 直链占比不低，这条一命中就是整源不可用。
    if (!_isPlaylistLike(original)) {
      stats.exemptHits++;
      // 记一条：起播诊断里「为什么没走代理」必须有答案，
      // 否则又一次变成「用户只能说没速度」。
      _log('非清单型地址，直连', detail: '$original');
      return null;
    }

    final passthrough = v.passthrough ? '&x=1' : '';
    // ★ v2.9.8：这条 URL 必须**以 .m3u8 结尾**，不是审美问题。
    //
    //   video_player 走 `MediaItem.fromUri(url)`，mimeType 为 null，
    //   androidx.media3 的 DefaultMediaSourceFactory 于是调
    //   Util.inferContentTypeForUriAndMimeType(uri, null) → inferContentTypeForUri：
    //   **只看 URI 最后一段的扩展名**。`/m?t=...` 没有扩展名 → CONTENT_TYPE_OTHER
    //   → ProgressiveMediaSource（当 mp4 解）。于是：
    //     · 代理只收到「一次」清单请求（就是这次），播放器把它当 mp4 去嗅探
    //     · 不会去要任何分片（HLS 解析器根本没被创建）
    //     · initialize() 不抛异常也不返回 → 界面停在 00:00 / 00:00，日记空白
    //   TV 端一直是好的，正因为它的代理地址写死为 `/playlist.m3u8?url=`，
    //   扩展名天然存在（FastStreamProxy.getProxyUrl）。手机端从 v2.9.0 起
    //   用的是 `/m?...`，这条链从第一天就不可能起播 —— 前面几轮补丁（连接池、
    //   gzip、类型门禁）都打在这之后，所以怎么修都没用。
    final proxiedUrl =
        'http://127.0.0.1:$port/m.m3u8?t=$_token&u=${_b64(original)}$passthrough';
    _log('代理入口', detail: proxiedUrl.length > 140
        ? '${proxiedUrl.substring(0, 140)}…'
        : proxiedUrl);
    return proxiedUrl;
  }

  /// 把 `/m.m3u8`、`/m`、`/m/index.m3u8` 统一折叠成路由名 `/m`。
  ///
  /// 只取第一段、去掉扩展名：`/__diag`、`/health`、`/s`、`/k` 原样通过。
  static String _routeOf(String path) {
    if (path.isEmpty || path == '/') return path;
    final first = path.substring(1).split('/').first;
    if (first.isEmpty) return '/';
    final dot = first.indexOf('.');
    return dot > 0 ? '/${first.substring(0, dot)}' : '/$first';
  }

  /// 与 TV 端 `FastStreamProxy.getProxyUrl` 逐条对齐的清单型判定。
  ///
  /// 命中任一即走代理：
  ///   · 路径/查询里出现 `.m3u8` / `.m3u`（绝大多数采集源）
  ///   · `/hls/`（部分 CDN 的目录风格）
  ///   · `live=1`（直播标志位）
  /// 其余一律直连 —— 直链媒体交给播放器自己处理，比代理更可靠。
  static bool _isPlaylistLike(String url) {
    if (!url.startsWith('http://') && !url.startsWith('https://')) {
      return false;
    }
    final lower = url.toLowerCase();
    if (lower.contains('.m3u8') || lower.contains('.m3u')) return true;
    if (lower.contains('/hls/')) return true;
    if (lower.contains('live=1')) return true;
    return false;
  }

  /// 分片直连地址（少数播放器需要手动喂分片时用）。
  String segmentUrlFor(String original) =>
      'http://127.0.0.1:$port/s?t=$_token&u=${_b64(original)}';

  // ------------------------------------------------------------------ 请求分发

  Future<void> _onRequest(HttpRequest req) async {
    // ★ v2.9.15：fail-open 需要「上游原始地址」，所以 target 提到 try 之外。
    //   任何一处抛异常都能据此 302 把播放器交还直连，而不是回 5xx 让
    //   播放器把这条本来正常的源判死并换源。
    Uri? target;
    try {
      // ★ v2.9.8：入口路径带 `.m3u8` 后缀（见 playlistUrlFor），服务端按「第一段 +
      //   去扩展名」折叠成路由名，`/m.m3u8` 与 `/m` 等价。这样既满足 ExoPlayer
      //   的类型推断，又不用为后缀再写一套分支。
      final path = _routeOf(req.uri.path);

      if (path == '/health') {
        await _json(req, <String, dynamic>{'ok': true, 'port': port});
        return;
      }
      if (path == '/__diag') {
        // 纯文本诊断快照：`adb shell curl` 或 App 内诊断面板直接读。
        // 一条命令能拿到「代理是否活着 / 是否熔断 / 最近 64 条事件」。
        final body =
            'FastProxy 127.0.0.1:$port\n'
            'degraded=$_degraded failStreak=$_consecutiveFailures '
            'cooldown=${_cooldownSec}s '
            'upstreamErrors=${stats.upstreamErrors} clientAborts=${stats.clientAborts} '
            'failOpen=${stats.failOpens} '
            'groups=${_groups.length} cacheEntries=${_cache.length}\n'
            'lastBadPlaylist=${_lastBadPlaylist ?? '-'}\n'
            '${'-' * 60}\n'
            '${recentLogText(limit: 64)}\n';
        await _text(req, body);
        return;
      }
      if (path == '/__stats') {
        stats.cacheBytes = _cache.bytes;
        stats.cacheEntries = _cache.length;
        await _json(req, <String, dynamic>{
          ...stats.toJson(),
          // v2.9.1 诊断位：
          //   degraded=true  → 代理已熔断，当前走直连（不是代理在跑）
          //   prefetchQueued → 预取队列深度，长期贴着上限说明窗口推得太猛
          // v2.9.14：cooldownSec / prefetchEpoch / warmupLeft 用来区分
          //   「熔断中」和「seek 后降档期」，否则两者都表现为速度低。
          'degraded': _degraded,
          'cooldownSec': _cooldownSec,
          'prefetchQueued': _prefetchQueued,
          'prefetchInflight': _prefetchInflight.length,
          'prefetchEpoch': _prefetchEpoch,
          'warmupLeft': _warmupLeft,
          'failStreak': _consecutiveFailures,
          // v2.9.17：被判死的 host 数量与名单。>0 说明有源站域名整体不可达，
          //   此时「速度慢」不是代理的问题，而是那些分片本来就要直连。
          'deadHosts': _deadHosts.length,
          'deadHostList': _deadHosts.keys.toList(),
        });
        return;
      }

      // 本地门禁：其他 App 拿不到 token，无法借用代理
      final t = req.uri.queryParameters['t'];
      if (t == null || t != _token) {
        req.response.statusCode = HttpStatus.forbidden;
        await req.response.close();
        return;
      }

      final raw = req.uri.queryParameters['u'];
      if (raw == null || raw.isEmpty) {
        req.response.statusCode = HttpStatus.badRequest;
        await req.response.close();
        return;
      }
      target = Uri.tryParse(_unb64(raw));
      if (target == null || !target.hasScheme) {
        req.response.statusCode = HttpStatus.badRequest;
        await req.response.close();
        return;
      }
      final tgt = target;

      switch (path) {
        case '/m':
          await _servePlaylist(
            req,
            tgt,
            passthrough: req.uri.queryParameters['x'] == '1',
          );
          break;
        case '/s':
          await _serveSegment(
            req,
            tgt,
            group: req.uri.queryParameters['g'],
            idx: int.tryParse(req.uri.queryParameters['i'] ?? '') ?? -1,
          );
          break;
        case '/k':
          await _serveKey(req, tgt);
          break;
        default:
          req.response.statusCode = HttpStatus.notFound;
          await req.response.close();
      }
    } on TimeoutException catch (e) {
      // ★ v2.9.15：上游超时是**上游**慢（源站限速 / 半死连接），不是代理坏。
      //   旧实现落进下面的 catch → 计一次熔断，慢源重试 8 次就能把加速关掉。
      //   归 upstreamErrors，然后 302：播放器用自己的超时直连，通常比我们
      //   12s 的预算更耐心，这一片还能救回来。
      //
      //   ★ v2.9.17：fail-open 不再计进 stats.errors。errors 只表示「代理自身
      //   异常」，upstreamErrors / failOpen 才是上游的事 —— 三个数各归各位，
      //   否则面板上 errors 一直涨，用户根本分不清是谁在坏。
      _markUpstreamError();
      final ok = await _failOpen(req, target);
      _log(
        '上游超时，${ok ? '302 交还上游直连' : '响应已开始，仅收尾'}',
        level: 'warn',
        detail: '$target | $e',
      );
    } on IOException catch (e) {
      // ★ v2.9.17：这里必须收 IOException 而不是只收 SocketException。
      //   SocketException（DNS 失败 / 连接被拒）、HandshakeException（TLS 被
      //   死站点或中间件掐断）、HttpException（报文异常）都是 IOException
      //   的子类。v2.9.15 只列了 SocketException，于是用户日记里那种
      //   `HandshakeException: Connection terminated during handshake`
      //   落进下面的通用 catch —— 既算「代理内部 bug」，又推进熔断。
      //   一条指向死域名的源，8 个分片就能把整场加速关掉，症状与 404 那次
      //   一模一样，只是换了个异常类型。
      _markUpstreamError();
      final kind = e is HandshakeException
          ? 'TLS 握手失败'
          : e is SocketException
          ? '上游连接失败'
          : '上游 I/O 异常';
      final ok = await _failOpen(req, target);
      _log(
        '$kind，${ok ? '302 交还上游直连' : '响应已开始，仅收尾'}',
        level: 'warn',
        detail: '$target | $e',
      );
    } on _UpstreamException catch (e) {
      // 重定向环 / 上游给了不可解析的响应 / 死 host 短路：源站的问题，同样 fail-open
      _markUpstreamError();
      final ok = await _failOpen(req, target);
      _log(
        '上游异常(${e.message})，${ok ? '302 交还上游直连' : '响应已开始，仅收尾'}',
        level: 'warn',
        detail: '$target',
      );
    } catch (e) {
      // 到这里的才是**代理自己**的 bug —— 唯一推进熔断的入口。
      stats.errors++;
      _markFail(reason: '内部异常');
      final ok = await _failOpen(req, target);
      _log(
        '请求处理异常${ok ? '，已 302 交还上游直连' : ''}',
        level: 'error',
        detail: '$e',
      );
    }
  }

  // ------------------------------------------------------------------ 播放列表

  Future<void> _servePlaylist(
    HttpRequest req,
    Uri target, {
    bool passthrough = false,
  }) async {
    stats.playlistRequests++;
    final sw = Stopwatch()..start();

    // 短剧豁免：302 交还播放器，播放器直连字节 CDN
    final v = ShortFormPolicy.judge(url: target.toString());
    if (v.direct) {
      stats.exemptHits++;
      req.response.statusCode = HttpStatus.found;
      req.response.headers.set(HttpHeaders.locationHeader, target.toString());
      req.response.headers.set(HttpHeaders.cacheControlHeader, 'no-store');
      await req.response.close();
      return;
    }

    // 播放列表走 meta 连接池：起播第一步，不能被正在下载的分片挤掉。
    final fetched = await _fetch(target, client: _metaClient);
    final up = fetched.resp;

    // 上游非 2xx：403/404 的 HTML 错误页绝不重写，原样透传交给播放器切源。
    if (up.statusCode >= 400) {
      await _relayError(req, up, target, 'playlist 上游');
      return;
    }

    // ★ v2.9.3 决策式读取：先探前 8 字节，再决定「当清单重写」还是「当媒体中继」。
    //
    //   旧实现无论内容是什么都 `_readAllText` 全量读进来再判定，问题有两个：
    //     1. 直链媒体（mp4/flv）被整份读进内存（几十 MB），白烧内存还慢；
    //     2. 非 UTF-8 的二进制体在这条读取路径上会让请求端拿不到任何响应 ——
    //        实测直接挂死，播放器一直转圈（这正是「手机黑屏、TV 正常」的形态）。
    //   现在只探前 8 字节：是清单就继续按文本读；不是就切流式中继，字节原样过。
    final it = StreamIterator<List<int>>(up);
    final headChunks = <List<int>>[];
    var headLen = 0;
    var headTimedOut = false;
    try {
      // 拿到够判定的前缀就停，最多读到 8 字节
      while (headLen < 8) {
        final more = await it.moveNext().timeout(upstreamTimeout);
        if (!more) break;
        headChunks.add(it.current);
        headLen += it.current.length;
      }
    } on TimeoutException {
      // 上游握手成功却迟迟不发字节：交给中继路径处理，不要在判定阶段挂死。
      headTimedOut = true;
    }

    var isPlaylist = false;
    if (!headTimedOut) {
      final probe = <int>[];
      outer:
      for (final chunk in headChunks) {
        for (final b in chunk) {
          probe.add(b);
          if (probe.length >= 8) break outer;
        }
      }
      isPlaylist = _looksLikeM3u8Head(probe);
    }

    final contentType = _typeOf(up, target);

    if (!isPlaylist) {
      // ---- 非清单：按媒体原样中继 ----
      //   播放器拿到的是真字节，而不是 502；这对「以为自己是 m3u8 的 mp4 直链」
      //   以及「源站把清单换成了错误页」两种情况都成立 —— 后者播放器会自己报错，
      //   比我们伪造一份空清单更有价值。
      //
      // ★ v2.9.9：统计改判到「实际是什么」。
      //   路由分类如果把分片误判进 /m（v2.9.8 那个 569 片的源就是这样），
      //   面板上会显示 `playlist=6 segment=0` —— 而 `segment=0` 原本的含义是
      //   「播放器一片都没要」，恰恰是最该警惕的形态。两者混淆会让下一次
      //   排障又绕一圈。这里把刚加的 playlist 计数退回、记到 segment 上。
      //   （若本次是从 _serveSegment 反查进来的，segment 会多算 1 次，
      //     这个误差比「两条故障线长得一模一样」便宜得多。）
      stats.playlistRequests--;
      stats.segmentRequests++;
      stats.bytesUpstream += headLen;
      _log('非 m3u8 内容，按媒体中继', level: 'warn', detail: '$target ct=$contentType');
      await _relayBody(req, up, it, headChunks, contentType);
      return;
    }

    // ---- 清单：把探针块与余下正文拼成完整文本 ----
    final buf = BytesBuilder(copy: false);
    for (final chunk in headChunks) {
      buf.add(chunk);
    }
    var tooLarge = false;
    try {
      while (await it.moveNext().timeout(upstreamTimeout)) {
        buf.add(it.current);
        if (buf.length > 32 * 1024 * 1024) {
          tooLarge = true;
          break;
        }
      }
    } on TimeoutException {
      // 清单读到一半上游卡住：当成截断处理，绝不把半份清单交出去（会丢 ENDLIST）
      tooLarge = true;
    }
    final bytes = buf.takeBytes();
    if (tooLarge) {
      // ★ v2.9.15：清单读到一半卡住 = **上游慢**，不是代理坏。
      //   v2.9.14 把它算代理故障（8 次慢清单就能熔断整场会话），这里改正。
      //   回 502 也是错的：播放器会判「源失效」并换源。改成 302 —— 播放器
      //   用自己的超时直连读清单，读得到就照常播（只是没加速），
      //   比把它判死强。
      _markUpstreamError();
      _log(
        'playlist 读取超时/超限，302 交还上游直连',
        level: 'error',
        detail: '$target',
      );
      await _failOpen(req, target);
      return;
    }
    stats.bytesUpstream += bytes.length;
    _markOk();

    var text = utf8.decode(bytes, allowMalformed: true);
    if (text.startsWith('\uFEFF')) text = text.substring(1); // 去 BOM
    final head = text.trimLeft();
    if (!head.startsWith('#EXTM3U')) {
      // 探针通过却仍不是清单（极少数：前 8 字节是 #EXTM3U 但主体是垃圾）
      // ★ v2.9.14：这是源站给了坏内容（登录墙 / 错误页），不是代理故障 ——
      //   若计入熔断，一个「整站都回 HTML」的源就能把代理整体关掉。
      _markUpstreamError();
      _lastBadPlaylist = head.length > 300 ? head.substring(0, 300) : head;
      _log(
        'playlist 不是 m3u8，拒绝重写',
        level: 'warn',
        detail:
            '$target | 原文首段: '
            '${_lastBadPlaylist!.replaceAll('\n', r'\n')}',
      );
      req.response.statusCode = HttpStatus.badGateway;
      await req.response.close();
      return;
    }

    // 用最终 URL（跟随 302 之后）作为 base —— 这是播放列表重写的正确基准。
    // 用原始请求地址会在「源站 302 到另一台 CDN」时把相对路径解析到错误主机。
    final base = fetched.finalUrl;

    if (passthrough) {
      // ★ v2.9.3：直通也必须把 URI 变成绝对地址。
      //
      //   旧实现原样返回源站清单，而播放器解析相对 URI 的基准是**响应 URL**，
      //   也就是 `http://127.0.0.1:<port>/m?...`。于是 `seg1.ts` 被解析成
      //   `http://127.0.0.1:<port>/seg1.ts` —— 没有 token，代理回 403，
      //   整集一个分片都取不到（黑屏 + 00:00 / 00:00）。
      //   直通的本意是「分片不走代理，但地址要能直接打到源站」。
      final absolutized = _absolutizePlaylist(text, base);
      final absBytes = utf8.encode(absolutized);
      req.response.statusCode = HttpStatus.ok;
      req.response.headers.set(
        HttpHeaders.contentTypeHeader,
        'application/vnd.apple.mpegurl',
      );
      req.response.headers.set(HttpHeaders.cacheControlHeader, 'no-cache');
      // HttpResponse.add 要的是 List<int>，不是 String。
      //   不转码 analyze 直接报 argument_type_not_assignable（CI 已抓到过）。
      req.response.headers.contentLength = absBytes.length;
      req.response.add(absBytes);
      await req.response.close();
      return;
    }

    final group = _digest(base.toString());
    final rewritten = _rewritePlaylist(text, base, group);

    // 拿到列表即预取，不等播放器来要
    final segs = _absoluteSegments(text, base);
    // 分组表按「集」增长：一部 100 集的剧就是 100 条，每条存上千个 URL。
    // 不设上限的长会话（连续刷剧）会无界膨胀，这里只保留最近 48 组。
    if (_groups.length >= 48 && !_groups.containsKey(group)) {
      final drop = _groups.keys
          .take(_groups.length - 47)
          .toList(growable: false);
      for (final k in drop) {
        _groups.remove(k);
      }
    }
    _groups[group] = segs;
    if (segs.isNotEmpty) _prefetch(segs);

    final outBytes = utf8.encode(rewritten);

    // 起播诊断最关键的一条：源站给了几片、耗时多少、写出多少字节。
    //   片数 0 = 空清单（播放器会 00:00/00:00 黑屏，正是用户反馈的形态）；
    //   耗时 > 3000ms = 源站/CDN 慢，与代理无关，别白折腾代理参数。
    //   v2.9.8 补上 out= 字节数：清单「发出去了但一个分片都没被要」时，
    //   这一条能把「上游拿到 0 片」和「下游根本没解析」区分开。
    _log(
      'playlist 重写完成 ${segs.length} 片',
      level: segs.isEmpty ? 'warn' : 'info',
      detail: '${base.host}${base.path} ${sw.elapsedMilliseconds}ms '
          'out=${outBytes.length}B',
    );

    req.response.statusCode = HttpStatus.ok;
    req.response.headers.set(
      HttpHeaders.contentTypeHeader,
      'application/vnd.apple.mpegurl',
    );
    req.response.headers.set(HttpHeaders.cacheControlHeader, 'no-cache');
    req.response.headers.set('access-control-allow-origin', '*');
    // 清单长度已知，直接声明 Content-Length：播放器无须依赖 chunked 的结束块，
    // 少一个「到底有没有读完」的歧义点。
    req.response.headers.contentLength = outBytes.length;
    req.response.add(outBytes);
    stats.bytesServed += outBytes.length;
    await req.response.close();
  }

  /// 媒体数据后缀。命中即**一定不是**清单，哪怕它出现在 `#EXT-X-STREAM-INF` 后面。
  ///
  /// 国内打包器有把 `.ts` 直接写在 `#EXT-X-STREAM-INF` 后面的（非法但存在），
  /// 单看「上一行是不是 STREAM-INF」会把它判成子清单。
  static const _mediaExts = <String>[
    '.ts', '.m4s', '.mp4', '.m4a', '.m4v',
    '.aac', '.mp3', '.flv', '.mkv', '.cmfv', '.cmfa',
  ];

  static bool _isMediaExt(String path) {
    final p = path.toLowerCase();
    for (final e in _mediaExts) {
      if (p.endsWith(e)) return true;
    }
    return false;
  }

  /// 单条 URI 该走清单路由（`/m`）还是分片路由（`/s`）。
  ///
  /// 只回答一个问题，判据按优先级：
  ///   1. `.m3u8` / `.m3u` 后缀 → 子清单（最可靠）
  ///   2. 媒体后缀（.ts/.m4s/.mp4…）→ 分片（哪怕紧跟 STREAM-INF）
  ///   3. 无后缀 → 只有紧跟 `#EXT-X-STREAM-INF` 才是子清单（`/v1/index` 这类变体）
  ///   4. 其余 → 分片
  ///
  /// [afterStreamInf] 由调用方维护：读到 `#EXT-X-STREAM-INF` 置真，消费掉一条
  /// 裸 URI 后置假（中间的注释行不清零，HLS 允许在两者之间穿插注释）。
  static bool _isChildUri(String path, {required bool afterStreamInf}) {
    final p = path.toLowerCase();
    if (p.endsWith('.m3u8') || p.endsWith('.m3u')) return true;
    if (_isMediaExt(p)) return false;
    return afterStreamInf;
  }

  /// 覆盖 HLS 全部携带 URI 的标签。少写一个，播放器就会直连源站，前面全白做。
  ///
  /// ★ v2.9.9：改成**逐行上下文判定**，不再用全文 `contains` 判 master。
  ///
  ///   v2.9.7 用
  ///     `text.contains('#EXT-X-STREAM-INF') || text.contains('#EXT-X-MEDIA')`
  ///   判「整份文件是不是 master」，然后 master 里所有裸 URI 一律按子清单包。
  ///   致命点在于：**任何 media playlist 都必然含 `#EXT-X-MEDIA-SEQUENCE:0`**，
  ///   `contains('#EXT-X-MEDIA')` 直接命中 → 整份 media playlist 被判成 master
  ///   → 569 条 `.ts` 分片全被包成 `/m.m3u8`。
  ///   实测形态（v2.9.8 诊断日志）：
  ///     · `playlist 重写完成 569 片`（569 条裸 URI 全被算成片）
  ///     · 之后每条分片请求都打出 `非 m3u8 内容，按媒体中继 ... plist0.ts ct=video/mp2t`
  ///     · `stats: playlist=6 segment=0`（分片全记在清单头上）
  ///   v2.9.3 的中继兜底把字节原样透传了，所以**画面能出来**，但：
  ///     分片缓存命中率恒为 0、预取（_prefetch）彻底失效、每片多一次
  ///     「先当清单探测 8 字节再弃用」的无用功，起播和续播都变慢。
  ///
  ///   现在按 HLS 规范逐条定性：
  ///     · `#EXT-X-KEY` / `#EXT-X-SESSION-KEY` 的 URI → `/k`
  ///     · `#EXT-X-STREAM-INF` 之后的**下一条裸 URI** → 子清单
  ///     · `#EXT-X-MEDIA:` / `#EXT-X-I-FRAME-STREAM-INF:` / `#EXT-X-RENDITION-REPORT:`
  ///       的 `URI=` 属性 → 子清单（规范规定，必须带冒号匹配，否则吃到 MEDIA-SEQUENCE）
  ///     · `#EXT-X-MAP` / `#EXT-X-PART` / `#EXT-X-PRELOAD-HINT` 的 `URI=` → 媒体，按后缀
  ///     · 其余裸 URI → 按 [_isChildUri] 判定
  String _rewritePlaylist(String text, Uri base, String group) {
    final out = StringBuffer();
    final uriAttr = RegExp(r'URI="([^"]*)"');

    // 分片在清单里的序号。滚动预取窗口靠它定位「当前播到第几片」——
    // 咕噜咕噜那套「每播一片再拉后 6 片」全靠这个下标，没有它就退化成
    // 「只在起播时预取一次」，播到第 7 片之后全部回源，转圈照旧。
    var segIdx = 0;

    // `#EXT-X-STREAM-INF` 已出现、还在等那一条 variant URI。
    var afterStreamInf = false;

    for (final raw in const LineSplitter().convert(text)) {
      if (raw.trim().isEmpty) {
        out.writeln(raw);
        continue;
      }

      if (raw.startsWith('#')) {
        var line = raw;

        // 密钥单独走 /k：不进公共缓存，且必须 no-store
        if (line.startsWith('#EXT-X-KEY') ||
            line.startsWith('#EXT-X-SESSION-KEY')) {
          line = line.replaceAllMapped(
            uriAttr,
            (m) => 'URI="${_wrap(base, m[1]!, group, kind: 'k')}"',
          );
        } else if (line.startsWith('#EXT-X-STREAM-INF')) {
          // 本行通常不带 URI，真正的 variant 在下一行裸 URI 上。
          // （带 URI= 的写法不存在于标准，但换了不亏：一律按子清单。）
          line = line.replaceAllMapped(
            uriAttr,
            (m) => 'URI="${_wrap(base, m[1]!, group, kind: 'm')}"',
          );
          afterStreamInf = true;
        } else if (line.startsWith('#EXT-X-I-FRAME-STREAM-INF:') ||
            line.startsWith('#EXT-X-MEDIA:') ||
            line.startsWith('#EXT-X-RENDITION-REPORT:')) {
          // 这三类的 URI 属性按规范一律指向另一份清单，必须走 /m。
          // 注意 `#EXT-X-MEDIA` 必须带冒号：media playlist 里的
          // `#EXT-X-MEDIA-SEQUENCE:0` 若被当成 master 标志，就是 v2.9.8 的黑屏。
          line = line.replaceAllMapped(
            uriAttr,
            (m) => 'URI="${_wrap(base, m[1]!, group, kind: 'm')}"',
          );
        } else if (line.contains('URI="')) {
          // MAP（init segment）/ PART（低延迟分片）/ PRELOAD-HINT：
          // 都是媒体数据，不是清单 —— 按后缀路由，不要强行 /m。
          line = line.replaceAllMapped(
            uriAttr,
            (m) => 'URI="${_wrap(base, m[1]!, group)}"',
          );
        }
        out.writeln(line);
        continue;
      }

      // 裸 URI 行：variant（子清单）或分片。只有分片才编号 ——
      // variant 是清单地址，编号会污染预取队列（把清单当分片下）。
      final line = raw.trim();
      Uri abs;
      try {
        abs = _resolveKeepQuery(base, line);
      } catch (_) {
        // 单行非法（非法转义 / 乱码）：原样保留这一行，不整份报废。
        out.writeln(line);
        afterStreamInf = false;
        continue;
      }
      final child = _isChildUri(abs.path, afterStreamInf: afterStreamInf);
      afterStreamInf = false;
      out.writeln(
        child
            ? _wrap(base, line, group, kind: 'm')
            : _wrap(base, line, group, idx: segIdx++),
      );
    }
    return out.toString();
  }

  /// 解析相对 URI，并在必要时继承 base 的 query。
  ///
  /// ★ v2.9.2：这是「签名源黑屏」的第二个真凶。
  ///
  ///   国内大量源的签名不在路径里，而在 query 上（`?t=...&key=...`）。
  ///   `Uri.resolve('v1/index.m3u8')` 会**丢掉** base 的 query：
  ///     base : https://cdn/x/index.m3u8?t=abc&key=def
  ///     ref  : v1/index.m3u8
  ///     result: https://cdn/x/v1/index.m3u8          ← 签名没了
  ///   源站一律 403 → 播放列表拿不到 → duration = 0 →
  ///   界面就是黑屏 + 00:00 / 00:00。
  ///
  ///   只在「相对 URI 自身没有 query」且「同 host」时继承：
  ///   绝对地址自带签名的不动，跨域 CDN 也不把签名带过去。
  static Uri _resolveKeepQuery(Uri base, String ref) {
    final abs = base.resolve(ref.trim());
    if (!abs.hasQuery && base.hasQuery && abs.host == base.host) {
      return abs.replace(query: base.query);
    }
    return abs;
  }

  String _wrap(
    Uri base,
    String raw,
    String group, {
    String? kind,
    int idx = -1,
  }) {
    if (raw.isEmpty) return raw;
    Uri abs;
    try {
      abs = _resolveKeepQuery(base, raw);
    } catch (_) {
      // 非法 URI：原样保留。抛出会把整份清单变成 500，一条坏行毁掉整集。
      return raw;
    }
    if (abs.scheme != 'http' && abs.scheme != 'https') {
      return raw; // data: / skd:
    }
    final route =
        kind ??
        (abs.path.toLowerCase().endsWith('.m3u8') ||
                abs.path.toLowerCase().endsWith('.m3u')
            ? 'm'
            : 's');
    // ★ v2.9.8：清单路由一律带 `.m3u8` 后缀。
    //   子清单（master 的 variant）虽然由 HLS 解析器自己拉、不靠后缀判类型，
    //   但保持同一种形态能避免「ABR 切档后拿到无后缀地址又被当 mp4」的第二条坑。
    final suffix = route == 'm' ? '.m3u8' : '';
    final i = idx >= 0 ? '&i=$idx' : '';
    return 'http://127.0.0.1:$port/$route$suffix?t=$_token&g=$group&u=${_b64(abs.toString())}$i';
  }

  /// 把清单里所有相对 URI 换成绝对地址，**但不再包代理**（直通模式用）。
  ///
  /// 只做 URI 绝对化这一个动作：`#EXT-X-KEY/MEDIA/MAP/PART` 的 `URI="..."` 与
  /// 裸 URI 行都要处理，否则播放器会拿 `http://127.0.0.1:<port>/xxx` 去请求。
  String _absolutizePlaylist(String text, Uri base) {
    final out = StringBuffer();
    final uriAttr = RegExp(r'URI="([^"]*)"');

    String absolutize(String raw) {
      final t = raw.trim();
      if (t.isEmpty) return raw;
      Uri abs;
      try {
        abs = _resolveKeepQuery(base, t);
      } catch (_) {
        return raw; // 单行非法：原样保留，不毁整份清单
      }
      if (abs.scheme != 'http' && abs.scheme != 'https') return raw;
      return abs.toString();
    }

    for (final raw in const LineSplitter().convert(text)) {
      if (raw.trim().isEmpty) {
        out.writeln(raw);
        continue;
      }
      if (raw.startsWith('#')) {
        if (raw.contains('URI="')) {
          out.writeln(
            raw.replaceAllMapped(uriAttr, (m) => 'URI="${absolutize(m[1]!)}"'),
          );
        } else {
          out.writeln(raw);
        }
        continue;
      }
      out.writeln(absolutize(raw));
    }
    return out.toString();
  }

  /// 提取「真正的分片」绝对地址，供预取与分组表使用。
  ///
  /// ★ v2.9.9：与 [_rewritePlaylist] 用同一套判据（[_isChildUri]）。
  ///
  ///   旧实现把**所有裸 URI** 都当分片收进来，于是：
  ///     · media playlist 里若有 `#EXT-X-MAP` 之外的清单引用，会被当分片预取；
  ///     · 更糟的是它和 `_rewritePlaylist` 的判据不一致 ——
  ///       重写时按 master 全包成 /m，提取时却全当分片，两个数据源各说各话，
  ///       预取队列里的 URL 和播放器实际要的 URL 根本不是同一个口径。
  ///   现在两条路径共用 [_isChildUri]，路由与预取不可能再分叉。
  List<String> _absoluteSegments(String text, Uri base) {
    final out = <String>[];
    var afterStreamInf = false;
    for (final raw in const LineSplitter().convert(text)) {
      final line = raw.trim();
      if (line.startsWith('#')) {
        if (line.startsWith('#EXT-X-STREAM-INF')) afterStreamInf = true;
        continue;
      }
      if (line.isEmpty) continue;
      Uri abs;
      try {
        abs = _resolveKeepQuery(base, line);
      } catch (_) {
        afterStreamInf = false;
        continue;
      }
      final child = _isChildUri(abs.path, afterStreamInf: afterStreamInf);
      afterStreamInf = false;
      if (child) continue; // 子清单不进预取队列（它不是媒体数据）
      if (abs.scheme == 'http' || abs.scheme == 'https') {
        out.add(abs.toString());
      }
    }
    return out;
  }

  // ------------------------------------------------------------------ 分片

  Future<void> _serveSegment(
    HttpRequest req,
    Uri target, {
    String? group,
    int idx = -1,
  }) async {
    stats.segmentRequests++;

    final key = target.toString();
    final rangeHeader = req.headers.value(HttpHeaders.rangeHeader);

    // ★ v2.9.14：跳片检测 —— 拖动进度条 / 切集时播放器要的片号是跳变的。
    //   这时必须把「还在排队但已经没用」的旧预取作废，并进入降档期，
    //   否则后台会用 3 条连接把 6 片旧数据拉满，播放器要的目标片抢不到带宽。
    _noteServedIdx(group, idx);

    final hit = _cache.get(key);
    if (hit != null) {
      stats.cacheHits++;
      _markOk(); // 命中是「代理确实在工作」的最硬证据
      await _writeBytes(req, hit.bytes, hit.contentType, rangeHeader);
      // 命中也要推进窗口：用户可能直接从第 20 片开始（拖动进度条），
      // 此时起播那次预取的第 0-5 片全是无效数据。
      _prefetchAhead(group, idx);
      return;
    }
    stats.cacheMisses++;

    await _playSem.guard(() async {
      // ★ v2.9.1：带 Range 且未命中时，原样回源 206 透传。
      //
      //   v2.9.0 会先读完整片再切片。seek 时播放器只要几十 KB 的头，
      //   代理却下 12MB 全片，playSem 被占满整个下载周期，后面 5 个
      //   真正的播放请求全在排队 —— 拖动进度条后「没速度」就是这么来的。
      if (rangeHeader != null) {
        final f = await _fetch(target, range: rangeHeader, client: _playClient);
        if (f.resp.statusCode >= 400) {
          await _relayError(req, f.resp, target, '分片上游');
          return;
        }
        // ★ v2.9.7：分片路由收到清单 —— 说明这张清单被上游以「无后缀路径 + Range」
        //   的形式要走了。绝不能把清单字节当分片透传（播放器会得到乱码）。
        //   丢掉这份响应，交给清单路径用 meta 池重取（autoUncompress=true）。
        if (_needsTextPath(f.resp, _typeOf(f.resp, target))) {
          await f.resp.drain<void>().catchError((_) {});
          _log('分片路由收到清单(Range)，转清单重写', level: 'warn', detail: '$target');
          await _servePlaylist(req, target);
          return;
        }
        await _streamThrough(req, f.resp, _typeOf(f.resp, target));
        return;
      }

      final fetched = await _fetch(target, client: _playClient);
      final up = fetched.resp;
      final ct = _typeOf(up, target);
      final cl = up.contentLength;

      // ★ v2.9.7：同上，无 Range 分支的类型兜底。
      //   路由分类再怎么修，也可能遇到「清单伪装成 .ts」或新形态的源站，
      //   所以这里再做一次内容类型判定，宁可多重取一次也不要把乱码交给解码器。
      if (_needsTextPath(up, ct)) {
        await up.drain<void>().catchError((_) {});
        _log('分片路由收到清单/压缩文本，转文本路径', level: 'warn', detail: '$target ct=$ct');
        await _servePlaylist(req, target);
        return;
      }

      // ★ v2.9.2：上游非 2xx 必须原样回状态码。
      //
      //   v2.9.0/v2.9.1 完全没检查状态码：403 / 404 的 HTML 错误页会走
      //   「长度明确 → 边推边攒」把几十 KB 的 HTML 当成 TS 分片推给解码器。
      //   ExoPlayer 解析失败但连接本身是 200，于是既不报错也不重试 ——
      //   画面黑住、duration 有值、进度条不动。把真实状态码透传回去，
      //   播放器才会按自己的策略切源 / 重试。
      if (up.statusCode >= 400) {
        await _relayError(req, up, target, '分片上游');
        return;
      }

      // 长度未知（chunked）或超单分片上限 —— 纯透传，不入池。
      // 宁可不缓存，也不要缓存一个无法判定完整性的截断版（TV 端就是这么花屏的）。
      if (cl < 0 || cl > maxSegmentBytes) {
        await _streamThrough(req, up, ct);
        return;
      }

      // ★ v2.9.1：长度明确时改「边推边攒」。
      //
      //   v2.9.0 是 _readAllBytes 整片读完才 add —— 首片 TTFF 等于
      //   整片下载时间，注释里写的「首块即推」根本没生效。这是手机端
      //   起播比 TV 端慢一倍以上的直接原因。
      //
      //   现在：上游来一块就转一块，同时攒进 BytesBuilder；
      //   攒够 cl 才入池（严格等于才算完整），否则丢弃。
      final res = req.response;
      res.statusCode = HttpStatus.ok;
      res.headers.set(HttpHeaders.contentTypeHeader, ct);
      res.headers.set(HttpHeaders.acceptRangesHeader, 'bytes');
      res.headers.set('access-control-allow-origin', '*');
      // 刻意不设 contentLength → chunked。上游断流时 close() 能干净收尾，
      // 播放器不会永久等待一个永远填不满的 Content-Length。

      final buf = BytesBuilder(copy: false);
      final flusher = _Flusher(res);
      var sent = 0;
      var broken = false;
      // ★ v2.9.15：broken 有两种成因，必须分开记 —— 上游卡死/断流是源站的
      //   问题（upstreamErrors），播放器 seek 掐断才是 clientAborts。
      var upstreamBroke = false;

      try {
        await for (final chunk in up.timeout(upstreamTimeout)) {
          buf.add(chunk);
          sent += chunk.length;
          res.add(chunk);
          stats.bytesServed += chunk.length;
          if (!await flusher.push(chunk)) {
            broken = true; // 客户端已断开
            break;
          }
        }
      } on TimeoutException {
        // ★ v2.9.15：上游读到一半卡住 = 上游问题，不是用户拖动
        stats.errors++;
        _markUpstreamError();
        upstreamBroke = true;
        broken = true;
      } on SocketException {
        stats.errors++;
        _markUpstreamError();
        upstreamBroke = true;
        broken = true;
      } catch (e) {
        stats.errors++;
        broken = true;
      }

      stats.bytesUpstream += sent;

      if (!broken && sent == cl) {
        // 严格等于声明长度才入池
        _cache.put(key, _CacheEntry(buf.takeBytes(), ct));
        _markOk();
      } else if (!broken) {
        // 上游提前结束但连接没报错 —— 源站给了个短包。
        // ★ v2.9.14：这是源站的问题，记上游错误，不推进熔断。
        stats.errors++;
        _markUpstreamError();
      } else if (!upstreamBroke) {
        // ★ v2.9.14：broken 是「播放器端断开」—— seek / 切源 / 退出时必然发生，
        //   旧实现把它计成代理失败，拖几次进度条就能把代理自己拖进熔断。
        _markClientAbort();
      }
      try {
        await res.close();
      } catch (_) {}
    });

    // 播完这一片，立刻向后推窗口 —— 咕噜咕噜「播一片拉六片」的落点
    _prefetchAhead(group, idx);
  }

  static String _typeOf(HttpClientResponse up, Uri target) =>
      up.headers.contentType?.mimeType ?? _guessType(target.path);

  /// 响应体是不是 HLS 清单（mime 层）。
  ///
  /// 采集源常见的三种写法：`application/vnd.apple.mpegurl`、
  /// 老的 `application/x-mpegURL`、以及把清单当文本发的 `text/plain`。
  /// 后两种在 `_looksLikeM3u8Head` 那层还能靠内容判定兜住，这里只负责
  /// 「一眼就能看出的清单」——用于路由分类出错时的自纠。
  static bool _isPlaylistMime(String contentType) {
    final c = contentType.toLowerCase();
    return c.contains('mpegurl') || c.contains('m3u');
  }

  /// 这个响应必须走「文本路径」（清单重写 / 解压后中继），不能当分片透传。
  ///
  /// 两个触发条件：
  ///  1. mime 一眼就是清单；
  ///  2. 上游带 `Content-Encoding: gzip` —— `_playClient.autoUncompress=false`，
  ///     压缩字节直接透传等于把乱码交给解码器；而清单被 gzip 是国内源站的常态。
  ///     分片是 TS/fMP4，正常不会被 gzip，所以这条不会误伤。
  static bool _needsTextPath(HttpClientResponse up, String contentType) {
    if (_isPlaylistMime(contentType)) return true;
    final enc =
        (up.headers.value(HttpHeaders.contentEncodingHeader) ?? '').toLowerCase();
    return enc.contains('gzip');
  }

  /// 前缀探针：跳过 UTF-8 BOM 与空白后是否等于 `#EXTM3U`。
  ///
  /// 只用来「决定这条请求按清单还是按媒体处理」，所以允许前缀不完整
  /// （只读到 7 字节时拿已有字节比对）。
  static bool _looksLikeM3u8Head(List<int> probe) {
    var i = 0;
    // UTF-8 BOM
    if (probe.length >= 3 &&
        probe[0] == 0xEF &&
        probe[1] == 0xBB &&
        probe[2] == 0xBF) {
      i = 3;
    }
    const tag = '#EXTM3U';
    while (i < probe.length &&
        (probe[i] == 0x20 ||
            probe[i] == 0x0A ||
            probe[i] == 0x0D ||
            probe[i] == 0x09)) {
      i++;
    }
    if (i >= probe.length) return false; // 全是空白，交给中继
    for (var k = 0; k < tag.length; k++) {
      if (i + k >= probe.length) return true; // 前缀已匹配到结尾，先当清单读
      if (probe[i + k] != tag.codeUnitAt(k)) return false;
    }
    return true;
  }

  /// 把上游正文原样中继给客户端（媒体，不是清单）。
  ///
  /// 与 [_streamThrough] 的区别只有一处：正文的前若干块已经被判定阶段读掉了，
  /// 必须先写出去再继续拉，否则客户端会永久缺一个开头（mp4 头没了 = 无法解码）。
  Future<void> _relayBody(
    HttpRequest req,
    HttpClientResponse up,
    StreamIterator<List<int>> it,
    List<List<int>> headChunks,
    String contentType,
  ) async {
    final res = req.response;
    res.statusCode = up.statusCode == HttpStatus.partialContent
        ? HttpStatus.partialContent
        : HttpStatus.ok;
    res.headers.set(HttpHeaders.contentTypeHeader, contentType);
    res.headers.set(HttpHeaders.acceptRangesHeader, 'bytes');
    res.headers.set('access-control-allow-origin', '*');
    final cr = up.headers.value(HttpHeaders.contentRangeHeader);
    if (cr != null) res.headers.set(HttpHeaders.contentRangeHeader, cr);

    // 同 _streamThrough：不设 contentLength，中途断流时客户端能正常收尾。
    final flusher = _Flusher(res);
    try {
      for (final chunk in headChunks) {
        res.add(chunk);
        stats.bytesServed += chunk.length;
        if (!await flusher.push(chunk)) break;
      }
      while (await it.moveNext()) {
        final chunk = it.current;
        res.add(chunk);
        stats.bytesServed += chunk.length;
        if (!await flusher.push(chunk)) break;
      }
    } catch (e) {
      stats.errors++;
      _log('媒体中继中断', level: 'warn', detail: '$e');
    }
    try {
      await res.close();
    } catch (_) {}
  }

  /// 上游非 2xx：把真实状态码 + 一小段响应体透传回播放器，并记一条 warn。
  ///
  /// 403 通常是 Referer/UA 防盗链不匹配，404 是分片真的没了，410/451 是下架。
  /// 这三种在播放器侧表现完全一样（黑屏 / 卡住），只有把状态码与目标 URL
  /// 一起落到日志里，排查才有方向。
  Future<void> _relayError(
    HttpRequest req,
    HttpClientResponse up,
    Uri target,
    String where,
  ) async {
    stats.errors++;
    // ★ v2.9.14：上游 4xx/5xx 是**源站**的问题（死链、防盗链、限速），
    //   代理只是老实把状态码透传回去让播放器切源。
    //   旧实现把它计入熔断：一条失效的 share 链接被播放器重试 8 次
    //   （日记 12:29:08~12:29:31 那八条 404），就把整场会话的加速关掉了。
    _markUpstreamError();
    _log('$where ${up.statusCode}', level: 'warn', detail: '$target');

    final res = req.response;
    res.statusCode = up.statusCode;
    final ct = up.headers.contentType?.mimeType;
    if (ct != null) res.headers.set(HttpHeaders.contentTypeHeader, ct);

    // 只转 8KB 错误体：够播放器/人看清是「登录墙」还是「403 页面」，又不至于把
    // 一整份 HTML 塞进解码器。不设 contentLength → chunked，close 可干净收尾。
    var forwarded = 0;
    try {
      await for (final chunk in up.timeout(upstreamTimeout)) {
        if (forwarded + chunk.length > 8 * 1024) break;
        res.add(chunk);
        forwarded += chunk.length;
      }
    } catch (_) {}
    try {
      await res.close();
    } catch (_) {}
  }

  // ------------------------------------------------------------------ 密钥

  Future<void> _serveKey(HttpRequest req, Uri target) async {
    // 密钥同样走 meta 池：key 拿不到，整条流一个字节都解不出来
    final fetched = await _fetch(target, client: _metaClient);

    // 403 的 key 一定是身份不对（Referer/UA），404 是 key 路径写错。
    // 把状态码原样回传，别让播放器拿着一段 HTML 去当 AES key。
    if (fetched.resp.statusCode >= 400) {
      await _relayError(req, fetched.resp, target, '密钥上游');
      return;
    }

    final bytes = await _readAllBytes(fetched.resp, limit: 256 * 1024);
    stats.bytesUpstream += bytes.length;

    final res = req.response;
    res.statusCode = HttpStatus.ok;
    res.headers.set(HttpHeaders.contentTypeHeader, 'application/octet-stream');
    // 密钥绝不进任何缓存：一条流一个 key，缓存在共享层等于内容越权
    res.headers.set(HttpHeaders.cacheControlHeader, 'private, no-store');
    res.headers.contentLength = bytes.length;
    res.add(bytes);
    stats.bytesServed += bytes.length;
    await res.close();
  }

  // ------------------------------------------------------------------ 写响应

  Future<void> _writeBytes(
    HttpRequest req,
    Uint8List body,
    String contentType,
    String? rangeHeader,
  ) async {
    final res = req.response;
    final r = _ByteRange.parse(rangeHeader, body.length);

    res.headers.set(HttpHeaders.contentTypeHeader, contentType);
    res.headers.set(HttpHeaders.acceptRangesHeader, 'bytes');
    res.headers.set('access-control-allow-origin', '*');

    if (r == null) {
      res.statusCode = HttpStatus.ok;
      res.headers.contentLength = body.length;
      res.add(body);
      stats.bytesServed += body.length;
    } else {
      final slice = Uint8List.sublistView(body, r.start, r.end + 1);
      res.statusCode = HttpStatus.partialContent;
      res.headers.set(
        HttpHeaders.contentRangeHeader,
        'bytes ${r.start}-${r.end}/${body.length}',
      );
      res.headers.contentLength = slice.length;
      res.add(slice);
      stats.bytesServed += slice.length;
    }
    await res.close();
  }

  Future<void> _streamThrough(
    HttpRequest req,
    HttpClientResponse up,
    String contentType,
  ) async {
    final res = req.response;

    // 上游返回 206 就原样回 206，并把 Content-Range 透传
    final upStatus = up.statusCode;
    res.statusCode = upStatus == HttpStatus.partialContent
        ? HttpStatus.partialContent
        : HttpStatus.ok;
    res.headers.set(HttpHeaders.contentTypeHeader, contentType);
    res.headers.set(HttpHeaders.acceptRangesHeader, 'bytes');
    res.headers.set('access-control-allow-origin', '*');

    final cr = up.headers.value(HttpHeaders.contentRangeHeader);
    if (cr != null) res.headers.set(HttpHeaders.contentRangeHeader, cr);

    // ★ 刻意不设 contentLength：
    //   设了就必须写满，否则客户端永久等待剩余字节。
    //   Dart 在未设长度时自动 chunked，中途断流播放器能拿到截断的完整响应。
    //
    // ★ v2.9.1：改成 32KB 节流 flush。
    //   v2.9.0 是「每 chunk 一次 await res.flush()」，而上游 chunk 常见
    //   4-8KB，一个 2MB 分片就是 250-500 次 flush 往返。flush 是异步的，
    //   每次都要等 socket write 完成，吞吐直接腰斩 —— 这正是「透传分支
    //   比直连还慢」的原因，也和文件头注释里写的 32KB 完全不符。
    final flusher = _Flusher(res);
    try {
      await for (final chunk in up.timeout(upstreamTimeout)) {
        res.add(chunk);
        stats.bytesServed += chunk.length;
        if (!await flusher.push(chunk)) break; // 客户端已断开，别再拉了
      }
    } on TimeoutException {
      // ★ v2.9.15：透传分支的中断按来源分账（诊断用，都不进熔断）
      stats.errors++;
      _markUpstreamError();
    } catch (e) {
      stats.errors++;
      _markClientAbort();
    }
    try {
      await res.close();
    } catch (_) {}
  }

  Future<void> _text(HttpRequest req, String body) async {
    final raw = utf8.encode(body);
    req.response.statusCode = HttpStatus.ok;
    req.response.headers.set(
      HttpHeaders.contentTypeHeader,
      'text/plain; charset=utf-8',
    );
    req.response.headers.set(HttpHeaders.cacheControlHeader, 'no-store');
    req.response.headers.contentLength = raw.length;
    req.response.add(raw);
    await req.response.close();
  }

  Future<void> _json(HttpRequest req, Map<String, dynamic> body) async {
    final raw = utf8.encode(jsonEncode(body));
    req.response.statusCode = HttpStatus.ok;
    req.response.headers.set(HttpHeaders.contentTypeHeader, 'application/json');
    req.response.headers.set(HttpHeaders.cacheControlHeader, 'no-store');
    req.response.headers.contentLength = raw.length;
    req.response.add(raw);
    await req.response.close();
  }

  // ------------------------------------------------------------------ 上游

  Future<_Fetched> _fetch(
    Uri target, {
    String? range,
    HttpClient? client,
  }) async {
    final hc = client ?? _playClient;
    var cur = target;
    for (var hop = 0; hop < 6; hop++) {
      // ★ v2.9.17：该 host 已判死 → 立刻抛上游异常（<1ms），
      //   由外层 302 fail-open 交还直连。不再付一次 5s 连接超时。
      if (_hostShortCircuited(cur)) {
        throw _UpstreamException('host 负缓存命中：${cur.host}');
      }
      HttpClientRequest req;
      HttpClientResponse resp;
      try {
        req = await hc.getUrl(cur);
        req.followRedirects = false;
        // 上游身份与播放器一致：UaPool 按 host 稳定绑定，测速/播放同一身份
        UaPool.headersFor(cur.toString()).forEach(req.headers.set);
        if (range != null) req.headers.set(HttpHeaders.rangeHeader, range);

        resp = await req.close().timeout(upstreamTimeout);
      } on IOException catch (e) {
        // SocketException(DNS 失败 / 连接被拒) 与 HandshakeException(TLS
        // 被中间件或死站点掐断) 都是**上游不可达**，不是代理的错。
        _noteHostFailure(cur, e);
        rethrow;
      } on TimeoutException catch (e) {
        _noteHostFailure(cur, e);
        rethrow;
      }
      // 拿到响应头就算这个 host 活着（后面读 body 慢/断不算死）
      _noteHostOk(cur);

      if (resp.isRedirect) {
        final loc = resp.headers.value(HttpHeaders.locationHeader);
        await resp.drain<void>();
        if (loc == null) return _Fetched(resp, cur);
        // ★ v2.9.7：相对 Location 也要继承 base 的 query。
        //   国内源的签名常在 ?t=&key= 上，`Uri.resolve` 会把它丢掉，一跳 403。
        cur = _resolveKeepQuery(cur, loc);
        continue;
      }
      return _Fetched(resp, cur);
    }
    throw _UpstreamException('redirect loop: $target');
  }

  Future<Uint8List> _readAllBytes(
    HttpClientResponse resp, {
    required int limit,
  }) async {
    final buf = BytesBuilder(copy: false);
    await for (final chunk in resp.timeout(upstreamTimeout)) {
      buf.add(chunk);
      if (buf.length > limit) {
        // 超限：放弃剩余，交由调用方走流式路径
        break;
      }
    }
    return buf.takeBytes();
  }

  // ------------------------------------------------------------------ 预取

  /// ★ v2.9.14：识别「跳片」并做两件事。
  ///
  ///   ① `_prefetchEpoch++` —— 让排队中还没开跑的旧预取任务作废；
  ///   ② 进入降档期 `_warmupLeft` —— 接下来几片只预取 2 片。
  ///
  /// 判据：同一 group 内序号不是「上一片 + 1」。
  /// 正常顺序播放永远连续；拖动进度条、点章节、切集都会跳。
  /// 起播后第一片（没有上一片记录）不算跳片。
  void _noteServedIdx(String? group, int idx) {
    if (group == null || idx < 0) return;
    final prev = _lastServedIdx[group];
    _lastServedIdx[group] = idx;
    if (prev == null || idx == prev + 1 || idx == prev) return;
    _prefetchEpoch++;
    _warmupLeft = 3;
    _log(
      '跳片 $prev → $idx：作废旧预取窗口，接下来 3 片降档预取',
      level: 'info',
    );
  }

  void _prefetch(List<String> segs) {
    final window = segs.length < preloadWindow ? segs.length : preloadWindow;
    _prefetchRange(segs, 0, window);
  }

  /// 以「刚播完的那片」为起点向后拉，而不是从头拉。
  ///
  /// 这是咕噜咕噜那套滚轮的关键：若每次都从头预取，播到第 10 片时
  /// 前 6 片早已在池里，`_cache.has` 全部命中 → 一个新片都不拉，
  /// 滚动窗口等于静止，转圈在第 7 片之后必然出现。
  void _prefetchAhead(String? group, int idx) {
    if (group == null || idx < 0) return;
    final segs = _groups[group];
    if (segs == null || segs.isEmpty) return;

    // ★ v2.9.14：seek 后的降档期只前视 2 片。
    //   拖动进度条时播放器几乎立刻要下一片，此时 6 片预取（最多 18MB）
    //   会把带宽吃满，目标片反而排在后面 —— 表现就是「快进卡、没速度」。
    var ahead = preloadAhead;
    if (_warmupLeft > 0) {
      _warmupLeft--;
      ahead = 2;
    }

    final from = idx + 1;
    final to = idx + 1 + ahead;
    _prefetchRange(
      segs,
      from < 0 ? 0 : from,
      to > segs.length ? segs.length : to,
    );
  }

  void _prefetchRange(List<String> segs, int from, int toExclusive) {
    if (from >= toExclusive) return;

    // v2.9.1：两条硬约束，缺一个就会「预取把播放挤死」。
    //
    //   ① in-flight 去重。v2.9.0 只查 _cache.has，不查「是否已在下载中」。
    //      播放器每个分片请求都会触发一次推窗，6 个并发请求 = 同一片被
    //      入队 6 次，_prefetchSem 队列堆到几十个，带宽全花在重复下载上。
    //   ② 队列上限。预取的作用是「让下一片更快」，不是「把上行跑满」。
    //      超过 并发数*3 就丢弃本次推窗 —— 播放器真来要时再回源。
    final cap = prefetchConcurrency * 3;
    // ★ v2.9.14：记下入队时的世代，执行前比对，跳片后旧任务直接作废。
    final epoch = _prefetchEpoch;

    for (var i = from; i < toExclusive; i++) {
      if (_prefetchQueued >= cap) return;
      final u = segs[i];
      if (_cache.has(u)) continue;
      if (!_prefetchInflight.add(u)) continue; // 已在飞
      _prefetchQueued++;
      stats.prefetchTasks++;
      unawaited(
        _prefetchSem.guard(() async {
          try {
            // 排队期间发生了跳片 —— 这一片很可能已经不是用户要看的位置了
            if (epoch != _prefetchEpoch) return;
            // 独立的预取连接池：预取再慢也抢不走播放器的 6 条连接
            final fetched = await _fetch(Uri.parse(u), client: _prefetchClient);
            final cl = fetched.resp.contentLength;
            if (cl > maxSegmentBytes) {
              await fetched.resp.drain<void>(); // 超大不入池，避免堆爆
              return;
            }
            final bytes = await _readAllBytes(
              fetched.resp,
              limit: maxSegmentBytes,
            );
            if (bytes.isEmpty) return;
            if (cl >= 0 && bytes.length != cl) return; // 截断不入池
            _cache.put(u, _CacheEntry(bytes, _guessType(Uri.parse(u).path)));
            stats.prefetchBytes += bytes.length;
          } catch (_) {
            // 预取失败不影响播放：播放器会自己来要
          } finally {
            _prefetchInflight.remove(u);
            _prefetchQueued--;
          }
        }),
      );
    }
  }

  // ------------------------------------------------------------------ 工具

  static String _b64(String s) =>
      base64Url.encode(utf8.encode(s)).replaceAll('=', '');

  static String _unb64(String s) {
    final pad = (4 - s.length % 4) % 4;
    return utf8.decode(base64Url.decode(s + '=' * pad));
  }

  static String _digest(String s) {
    var h = 0x811c9dc5;
    for (final c in s.codeUnits) {
      h ^= c;
      h = (h * 0x01000193) & 0xFFFFFFFF;
    }
    return h.toRadixString(16);
  }

  static String _guessType(String path) {
    final p = path.toLowerCase();
    if (p.endsWith('.m4s') || p.endsWith('.mp4')) return 'video/mp4';
    if (p.endsWith('.aac')) return 'audio/aac';
    if (p.endsWith('.m4a')) return 'audio/mp4';
    if (p.endsWith('.vtt')) return 'text/vtt';
    return 'video/mp2t';
  }
}

// ======================================================================
// 基础设施
// ======================================================================

class _Fetched {
  final HttpClientResponse resp;
  final Uri finalUrl;
  _Fetched(this.resp, this.finalUrl);
}

/// 32KB 节流 flush。
///
/// v2.9.0 的实际实现是「每 chunk 一次 await res.flush()」，而上游 chunk
/// 常见 4-8KB：一个 2MB 分片就是 250-500 次 flush 往返，每次都等 socket
/// write 回来，吞吐被自己的 await 拖死（文件头注释写的 32KB 从未生效）。
/// 这里累积到 32KB 才推一次，首块仍然立刻可读（<32KB 的那次由 close 带出）。
class _Flusher {
  _Flusher(this.res);
  final HttpResponse res;

  /// 32KB 是「一次 socket write 能高效带走」的粒度，也是咕噜咕噜那套的取值。
  static const int threshold = 32 * 1024;

  int _acc = 0;
  bool _first = true;

  /// 返回 false 表示客户端已断开，调用方应停止拉取上游。
  ///
  /// 首块无条件 flush —— 起播 TTFF 全压在这一块上，不能等它凑满 32KB。
  Future<bool> push(List<int> chunk) async {
    _acc += chunk.length;
    if (!_first && _acc < threshold) return true;
    _first = false;
    _acc = 0;
    try {
      await res.flush();
      return true;
    } catch (_) {
      return false;
    }
  }
}

class _CacheEntry {
  final Uint8List bytes;
  final String contentType;
  const _CacheEntry(this.bytes, this.contentType);
}

/// 按字节容量淘汰的 LRU。Dart 的 Map 默认保持插入顺序，
/// 命中时 remove + 重新放入即可把条目移到队尾（最近使用）。
class _SegCache {
  _SegCache(this.maxBytes);
  final int maxBytes;
  final Map<String, _CacheEntry> _map = <String, _CacheEntry>{};
  int _bytes = 0;

  int get bytes => _bytes;
  int get length => _map.length;
  bool has(String k) => _map.containsKey(k);

  _CacheEntry? get(String k) {
    final e = _map.remove(k);
    if (e == null) return null;
    _map[k] = e;
    return e;
  }

  void put(String k, _CacheEntry e) {
    final old = _map.remove(k);
    if (old != null) _bytes -= old.bytes.length;
    _map[k] = e;
    _bytes += e.bytes.length;
    while (_bytes > maxBytes && _map.isNotEmpty) {
      final firstKey = _map.keys.first;
      final v = _map.remove(firstKey);
      if (v != null) _bytes -= v.bytes.length;
    }
  }

  void clear() {
    _map.clear();
    _bytes = 0;
  }
}

/// ★ v2.9.15：**上游**的异常，区别于代理自身的 bug。
///
/// `_onRequest` 用它把「源站问题」和「我的代码问题」分流：
///   · 本类型 / TimeoutException / SocketException → 记 upstreamErrors + fail-open
///   · 其余一切                                        → 记熔断 + fail-open
/// 分流的意义：只有后者才该把整场会话的加速关掉。
class _UpstreamException implements Exception {
  const _UpstreamException(this.message);
  final String message;
  @override
  String toString() => '_UpstreamException($message)';
}

/// 简单的公平信号量。Dart 没有内建，而 HttpClient.maxConnectionsPerHost
/// 只管连接数，管不住「一次发起多少个请求」，所以这层仍需要。
class _Sem {
  _Sem(this.max);
  final int max;
  int _used = 0;
  final List<Completer<void>> _queue = <Completer<void>>[];

  Future<void> acquire() async {
    if (_used < max) {
      _used++;
      return;
    }
    final c = Completer<void>();
    _queue.add(c);
    await c.future;
  }

  void release() {
    if (_queue.isNotEmpty) {
      _queue.removeAt(0).complete();
    } else if (_used > 0) {
      _used--;
    }
  }

  Future<T> guard<T>(Future<T> Function() fn) async {
    await acquire();
    try {
      return await fn();
    } finally {
      release();
    }
  }
}

class _ByteRange {
  final int start;
  final int end; // inclusive
  const _ByteRange(this.start, this.end);

  static _ByteRange? parse(String? header, int total) {
    if (header == null || total <= 0) return null;
    final m = RegExp(r'^bytes=(\d*)-(\d*)$').firstMatch(header.trim());
    if (m == null) return null;

    final s = m[1]!;
    final e = m[2]!;

    if (s.isEmpty) {
      // bytes=-500 → 末尾 500 字节
      final n = int.tryParse(e) ?? 0;
      if (n <= 0) return null;
      final start = total - n;
      return _ByteRange(start < 0 ? 0 : start, total - 1);
    }

    final start = int.tryParse(s) ?? 0;
    if (start >= total) return null;
    var end = e.isEmpty ? total - 1 : (int.tryParse(e) ?? total - 1);
    if (end >= total) end = total - 1;
    if (end < start) return null;
    return _ByteRange(start, end);
  }
}

// ======================================================================
// INTEGRATION —— 四处接入，全部在 Dart 侧，不改 native
// ======================================================================
//
// 【0】启动（main() 或 app 初始化，越早越好）
//
//   final proxy = FastProxyServer();
//   await proxy.start();
//   debugPrint('[proxy] 127.0.0.1:${proxy.port}');
//
//   建议 30 分钟无播放后 stop()，避免常驻内存池。
//
// 【1】lib/services/exo_player_backend.dart — open()
//
//   把「直接拿 url 起播」改成「先问代理要不要接」：
//
//   - final playUrl = await HlsQualitySelector.highest(url, headers: effectiveHeaders);
//   + final proxy = FastProxyServer.instance;
//   + final proxied = proxy?.playlistUrlFor(url,
//   +         sourceName: sourceName, sourceId: sourceId);
//   + // null = 短剧/签名源豁免，直连；非 null = 走本地代理
//   + final playUrl = proxied ??
//   +     await HlsQualitySelector.highest(url, headers: effectiveHeaders);
//   +
//   + // 豁免分支必须补 headers，否则红果这类防盗链源 403。
//   + // 代理分支由代理层自己注入，播放器不需要再带。
//   + final playHeaders = proxied == null ? effectiveHeaders : <String, dynamic>{};
//
//   然后 VideoPlayerController.networkUrl(Uri.parse(playUrl), httpHeaders: playHeaders)
//
//   ★ 注意 open() 里那个 `hasUa` 判断：它现在会在 player_screen 传入
//     iPhone Safari UA 时保留调用方的 UA，导致身份在夸克/iPhone 之间飘。
//     接入代理后应删除该判断，UA 统一由 UaPool 决定。
//
// 【2】lib/services/m3u8_service.dart — 三处 _dio 请求头
//
//   - options: Options(headers: {'User-Agent': _ua})
//   + options: Options(headers: UaPool.headersFor(url))
//
//   涉及：_fetchM3u8Content / _resolveSegments / _measureLatency /
//         _downloadSegmentBytes / _measureRangeDownloadSpeed
//   五处必须一起改 —— 只改一处的结果是「测速通道与播放通道身份不同」，
//   这正是手机上「评分与实际可播性脱节」的根因。
//
// 【3】lib/screens/player_screen.dart — _browserHeaders
//
//   整段删除。它给的 iPhone Safari UA 会让 exo_player_backend 的 hasUa
//   分支保留它，从而绕开白名单池。保留该字段等于保留第 5 种身份。
//
// 【4】失败回调 → UaPool.reportFailure
//
//   _downloadSegmentBytes 拿到 403 / initialize 抛错时：
//   + UaPool.reportFailure(UaPool.hostOf(url), UaPool.uaForHost(UaPool.hostOf(url)));
//
//   连续 2 次失败后 UaPool 自动把该 host 升级到池中下一个身份，
//   成功后清零。这是「某个 UA 被某源拉黑后永远失败」的唯一出路。
//
// --------------------------------------------------------------------
// 验证指标（不埋这三条就无法判断改造是否有效）
// --------------------------------------------------------------------
//   GET http://127.0.0.1:<port>/__stats
//
//   · hitRate      目标 > 0.6。低于 0.3 说明预取窗口太小或分片被复用得少
//   · savedMB      应显著大于 0。等于 0 说明缓存从未命中 → 检查 maxSegmentBytes
//   · errors       应接近 0。持续增长看 stderr 的 [FastProxy] 行
//
//   起播 TTFF 埋点（t0 到 controller.initialize 完成）：
//     改造前 p50 ≈ 8000ms（等测速）
//     改造后目标 p50 < 1200ms、p95 < 2500ms
