// 红果短剧协议常量 —— 逐字对齐 Kotlin `VendorConstants.kt`。
//
// 长表（S 盒 / 哈希表）以字符串常量保存、启动时解码，避免手抄 1024 个整数
// 出错。数值本身不可改：任何一位变动都会导致服务端验签失败并返回空包。
import 'dart:convert';
import 'dart:math';
import 'dart:typed_data';

import 'bytes.dart';

/// 旧 Gorgon / Argus 信封配套 UA（版本 73532）。不能跟 V5 一起升到 74532，
/// 否则信封与 UA 版本错位会被网关直接拒。
const String kVideoUa =
    'com.phoenix.read/73532 (Linux; U; Android 14; zh_CN; 23049RAD8C; '
    'Build/UKQ1.230804.001; Cronet/TTNetVersion:04657795 2026-01-23 '
    'QuicVersion:c67e9834 2025-09-08)';

const String kAppUa =
    'com.phoenix.read/73532 (Linux; U; Android 14; zh_CN; 23049RAD8C; '
    'Build/UKQ1.230804.001)';

/// Mobile V5 播放链路 UA（74532 / 7.4.5.32）。
///
/// 2026-12 起必须与 realDevice Medusa（f21=369）配套：Redmi 25053RT47C / Android 16 /
/// Cronet 74532。旧 PGT-AN10 + Android 12 + tt-ok 的 UA 只配 classic 312 信封，
/// 与 realDevice 设备块混搭会被服务端回 HTTP 200 + 空 body。
const String kMobileV5Ua =
    'com.phoenix.read/74532 (Linux; U; Android 16; zh_CN; 25053RT47C; '
    'Build/BP2A.250605.031.A3; Cronet/TTNetVersion:8d40f833 2026-03-03 '
    'QuicVersion:21ac1950 2025-11-18)';

/// 上游匿名播放设备注册（7.3.9.32 画像）专用 UA，与 Kotlin `UPSTREAM_REGISTER_UA` 一致。
const String kUpstreamRegisterUa =
    'com.phoenix.read/72232 (Linux; U; Android 16; zh_CN; 25053RT47C; '
    'Build/BP2A.250605.031.A3)';

/// video_tab 恢复通道专用 UA（Android 16 / 25053RT47C）。
const String kMobileV5RecoveryUa =
    'com.phoenix.read/74532 (Linux; U; Android 16; zh_CN; 25053RT47C; '
    'Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 '
    'QuicVersion:c67e9834 2025-09-08)';

const String kMobileV5Endpoint =
    'https://api5-normal-sinfonlinea.fqnovel.com/novel/player/multi_video_model/player/v1';
const String kAlternateV5Endpoint =
    'https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_model/player/v1';

/// video_detail 端点（分集列表）。
const String kMobileV5DetailEndpoint =
    'https://api5-normal-sinfonlineb.fqnovel.com/novel/player/video_detail/v1/';

// 版本坐标：红果 2026-12-02 起只认 74532 / 7.4.5.32 / f21=369，
// 旧 74332 会被回 HTTP 200 + 空包。
const String kMobileV5VersionCode = '74532';
const String kMobileV5VersionName = '7.4.5.32';
const String kMobileV5Channel = 'update_64';
const String kMobileV5DeviceType = '25053RT47C';
const String kMobileV5OsVersion = '16';
const String kMobileV5License = '646637794';
const int kMobileV5Branch = 12;
const int kMobileV5DeviceLevel = 1;

/// realDevice Medusa env 里固定的设备环境 JSON（对齐 hongguo-android-cast
/// `PlaybackSignerV5.DEVICE_ENV_JSON`）。
const String kV5DeviceEnvJson =
    '{"cmr":16777216,"cmr2":16777216,"un_h":2398682137,"vpn":0,"sts":27,'
    '"kd":0,"fkd":1963693275,"pd":1442983616,'
    '"lp":"2|520830913092|521433182354|2078052786776|1081701896",'
    '"fl":"0|0|2523408538|2586339478|997724116|0|0|0|0|606600138",'
    '"dyn":"","do":0,"tk":true}';

/// realDevice Medusa 安装时间锚点（毫秒），与 Kotlin `MEDUSA_INSTALL_ANCHOR_MS` 一致。
const int kMedusaInstallAnchorMs = 1795440816000;

final Random _counterRng = Random();
int _medusaCounter = 20 + _counterRng.nextInt(100);

/// 进程级 Medusa 计数器（f15 的 field1），每次签名自增。
int nextMedusaCounter() => ++_medusaCounter;

const String _magicHex = '2d4b4fca49750d433fb5ae2c226dcc56';
const String _v5KeyHex = 'b23c2a470a20d105dc3f8c4438f8272ed46d6c89ffdcdedd5108698d26e9489d';

const String _v5SboxHex =
    '53290fe9e51f316f90f74a7e034d367784ab49237cd0135cdc632c322fd3be0e2624a417ecd9151a7ff64f60730a87f9445e'
    'c6ada2f865d22b696c4188f24c0df37b75510b939f6bc2fe6883e68bc8c722181ba0bdb08c9871b50c9a16b46eea8eed20ba'
    '4b8a14e0fcf1468dbbef05a93e5a9d7dcf06898635c1fd99f5de287a80c594daaab19b6279fbd75070cb52eb2555c456e39e'
    '7839853874e2f0013ac0b64742d8ca10e4b79c955de8b843ce4ed464a6a72ed508091c92e7b3eedd1e1dd12afac321618fa3'
    'd65f9167c982f43d66a53c6a1997585b346dbf9672ff37cdbc073b2dae11453304df00815476b2a13fccdb30b957a8acafe1'
    '27400248591238922563e36406d37a24100b7902a028044e218453c2a399199c9d13dc40c55ba67e502273850ebdc1a2e218'
    '8b8f2d9e3cb909b8c46a2a9f4a6dd93007eafa65b7b3a881aa908cc74f0ad76bbbb58617c37012ca05a469fd44e62eecf1e4'
    '272ce860c0ae5eadf99b20d8f0234174006f3f110d7657d01645d4eff8f71471cbfe1cb2f52648727bf3c9de55153e031b4d'
    '61757db63dbf7782eeafe9018a8891362fb14759ac32bab03b349aeb5a377c5156be4c8dfbe13a684bda39cf836697c89454'
    '5fe0f2491acea9fc6252f4ff1e0fe72bd2df6e67a7f635e5bcc6d1a5dd951d89960887a18eb40c785cdb1f80ed42299333ab'
    '98cdd67f316cd54346585dccd759fb722789b08807cc0fda293f7e5e1819bb0353517020b31d3d00374952bea2c421e86204'
    '0a9ec892a05b266b7a0d0cc316f483b81af39715657ffe32ad8de0c13077646035236ee5363e5f900e9a7cf850a81cd9960b'
    '6df73317226f99eaa6fff15cec34acb98246639b918ab2851466a7cdfc4ad1b52c2ae95a58d3734e47ddd5b7560193f644ef'
    '9c408b7dee39b4d6aabf4de761e3252d4c7ba3843187745d55e6a5db05d42b45caed43c0c5d0b64bfa9d94a4a9d8f2f0e1a1'
    '08dcfd288fd2bc1fc7bd675412138169cb09249875ba3b68cfb11180afae104fc9789571c6dfce02413886796ae21e3c488c'
    'c21b9f423a066c2eabf98e2fdeeb5776e4f5d09a515ba58cbbab3e37b09fd4f6d9244df80512e84cd7956be301cf64f1429d'
    '58577cc241f3a2c655144f81aaf95a4e108da894b38970561ae9002619fbbac91fa922ed202bfc62cb08e0de2a7f3631435f'
    '8b47c8a3c563b4db4071ce74c46da6fa696a9e282d1e825d663b93bfd56c48dce1884bb10fccea063929f746443fd830a423'
    '2e53da21a1f2d1bdfebc3a02c10a1b8ad31d04fd616590d272ac737e98eb33af60528716bee78ec0ee8699031177277d9cff'
    '32542c67caf5f44591681335ae0e178f3409a7803db83892dde5b9b7f0c750e24aef077badd678a09b850b84ec1597e4963c'
    'b5e675df1c0d6fb618496ecd76c35c798325590c2fb27a5e';

const String _sboxB64 =
    '+n0Ia5xZs0sEXznQOEqRmQBnpiCf9U2Ccybu3xhmgzOAAxn72f6uqqmwUsYL83klTni0NqxdGieeiNu9PGPsSRXBMB/cuFbUbM3K'
    'CUPINaPvHvSW0vwOcnuUhNHqRVpiAj/TEoE0K91+5ijypUYTATsh9mE3KSoN7Yyvv51cuyR2D3XkU4nhmI2xmmVwT1RMWKtub4sj'
    'xAcRDLrPoKSO2AU9FLLadMPX577Wf95IFj6FkKFVt3dCIsmGUC4X+WQxLJvxbRxEaOPpqJOXyzJX6+Vxaq3AzMfF/WAdoi1Hp+JR'
    'aV56zgpBtpWP97mH4DoGEIq1+FvV8LyS/3wvwugbQOwb2r26mJEMsiuDQTRn+wrYdrVGBVlhI3WQhyrjUBVMrLF5667llUcEaPCG'
    'PVGLD8qO5LlO8hKCvA7V9+8oJc9bXelqVQLhM76T5/WtnT45JKji+hdX0HoNCDDWuKON/QeaxB5uImSX0h2wv0VmP2zd2yeApxHc'
    'psVS+MC2yFwAc2B7oBkTqsk1SEvTpM2fmfMQREBUfin0Bh+iq6EvPPavhWI2IX9e3yAas7Tm/3KEj2UmlFp36kN4x0rMLBRrxuh0'
    'U/zUHM4xcAMYjJY4MonxOl/X+alpt2M3WMI7w3HLnpIBigtNiJu7T21v4P6lSd5WFgntnMEt7oF92XzRLkJbTcGmXepE/UVOG6E/'
    '0YnhfS+q26utWcuxzpooyeD2cDlK1/8w9d28VzsRjbLuALbmGlp8+d7EzS6Au7lMpZ+ECMZvQmzwJ+eLOpxR+2chdUExp8ogQyq3'
    'v9l68rX4jCwjg0+PYKAEEzcU4wHFY2ZcdIHfWL1okD3SszT0GZMyKdZJrg1L2AeerB4tC0C4crp2EHGo5FYdSP7lwkeR2ocmnR+I'
    'a8CYviUJlzOjhRZef9xuVOn3qcjow3fQgivsAmKKkg4+sA8F8/GWeDiGNhg8JM8KtFPMYWWkx5TVFX5t73kiNRJqjlIGVXtGZFCV'
    '4gzt0xcDopuZ6xz8r9Rzafpf9ywev8jh8592gHFIqpStZPuJxmDDMrNN0uBE3V+oscdoIzTJbRJ/t+sVvqnReJOgDJKk10fjisJw'
    'qyZBmnmn2BSFj8BvVtCMEbkuPOKdzw7eA11GPs04Qw8zWtkaZWwiO/wwpojqN6K0jY5RnNZA7vn4hPSul+nKCkVnVwQvg1zVxcSC'
    'tqORmB9KrJaBbssbCQivGJVJfVTt+hYxOtq4ZvWl8f4QAQZ0zGPffCgl9s6yT4vlvIdpu4YhBwA25wtQWZsc6GJYGWHyvSdeuh3m'
    'mUI9DSq13Fsp8C1MU3tqc04/df9LoTUXVXI5INOw/e8C7Hd+5CvbkMEFnnrUUmskEw==';

/// 旧信封 S 盒（1024 字节 = 4 × 256，按 ts & 3 选段）。
final Uint8List sbox = base64.decode(_sboxB64);

/// V5 S 盒（同上）。
final Uint8List playbackV5SBox = hexBytes(_v5SboxHex);

final Uint8List playbackV5Magic = hexBytes(_magicHex);
final Uint8List playbackV5Key = hexBytes(_v5KeyHex);

/// F13 / 旧 medusa 共用的 64 项轮常量。
const List<int> hashTable = <int>[
  -340373585, 128638146, -818837569, -535742209, 1829502207, 1513137086, -1273309640, 873991864,
  -231478417, -1314552628, -859632185, 1204935505, -715762722, 1890078625, 1464286226, -143719800,
  738688778, -636630320, -71798932, -37433600, 1753874957, -428423514, -1932119157, 440175886,
  -857165717, 1792077067, -1605228777, -596530045, 579197809, -709567066, 1936688720, 1700802668,
  1635574438, -467451522, 172024131, 1414414386, -1998587094, 1902910176, 1279687304, 95566771,
  -506415002, -1163666248, -1372359469, -1019733424, 386070363, -26369176, -256585912, 1309670328,
  1923797261, 650459709, -222502666, -1269467775, 1243971549, -1942912350, -1425327226, 1029569300,
  1326462516, -746892585, 1146027798, -351652911, 1822977902, 2640807, 137919738, 1605596550,
];

// ── 设备身份 ────────────────────────────────────────────────
// Kotlin 侧绑定 SharedPreferences 并做黑名单驱逐；Dart 侧只需要一组稳定的
// 合法身份，持久化交给调用方（SharedPreferences / 文件均可）。

final Random _rng = Random.secure();

String randomInstallId() {
  final StringBuffer sb = StringBuffer('2');
  for (int i = 0; i < 15; i++) {
    sb.write(_rng.nextInt(10));
  }
  return sb.toString();
}

String randomHex(int len) {
  const String chars = '0123456789abcdef';
  final StringBuffer sb = StringBuffer();
  for (int i = 0; i < len; i++) {
    sb.write(chars[_rng.nextInt(16)]);
  }
  return sb.toString();
}

String randomNonce() {
  final Uint8List raw = Uint8List.fromList(
    List<int>.generate(18, (_) => _rng.nextInt(256)),
  );
  return base64Url.encode(raw).replaceAll('=', '');
}

/// 一次进程生命周期的设备身份快照。
class DeviceIdentity {
  DeviceIdentity({
    required this.installIid,
    required this.installDeviceId,
    required this.openUdid,
    required this.clientUdid,
    required this.cdid,
    String? processNonce,
    int? processStarted,
  })  : processNonce = processNonce ?? randomNonce(),
        processStarted =
            processStarted ?? DateTime.now().millisecondsSinceEpoch;

  factory DeviceIdentity.fresh() => DeviceIdentity(
        installIid: randomInstallId(),
        installDeviceId: randomInstallId(),
        openUdid: randomHex(16),
        clientUdid: _uuid(),
        cdid: _uuid(),
      );

  final String installIid;
  final String installDeviceId;
  final String openUdid;
  final String clientUdid;
  final String cdid;

  /// 进程级 nonce / 启动时刻：Kotlin 侧用于填充 deviceProto 的字段 5/25-28。
  final String processNonce;
  final int processStarted;

  /// 请求公共参数表，键序与 Kotlin `VendorConstants.device` 保持一致。
  Map<String, String> toQueryValues() => <String, String>{
        'iid': installIid,
        'device_id': installDeviceId,
        'openudid': openUdid,
        'clientudid': clientUdid,
        'cdid': cdid,
        'ac': 'wifi',
        'channel': 'update_64',
        'aid': '8662',
        'app_name': 'novelread',
        'version_code': kMobileV5VersionCode,
        'version_name': kMobileV5VersionName,
        'device_platform': 'android',
        'os': 'android',
        'ssmix': 'a',
        'device_type': '25053RT47C',
        'device_brand': 'Redmi',
        'language': 'zh',
        'os_api': '36',
        'os_version': '16',
        'manifest_version_code': kMobileV5VersionCode,
        'resolution': '1280*2772',
        'dpi': '520',
        'update_version_code': kMobileV5VersionCode,
        'host_abi': 'arm64-v8a',
        'dragon_device_type': 'phone',
        'pv_player': kMobileV5VersionCode,
        'compliance_status': '0',
        'need_personal_recommend': '1',
        'player_so_load': '1',
        'is_android_pad_screen': '0',
      };
}

String _uuid() {
  final Random r = _rng;
  final List<int> b = List<int>.generate(16, (_) => r.nextInt(256));
  b[6] = (b[6] & 0x0f) | 0x40;
  b[8] = (b[8] & 0x3f) | 0x80;
  final String h = hexStr(b);
  return '${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}'
      '-${h.substring(16, 20)}-${h.substring(20, 32)}';
}
