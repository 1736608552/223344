// tool/proxy_gzip_probe.dart
//
// 验证「源站对 m3u8 做 gzip」时代理是否还能正确重写。
//
//   dart tool/proxy_gzip_probe.dart
//
// 为什么必须测这一条
// ---------------------------------------------------------------------------
// 国内不少源站/CDN 对文本资源**无条件** gzip（不看 Accept-Encoding）。
// v2.9.0/v2.9.1 把三个 HttpClient 全设成 autoUncompress = false（为了让
// Range 语义不被自动解压破坏，这个取舍本身没错），但 playlist 也走了同一套：
//   · autoUncompress = false → Dart 不发 Accept-Encoding，也**不会**解压
//   · 源站照样回 Content-Encoding: gzip
//   · _readAllText 拿到的是 gzip 二进制，utf8.decode(allowMalformed) 出一堆 U+FFFD
//   · _rewritePlaylist 逐行处理这堆乱码 → 输出仍然不是合法 m3u8
//   · 播放器解析失败 → duration = 0 → 界面就是「黑屏 + 00:00 / 00:00」
//
// 修法：playlist 用 autoUncompress = true 的 meta 客户端。

import 'dart:convert';
import 'dart:io';

import '../lib/services/fast_proxy_server.dart';

int _pass = 0;
int _fail = 0;

void _check(String name, bool ok, [String extra = '']) {
  if (ok) {
    _pass++;
    print('  PASS  $name${extra.isEmpty ? '' : '  ($extra)'}');
  } else {
    _fail++;
    print('  FAIL  $name${extra.isEmpty ? '' : '  ($extra)'}');
  }
}

Future<void> main() async {
  final up = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
  up.autoCompress = false;

  const plain =
      '#EXTM3U\n'
      '#EXT-X-VERSION:3\n'
      '#EXT-X-TARGETDURATION:4\n'
      '#EXTINF:4.0,\n'
      'seg0.ts\n'
      '#EXTINF:4.0,\n'
      'seg1.ts\n'
      '#EXT-X-ENDLIST\n';

  up.listen((req) async {
    final res = req.response;
    if (req.uri.path == '/plain.m3u8') {
      final raw = utf8.encode(plain);
      res.statusCode = 200;
      res.headers.contentType = ContentType('application', 'vnd.apple.mpegurl');
      res.headers.contentLength = raw.length;
      res.add(raw);
      await res.close();
      return;
    }
    if (req.uri.path == '/gz.m3u8') {
      // 无条件 gzip：完全忽略客户端的 Accept-Encoding
      final gz = gzip.encode(utf8.encode(plain));
      res.statusCode = 200;
      res.headers.contentType = ContentType('application', 'vnd.apple.mpegurl');
      res.headers.set(HttpHeaders.contentEncodingHeader, 'gzip');
      res.headers.contentLength = gz.length;
      res.add(gz);
      await res.close();
      return;
    }
    if (req.uri.path == '/signed.m3u8') {
      // 签名源：query 里没有 key 就 403（模拟国内 ?t=&key= 鉴权）
      if (req.uri.queryParameters['key'] != 'def') {
        res.statusCode = 403;
        res.headers.contentType = ContentType.html;
        final msg = utf8.encode('<html>403 forbidden</html>');
        res.headers.contentLength = msg.length;
        res.add(msg);
        await res.close();
        return;
      }
      const signed =
          '#EXTM3U\n'
          '#EXT-X-VERSION:3\n'
          '#EXT-X-TARGETDURATION:4\n'
          '#EXTINF:4.0,\n'
          'segA.ts\n'
          '#EXTINF:4.0,\n'
          'segB.ts\n'
          '#EXT-X-ENDLIST\n';
      final raw = utf8.encode(signed);
      res.statusCode = 200;
      res.headers.contentType = ContentType('application', 'vnd.apple.mpegurl');
      res.headers.contentLength = raw.length;
      res.add(raw);
      await res.close();
      return;
    }

    // 分片：给点字节，让重写后的 URL 至少可达
    res.statusCode = 200;
    res.headers.contentType = ContentType('video', 'mp2t');
    final b = List<int>.filled(1880, 0x47);
    res.headers.contentLength = b.length;
    res.add(b);
    await res.close();
  });

  final proxy = FastProxyServer(preloadWindow: 0, preloadAhead: 0);
  await proxy.start();
  final base = 'http://127.0.0.1:${up.port}';
  final hc = HttpClient();

  Future<String> fetchPlaylist(String name) async {
    final u = proxy.playlistUrlFor('$base/$name')!;
    final r = await hc.getUrl(Uri.parse(u)).then((x) => x.close());
    final raw = await r.expand((x) => x).toList();
    return utf8.decode(raw, allowMalformed: true);
  }

  print('[probe] proxy :${proxy.port}  upstream :${up.port}');

  // ---- 1. 未压缩：基线，必须正常
  final a = await fetchPlaylist('plain.m3u8');
  _check(
    'plain 以 #EXTM3U 开头',
    a.trimLeft().startsWith('#EXTM3U'),
    a.substring(0, a.length < 24 ? a.length : 24).replaceAll('\n', r'\n'),
  );
  _check(
    'plain 含 2 个代理分片',
    RegExp('127\\.0\\.0\\.1').allMatches(a).length == 2,
    '${RegExp('127.0.0.1').allMatches(a).length}',
  );

  // ---- 2. gzip：这才是要抓的
  final b = await fetchPlaylist('gz.m3u8');
  // 只要没有 U+FFFD（utf8.decode 遇到非法字节的替换字符）就是解压成功。
  //   之前用「不可打印字符数」判定，把换行符也算进去了，是测试自身的错。
  final replacementChars = '\uFFFD'.allMatches(b).length;
  _check(
    'gzip 源输出以 #EXTM3U 开头（未被压成乱码）',
    b.trimLeft().startsWith('#EXTM3U'),
    '首 32 字节: ${b.substring(0, b.length < 32 ? b.length : 32).replaceAll('\n', r'\n')}',
  );
  _check(
    'gzip 源无 UTF-8 替换字符（说明已正确解压）',
    replacementChars == 0,
    '$replacementChars 个',
  );
  _check(
    'gzip 源含 2 个代理分片',
    RegExp('127\\.0\\.0\\.1').allMatches(b).length == 2,
    '${RegExp('127.0.0.1').allMatches(b).length}',
  );

  // ---- 3. 签名源：相对分片必须继承 base 的 query
  final c = await fetchPlaylist('signed.m3u8?t=abc&key=def');
  _check(
    '签名源清单未被 403',
    c.trimLeft().startsWith('#EXTM3U'),
    c.substring(0, c.length < 40 ? c.length : 40).replaceAll('\n', r'\n'),
  );

  final segLine = const LineSplitter()
      .convert(c)
      .map((e) => e.trim())
      .firstWhere((e) => e.startsWith('http'), orElse: () => '');
  final uParam = Uri.tryParse(segLine)?.queryParameters['u'] ?? '';
  var decodedSeg = '';
  try {
    final padded = uParam.padRight((uParam.length + 3) ~/ 4 * 4, '=');
    decodedSeg = utf8.decode(base64Url.decode(padded));
  } catch (_) {}
  _check('分片继承了 base 的签名 query', decodedSeg.contains('key=def'), decodedSeg);

  await proxy.stop();
  await up.close(force: true);

  print('');
  print('passed=$_pass failed=$_fail');
  exit(_fail == 0 ? 0 : 1);
}
