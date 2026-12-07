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
// ★ v2.9.9 补的第 [8] 组：**混合清单**
// ---------------------------------------------------------------------------
// 教训：探针此前 32 条全绿，却漏掉了 v2.9.8 上「能播但满屏 warn」的真 bug。
// 原因不是断言写得松，而是**仿真源站比真实源站"干净"**：
//   真实的叶子清单一定有 `#EXT-X-MEDIA-SEQUENCE:0`，而探针的 variantPlaylist 没有。
//   于是 `text.contains('#EXT-X-MEDIA')` 这类「全文找 master 标志」的写法，
//   在探针里永远不触发，在真机上 100% 触发（每份叶子清单都会命中的那种 100%）。
// 现在 variantPlaylist 带回 MEDIA-SEQUENCE，并新增 /cdn3 混合清单
// （MEDIA-SEQUENCE + EXT-X-MEDIA 音轨 + EXT-X-STREAM-INF 后跟 .ts + 多条 .ts），
// 把「路由分类会不会把分片送进清单门」变成可断言的事实。
//
// 建模原则：仿真源站要"脏"到和真源一样，否则绿灯只证明探针自己假。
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

/// media playlist（叶子清单）。
///
/// ★ v2.9.9：这里必须带 `#EXT-X-MEDIA-SEQUENCE` —— 真实源的叶子清单一条不落。
///   而 v2.9.7 的 master 判定写的是 `text.contains('#EXT-X-MEDIA')`，
///   于是**每一份叶子清单都会被判成 master**（MEDIA-SEQUENCE 里含 MEDIA），
///   所有 `.ts` 被包成 `/m.m3u8`。
///   探针此前没有这一行，所以 32 条断言全绿却没抓到那个 bug —— 这是探针的
///   建模盲区（仿真源站比真实源站"干净"），补上后这条链才真正被覆盖。
String variantPlaylist() => '''
#EXTM3U
#EXT-X-VERSION:7
#EXT-X-TARGETDURATION:4
#EXT-X-MEDIA-SEQUENCE:0
#EXT-X-PLAYLIST-TYPE:VOD
#EXT-X-MAP:URI="init.mp4?$kSig"
#EXT-X-KEY:METHOD=AES-128,URI="key.bin?$kSig"
#EXTINF:4.000,
seg0.ts
#EXTINF:4.000,
seg1.ts
#EXT-X-ENDLIST
''';

/// 「混合清单」：v2.9.8 那份 569 片的源就是这个形态。
///
/// 同一条文本里既有 `#EXT-X-MEDIA`（音轨声明，URI 指向子清单）
/// 又有 `#EXT-X-STREAM-INF`（码率标注，但**后面跟的是 .ts**，打包器写错），
/// 主体是几百条 `.ts` 分片。任何「全文 contains 判 master」的做法都会把它整份
/// 当 master，把所有分片包成清单路由。
String mixedPlaylist() => '''
#EXTM3U
#EXT-X-VERSION:3
#EXT-X-TARGETDURATION:4
#EXT-X-MEDIA-SEQUENCE:0
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="中文",DEFAULT=YES,URI="audio.m3u8?$kSig"
#EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1920x1080,AUDIO="aud"
p0.ts
#EXTINF:4.000,
p0.ts
#EXTINF:4.000,
p1.ts
#EXTINF:4.000,
p2.ts
#EXT-X-ENDLIST
''';

/// 音轨子清单（EXT-X-MEDIA 的 URI 指向它，必须走 /m）。
String audioPlaylist() => '''
#EXTM3U
#EXT-X-VERSION:3
#EXT-X-TARGETDURATION:4
#EXT-X-MEDIA-SEQUENCE:0
#EXTINF:4.000,
a0.ts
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

    // ---- /cdn3：混合清单（v2.9.8 那份 569 片的源）----
    //
    //   复现真源的关键：叶子清单里同时出现 `#EXT-X-MEDIA-SEQUENCE`、
    //   `#EXT-X-MEDIA:` 音轨声明、`#EXT-X-STREAM-INF` 和上百条 `.ts`。
    //   路由判定只要用「全文 contains 找 master 标志」，这里就必错。
    if (uri.path == '/cdn3/index.m3u8') {
      logIt('mixed gzip (media-sequence + EXT-X-MEDIA + ts)');
      final body = gzipText(mixedPlaylist());
      res.statusCode = 200;
      res.headers.contentType = ContentType('application', 'vnd.apple.mpegurl');
      res.headers.set(HttpHeaders.contentEncodingHeader, 'gzip');
      res.headers.contentLength = body.length;
      res.add(body);
      await res.close();
      return;
    }

    if (uri.path == '/cdn3/audio.m3u8') {
      logIt('audio variant gzip');
      final body = gzipText(audioPlaylist());
      res.statusCode = 200;
      res.headers.contentType = ContentType('application', 'vnd.apple.mpegurl');
      res.headers.set(HttpHeaders.contentEncodingHeader, 'gzip');
      res.headers.contentLength = body.length;
      res.add(body);
      await res.close();
      return;
    }

    if (uri.path.startsWith('/cdn3/') && uri.path.endsWith('.ts')) {
      final name = uri.pathSegments.last;
      final idx = name.startsWith('a') ? 40 : 20 + int.parse(name.substring(1, 2));
      final data = segBytes(idx, 96 * 1024);
      logIt('$name len=${data.length} range=${req.headers.value('range') ?? '-'}');
      res.statusCode = 200;
      res.headers.contentType = ContentType('video', 'mp2t');
      res.headers.contentLength = data.length;
      res.add(data);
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

  // ---- 8. 混合清单：v2.9.8 「能播但满屏 warn」的形态
  //
  //   用户侧日志（v2.9.8 实机）：
  //     playlist 重写完成 569 片 | ... out=101991B
  //     非 m3u8 内容，按媒体中继 | .../plist0.ts ct=video/mp2t     ×5
  //     stats: playlist=6 segment=0 hit=0 miss=0
  //   画面能出来（v2.9.3 的中继兜底），但分片缓存、预取、命中率全部失效。
  //   根因是 `contains('#EXT-X-MEDIA')` 命中 `#EXT-X-MEDIA-SEQUENCE`。
  stdout.writeln('\n[8] 混合清单（MEDIA-SEQUENCE + EXT-X-MEDIA + 多条 .ts）');
  final s0 = jsonDecode(
      (await sim.get('http://127.0.0.1:${proxy.port}/__stats')).text)
      as Map<String, dynamic>;
  final pBefore = (s0['playlist'] as num? ?? 0).toInt();
  final segBefore = (s0['segment'] as num? ?? 0).toInt();

  final mixedEntry =
      proxy.playlistUrlFor('${origin.base}/cdn3/index.m3u8?$kSig');
  check('混合清单入口被接管且可推断 HLS',
      mixedEntry != null && inferContentType(mixedEntry) == 'HLS',
      'entry=$mixedEntry');
  final rMixed = mixedEntry == null
      ? _Resp(0, null, Uint8List(0))
      : await sim.get(mixedEntry);
  check('混合清单返回 200 且正文是清单',
      rMixed.status == 200 && rMixed.text.trimLeft().startsWith('#EXTM3U'),
      'status=${rMixed.status} head=${rMixed.text.length > 60 ? rMixed.text.substring(0, 60) : rMixed.text}');

  final mixedUris = bareUris(rMixed.text);
  check('混合清单的裸 URI 全部被包装', mixedUris.isNotEmpty && mixedUris.every(isAbsoluteHttp),
      mixedUris.join(' | '));
  // ★ 核心断言：这些是 .ts 分片，绝不能走清单路由。
  //   走 /m 会让每片都先被「当清单探测」再降级中继 —— 就是满屏 warn 的来源。
  check('混合清单里的 .ts 全部走分片路由（/s），没有一条被判成子清单',
      mixedUris.every((u) => Uri.parse(u).path == '/s'),
      mixedUris.map((u) => Uri.parse(u).path).join(' | '));
  check('混合清单里分片数 = 4（p0 出现两次 + p1 + p2）',
      mixedUris.length == 4, 'count=${mixedUris.length}');

  final audioUri = uriAttr(rMixed.text, '#EXT-X-MEDIA');
  check('EXT-X-MEDIA 的 URI 仍走清单路由（/m.m3u8）且可推断 HLS',
      audioUri != null &&
          Uri.parse(audioUri).path.endsWith('.m3u8') &&
          inferContentType(audioUri) == 'HLS',
      'uri=$audioUri');
  if (audioUri != null && isAbsoluteHttp(audioUri)) {
    final rAudio = await sim.get(audioUri);
    check('音轨子清单返回 200 且是清单（没被当媒体中继）',
        rAudio.status == 200 && rAudio.text.trimLeft().startsWith('#EXTM3U'),
        'status=${rAudio.status} ct=${rAudio.contentType} '
            'head=${rAudio.text.length > 60 ? rAudio.text.substring(0, 60) : rAudio.text}');
  }

  if (mixedUris.isNotEmpty) {
    final want = segBytes(20, 96 * 1024);
    final rSeg = await sim.get(mixedUris.first);
    check('混合清单的分片能取到正确字节（走 /s 的整条链通）',
        rSeg.status == 200 && _eq(rSeg.bytes, want),
        'status=${rSeg.status} ${_diffHint(rSeg.bytes, want)}');
  }

  // 统计口径：分片记在 segment 上。`segment=0` 必须只代表「真的一片都没要」，
  // 不能再被「走错门的清单路由」占用。
  final stats2 = await sim.get('http://127.0.0.1:${proxy.port}/__stats');
  final js = jsonDecode(stats2.text) as Map<String, dynamic>;
  final pAfter = (js['playlist'] as num? ?? 0).toInt();
  final segAfter = (js['segment'] as num? ?? 0).toInt();
  check('分片请求计入 segment（不是记在 playlist 头上）',
      segAfter - segBefore >= 1,
      'segment $segBefore → $segAfter');
  check('混合清单只新增 2 次 playlist（入口 + 音轨），分片一条都没混进去',
      pAfter - pBefore <= 2,
      'playlist $pBefore → $pAfter（新增 ${pAfter - pBefore}）');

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
