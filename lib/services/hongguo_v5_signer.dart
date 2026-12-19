// 红果 V5 信封签名门面（跨平台）
//
// 背景：Android 原生 `HongguoStreamResolver` 里那两条链路（`signVideoDetail` 与
// `executeMobileV5VideoModel`）走的是 2026-12-02 之后服务端唯一认的 V5 信封
// （`X-Khronos` / `X-Helios` / `X-Medusa` / `X-SS-STUB`，f21=369，74532 / 7.4.5.32）。
// 本文件把这两条链路的**参数表与字段序**原样搬到 Dart，供 Windows / macOS / Linux / iOS
// 复用 —— 这些平台没有 Kotlin 层，原先只能退化到 `_signHongguo`（只出 `X-Gorgon`），
// 服务端一律回 `HTTP 200 + 空 body`，表现为「PC 端一集都放不出来」。
//
// 三条硬约束（改动前先读 `lib/hongguo/signer.dart` 顶部的同款警告）：
//   1. 字段序 = 服务端重算顺序。`videoDetailKeys` / `playbackKeys` 一个字都不能挪，
//      少一个字段服务端就静默回空包，且**不报错**。
//   2. 版本坐标必须自洽：`version_code` / `version_name` / `update_version_code` /
//      `manifest_version_code` / UA 全部锁在 74532 / 7.4.5.32，混搭旧值会被判异常客户端。
//   3. body 必须是 gzip 后的字节，`X-SS-STUB` 取**压缩后**字节的 MD5。
import 'dart:convert';
import 'dart:io' show gzip;
import 'dart:typed_data';

import 'package:luna_tv/hongguo/signer.dart';
import 'package:luna_tv/hongguo/vendor_constants.dart';

/// 红果官方 `video_detail/v1` 的 V5 字段序。
///
/// 对齐 `HongguoStreamResolver.videoDetailKeys`（21 项）。注意它和
/// [HongguoSigner.playbackV5QueryKeys]（取流用的 14 项）**不是**同一套，
/// 两者混用必空包。
const List<String> kHongguoVideoDetailKeys = <String>[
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

/// 取流（`multi_video_model/*`）的 V5 字段序。
///
/// 2026-12-06 起与 `video_detail` 一致用 21 项完整表（旧 14 项会被服务端
/// 重算不匹配回空包）；字段序与 Kotlin `videoDetailKeys` 完全对齐。
const List<String> kHongguoPlaybackKeys = kHongguoVideoDetailKeys;

/// 单集独立协议 `video_model/v1` 的 V5 字段序（39 项）。
///
/// 对齐 `HongguoStreamResolver.SINGLE_MODEL_V5_KEYS`。这条链路是取流的最后一档兜底，
/// 参数表故意用「Xiaomi 23049RAD8C + 73932 时代」的指纹，与主链路（PGT-AN10）区分开，
/// 这样两条链路的失败模式不会同时命中。
const List<String> kHongguoSingleModelKeys = <String>[
  'iid',
  'device_id',
  'ac',
  'channel',
  'aid',
  'app_name',
  'cdid',
  'version_code',
  'version_name',
  'device_platform',
  'os',
  'ssmix',
  'device_type',
  'device_brand',
  'language',
  'os_api',
  'os_version',
  'manifest_version_code',
  'resolution',
  'dpi',
  'update_version_code',
  'host_abi',
  'dragon_device_type',
  'pv_player',
  'compliance_status',
  'need_personal_recommend',
  'player_so_load',
  'is_android_pad_screen',
  'openudid',
  'rom_version',
  'klink_egdi',
  'video_id',
  'video_id_type',
  'device_level',
  'need_all_video_definition',
  'need_mp4_align',
  'use_os_player',
  'video_platform',
  '_rticket',
];

/// 把 Kotlin 侧 `VendorConstants` 的 V5 指纹常量在这里集中一份，
/// 避免调用点各自拼字符串拼出不一致的组合。
class HongguoV5Fingerprint {
  const HongguoV5Fingerprint._();

  static const String versionCode = kMobileV5VersionCode; // 74532
  static const String versionName = kMobileV5VersionName; // 7.4.5.32
  static const String channel = kMobileV5Channel; // update_64
  static const String deviceType = kMobileV5DeviceType; // 25053RT47C
  static const String deviceBrand = 'Redmi';
  static const String osVersion = kMobileV5OsVersion; // 16
  static const String osApi = '36';
  static const String hostAbi = 'arm64-v8a';

  /// 单集兜底链路沿用 73932 指纹（见 [kHongguoSingleModelKeys] 注释）。
  static const String legacyChannel = 'update_64';
  static const String legacyDeviceType = '23049RAD8C';
  static const String legacyDeviceBrand = 'Redmi';
  static const String legacyOsVersion = '14';
  static const String legacyOsApi = '34';
  static const String legacyResolution = '1080*2400';
  static const String legacyDpi = '440';
  static const String legacyRomVersion = 'V417IR+release-keys';
}

/// V5 签名门面。
///
/// 进程内只应存在一个实例：`DeviceIdentity.processNonce` / `processStarted` 是
/// **进程级**参数（Kotlin 侧同样在 `VendorConstants` 里只初始化一次），
/// 每次请求重建会让 `X-Medusa` 里的设备指纹跳变，触发风控。
class HongguoV5Signer {
  HongguoV5Signer._(this._signer, this._identityFingerprint);

  final HongguoSigner _signer;

  /// `deviceId|iid|cdid` 三元组指纹，身份变了就重建签名器。
  final String _identityFingerprint;

  static HongguoV5Signer? _cached;

  /// 取得（必要时创建）进程级签名器。
  ///
  /// [deviceId] / [installId] / [cdid] 来自 `DuanjuCoreBridge` 的持久化身份，
  /// 必须与请求 query 里实际带的值完全一致 —— 服务端会用它们重算指纹。
  static HongguoV5Signer obtain({
    required String deviceId,
    required String installId,
    required String cdid,
    String? openUdid,
    String? clientUdid,
  }) {
    final String fp = '$deviceId|$installId|$cdid';
    final HongguoV5Signer? cached = _cached;
    if (cached != null && cached._identityFingerprint == fp) return cached;

    final HongguoSigner signer = HongguoSigner(
      identity: DeviceIdentity(
        installDeviceId: deviceId,
        installIid: installId,
        cdid: cdid,
        openUdid: openUdid ?? (cdid.replaceAll('-', '')).padRight(16, '0').substring(0, 16),
        clientUdid: clientUdid ?? cdid,
      ),
    );
    final HongguoV5Signer created = HongguoV5Signer._(signer, fp);
    _cached = created;
    return created;
  }

  /// 身份换发后调用，强制下一次 [obtain] 重建签名器。
  static void reset() => _cached = null;

  static Uint8List gzipJson(Object payload) =>
      Uint8List.fromList(gzip.encode(utf8.encode(jsonEncode(payload))));

  /// `POST /novel/player/video_detail/v1/` —— 全剧分集 vid 列表。
  ///
  /// [payload] 形如 `{'series_id': ..., 'biz_param': {...}}`，调用方负责字段语义，
  /// 这里只负责 gzip + 签名，保证 body 与 `X-SS-STUB` 一致。
  SignedRequest videoDetail({
    required String seriesId,
    required Map<String, dynamic> payload,
    required String deviceId,
    required String installId,
    required String cdid,
  }) {
    final Uint8List body = gzipJson(payload);
    final Map<String, String> values = <String, String>{
      'aid': '8662',
      'app_name': 'novelread',
      'version_code': HongguoV5Fingerprint.versionCode,
      'version_name': HongguoV5Fingerprint.versionName,
      'update_version_code': HongguoV5Fingerprint.versionCode,
      'manifest_version_code': HongguoV5Fingerprint.versionCode,
      'os': 'android',
      'ssmix': 'a',
      'channel': HongguoV5Fingerprint.channel,
      'device_platform': 'android',
      'device_type': HongguoV5Fingerprint.deviceType,
      'device_brand': HongguoV5Fingerprint.deviceBrand,
      'os_version': HongguoV5Fingerprint.osVersion,
      'os_api': HongguoV5Fingerprint.osApi,
      'ac': 'wifi',
      'language': 'zh',
      'host_abi': HongguoV5Fingerprint.hostAbi,
      'iid': installId,
      'cdid': cdid,
      'device_id': deviceId,
    };
    return _signer.signPlaybackV5Keys(
      kMobileV5DetailEndpoint,
      values,
      body,
      kHongguoVideoDetailKeys,
      realDevice: true,
    );
  }

  /// `POST /novel/player/multi_video_model/player/v1` —— 正片取流。
  ///
  /// [deviceLevel] 默认 1（Kotlin `mobileV5DeviceLevel`）。调高到 3/4 会拿到更全的
  /// 档位表，但同时更容易被判异常客户端，所以主链路保守用 1，单集兜底才用 4。
  SignedRequest playback({
    required String base,
    required String vid,
    required String deviceId,
    required String installId,
    required String cdid,
    int deviceLevel = 1,
    String drScene = 'player',
  }) {
    final Map<String, dynamic> payload = <String, dynamic>{
      'biz_param': <String, dynamic>{
        'detail_page_version': 0,
        'device_level': deviceLevel,
        'disable_digg_stat': false,
        'disable_video_relate_book': false,
        'need_all_video_definition': true,
        'need_mp4_align': false,
        'use_os_player': false,
        'use_server_dns': false,
        'video_platform': 1024,
      },
      'mixed_video_id_map': <String, dynamic>{
        '1004': <String>[vid],
      },
      'dr_scene': drScene,
    };
    final Uint8List body = gzipJson(payload);
    final Map<String, String> values = <String, String>{
      'aid': '8662',
      'app_name': 'novelread',
      'version_code': HongguoV5Fingerprint.versionCode,
      'version_name': HongguoV5Fingerprint.versionName,
      'update_version_code': HongguoV5Fingerprint.versionCode,
      'manifest_version_code': HongguoV5Fingerprint.versionCode,
      'os': 'android',
      'ssmix': 'a',
      'channel': HongguoV5Fingerprint.channel,
      'device_platform': 'android',
      'device_type': HongguoV5Fingerprint.deviceType,
      'device_brand': HongguoV5Fingerprint.deviceBrand,
      'os_version': HongguoV5Fingerprint.osVersion,
      'os_api': HongguoV5Fingerprint.osApi,
      'ac': 'wifi',
      'language': 'zh',
      'host_abi': HongguoV5Fingerprint.hostAbi,
      'iid': installId,
      'cdid': cdid,
      'device_id': deviceId,
    };
    return _signer.signPlaybackV5Keys(
      base,
      values,
      body,
      kHongguoPlaybackKeys,
      realDevice: true,
    );
  }

  /// `POST /novel/player/video_model/v1/` —— 单集独立协议兜底。
  SignedRequest singleModel({
    required String vid,
    required String deviceId,
    required String installId,
    required String cdid,
    String openUdid = '',
  }) {
    final Map<String, dynamic> payload = <String, dynamic>{
      'video_id': vid,
      'video_id_type': 0,
      'need_all_video_definition': true,
      'need_mp4_align': false,
      'use_os_player': false,
      'video_platform': 1024,
      'dr_scene': 'player',
    };
    final Uint8List body = gzipJson(payload);
    final Map<String, String> values = <String, String>{
      'iid': installId,
      'device_id': deviceId,
      'ac': 'wifi',
      'channel': HongguoV5Fingerprint.legacyChannel,
      'aid': '8662',
      'app_name': 'novelread',
      'cdid': cdid,
      'version_code': HongguoV5Fingerprint.versionCode,
      'version_name': HongguoV5Fingerprint.versionName,
      'device_platform': 'android',
      'os': 'android',
      'ssmix': 'a',
      'device_type': HongguoV5Fingerprint.legacyDeviceType,
      'device_brand': HongguoV5Fingerprint.legacyDeviceBrand,
      'language': 'zh',
      'os_api': HongguoV5Fingerprint.legacyOsApi,
      'os_version': HongguoV5Fingerprint.legacyOsVersion,
      'manifest_version_code': HongguoV5Fingerprint.versionCode,
      'resolution': HongguoV5Fingerprint.legacyResolution,
      'dpi': HongguoV5Fingerprint.legacyDpi,
      'update_version_code': HongguoV5Fingerprint.versionCode,
      'host_abi': HongguoV5Fingerprint.hostAbi,
      'dragon_device_type': 'phone',
      'pv_player': HongguoV5Fingerprint.versionCode,
      'compliance_status': '0',
      'need_personal_recommend': '1',
      'player_so_load': '1',
      'is_android_pad_screen': '0',
      'openudid': openUdid,
      'rom_version': HongguoV5Fingerprint.legacyRomVersion,
      'klink_egdi': '',
      'video_id': vid,
      'video_id_type': '0',
      'device_level': '4',
      'need_all_video_definition': '1',
      'need_mp4_align': '0',
      'use_os_player': '0',
      'video_platform': '1024',
    };
    return _signer.signPlaybackV5Keys(
      'https://api5-normal-sinfonlineb.fqnovel.com/novel/player/video_model/v1/',
      values,
      body,
      kHongguoSingleModelKeys,
    );
  }
}
