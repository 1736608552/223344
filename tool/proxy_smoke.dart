// tool/proxy_smoke.dart
//
// FastProxyServer 端到端冒烟测试（纯 dart:io，不依赖 Flutter）。
//
//   dart run tool/proxy_smoke.dart
//
// 为什么必须用「限速上游」而不是本机回环直发
// ---------------------------------------------------------------------------
// 本机回环带宽太高，v2.9.0 那个「整片读完才推」的缺陷在 1MB 分片上只差
// 几毫秒，测不出来。这里把上游限速到 ~800KB/s（32KB / 40ms），
// 1.5MB 分片整片要 1.9s，而首块只要 40ms —— 两者差 40 倍，
// 「首块即推是否真的生效」变成一条硬断言。
//
// 覆盖的回归点
// ---------------------------------------------------------------------------
//   1. TTFF：首字节必须远早于整片下载完成（v2.9.0 会失败）
//   2. 缓存：同片第二次请求必须命中且字节完全一致
//   3. Range：带 Range 的请求必须 206 + Content-Range，且只回对应切片
//   4. 并发：8 路同时拉分片，在预取也在跑的情况下必须全部 200
//      —— 这条对应「连接池被预取饿死」的修复
//   5. 播放列表重写：分片必须全部指向 127.0.0.1，且带 &i= 下标

import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import '../lib/services/fast_proxy_server.dart';

const int _segBytes = 1536 * 1024; // 1.5MB
const int _segCount = 8;
const int _chunk = 32 * 1024;
const Duration _chunkDelay = Duration(milliseconds: 40); // ~800KB/s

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

/// 固定可复现的分片内容：第 i 片全部填充 (i+1)，方便校验切片位置。
Uint8List _segBody(int i) =>
    Uint8List(_segBytes)..fillRange(0, _segBytes, i + 1);

Future<void> main() async {
  // ---------------------------------------------------------------- 上游
  final upstream = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
  upstream.autoCompress = false;

  final segs = List<Uint8List>.generate(_segCount, _segBody);

  upstream.listen((req) async {
    final p = req.uri.path;
    final res = req.response;

    // ★ v2.9.15 fail-open 用的两个假上游：
    //   /hang.m3u8 —— 永不响应（模拟源站半死连接 / 限速到读不完清单）
    //   /loop.m3u8 —— 302 指向自己（模拟源站重定向环）
    if (p == '/hang.m3u8') {
      await Future<void>.delayed(const Duration(seconds: 6));
      try {
        await res.close();
      } catch (_) {}
      return;
    }
    if (p == '/loop.m3u8') {
      res.statusCode = 302;
      res.headers.set(HttpHeaders.locationHeader, '/loop.m3u8');
      await res.close();
      return;
    }

    if (p == '/index.m3u8') {
      final b = StringBuffer()
        ..writeln('#EXTM3U')
        ..writeln('#EXT-X-VERSION:3')
        ..writeln('#EXT-X-TARGETDURATION:6');
      for (var i = 0; i < _segCount; i++) {
        b
          ..writeln('#EXTINF:6.0,')
          ..writeln('seg$i.ts');
      }
      b.writeln('#EXT-X-ENDLIST');
      final raw = utf8.encode(b.toString());
      res.statusCode = 200;
      res.headers.contentType = ContentType('application', 'vnd.apple.mpegurl');
      res.headers.contentLength = raw.length;
      res.add(raw);
      await res.close();
      return;
    }

    final m = RegExp(r'^/seg(\d+)\.ts$').firstMatch(p);
    if (m == null) {
      res.statusCode = 404;
      await res.close();
      return;
    }
    final i = int.parse(m[1]!);
    final body = segs[i];

    // Range 支持（seek 走这条）
    final rh = req.headers.value(HttpHeaders.rangeHeader);
    var start = 0;
    var end = body.length - 1;
    var partial = false;
    if (rh != null) {
      final rm = RegExp(r'^bytes=(\d*)-(\d*)$').firstMatch(rh.trim());
      if (rm != null) {
        partial = true;
        start = rm[1]!.isEmpty ? 0 : int.parse(rm[1]!);
        end = rm[2]!.isEmpty ? body.length - 1 : int.parse(rm[2]!);
        if (end >= body.length) end = body.length - 1;
        res.headers.set(
          HttpHeaders.contentRangeHeader,
          'bytes $start-$end/${body.length}',
        );
        res.statusCode = 206;
      }
    } else {
      res.statusCode = 200;
    }
    res.headers.contentType = ContentType('video', 'mp2t');
    res.headers.contentLength = end - start + 1;

    // ★ 限速：分块发，块间 40ms
    for (var off = start; off <= end; off += _chunk) {
      final to = (off + _chunk - 1) > end ? end : (off + _chunk - 1);
      res.add(Uint8List.sublistView(body, off, to + 1));
      await res.flush();
      await Future<void>.delayed(_chunkDelay);
    }
    await res.close();
  });

  final upBase = 'http://127.0.0.1:${upstream.port}';

  // ------------------------------------------------ A. 纯播放路径（关预取）
  // 关掉预取，才能把「播放自身的首字节延迟」单独量出来。
  final pure = FastProxyServer(
    preloadWindow: 0,
    preloadAhead: 0,
    prefetchConcurrency: 1,
  );
  await pure.start();
  print('[smoke] proxy(A) 127.0.0.1:${pure.port}  上游 $upBase');

  final playlistUrl = pure.playlistUrlFor('$upBase/index.m3u8');
  _check('playlistUrlFor 非 null（未豁免）', playlistUrl != null);

  final hc = HttpClient();

  // ---- 1. 播放列表重写
  final pr = await hc.getUrl(Uri.parse(playlistUrl!)).then((r) => r.close());
  final pBody = await utf8.decodeStream(pr);
  final segUrls = const LineSplitter()
      .convert(pBody)
      .map((e) => e.trim())
      .where((e) => e.isNotEmpty && !e.startsWith('#'))
      .toList();

  _check('播放列表 8 个分片全部重写', segUrls.length == _segCount, '${segUrls.length} 条');
  _check(
    '分片一律指向 127.0.0.1',
    segUrls.every((u) => u.startsWith('http://127.0.0.1:${pure.port}/s?')),
  );
  _check(
    '分片带 &i= 下标（滚动窗口依赖它）',
    segUrls.every((u) => RegExp(r'[&?]i=\d+').hasMatch(u)),
  );

  // ---- 2. TTFF：首字节必须远早于整片
  final sw = Stopwatch()..start();
  final r0 = await hc.getUrl(Uri.parse(segUrls[0])).then((r) => r.close());
  final chunks = <List<int>>[];
  var ttff = -1;
  await for (final c in r0.timeout(const Duration(seconds: 10))) {
    if (ttff < 0) ttff = sw.elapsedMilliseconds;
    chunks.add(c);
  }
  final firstByte = chunks.isEmpty ? <int>[] : chunks.first;

  // 整片理论耗时 ≈ 48 块 * 40ms ≈ 1920ms；旧实现首字节≈整片
  _check('首字节 < 500ms（首块即推生效）', ttff >= 0 && ttff < 500, '${ttff}ms');
  _check('首块长度合理', firstByte.length <= _chunk + 1, '${firstByte.length}B');

  // 确认总字节 = 声明长度
  var total = chunks.fold<int>(0, (a, c) => a + c.length);
  _check('整片字节数 == 1.5MB', total == _segBytes, '$total');
  _check(
    '响应为 chunked（未声明 Content-Length）',
    r0.contentLength < 0,
    '${r0.contentLength}',
  );

  // ---- 3. 缓存：第二次同片应瞬间返回且内容一致
  final sw2 = Stopwatch()..start();
  final r1 = await hc.getUrl(Uri.parse(segUrls[0])).then((r) => r.close());
  final cached = await r1.expand((x) => x).toList();
  final hitMs = sw2.elapsedMilliseconds;

  _check('缓存命中 < 150ms', hitMs < 150, '${hitMs}ms');
  _check('缓存字节一致', cached.length == _segBytes, '${cached.length}');
  _check(
    '缓存声明了 Content-Length（命中路径可整片给）',
    r1.contentLength == _segBytes,
    '${r1.contentLength}',
  );

  // ---- 4. Range 未命中 → 206 透传
  final reqR = await hc.getUrl(Uri.parse(segUrls[3]));
  reqR.headers.set(HttpHeaders.rangeHeader, 'bytes=0-65535');
  final r2 = await reqR.close();
  final ranged = await r2.expand((x) => x).toList();
  _check('Range 未命中返回 206', r2.statusCode == 206, '${r2.statusCode}');
  _check(
    'Content-Range 正确',
    r2.headers.value(HttpHeaders.contentRangeHeader) ==
        'bytes 0-65535/$_segBytes',
    '${r2.headers.value(HttpHeaders.contentRangeHeader)}',
  );
  _check('只回 64KB', ranged.length == 65536, '${ranged.length}');
  _check('切片内容对应第 4 片', ranged.every((b) => b == 4));

  // ---- 5. 命中后 Range → 本地切 206
  final reqR2 = await hc.getUrl(Uri.parse(segUrls[0]));
  reqR2.headers.set(HttpHeaders.rangeHeader, 'bytes=1000-1999');
  final r3 = await reqR2.close();
  final slice = await r3.expand((x) => x).toList();
  _check('缓存命中 + Range 返回 206', r3.statusCode == 206, '${r3.statusCode}');
  _check('本地切片 1000 字节', slice.length == 1000, '${slice.length}');

  pure.stop();

  // ------------------------------------------- B. 预取与播放争用（默认参数）
  final busy = FastProxyServer();
  await busy.start();
  print('[smoke] proxy(B) 127.0.0.1:${busy.port}  预取开启，测争用');

  final hb = HttpClient();
  final burl = busy.playlistUrlFor('$upBase/index.m3u8')!;
  final br = await hb.getUrl(Uri.parse(burl)).then((r) => r.close());
  final bBody = await utf8.decodeStream(br);
  final bUrls = const LineSplitter()
      .convert(bBody)
      .map((e) => e.trim())
      .where((e) => e.isNotEmpty && !e.startsWith('#'))
      .toList();

  // 8 路并发拉全部非缓存分片，同时后台预取在跑
  final swB = Stopwatch()..start();
  final results = await Future.wait(
    bUrls.map((u) async {
      final r = await hb.getUrl(Uri.parse(u)).then((x) => x.close());
      var n = 0;
      await for (final c in r) {
        n += c.length;
      }
      return n;
    }),
  ).timeout(const Duration(seconds: 20));
  final busyMs = swB.elapsedMilliseconds;

  _check('8 路并发全部成功', results.length == _segCount, '${results.length}');
  _check('每路字节完整', results.every((n) => n == _segBytes), results.join(','));
  _check('并发完成 < 20s（无队头阻塞死锁）', busyMs < 20000, '${busyMs}ms');

  // ---- 6. stats 自检
  final sr = await hb
      .getUrl(Uri.parse('http://127.0.0.1:${busy.port}/__stats'))
      .then((r) => r.close());
  final stats = jsonDecode(await utf8.decodeStream(sr)) as Map<String, dynamic>;
  print('[smoke] stats = $stats');
  _check('未熔断', stats['degraded'] == false, '${stats['degraded']}');
  _check('errors 很少', (stats['errors'] as num) <= 2, '${stats['errors']}');
  _check(
    '预取确有产出',
    (stats['prefetchMB'] as num) > 0,
    '${stats['prefetchMB']}MB',
  );

  // ---- 7. ★ v2.9.14 熔断口径：上游 404 不得把代理关掉
  //
  //   线上日记（12:29）里，播放器重试一条已失效的 share 链接，源站连回
  //   8 次 404；旧实现把这 8 次算成代理故障 → 熔断 → 整场会话的加速被关掉
  //   （之后连正常源也 proxied=false），用户看到的就是「正常播放不卡、
  //   一快进就卡、还没速度」。这条断言把口径钉死。
  final brk = FastProxyServer(
    preloadWindow: 0,
    preloadAhead: 0,
    prefetchConcurrency: 1,
  );
  await brk.start();

  final deadStatuses = <int>[];
  var degradedMidway = false;
  for (var i = 0; i < 10; i++) {
    final u = brk.playlistUrlFor('$upBase/dead/index.m3u8');
    if (u == null) {
      degradedMidway = true;
      break;
    }
    final r = await hc.getUrl(Uri.parse(u)).then((x) => x.close());
    deadStatuses.add(r.statusCode);
    await r.drain<void>();
  }
  _check(
    '死链 404 原样透传 10 次',
    deadStatuses.length == 10 && deadStatuses.every((s) => s == 404),
    deadStatuses.join(','),
  );
  _check('上游 404 不触发熔断', !degradedMidway);

  var bstats = await _stats(hc, brk.port);
  _check(
    'upstreamErrors >= 10',
    (bstats['upstreamErrors'] as num) >= 10,
    '${bstats['upstreamErrors']}',
  );
  _check(
    'failStreak 仍为 0（404 不计分）',
    (bstats['failStreak'] as num) == 0,
    '${bstats['failStreak']}',
  );

  final goodAgain = brk.playlistUrlFor('$upBase/index.m3u8');
  _check('坏源之后好源仍然走代理', goodAgain != null);

  // ---- 8. ★ v2.9.14 跳片（seek）识别：预取世代必须 +1
  //
  //   拖动进度条时播放器要的片号是跳变的。旧实现不做区分，后台继续用
  //   3 条连接下载**旧位置**的 6 片，把上行吃满，目标片反而抢不到带宽。
  //   跳变检测 + 世代作废 + 降档预取就是这条的落点。
  final pl2 = await hc.getUrl(Uri.parse(goodAgain!)).then((x) => x.close());
  final body2 = await utf8.decodeStream(pl2);
  final segs2 = const LineSplitter()
      .convert(body2)
      .map((e) => e.trim())
      .where((e) => e.isNotEmpty && !e.startsWith('#'))
      .toList();
  for (final i in <int>[6, 2]) {
    final r = await hc.getUrl(Uri.parse(segs2[i])).then((x) => x.close());
    await r.drain<void>();
  }
  bstats = await _stats(hc, brk.port);
  _check(
    '跳片后预取世代 +1',
    (bstats['prefetchEpoch'] as num) >= 1,
    '${bstats['prefetchEpoch']}',
  );
  _check(
    '跳片不推进熔断',
    (bstats['failStreak'] as num) == 0,
    '${bstats['failStreak']}',
  );
  brk.stop();

  // ---- 9. ★ v2.9.15 fail-open：代理处理不了时 302 交还上游，绝不回 5xx
  //
  //   为什么这条比「熔断口径」更重要：
  //     播放器拿到 4xx/5xx 的默认反应是「这个源坏了」—— 拉黑 + 换源。
  //     代理自己的一次内部异常 / 一次上游超时，不该让整条源被判死。
  //     302 是逐请求粒度：这一片直连，下一片照样回来找代理。
  //
  //   两条最典型的、以前会回 5xx 的路径：
  //     a) 清单读到一半上游卡住（upstreamTimeout 到点）→ 旧 502
  //     b) 源站重定向环（_fetch 6 跳后抛）→ 旧 500
  //   现在都必须是 302 + Location 指回**上游原始地址**（不是本地代理地址）。
  final fo = FastProxyServer(
    preloadWindow: 0,
    preloadAhead: 0,
    prefetchConcurrency: 1,
    upstreamTimeout: const Duration(milliseconds: 400),
  );
  await fo.start();

  // followRedirects=false，才能看到 302 本身而不是被 Dart 自动跟走
  final nf = HttpClient();
  Future<HttpClientResponse> rawGet(String u) async {
    final rq = await nf.getUrl(Uri.parse(u));
    rq.followRedirects = false;
    return rq.close();
  }

  final hangProxy = fo.playlistUrlFor('$upBase/hang.m3u8');
  _check('挂起源仍然交给代理（未被预判豁免）', hangProxy != null);
  final hangRes = await rawGet(hangProxy!).timeout(const Duration(seconds: 5));
  final hangLoc = hangRes.headers.value(HttpHeaders.locationHeader);
  var hangBodyLen = 0;
  await for (final c in hangRes) {
    hangBodyLen += c.length;
  }
  _check(
    '上游超时 → 302（不是 502/504）',
    hangRes.statusCode == 302,
    '${hangRes.statusCode}',
  );
  _check(
    'Location 指回上游原始地址',
    hangLoc == '$upBase/hang.m3u8',
    '$hangLoc',
  );
  _check('fail-open 响应体为空（不吐半份清单）', hangBodyLen == 0, '$hangBodyLen');

  final loopProxy = fo.playlistUrlFor('$upBase/loop.m3u8');
  final loopRes = await rawGet(loopProxy!).timeout(const Duration(seconds: 5));
  final loopLoc = loopRes.headers.value(HttpHeaders.locationHeader);
  await loopRes.drain<void>();
  _check(
    '重定向环 → 302（不是 500）',
    loopRes.statusCode == 302,
    '${loopRes.statusCode}',
  );
  _check('重定向环 Location 原文透传', loopLoc == '$upBase/loop.m3u8', '$loopLoc');

  final fstats = await _stats(hc, fo.port);
  _check(
    'fail-open 次数 == 2',
    (fstats['failOpen'] as num) == 2,
    '${fstats['failOpen']}',
  );
  _check(
    '两类 fail-open 都不推进熔断',
    (fstats['failStreak'] as num) == 0,
    '${fstats['failStreak']}',
  );
  _check('代理仍未降级', fstats['degraded'] == false, '${fstats['degraded']}');
  _check(
    '超时与重定向环记在上游账上',
    (fstats['upstreamErrors'] as num) >= 2,
    '${fstats['upstreamErrors']}',
  );
  // fail-open 之后代理必须还能正常工作 —— 否则「逐请求兜底」就成了「整场失效」
  final stillGood = fo.playlistUrlFor('$upBase/index.m3u8');
  _check('fail-open 不影响后续代理', stillGood != null);
  final stillRes = await hc
      .getUrl(Uri.parse(stillGood!))
      .then((r) => r.close());
  final stillBody = await utf8.decodeStream(stillRes);
  _check(
    'fail-open 后清单仍被正常重写',
    stillRes.statusCode == 200 && stillBody.contains('/s?'),
    '${stillRes.statusCode}',
  );
  fo.stop();

  // ------------------------------------------------------- 死 host 短路（v2.9.17）
  //
  // 现场（v2.9.15 实机日记）：清单在 v.gsuus.com，分片全指向已停用的
  // gs.gszyi.com。每要一片都要付一次连接超时（5s），528 片里十几片指向它
  // 就是白等一分钟，用户感受是「卡、没速度」，而日志里只有几条 SocketException。
  //
  // v2.9.17：同一 host 连续 3 次连接层失败 → 判死 60s，期间该 host 直接 302
  // （<1ms，不再等 connect 超时）；到期自动重试，成功即解除。
  //
  // .invalid 是 RFC 2606 保留域名，任何 DNS 都必须回 NXDOMAIN，不会误伤真站。
  const deadHost = 'no-such-host-for-proxy-smoke.invalid';
  final dv = FastProxyServer(
    preloadWindow: 0,
    preloadAhead: 0,
    prefetchConcurrency: 1,
    upstreamTimeout: const Duration(milliseconds: 400),
  );
  await dv.start();
  final deadProxy = dv.playlistUrlFor('http://$deadHost/index.m3u8');
  _check('死域名仍然交给代理（未被预判豁免）', deadProxy != null);

  final deadCodes = <int>[];
  final deadMs = <int>[];
  for (var i = 0; i < 4; i++) {
    final sw = Stopwatch()..start();
    final r = await rawGet(deadProxy!).timeout(const Duration(seconds: 15));
    await r.drain<void>();
    sw.stop();
    deadCodes.add(r.statusCode);
    deadMs.add(sw.elapsedMilliseconds);
  }
  _check('死域名 4 次全部 302（从不回 5xx）', deadCodes.every((c) => c == 302), '$deadCodes');

  final dstats = await _stats(hc, dv.port);
  _check(
    '连续 3 次失败后 host 已判死',
    (dstats['deadHosts'] as num) >= 1,
    '${dstats['deadHosts']} ${dstats['deadHostList']}',
  );
  _check(
    '判死后请求走短路（<300ms，不再等 5s 连接超时）',
    deadMs.last < 300,
    '${deadMs.last}ms（全程 $deadMs）',
  );
  _check(
    '死 host 不推进熔断',
    (dstats['failStreak'] as num) == 0,
    '${dstats['failStreak']}',
  );
  _check(
    '死 host 记在上游账上',
    (dstats['upstreamErrors'] as num) >= 3,
    '${dstats['upstreamErrors']}',
  );
  _check(
    '死 host 不计进 errors（不是代理自身 bug）',
    (dstats['errors'] as num) == 0,
    '${dstats['errors']}',
  );
  _check('死 host 不熔断', dstats['degraded'] == false, '${dstats['degraded']}');
  await dv.stop();

  busy.stop();
  await upstream.close(force: true);

  print('');
  print('passed=$_passed failed=$_failed');
  exit(_failed == 0 ? 0 : 1);
}

Future<Map<String, dynamic>> _stats(HttpClient hc, int port) async {
  final r = await hc
      .getUrl(Uri.parse('http://127.0.0.1:$port/__stats'))
      .then((x) => x.close());
  return jsonDecode(await utf8.decodeStream(r)) as Map<String, dynamic>;
}
