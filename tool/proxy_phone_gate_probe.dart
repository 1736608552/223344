// 手机端 v2.9.3 修复验证：类型门禁 + 非清单中继 + 直通地址绝对化
import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import '../lib/services/fast_proxy_server.dart';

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

String _b64(String s) => base64Url.encode(utf8.encode(s)).replaceAll('=', '');

Future<void> main() async {
  await runZonedGuarded(
    () async {
      final bin = Uint8List(1024 * 1024);
      for (var i = 0; i < bin.length; i++) {
        bin[i] = i & 0xFF;
      }
      final smallBin = Uint8List(64 * 1024);
      for (var i = 0; i < smallBin.length; i++) {
        smallBin[i] = i & 0xFF;
      }
      const mediaPlaylist =
          '#EXTM3U\n'
          '#EXT-X-VERSION:3\n'
          '#EXT-X-TARGETDURATION:4\n'
          '#EXTINF:4.0,\n'
          'seg1.ts\n'
          '#EXTINF:4.0,\n'
          'seg2.ts\n'
          '#EXT-X-ENDLIST\n';

      final up = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
      up.listen((req) {
        final p = req.uri.path;
        final res = req.response;
        try {
          if (p == '/movie.mp4') {
            res.statusCode = 200;
            res.headers.contentType = ContentType('video', 'mp4');
            res.headers.contentLength = bin.length;
            res.add(bin);
            res.close();
          } else if (p == '/small.bin') {
            res.statusCode = 200;
            res.headers.contentType = ContentType.binary;
            res.headers.contentLength = smallBin.length;
            res.add(smallBin);
            res.close();
          } else if (p == '/index.m3u8' || p == '/pass.m3u8') {
            final raw = utf8.encode(mediaPlaylist);
            res.statusCode = 200;
            res.headers.contentType = ContentType(
              'application',
              'vnd.apple.mpegurl',
            );
            res.headers.contentLength = raw.length;
            res.add(raw);
            res.close();
          } else if (p.endsWith('.ts')) {
            final seg = Uint8List(2048);
            for (var i = 0; i < seg.length; i++) {
              seg[i] = 0x47;
            }
            res.statusCode = 200;
            res.headers.contentType = ContentType('video', 'mp2t');
            res.headers.contentLength = seg.length;
            res.add(seg);
            res.close();
          } else {
            res.statusCode = 404;
            res.close();
          }
        } catch (e) {
          _log('    [up] err $e');
        }
      });
      final base = 'http://127.0.0.1:${up.port}';

      final proxy = await FastProxyServer.boot(
        upstreamTimeout: const Duration(seconds: 5),
      );
      proxy.logSink = (l) => _log('    [proxy] $l');
      final port = proxy.port;
      _log('[probe] upstream=$base proxy=127.0.0.1:$port');

      Future<String> get(String url) async {
        final c = HttpClient()..idleTimeout = const Duration(seconds: 3);
        try {
          final r = await c.getUrl(Uri.parse(url));
          final resp = await r.close();
          final body = await resp
              .transform(latin1.decoder)
              .join()
              .timeout(
                const Duration(seconds: 10),
                onTimeout: () => '::TIMEOUT::',
              );
          if (body == '::TIMEOUT::') return 'TIMEOUT|';
          return '${resp.statusCode}|${resp.headers.contentType}|$body';
        } catch (e) {
          return 'ERR|$e';
        } finally {
          c.close(force: true);
        }
      }

      // ---- A. 类型门禁：直链媒体不再进代理
      _check(
        'A. mp4 直链不进代理（门禁生效）',
        proxy.playlistUrlFor('$base/movie.mp4') == null,
        'null',
      );
      _check(
        'A. 无扩展名直链不进代理',
        proxy.playlistUrlFor('$base/live/12345') == null,
        'null',
      );
      _check(
        'A. /hls/ 路径仍进代理',
        proxy.playlistUrlFor('$base/hls/ch1/index') != null,
        'proxied',
      );
      _check(
        'A. m3u8 仍进代理',
        proxy.playlistUrlFor('$base/index.m3u8') != null,
        'proxied',
      );

      // ---- B. 非清单误入 /m：必须中继，不许 502，更不许挂死
      for (final probe in const ['/movie.mp4', '/small.bin']) {
        final out = await get(
          'http://127.0.0.1:$port/m?t=${proxy.token}&u=${_b64('$base$probe')}',
        );
        final p = out.split('|');
        _check(
          'B. $probe 误入 /m → 200 中继（不挂死）',
          p.first == '200',
          'status=${p.first} ct=${p.length > 1 ? p[1] : "-"} len=${p.length > 2 ? p[2].length : 0}',
        );
      }

      // ---- B2. 中继字节必须完整（截断的 mp4 一样不能播）
      {
        final c = HttpClient();
        final r = await c.getUrl(
          Uri.parse(
            'http://127.0.0.1:$port/m?t=${proxy.token}&u=${_b64('$base/movie.mp4')}',
          ),
        );
        final resp = await r.close();
        var total = 0;
        await for (final ch in resp) {
          total += ch.length;
        }
        c.close(force: true);
        _check('B2. mp4 中继字节完整 = 1048576', total == 1048576, '\$total');
      }

      // ---- C. 正常清单：改写 + 分片可取
      final m3u8Proxy = proxy.playlistUrlFor('$base/index.m3u8')!;
      final mOut = await get(m3u8Proxy);
      final mParts = mOut.split('|');
      _check('C. 清单 → 200', mParts.first == '200', 'status=${mParts.first}');
      final segList = const LineSplitter()
          .convert(mParts.length > 2 ? mParts[2] : '')
          .map((e) => e.trim())
          .where((e) => e.startsWith('http'))
          .toList();
      _check(
        'C. 分片改写为本地 /s',
        segList.isNotEmpty && segList.first.contains('127.0.0.1:$port/s?'),
        segList.isEmpty ? '-' : 'ok',
      );
      if (segList.isNotEmpty) {
        final s = await get(segList.first);
        _check(
          'C. 分片可取 200',
          s.split('|').first == '200',
          'status=${s.split('|').first}',
        );
      }

      // ---- D. 直通模式：分片必须是绝对地址（指向源站，不是回环）
      final pOut = await get(
        'http://127.0.0.1:$port/m?t=${proxy.token}&u=${_b64('$base/pass.m3u8')}&x=1',
      );
      final pParts = pOut.split('|');
      final pBody = pParts.length > 2 ? pParts[2] : '';
      final pSegs = const LineSplitter()
          .convert(pBody)
          .map((e) => e.trim())
          .where((e) => e.startsWith('http') && !e.startsWith('#'))
          .toList();
      _check(
        'D. 直通分片已是绝对地址',
        pSegs.isNotEmpty && pSegs.first.startsWith(base),
        pSegs.isEmpty ? '-' : pSegs.first,
      );
      _check('D. 直通分片不再指向回环', !pBody.contains('127.0.0.1:$port/seg1.ts'), 'ok');

      await proxy.stop();
      await up.close(force: true);
      _log('\npassed=$_pass failed=$_fail');
      exit(_fail == 0 ? 0 : 1);
    },
    (e, st) {
      _log('[UNCAUGHT] $e\n$st');
      exit(9);
    },
  );
}
