// 红果 V5 端到端探针：用移植后的 Dart 签名真打一次 video_detail，
// 看服务端是否认这套信封。
//
// 判定标准（比"能编译"有用得多）：
//   len=0                → 签名整体被拒（f21 / 字段序 / 掩码错）
//   len>0 且 code!=0     → 签名过了，参数或设备身份被拒
//   code=0 且集数==总集数 → 这条链路在非 Android 平台真的通了
//
// 运行：dart run tool/hongguo_v5_probe.dart [seriesId]
import 'dart:convert';
import 'dart:io';
import 'dart:math';

import 'package:http/http.dart' as http;
import 'package:luna_tv/services/hongguo_v5_signer.dart';

String _randomId() {
  final Random r = Random();
  return '2${List<String>.generate(15, (_) => '${r.nextInt(10)}').join()}';
}

String _uuidV4() {
  final Random r = Random();
  final List<int> b = List<int>.generate(16, (_) => r.nextInt(256));
  b[6] = (b[6] & 0x0f) | 0x40;
  b[8] = (b[8] & 0x3f) | 0x80;
  final String h = b.map((int x) => x.toRadixString(16).padLeft(2, '0')).join();
  return '${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-'
      '${h.substring(16, 20)}-${h.substring(20)}';
}

/// 走官方明文注册协议拿真实非 0 的 device_id / install_id。
///
/// 这一步**不能省**：`video_detail` 用随机 ID 也能过（只要签名对），但
/// `multi_video_model/*` 取流对未注册身份一律回 `200 + len=0` —— 表现就是
/// 「分集列表 84 集、点开一集黑屏」。Android 侧由 `DeviceRegister.kt` 负责，
/// Dart 侧对应 `DuanjuCoreBridge._registerHongguoDeviceViaHttp`。
Future<(String, String, String)?> _registerDevice() async {
  final int stamp = DateTime.now().millisecondsSinceEpoch;
  final String cdid = _uuidV4();
  final String openudid = cdid.replaceAll('-', '').substring(0, 16);
  final String clientudid = _uuidV4();
  final Map<String, String> q = <String, String>{
    '_rticket': '$stamp',
    'ac': 'wifi',
    'aid': '8662',
    'app_name': 'novelread',
    'channel': 'update_64',
    'device_brand': 'Redmi',
    'device_platform': 'android',
    'device_type': '23049RAD8C',
    'dpi': '440',
    'language': 'zh',
    'manifest_version_code': '73532',
    'os': 'android',
    'os_api': '34',
    'os_version': '14',
    'req_id': _uuidV4(),
    'resolution': '1080*2400',
    'ssmix': 'a',
    'update_version_code': '73532',
    'version_code': '73532',
    'version_name': '7.3.5.32',
  };
  final List<String> keys = q.keys.toList()..sort();
  final String qs = keys
      .map((String k) => '${Uri.encodeQueryComponent(k)}=${Uri.encodeQueryComponent(q[k]!)}')
      .join('&');
  final String body = jsonEncode(<String, dynamic>{
    'magic_tag': 'ss_app_log',
    'header': <String, dynamic>{
      'display_name': '红果免费短剧',
      'aid': 8662,
      'app_version': '7.3.5.32',
      'version_code': 73532,
      'manifest_version_code': 73532,
      'update_version_code': 73532,
      'channel': 'update_64',
      'package': 'com.phoenix.read',
      'app_language': 'zh',
      'os': 'Android',
      'os_version': '14',
      'os_api': 34,
      'device_model': '23049RAD8C',
      'device_brand': 'Redmi',
      'device_manufacturer': 'Xiaomi',
      'cpu_abi': 'arm64-v8a',
      'density_dpi': 440,
      'display_density': 'xxhdpi',
      'resolution': '2400x1080',
      'language': 'zh',
      'timezone': 8,
      'access': 'wifi',
      'openudid': openudid,
      'clientudid': clientudid,
      'cdid': cdid,
      'region': 'CN',
      'tz_name': 'Asia/Shanghai',
      'tz_offset': 28800,
      'sim_region': 'cn',
      'device_platform': 'android',
      'not_request_sender': 0,
      'is_system_app': 0,
      'sdk_flavor': 'china',
      'rom': 'MIUI-V14.0.23.0.TMACNXM',
      'rom_version': 'UKQ1.230804.001',
    },
    '_gen_time': stamp,
  });
  final http.Response r = await http
      .post(
        Uri.parse('https://log.snssdk.com/service/2/device_register/?$qs'),
        headers: <String, String>{
          'User-Agent':
              'com.phoenix.read/73532 (Linux; U; Android 14; zh_CN; 23049RAD8C; Build/UKQ1.230804.001)',
          'Accept': 'application/json',
          'Content-Type': 'application/json; charset=utf-8',
        },
        body: utf8.encode(body),
      )
      .timeout(const Duration(seconds: 8));
  if (r.statusCode != 200 || r.body.isEmpty) return null;
  // device_id 有时是 19 位数字（超出 JS/Dart 的 int 安全区），先按字符串取。
  final String safe = r.body.replaceAllMapped(
    RegExp(r'("(?:device_id|install_id)"\s*:\s*)(\d{16,})'),
    (Match m) => '${m.group(1)}"${m.group(2)}"',
  );
  final dynamic j = jsonDecode(safe);
  final String d = (j['device_id_str'] ?? j['device_id'] ?? '').toString();
  final String i = (j['install_id_str'] ?? j['install_id'] ?? '').toString();
  if (d.isEmpty || d == '0' || i.isEmpty || i == '0') return null;
  return (d, i, cdid);
}

Future<void> main(List<String> args) async {
  final String seriesId = args.isNotEmpty ? args.first : '7704504409945803801';
  String devId = _randomId();
  String iid = _randomId();
  String cdid = _uuidV4();

  stdout.writeln('[probe] seriesId=$seriesId');

  // 先注册，拿真实身份；失败再退回随机 ID（video_detail 段仍能跑通）
  final reg = await _registerDevice();
  if (reg != null) {
    devId = reg.$1;
    iid = reg.$2;
    cdid = reg.$3;
    stdout.writeln('[probe] 注册成功 device_id=$devId iid=$iid');
  } else {
    stdout.writeln('[probe] 注册失败，退回随机身份（取流段预计空包）');
  }
  stdout.writeln('[probe] device_id=$devId iid=$iid cdid=$cdid');

  final HongguoV5Signer signer = HongguoV5Signer.obtain(
    deviceId: devId,
    installId: iid,
    cdid: cdid,
  );
  final signed = signer.videoDetail(
    seriesId: seriesId,
    payload: <String, dynamic>{
      'series_id': seriesId,
      'biz_param': <String, dynamic>{
        'caller_scene': 'single_col',
        'detail_page_version': 0,
        'from_video_id': '',
        'need_all_video_definition': false,
        'need_mp4_align': false,
        'source': 4,
        'video_id_type': 1,
      },
    },
    deviceId: devId,
    installId: iid,
    cdid: cdid,
  );

  stdout.writeln('[probe] url=${signed.url}');
  stdout.writeln('[probe] headers=${signed.headers.keys.toList()}');
  stdout.writeln(
    '[probe] bodyLen=${signed.body?.length} '
    'medusaLen=${signed.headers['X-Medusa']?.length} '
    'heliosLen=${signed.headers['X-Helios']?.length}',
  );

  final http.Response resp = await http
      .post(
        Uri.parse(signed.url),
        headers: <String, String>{
          ...signed.headers,
          'User-Agent':
              'com.phoenix.read/74532 (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)',
          'Accept': 'application/json',
          'Content-Type': 'application/json; charset=utf-8',
          'Content-Encoding': 'gzip',
          'Cookie': 'install_id=$iid; store-region=cn; store-region-src=did',
        },
        body: signed.body,
      )
      .timeout(const Duration(seconds: 15));

  stdout.writeln('[probe] HTTP ${resp.statusCode} len=${resp.body.length}');
  if (resp.body.isEmpty) {
    stdout.writeln('[probe] 空包 → 签名被拒（对照 FIXLOG v2.8.25 的判定表）');
    exitCode = 2;
    return;
  }
  stdout.writeln('[probe] preview=${resp.body.substring(0, min(200, resp.body.length))}');
  String firstVid = '';
  try {
    final dynamic j = jsonDecode(resp.body);
    final int code = (j['code'] ?? j['Code'] ?? -1) as int;
    final dynamic list = j['data']?['video_data']?['video_list'];
    final int n = list is List ? list.length : 0;
    stdout.writeln('[probe] code=$code episodes=$n');
    if (list is List && list.isNotEmpty) {
      firstVid = (list.first['vid'] ?? list.first['video_id'] ?? '').toString();
    }
  } catch (e) {
    stdout.writeln('[probe] JSON 解析失败: $e');
  }

  // ── 第二段：取流。这一段才是「点开能不能播」的分界线 ────────────────
  // 过了签名关但拿不到 video_list / spade_a，表现就是「有集数、点了黑屏」。
  if (firstVid.isEmpty) {
    stdout.writeln('[probe] 没拿到 vid，跳过取流段');
    return;
  }
  stdout.writeln('[probe] 取流 vid=$firstVid');

  const List<String> endpoints = <String>[
    'https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_model/player/v1',
    'https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_model/preload/v1',
  ];
  for (final String ep in endpoints) {
    final signedPlay = signer.playback(
      base: ep,
      vid: firstVid,
      deviceId: devId,
      installId: iid,
      cdid: cdid,
    );
    final http.Response pr = await http
        .post(
          Uri.parse(signedPlay.url),
          headers: <String, String>{
            ...signedPlay.headers,
            'User-Agent':
                'com.phoenix.read/74532 (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)',
            'Accept': 'application/json',
            'Content-Type': 'application/json; charset=utf-8',
            'Content-Encoding': 'gzip',
            'Cookie': 'install_id=$iid; store-region=cn; store-region-src=did',
          },
          body: signedPlay.body,
        )
        .timeout(const Duration(seconds: 15));
    final String tag = ep.split('/multi_video_model/').last;
    stdout.writeln(
      '[probe] playback[$tag] HTTP ${pr.statusCode} len=${pr.body.length}',
    );
    if (pr.body.isEmpty) continue;
    try {
      final dynamic pj = jsonDecode(pr.body);
      final int pcode = (pj['code'] ?? pj['Code'] ?? -1) as int;
      dynamic vm = pj['data']?[firstVid]?['video_model'] ?? pj['data']?['video_model'];
      if (vm is String) {
        vm = vm.trim().startsWith('{')
            ? jsonDecode(vm)
            : jsonDecode(utf8.decode(base64.decode(vm)));
      }
      final dynamic vl = (vm is Map) ? vm['video_list'] : null;
      final List<dynamic> opts =
          vl is List ? vl : (vl is Map ? vl.values.toList() : <dynamic>[]);
      int withKey = 0;
      int withUrl = 0;
      for (final dynamic o in opts) {
        if (o is! Map) continue;
        final dynamic enc = o['encrypt_info'];
        if (enc is Map && (enc['spade_a']?.toString().isNotEmpty ?? false)) {
          withKey++;
        }
        if ((o['main_url']?.toString().isNotEmpty ?? false)) withUrl++;
      }
      stdout.writeln(
        '[probe] playback[$tag] code=$pcode 档位=${opts.length} '
        '有主地址=$withUrl 有spade_a=$withKey',
      );
    } catch (e) {
      stdout.writeln('[probe] playback[$tag] 解析失败: $e');
    }
  }
}
