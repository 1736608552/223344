// 红果短剧 V5 客户端 —— PC / iOS 独立取流入口。
//
// 这是替换 `duanju_core_bridge.dart` 里那条「简化版 X-Gorgon」的关键：
// 原来 `_signHongguo` 只产 X-Gorgon，官方 2026-12-02 起对
// `video_detail/v1` 只认 V5（X-Khronos / X-Helios / X-Medusa、f21=369），
// 旧信封回 HTTP 200 空包或只给前 3 集试看，所以 PC/iOS 表现为「看不了」。
//
// 用法：
//   final client = HongguoClient(identity: myIdentity);
//   final detail = await client.fetchVideoDetail('7600000000000000000');
//   // detail.vids 是全量分集 vid，可直接喂给 resolve
//
// 依赖：package:http（仓库已有）。gzip 用 dart:io，因此仅限移动/桌面端。
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:http/http.dart' as http;

import 'signer.dart';
import 'vendor_constants.dart';

class HongguoVideoDetail {
  const HongguoVideoDetail({
    required this.seriesId,
    required this.vids,
    required this.episodeCount,
    required this.statusCode,
    required this.rawLength,
  });

  final String seriesId;

  /// 按 `vid_index` 升序排列的分集 vid。空表示失败。
  final List<String> vids;
  final int episodeCount;
  final int statusCode;
  final int rawLength;

  bool get ok => vids.isNotEmpty;

  @override
  String toString() =>
      'HongguoVideoDetail($seriesId, vids=${vids.length}, episodes=$episodeCount, http=$statusCode, raw=$rawLength)';
}

class HongguoClient {
  HongguoClient({
    required this.identity,
    http.Client? httpClient,
    HongguoSigner? signer,
  })  : _http = httpClient ?? http.Client(),
        signer = signer ?? HongguoSigner(identity: identity);

  final DeviceIdentity identity;
  final HongguoSigner signer;
  final http.Client _http;

  static const String _host = 'https://api5-normal-sinfonlineb.fqnovel.com';

  /// 2026-12-06 起 `video_detail/v1` 与取流一致用 21 项字段序，且必须走
  /// realDevice Medusa（f21=369 + medusa-device 派生设备块），否则回 200 空包。
  static const List<String> _v5Keys = <String>[
    'aid',
    'app_name',
    'version_code',
    'version_name',
    'update_version_code',
    'manifest_version_code',
    'os',
    'ssmix',
    'channel',
    'device_platform',
    'device_type',
    'device_brand',
    'os_version',
    'os_api',
    'ac',
    'language',
    'host_abi',
    'iid',
    'cdid',
    'device_id',
    '_rticket',
  ];

  /// 分集列表（对应官方 `/novel/player/video_detail/v1/`）。
  ///
  /// 旧实现用 `_signHongguo` 打这条接口，只能拿到前 3 集或空包；
  /// 这里换成 `signPlaybackV5`，与手机端 Kotlin `Signer.signPlaybackV5` 同源。
  Future<HongguoVideoDetail> fetchVideoDetail(String seriesId) async {
    final String cleanId = cleanSeriesId(seriesId);
    final Map<String, String> values = identity.toQueryValues();

    final Map<String, Object?> payload = <String, Object?>{
      'series_id': cleanId,
      'biz_param': <String, Object?>{
        'caller_scene': 'single_col',
        'detail_page_version': 0,
        'from_video_id': '',
        'need_all_video_definition': false,
        'need_mp4_align': false,
        'source': 4,
        'video_id_type': 1,
      },
    };

    // 官方要求 body 是 gzip，且 X-SS-STUB 取压缩后字节的 MD5。
    final List<int> raw = utf8.encode(jsonEncode(payload));
    final List<int> gzipped = gzip.encode(raw);
    final Uint8List body = Uint8List.fromList(gzipped);

    final SignedRequest req = signer.signPlaybackV5Keys(
      '$_host/novel/player/video_detail/v1/',
      values,
      body,
      _v5Keys,
      realDevice: true,
    );

    final http.Response resp = await _http
        .post(
          Uri.parse(req.url),
          headers: <String, String>{
            'User-Agent': kMobileV5Ua,
            'Accept': 'application/json',
            'Content-Type': 'application/json; charset=utf-8',
            'Content-Encoding': 'gzip',
            'X-XS-From-Web': '0',
            'Sdk-Version': '2',
            'Cookie': 'store-region=cn; store-region-src=did; '
                'install_id=${identity.installIid}',
            ...req.headers,
          },
          body: req.body,
        )
        .timeout(const Duration(seconds: 12));

    return _parseDetail(cleanId, resp);
  }

  HongguoVideoDetail _parseDetail(String seriesId, http.Response resp) {
    final List<String> vids = <String>[];
    int total = 0;

    if (resp.statusCode == 200) {
      try {
        final Object? decoded = jsonDecode(resp.body);
        if (decoded is Map) {
          final Object? code = decoded['code'] ?? decoded['Code'];
          final Object? data = decoded['data'];
          if ((code == 0) && data is Map) {
            final Object? videoData = data['video_data'];
            if (videoData is Map) {
              final Object? list = videoData['video_list'];
              final Object? cnt = videoData['video_total_count'] ??
                  videoData['episode_cnt'];
              total = int.tryParse('${cnt ?? ''}') ?? 0;
              if (list is List) {
                final List<MapEntry<int, String>> pairs = <MapEntry<int, String>>[];
                for (int i = 0; i < list.length; i++) {
                  final Object? item = list[i];
                  if (item is! Map) continue;
                  final String vid =
                      (item['vid'] ?? item['video_id'] ?? '').toString().trim();
                  if (vid.isEmpty) continue;
                  final int index =
                      int.tryParse('${item['vid_index'] ?? ''}') ?? (i + 1);
                  pairs.add(MapEntry<int, String>(index, vid));
                }
                pairs.sort((MapEntry<int, String> a, MapEntry<int, String> b) =>
                    a.key.compareTo(b.key));
                vids.addAll(pairs.map((MapEntry<int, String> e) => e.value));
              }
            }
          }
        }
      } catch (_) {
        // 非 JSON（风控页 / 空包）按失败处理，由调用方决定是否换通道。
      }
    }

    return HongguoVideoDetail(
      seriesId: seriesId,
      vids: vids,
      episodeCount: total == 0 ? vids.length : total,
      statusCode: resp.statusCode,
      rawLength: resp.bodyBytes.length,
    );
  }

  /// 清洗剧集 ID：去掉 `hongguo:` / `hg-series-v1:` / `shortdrama:` 前缀，
  /// 复合 ID 里抠出纯数字段（与桥接层 `DuanjuCoreBridge.cleanSeriesId` 一致）。
  static String cleanSeriesId(String raw) {
    String s = raw.trim();
    for (final String prefix in <String>[
      'hongguo:',
      'hg-series-v1:',
      'shortdrama:',
    ]) {
      if (s.startsWith(prefix)) {
        s = s.substring(prefix.length).trim();
        break;
      }
    }
    if (!RegExp(r'^\d+$').hasMatch(s)) {
      final RegExpMatch? m = RegExp(r'(\d{6,32})').firstMatch(s);
      if (m != null) return m.group(1)!;
    }
    return s;
  }

  void close() => _http.close();
}
