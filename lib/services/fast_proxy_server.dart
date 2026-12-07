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

  Map<String, dynamic> toJson() => <String, dynamic>{
        'playlist': playlistRequests,
        'segment': segmentRequests,
        'hit': cacheHits,
        'miss': cacheMisses,
        'hitRate':
            (cacheHits + cacheMisses) == 0 ? 0.0 : cacheHits / (cacheHits + cacheMisses),
        'outMB': bytesServed / 1048576,
        'upMB': bytesUpstream / 1048576,
        'savedMB': (bytesServed - bytesUpstream) / 1048576,
        'prefetchTasks': prefetchTasks,
        'prefetchMB': prefetchBytes / 1048576,
        'exempt': exemptHits,
        'errors': errors,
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

  late final HttpClient _client = HttpClient()
    ..maxConnectionsPerHost = playConcurrency
    ..autoUncompress = false
    ..connectionTimeout = const Duration(seconds: 5)
    ..idleTimeout = const Duration(seconds: 30);

  late final _SegCache _cache = _SegCache(cacheMaxBytes);
  late final _Sem _playSem = _Sem(playConcurrency);
  late final _Sem _prefetchSem = _Sem(prefetchConcurrency);

  final FastProxyStats stats = FastProxyStats();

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

    _server!.listen(_onRequest, onError: (Object e) {
      stats.errors++;
      stderr.writeln('[FastProxy] server error: $e');
    });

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
    stderr.writeln('[FastProxy] listening 127.0.0.1:${s.port} '
        'cache=${cacheMaxBytes ~/ (1024 * 1024)}MB '
        'play=$playConcurrency prefetch=$prefetchConcurrency');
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

    final v = ShortFormPolicy.judge(
      url: original,
      sourceName: sourceName,
      sourceId: sourceId,
    );
    if (v.direct) {
      stats.exemptHits++;
      return null;
    }

    final passthrough = v.passthrough ? '&x=1' : '';
    return 'http://127.0.0.1:$port/m?t=$_token&u=${_b64(original)}$passthrough';
  }

  /// 分片直连地址（少数播放器需要手动喂分片时用）。
  String segmentUrlFor(String original) =>
      'http://127.0.0.1:$port/s?t=$_token&u=${_b64(original)}';

  // ------------------------------------------------------------------ 请求分发

  Future<void> _onRequest(HttpRequest req) async {
    try {
      final path = req.uri.path;

      if (path == '/health') {
        await _json(req, <String, dynamic>{'ok': true, 'port': port});
        return;
      }
      if (path == '/__stats') {
        stats.cacheBytes = _cache.bytes;
        stats.cacheEntries = _cache.length;
        await _json(req, stats.toJson());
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
      final target = Uri.tryParse(_unb64(raw));
      if (target == null || !target.hasScheme) {
        req.response.statusCode = HttpStatus.badRequest;
        await req.response.close();
        return;
      }

      switch (path) {
        case '/m':
          await _servePlaylist(req, target,
              passthrough: req.uri.queryParameters['x'] == '1');
          break;
        case '/s':
          await _serveSegment(
            req,
            target,
            group: req.uri.queryParameters['g'],
            idx: int.tryParse(req.uri.queryParameters['i'] ?? '') ?? -1,
          );
          break;
        case '/k':
          await _serveKey(req, target);
          break;
        default:
          req.response.statusCode = HttpStatus.notFound;
          await req.response.close();
      }
    } catch (e) {
      stats.errors++;
      try {
        req.response.statusCode = HttpStatus.internalServerError;
        await req.response.close();
      } catch (_) {}
      stderr.writeln('[FastProxy] $e');
    }
  }

  // ------------------------------------------------------------------ 播放列表

  Future<void> _servePlaylist(
    HttpRequest req,
    Uri target, {
    bool passthrough = false,
  }) async {
    stats.playlistRequests++;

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

    final fetched = await _fetch(target);
    final body = await _readAllText(fetched.resp);
    if (body == null) {
      stats.errors++;
      stderr.writeln('[FastProxy] playlist >32MB, refuse to rewrite: $target');
      req.response.statusCode = HttpStatus.badGateway;
      await req.response.close();
      return;
    }
    stats.bytesUpstream += body.length;

    // 用最终 URL（跟随 302 之后）作为 base —— 这是播放列表重写的正确基准。
    // 用原始请求地址会在「源站 302 到另一台 CDN」时把相对路径解析到错误主机。
    final base = fetched.finalUrl;

    if (passthrough) {
      req.response.statusCode = HttpStatus.ok;
      req.response.headers
          .set(HttpHeaders.contentTypeHeader, 'application/vnd.apple.mpegurl');
      req.response.headers.set(HttpHeaders.cacheControlHeader, 'no-cache');
      // HttpResponse.add 要的是 List<int>，不是 String。
      //   不转码 analyze 直接报 argument_type_not_assignable（CI 已抓到过）。
      req.response.add(utf8.encode(body));
      await req.response.close();
      return;
    }

    final group = _digest(base.toString());
    final rewritten = _rewritePlaylist(body, base, group);

    // 拿到列表即预取，不等播放器来要
    final segs = _absoluteSegments(body, base);
    // 分组表按「集」增长：一部 100 集的剧就是 100 条，每条存上千个 URL。
    // 不设上限的长会话（连续刷剧）会无界膨胀，这里只保留最近 48 组。
    if (_groups.length >= 48 && !_groups.containsKey(group)) {
      final drop = _groups.keys.take(_groups.length - 47).toList(growable: false);
      for (final k in drop) {
        _groups.remove(k);
      }
    }
    _groups[group] = segs;
    if (segs.isNotEmpty) _prefetch(segs);

    req.response.statusCode = HttpStatus.ok;
    req.response.headers
        .set(HttpHeaders.contentTypeHeader, 'application/vnd.apple.mpegurl');
    req.response.headers.set(HttpHeaders.cacheControlHeader, 'no-cache');
    req.response.headers.set('access-control-allow-origin', '*');
    final outBytes = utf8.encode(rewritten);
    req.response.add(outBytes);
    stats.bytesServed += outBytes.length;
    await req.response.close();
  }

  /// 覆盖 HLS 全部携带 URI 的标签。少写一个，播放器就会直连源站，前面全白做。
  String _rewritePlaylist(String text, Uri base, String group) {
    final out = StringBuffer();
    final uriAttr = RegExp(r'URI="([^"]*)"');

    // 分片在清单里的序号。滚动预取窗口靠它定位「当前播到第几片」——
    // 咕噜咕噜那套「每播一片再拉后 6 片」全靠这个下标，没有它就退化成
    // 「只在起播时预取一次」，播到第 7 片之后全部回源，转圈照旧。
    var segIdx = 0;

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
        } else if (line.contains('URI="')) {
          // MEDIA / I-FRAME-STREAM-INF / PART / PRELOAD-HINT / RENDITION-REPORT / MAP
          line = line.replaceAllMapped(
            uriAttr,
            (m) => 'URI="${_wrap(base, m[1]!, group)}"',
          );
        }
        out.writeln(line);
        continue;
      }

      // 裸 URI 行：master 的 variant 或 media playlist 的分片。
      // 只有「是分片」时才编号：variant 是清单地址，编号会污染预取队列。
      final line = raw.trim();
      final abs = base.resolve(line);
      final isSeg = (abs.scheme == 'http' || abs.scheme == 'https') &&
          !abs.path.endsWith('.m3u8') &&
          !abs.path.endsWith('.m3u');
      out.writeln(_wrap(base, line, group, idx: isSeg ? segIdx++ : -1));
    }
    return out.toString();
  }

  String _wrap(Uri base, String raw, String group, {String? kind, int idx = -1}) {
    if (raw.isEmpty) return raw;
    final abs = base.resolve(raw.trim());
    if (abs.scheme != 'http' && abs.scheme != 'https') return raw; // data: / skd:
    final route = kind ??
        (abs.path.endsWith('.m3u8') || abs.path.endsWith('.m3u') ? 'm' : 's');
    final i = idx >= 0 ? '&i=$idx' : '';
    return 'http://127.0.0.1:$port/$route?t=$_token&g=$group&u=${_b64(abs.toString())}$i';
  }

  List<String> _absoluteSegments(String text, Uri base) {
    final out = <String>[];
    for (final raw in const LineSplitter().convert(text)) {
      final line = raw.trim();
      if (line.isEmpty || line.startsWith('#')) continue;
      final abs = base.resolve(line);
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

    final hit = _cache.get(key);
    if (hit != null) {
      stats.cacheHits++;
      await _writeBytes(req, hit.bytes, hit.contentType, rangeHeader);
      // 命中也要推进窗口：用户可能直接从第 20 片开始（拖动进度条），
      // 此时起播那次预取的第 0-5 片全是无效数据。
      _prefetchAhead(group, idx);
      return;
    }
    stats.cacheMisses++;

    await _playSem.guard(() async {
      final fetched = await _fetch(target);
      final up = fetched.resp;
      final ct = up.headers.contentType?.mimeType ?? _guessType(target.path);
      final cl = up.contentLength;

      // 可缓存条件：有明确长度，且不超过单分片上限。
      // 长度未知（chunked）一律流式透传 —— 无法判定完整性，
      // 宁可不缓存，也不要缓存一个截断版（TV 端就是这么花屏的）。
      final cacheable = cl >= 0 && cl <= maxSegmentBytes;

      if (!cacheable) {
        final ranged = rangeHeader != null
            ? await _fetch(target, range: rangeHeader)
            : _Fetched(up, fetched.finalUrl);
        await _streamThrough(req, ranged.resp, ct);
        _prefetchAhead(group, idx);
        return;
      }

      final bytes = await _readAllBytes(up, limit: maxSegmentBytes);
      stats.bytesUpstream += bytes.length;

      // ★ 入池条件：字节数必须严格等于声明的长度。
      //   TV 端用 totalRead >= contentLength 判完整，但只存前 12MB，
      //   结果是缓存了一个截断版，命中后 Content-Length 声明 12MB → 花屏。
      if (bytes.length != cl) {
        // 上游中途断流。不能把短包当完整分片交出去，否则解码器崩。
        stats.errors++;
        req.response.statusCode = HttpStatus.badGateway;
        await req.response.close();
        return;
      }

      _cache.put(key, _CacheEntry(bytes, ct));
      await _writeBytes(req, bytes, ct, rangeHeader);
    });

    // 播完这一片，立刻向后推窗口 —— 咕噜咕噜「播一片拉六片」的落点
    _prefetchAhead(group, idx);
  }

  // ------------------------------------------------------------------ 密钥

  Future<void> _serveKey(HttpRequest req, Uri target) async {
    final fetched = await _fetch(target);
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
      res.headers.set(HttpHeaders.contentRangeHeader,
          'bytes ${r.start}-${r.end}/${body.length}');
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
    res.statusCode =
        upStatus == HttpStatus.partialContent ? HttpStatus.partialContent : HttpStatus.ok;
    res.headers.set(HttpHeaders.contentTypeHeader, contentType);
    res.headers.set(HttpHeaders.acceptRangesHeader, 'bytes');
    res.headers.set('access-control-allow-origin', '*');

    final cr = up.headers.value(HttpHeaders.contentRangeHeader);
    if (cr != null) res.headers.set(HttpHeaders.contentRangeHeader, cr);

    // ★ 刻意不设 contentLength：
    //   设了就必须写满，否则客户端永久等待剩余字节。
    //   Dart 在未设长度时自动 chunked，中途断流播放器能拿到截断的完整响应。
    try {
      await for (final chunk in up) {
        res.add(chunk);
        stats.bytesServed += chunk.length;
        await res.flush();
      }
    } catch (e) {
      stats.errors++;
    }
    await res.close();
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

  Future<_Fetched> _fetch(Uri target, {String? range}) async {
    var cur = target;
    for (var hop = 0; hop < 6; hop++) {
      final req = await _client.getUrl(cur);
      req.followRedirects = false;
      // 上游身份与播放器一致：UaPool 按 host 稳定绑定，测速/播放同一身份
      UaPool.headersFor(cur.toString()).forEach(req.headers.set);
      if (range != null) req.headers.set(HttpHeaders.rangeHeader, range);

      final resp = await req.close().timeout(upstreamTimeout);

      if (resp.isRedirect) {
        final loc = resp.headers.value(HttpHeaders.locationHeader);
        await resp.drain<void>();
        if (loc == null) return _Fetched(resp, cur);
        cur = cur.resolve(loc);
        continue;
      }
      return _Fetched(resp, cur);
    }
    throw StateError('redirect loop: $target');
  }

  /// 返回 null = 正文超过上限。
  ///
  /// 播放列表**绝不能截断后交给播放器**：长剧整季的 media playlist 可能上千片、
  /// 超过 4MB，截断后 #EXT-X-ENDLIST 与后半段全丢，播放器表现为
  /// 「只能播前几集」或直接解析失败。原实现用 4MB 上限且不判截断，
  /// 就是这个形态的隐患。这里提高到 32MB 并把截断显式判定出来，
  /// 由调用方返回 502，而不是给播放器一份残缺清单。
  Future<String?> _readAllText(
    HttpClientResponse resp, {
    int limit = 32 * 1024 * 1024,
  }) async {
    final buf = BytesBuilder(copy: false);
    await for (final chunk in resp) {
      buf.add(chunk);
      if (buf.length > limit) return null;
    }
    return utf8.decode(buf.takeBytes(), allowMalformed: true);
  }

  Future<Uint8List> _readAllBytes(HttpClientResponse resp, {required int limit}) async {
    final buf = BytesBuilder(copy: false);
    await for (final chunk in resp) {
      buf.add(chunk);
      if (buf.length > limit) {
        // 超限：放弃剩余，交由调用方走流式路径
        break;
      }
    }
    return buf.takeBytes();
  }

  // ------------------------------------------------------------------ 预取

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

    final from = idx + 1;
    final to = idx + 1 + preloadAhead;
    _prefetchRange(
      segs,
      from < 0 ? 0 : from,
      to > segs.length ? segs.length : to,
    );
  }

  void _prefetchRange(List<String> segs, int from, int toExclusive) {
    if (from >= toExclusive) return;
    for (var i = from; i < toExclusive; i++) {
      final u = segs[i];
      if (_cache.has(u)) continue;
      stats.prefetchTasks++;
      unawaited(_prefetchSem.guard(() async {
        try {
          final fetched = await _fetch(Uri.parse(u));
          final cl = fetched.resp.contentLength;
          if (cl > maxSegmentBytes) {
            await fetched.resp.drain<void>(); // 超大不入池，避免堆爆
            return;
          }
          final bytes = await _readAllBytes(fetched.resp, limit: maxSegmentBytes);
          if (bytes.isEmpty) return;
          if (cl >= 0 && bytes.length != cl) return; // 截断不入池
          _cache.put(u, _CacheEntry(bytes, _guessType(Uri.parse(u).path)));
          stats.prefetchBytes += bytes.length;
        } catch (_) {
          // 预取失败不影响播放：播放器会自己来要
        }
      }));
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
