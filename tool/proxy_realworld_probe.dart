// tool/proxy_realworld_probe.dart
//
// 手机端本地加速代理的「真实采集站」回归。
//
// 为什么需要它
// ---------------------------------------------------------------------------
// v2.9.0~v2.9.4 手机端黑屏（00:00 / 00:00），TV 端同一批源却正常。
// 三轮补丁（连接池、gzip、类型门禁）都打在「已知会错」的点上，但都没命中，
// 最后靠 v2.9.5 关掉代理才恢复播放 —— 说明代理里仍有一条没被发现的链路缺陷。
//
// 以前的探针只测了「理想上游」：明文清单、`.m3u8` 后缀、无签名。
// 真实采集站不是这样：
//   · 文本清单**无条件** gzip（不看 Accept-Encoding）
//   · 签名在 query（`?t=...&key=...`），相对分片不带 query
//   · 清晰度变体常是 `/v1/index` 这种**没有 .m3u8 后缀**的路径
//   · 播放地址 302 跳到另一台 CDN，相对路径要以**跳转后**的地址为基准
//   · 缺签名直接回 403 + HTML 错误页（绝不能被当成清单或分片）
//
// 本探针起一台仿真源站，按 ExoPlayer 的真实请求序列走完整条链：
//   入口 → master → variant → EXT-X-KEY → EXT-X-MAP → 分片(Range/整片/chunked)
// 任何一环拿不到正确字节，断言即失败。
//
// 运行：dart run tool/proxy_realworld_probe.dart

import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import '../lib/services/fast_proxy_server.dart';

// ---------------------------------------------------------------- 断言框架

int _pass = 0;
int _fail = 0;

void check(String name, bool ok, [String detail = '']) {
  if (ok) {
    _pass++;
    stdout.writeln('  \x1b[32mPASS\x1b[0m $name');
  } else {
    _fail++;
    stdout.writeln('  \x1b[31mFAIL\x1b[0m $name${detail.isEmpty ? '' : ' :: $detail'}');
  }
}

// ---------------------------------------------------------------- 仿真源站

const String kSig = 't=1754512345&key=ab12cd34ef56';

/// 分片字节：可复现的确定性内容，便于逐字节比对。
Uint8List segBytes(int index, int length) {
  final b = Uint8List(length);
  for (var i = 0; i < length; i++) {
    b[i] = (index * 37 + i) & 0xFF;
  }
  return b;
}

final Uint8List kInitBytes = segBytes(90, 4096);
final Uint8List kKeyBytes = Uint8List.fromList(List<int>.generate(16, (i) => (i * 11 + 7) & 0xFF));

/// 文本一律 gzip —— 复现「无条件 gzip」的源站行为。
List<int> gzipText(String text) {
  final raw = utf8.encode(text);
  return GZipCodec().encode(raw);
}

String masterPlaylist() => '''
#EXTM3U
#EXT-X-VERSION:3
#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS="avc1.4d401e,mp4a.40.2"
v1/index?$kSig
#EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2"
v2/index.m3u8?$kSig
''';

String variantPlaylist() => '''
#EXTM3U
#EXT-X-VERSION:7
#EXT-X-TARGETDURATION:4
#EXT-X-MAP:URI="init.mp4?$kSig"
#EXT-X-KEY:METHOD=AES-128,URI="key.bin?$kSig"
#EXTINF:4.000,
seg0.ts
#EXTINF:4.000,
seg1.ts
#EXT-X-ENDLIST
''';

class Origin {
  late HttpServer _server;
  int get port => _server.port;
  String get base => 'http://127.0.0.1:$port';

  int hits = 0;
  final List<String> log = <String>[];

  Future<void> start() async {
    _server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    _server.autoCompress = false;
    _server.listen(_handle);
  }

  Future<void> stop() => _server.close(force: true);

  bool _signed(Uri uri) => uri.query.contains('t=') && uri.query.contains('key=');

  Future<void> _handle(HttpRequest req) async {
    hits++;
    final uri = req.uri;
    final res = req.response;

    void logIt(String note) {
      log.add('${req.method} ${uri.path}?${uri.query} -> $note');
    }

    // 缺签名：403 + HTML 错误页（绝不能被当成清单解析）
    if (!_signed(uri)) {
      logIt('403 no-signature');
      res.statusCode = 403;
      res.headers.contentType = ContentType.html;
      res.write('<html><body>403 Forbidden</body></html>');
      await res.close();
      return;
    }

    // 入口 302 → 另一台 CDN（测试「以跳转后的地址为基准」）
    if (uri.path == '/live/index.m3u8') {
      logIt('302 -> /cdn2/index.m3u8');
      res.statusCode = 302;
      res.headers.set(HttpHeaders.locationHeader, '/cdn2/index.m3u8?$kSig');
      await res.close();
      return;
    }

    if (uri.path == '/cdn2/index.m3u8') {
      logIt('master gzip');
      final body = gzipText(masterPlaylist());
      res.statusCode = 200;
      res.headers.contentType = ContentType('application', 'vnd.apple.mpegurl');
      res.headers.set(HttpHeaders.contentEncodingHeader, 'gzip');
      res.headers.contentLength = body.length;
      res.add(body);
      await res.close();
      return;
    }

    // 变体 1：**没有 .m3u8 后缀**（国内源常见）
    if (uri.path == '/cdn2/v1/index') {
      logIt('variant(no-ext) gzip');
      final body = gzipText(variantPlaylist());
      res.statusCode = 200;
      res.headers.contentType = ContentType('application', 'vnd.apple.mpegurl');
      res.headers.set(HttpHeaders.contentEncodingHeader, 'gzip');
      res.headers.contentLength = body.length;
      res.add(body);
      await res.close();
      return;
    }

    // 变体 2：标准后缀
    if (uri.path == '/cdn2/v2/index.m3u8') {
      logIt('variant(.m3u8) gzip');
      final body = gzipText(variantPlaylist());
      res.statusCode = 200;
      res.headers.contentType = ContentType('application', 'vnd.apple.mpegurl');
      res.headers.set(HttpHeaders.contentEncodingHeader, 'gzip');
      res.headers.contentLength = body.length;
      res.add(body);
      await res.close();
      return;
    }

    if (uri.path == '/cdn2/v1/init.mp4') {
      logIt('init.mp4');
      res.statusCode = 200;
      res.headers.contentType = ContentType('video', 'mp4');
      res.headers.contentLength = kInitBytes.length;
      res.add(kInitBytes);
      await res.close();
      return;
    }

    if (uri.path == '/cdn2/v1/key.bin') {
      logIt('key.bin');
      res.statusCode = 200;
      res.headers.contentType = ContentType('application', 'octet-stream');
      res.headers.contentLength = kKeyBytes.length;
      res.add(kKeyBytes);
      await res.close();
      return;
    }

    // seg0：正常 Content-Length
    if (uri.path == '/cdn2/v1/seg0.ts') {
      final data = segBytes(0, 1024 * 1024);
      logIt('seg0 1MB len=${data.length} range=${req.headers.value('range') ?? '-'}');
      final range = req.headers.value(HttpHeaders.rangeHeader);
      if (range != null && range.startsWith('bytes=')) {
        final spec = range.substring(6).split('-');
        final start = int.tryParse(spec.first) ?? 0;
        final end = spec.length > 1 && spec[1].isNotEmpty
            ? int.tryParse(spec[1]) ?? data.length - 1
            : data.length - 1;
        final slice = data.sublist(start, (end + 1).clamp(0, data.length));
        res.statusCode = 206;
        res.headers.contentType = ContentType('video', 'mp2t');
        res.headers.set(
          HttpHeaders.contentRangeHeader,
          'bytes $start-${(end).clamp(0, data.length - 1)}/${data.length}',
        );
        res.headers.contentLength = slice.length;
        res.add(slice);
      } else {
        res.statusCode = 200;
        res.headers.contentType = ContentType('video', 'mp2t');
        res.headers.contentLength = data.length;
        res.add(data);
      }
      await res.close();
      return;
    }

    // seg1：chunked（上游不给 Content-Length）—— 必须走纯透传，不能入池
    if (uri.path == '/cdn2/v1/seg1.ts') {
      final data = segBytes(1, 512 * 1024);
      logIt('seg1 chunked len=${data.length}');
      res.statusCode = 200;
      res.headers.contentType = ContentType('video', 'mp2t');
      // 不设 contentLength → Dart 自动 chunked
      for (var off = 0; off < data.length; off += 32 * 1024) {
        final end = (off + 32 * 1024).clamp(0, data.length);
        res.add(data.sublist(off, end));
        await res.flush();
      }
      await res.close();
      return;
    }

    // mp4 直链：用于验证「非清单型地址必须直连、不进代理」
    if (uri.path == '/cdn2/movie.mp4') {
      logIt('movie.mp4');
      res.statusCode = 200;
      res.headers.contentType = ContentType('video', 'mp4');
      res.headers.contentLength = 1024;
      res.add(segBytes(7, 1024));
      await res.close();
      return;
    }

    logIt('404');
    res.statusCode = 404;
    await res.close();
  }
}

// ---------------------------------------------------------------- 播放器模拟

/// 完全按 ExoPlayer 的方式请求：带 UA / Referer / Accept，分片首请求带 Range。
class PlayerSim {
  PlayerSim({required this.proxyPort});

  final int proxyPort;
  final HttpClient _c = HttpClient()..autoUncompress = true;

  Future<_Resp> get(String url, {String? range}) async {
    final req = await _c.getUrl(Uri.parse(url));
    req.headers.set(
      HttpHeaders.userAgentHeader,
      'Mozilla/5.0 (Linux; Android 14; 22081212C Build/UP1A.231005.007) '
      'AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.260 '
      'Mobile Safari/537.36 Quark/7.4.3.700',
    );
    // 关键：播放器把 Referer 设成**自己请求的地址**（127.0.0.1），
    // 这就是「相对地址被按回环地址解析」这条坑的物理来源。
    req.headers.set(HttpHeaders.refererHeader, 'http://127.0.0.1:$proxyPort/');
    req.headers.set(HttpHeaders.acceptHeader, '*/*');
    if (range != null) req.headers.set(HttpHeaders.rangeHeader, range);
    final resp = await req.close();
    final bytes = await resp.fold<BytesBuilder>(
      BytesBuilder(copy: false),
      (b, chunk) => b..add(chunk),
    ).then((b) => b.takeBytes());
    return _Resp(resp.statusCode, resp.headers, bytes);
  }

  void close() => _c.close(force: true);
}

class _Resp {
  _Resp(this.status, this.headers, this.bytes);
  final int status;
  final HttpHeaders? headers;
  final Uint8List bytes;

  String get text => utf8.decode(bytes, allowMalformed: true);
  String? get contentType => headers?.contentType?.mimeType;
  String? header(String name) => headers?.value(name);
}

/// 从清单里取「裸 URI 行」与「带 URI="..." 的标签值」，行为对齐 HLS 解析器。
List<String> bareUris(String playlist) {
  final out = <String>[];
  for (final raw in const LineSplitter().convert(playlist)) {
    final line = raw.trim();
    if (line.isEmpty || line.startsWith('#')) continue;
    out.add(line);
  }
  return out;
}

String? uriAttr(String playlist, String tag) {
  for (final raw in const LineSplitter().convert(playlist)) {
    if (raw.startsWith(tag)) {
      final m = RegExp(r'URI="([^"]*)"').firstMatch(raw);
      if (m != null) return m.group(1);
    }
  }
  return null;
}

bool isAbsoluteHttp(String s) => s.startsWith('http://') || s.startsWith('https://');

bool looksLoopback(String s) => s.contains('127.0.0.1');

/// 复刻 androidx.media3 `Util.inferContentTypeForUriAndMimeType(uri, null)`。
///
/// 这是 v2.9.8 那个真因的判据：video_player 建 `MediaItem.fromUri(url)` 时
/// mimeType 是 null，ExoPlayer **只按 URI 最后一段的扩展名**决定媒体源类型。
/// 没有 `.m3u8` 后缀 → 不是 HLS → ProgressiveMediaSource（当 mp4 解）→
/// 一个分片都不会请求，`initialize()` 不抛异常也不返回，界面停在 00:00 / 00:00。
///
/// 探针里把这条判据显式化：只要代理入口或子清单的地址不是 HLS，断言即失败。
/// 这比「正文是不是合法 m3u8」更靠前 —— 正文再合法，播放器也不会用 HLS 解析器。
String inferContentType(String url) {
  final segs = Uri.tryParse(url)?.pathSegments ?? const <String>[];
  final last = segs.isEmpty ? '' : segs.last;
  final dot = last.lastIndexOf('.');
  final ext = dot <= 0 ? '' : last.substring(dot + 1).toLowerCase();
  switch (ext) {
    case 'm3u8':
    case 'm3u':
      return 'HLS';
    case 'mp4':
    case 'm4v':
    case 'webm':
    case 'mkv':
    case 'ts':
      return 'PROGRESSIVE';
    default:
      return 'OTHER';
  }
}

// ---------------------------------------------------------------- 主流程

Future<void> main() async {
  stdout.writeln('=== 仿真采集站回归：手机端本地加速代理 ===\n');

  final origin = Origin();
  await origin.start();
  stdout.writeln('仿真源站: ${origin.base}');

  final proxy = FastProxyServer(cacheMaxBytes: 8 * 1024 * 1024);
  await proxy.start();
  stdout.writeln('代理: 127.0.0.1:${proxy.port}\n');

  final sim = PlayerSim(proxyPort: proxy.port);
  final masterUrl = '${origin.base}/live/index.m3u8?$kSig';

  // ---- 1. 入口：类型门禁 + 代理地址生成
  stdout.writeln('[1] 入口地址生成');
  final proxied = proxy.playlistUrlFor(masterUrl);
  check('清单型地址被接管', proxied != null && looksLoopback(proxied),
      'proxied=$proxied');
  // ★ v2.9.8 回归闸门：入口地址必须能被 ExoPlayer 推断成 HLS。
  check('入口 URL 的后缀能让 ExoPlayer 判成 HLS',
      proxied != null && inferContentType(proxied) == 'HLS',
      'proxied=$proxied infer=${proxied == null ? '-' : inferContentType(proxied)}');
  check('入口 URL 以 .m3u8 结尾',
      proxied != null && Uri.parse(proxied).path.endsWith('.m3u8'),
      'path=${proxied == null ? '-' : Uri.parse(proxied).path}');
  final mp4 = proxy.playlistUrlFor('${origin.base}/cdn2/movie.mp4?$kSig');
  check('mp4 直链不被接管（返回 null → 直连）', mp4 == null, 'got=$mp4');

  // ---- 2. master：302 跟随 + gzip 解压 + 变体改写
  stdout.writeln('\n[2] master 清单（入口 302 → /cdn2）');
  final rMaster = await sim.get(proxied!);
  check('master 返回 200', rMaster.status == 200, 'status=${rMaster.status}');
  check('master 正文以 #EXTM3U 开头', rMaster.text.trimLeft().startsWith('#EXTM3U'),
      'head=${rMaster.text.length > 60 ? rMaster.text.substring(0, 60) : rMaster.text}');
  // 清单长度已知就声明 —— 播放器不必依赖 chunked 结束块，少一个「读没读完」的歧义
  check('master 响应声明了 Content-Length',
      rMaster.header(HttpHeaders.contentLengthHeader) != null,
      'cl=${rMaster.header(HttpHeaders.contentLengthHeader)}');
  final variants = bareUris(rMaster.text);
  check('master 解析出 2 个变体', variants.length == 2, 'count=${variants.length}');
  check('所有变体行都已绝对化/包装（无裸相对路径）',
      variants.every((v) => isAbsoluteHttp(v)),
      variants.join(' | '));
  // 子清单也要能被判成 HLS：ABR 切档后拿到的是同一个形态，不能又掉回 mp4 解析
  check('所有变体地址都能被推断成 HLS',
      variants.every((v) => inferContentType(v) == 'HLS'),
      variants.map((v) => Uri.parse(v).path).join(' | '));

  // ---- 3. 变体 1：没有 .m3u8 后缀 —— 必须仍然按「清单」处理
  stdout.writeln('\n[3] 变体 1（/v1/index，无 .m3u8 后缀）');
  final rVar =
      variants.isNotEmpty ? await sim.get(variants.first) : _Resp(0, null, Uint8List(0));
  check('变体请求返回 200', rVar.status == 200, 'status=${rVar.status}');
  check('变体正文是清单而不是媒体字节', rVar.text.trimLeft().startsWith('#EXTM3U'),
      'ct=${rVar.contentType} head=${rVar.text.length > 80 ? rVar.text.substring(0, 80) : rVar.text}');
  final segs = bareUris(rVar.text);
  check('变体解析出 2 个分片', segs.length == 2, 'count=${segs.length}');
  check('分片行全部绝对化/包装', segs.every(isAbsoluteHttp), segs.join(' | '));

  // ---- 4. EXT-X-KEY / EXT-X-MAP：必须也被包装（否则播放器打回环拿不到）
  stdout.writeln('\n[4] 密钥与初始化段');
  final keyUri = uriAttr(rVar.text, '#EXT-X-KEY');
  final mapUri = uriAttr(rVar.text, '#EXT-X-MAP');
  check('EXT-X-KEY 的 URI 已改写', keyUri != null && isAbsoluteHttp(keyUri), 'uri=$keyUri');
  check('EXT-X-MAP 的 URI 已改写', mapUri != null && isAbsoluteHttp(mapUri), 'uri=$mapUri');

  if (keyUri != null && isAbsoluteHttp(keyUri)) {
    final rKey = await sim.get(keyUri);
    check('密钥返回 200', rKey.status == 200, 'status=${rKey.status}');
    check('密钥是 16 字节原文', rKey.bytes.length == 16, 'len=${rKey.bytes.length}');
    check('密钥内容与源站一致',
        rKey.bytes.length == kKeyBytes.length && _eq(rKey.bytes, kKeyBytes),
        _diffHint(rKey.bytes, kKeyBytes));
  }
  if (mapUri != null && isAbsoluteHttp(mapUri)) {
    final rMap = await sim.get(mapUri);
    check('init 段返回 200', rMap.status == 200, 'status=${rMap.status}');
    check('init 段字节一致',
        _eq(rMap.bytes, kInitBytes),
        _diffHint(rMap.bytes, kInitBytes));
  }

  // ---- 5. 分片：整片（Content-Length）与 Range 两条路径
  stdout.writeln('\n[5] 分片传输');
  final expect0 = segBytes(0, 1024 * 1024);
  if (segs.isNotEmpty) {
    final rFull = await sim.get(segs[0]);
    check('seg0 整片返回 200', rFull.status == 200, 'status=${rFull.status}');
    check('seg0 整片字节一致', _eq(rFull.bytes, expect0),
        _diffHint(rFull.bytes, expect0));

    final rRange = await sim.get(segs[0], range: 'bytes=0-65535');
    check('seg0 Range 请求返回 206/200', rRange.status == 206 || rRange.status == 200,
        'status=${rRange.status}');
    check('seg0 Range 首 64KB 内容正确',
        rRange.bytes.length >= 65536 &&
            _eq(Uint8List.sublistView(rRange.bytes, 0, 65536),
                Uint8List.sublistView(expect0, 0, 65536)),
        'len=${rRange.bytes.length}');
    final cr = rRange.header(HttpHeaders.contentRangeHeader);
    check('seg0 Range 响应带 Content-Range', cr != null, 'cr=$cr');
  }

  final expect1 = segBytes(1, 512 * 1024);
  if (segs.length > 1) {
    final rChunked = await sim.get(segs[1]);
    check('seg1（上游 chunked）返回 200', rChunked.status == 200, 'status=${rChunked.status}');
    check('seg1 chunked 字节一致', _eq(rChunked.bytes, expect1),
        _diffHint(rChunked.bytes, expect1));
  }

  // ---- 6. 缓存/预取之后重复请求必须仍然正确（幂等）
  stdout.writeln('\n[6] 重复请求（缓存命中路径）');
  if (segs.isNotEmpty) {
    final again = await sim.get(segs[0]);
    check('seg0 二次请求字节一致', _eq(again.bytes, expect0),
        _diffHint(again.bytes, expect0));
  }

  // ---- 7. 短剧豁免 / 熔断：不制造故障面
  stdout.writeln('\n[7] 诊断与降级');
  final diag = await sim.get('http://127.0.0.1:${proxy.port}/__diag');
  check('/__diag 可读', diag.status == 200 && diag.text.contains('FastProxy'),
      'status=${diag.status}');
  check('代理未熔断', !diag.text.contains('degraded=true'));

  final stats = await sim.get('http://127.0.0.1:${proxy.port}/__stats');
  check('/__stats 可读', stats.status == 200 && stats.text.contains('"playlist"'),
      'status=${stats.status}');

  // ---- 汇总
  sim.close();
  await proxy.stop();
  await origin.stop();

  stdout.writeln('\n源站请求记录（${origin.hits} 次）:');
  for (final l in origin.log) {
    stdout.writeln('  · $l');
  }

  stdout.writeln('\n=== $_pass/${_pass + _fail} 通过, $_fail 失败 ===');
  if (_fail > 0) {
    stdout.writeln('\x1b[31m存在失败断言，退出码 1\x1b[0m');
    exit(1);
  }
}

bool _eq(List<int> a, List<int> b) {
  if (a.length != b.length) return false;
  for (var i = 0; i < a.length; i++) {
    if (a[i] != b[i]) return false;
  }
  return true;
}

String _diffHint(List<int> got, List<int> want) {
  if (got.length != want.length) {
    return 'len got=${got.length} want=${want.length}'
        '${got.isEmpty ? ' (空响应)' : ''}';
  }
  for (var i = 0; i < got.length; i++) {
    if (got[i] != want[i]) {
      return '首个不同字节 @$i: got=${got[i]} want=${want[i]}';
    }
  }
  return '';
}
