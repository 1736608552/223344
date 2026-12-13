// 黄金向量回归测试 —— 期望值来自一份独立转写的 Node 实现（用 OpenSSL 的
// SM3/MD5/AES 作底座），不是从本实现反推的，因此能真正发现移植偏差。
//
// 运行：dart run test/hongguo_v5_verify.dart
import 'dart:convert';
import 'dart:math';
import 'dart:typed_data';

import 'package:luna_tv/hongguo/aes_v3.dart';
import 'package:luna_tv/hongguo/bytes.dart';
import 'package:luna_tv/hongguo/md5.dart';
import 'package:luna_tv/hongguo/signer.dart';
import 'package:luna_tv/hongguo/sm3.dart';
import 'package:luna_tv/hongguo/vendor_constants.dart';

int _pass = 0;
int _fail = 0;

void _eq(String name, Object actual, Object expected) {
  if ('$actual' == '$expected') {
    _pass++;
  } else {
    _fail++;
    print('FAIL $name');
    print('  actual  : $actual');
    print('  expected: $expected');
  }
}

HongguoSigner _signer() => HongguoSigner(
      identity: DeviceIdentity(
        installIid: '2000000000000001',
        installDeviceId: '2000000000000002',
        openUdid: '0011223344556677',
        clientUdid: '11111111-2222-4333-8444-555555555555',
        cdid: '11111111-2222-4333-8444-666666666666',
        processNonce: 'FIXEDNONCE012345678',
        processStarted: 1765000000000,
      ),
      clock: () => 1765600000000,
      random: Random(42),
    );

void main() {
  // ── 密码学底座 ──
  _eq('SM3(abc)', hexStr(sm3(utf8.encode('abc'))),
      '66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0');
  _eq('MD5(abc)', hexStr(md5(utf8.encode('abc'))),
      '900150983cd24fb0d6963f7d28e17f72');

  final HongguoSigner s = _signer();
  const String q1 =
      'aid=8662&app_name=novelread&ts=1765600000&_rticket=1765600000000';
  const String qFull =
      'aid=8662&app_name=novelread&version_code=74532&version_name=7.4.5.32'
      '&manifest_version_code=74532&channel=update_64&device_platform=android'
      '&device_type=23049RAD8C&os_version=14&update_version_code=74532'
      '&iid=2000000000000001&cdid=11111111-2222-4333-8444-666666666666'
      '&device_id=2000000000000002&_rticket=1765600000026';
  final Uint8List body =
      Uint8List.fromList(utf8.encode('{"series_id":"7600000000000000000"}'));
  final Uint8List qFullSm3 = sm3(utf8.encode(qFull));
  final Uint8List bodyMd5 = md5(body);

  // ── branch（覆盖 _getIv 的 32 位掩码语义）──
  _eq('branch(q1,null)', s.branch(q1, null, 1765600000), 1);
  _eq('branch(q1,body)', s.branch(q1, body, 1765600000), 2);
  _eq('branch(a=1&b=2,null)', s.branch('a=1&b=2', null, 1765600000), 2);
  _eq('branch("",body)', s.branch('', body, 1765600000), 2);

  // ── F13（两套实现，别混用）──
  _eq('hashF13(body)', hexStr(s.hashF13(qFullSm3, bodyMd5, 1765600000)),
      'd4f9c08379f7ebc83188a171f2f6d2132d6c67de');
  _eq('hashF13(empty)', hexStr(s.hashF13(qFullSm3, Uint8List(16), 1765600000)),
      '90f381ae0c16bc75bcf7008828f947196f072a44');
  _eq('playbackV5F13(body)', hexStr(s.playbackV5F13(qFullSm3, bodyMd5, 1765600000)),
      '0fb9ea14e05b411ad866698ff5f53d2afcb7196a');
  _eq('playbackV5F13(empty)', hexStr(s.playbackV5F13(qFullSm3, Uint8List(16), 1765600000)),
      '2b74aeea25d582ec82cf1ca89c8a41b8e7f8c2a7');

  // ── 32 位变换 ──
  _eq('gorgon(r=65535)', s.gorgon(q1, body, 1765600000, 65535),
      '8404ffff40014acd4e8a27ddc9245e23b16f83ef49f412003188');
  _eq('gorgon(r=-1234567)', s.gorgon(q1, body, 1765600000, -1234567),
      '840479294001093215133efc28d92672b66c077bc0d1066f8dac');

  // ── 64 位变换（含负数 nonce，覆盖有符号移位）──
  _eq('helios(123456789)', s.helios(1765600000, nonce: 123456789),
      'Fc1bB1sedX7ry4twO1AD49dGJAwAH4hPd4nuYLmWEwUQiS1Z');
  _eq('helios(-987654321)', s.helios(1765600000, nonce: -987654321),
      'T5chxb65NIX9JJXfTP7zKy+AHuyU6BF4QpqpZTF73HE5Wy/n');
  _eq('ladon(123456789)',
      s.playbackLadon(1765600000, aid: '8662', nonce: 123456789),
      'Fc1bByUJAEdsZLWlIrIU784cXbKLZ1E7Z+/fMDKJ9tkjdNzR');
  _eq('ladon(-987654321)',
      s.playbackLadon(1765600000, aid: '8662', nonce: -987654321),
      'T5chxR8XLHdRekdK14fdlkW0mWTaFr+oWvG9754+gg9afgFw');
  _eq('v5helios(123456789)',
      s.playbackV5Helios(1765600000, nonce: 123456789),
      'Fc1bBx7loUgkR9CH4YYFK4S/BDli4ZngthjUuKQgsDgOXLQG');
  _eq('v5helios(-987654321)',
      s.playbackV5Helios(1765600000, nonce: -987654321),
      'T5chxY8ws3qJGgNEFTL5HoH6uTyO0R2hoojlf3U0X4rdVmdZ');

  // ── AesV3 四个分支 ──
  final Uint8List src =
      Uint8List.fromList(List<int>.generate(300, (int i) => i & 0xff));
  const List<String> aesExpected = <String>[
    '2c200102030407078708490e0b040d0e8f301112131c15179718191e1b141d1f',
    '46004102030407060728090e1b040d0e8f305112031415169738591a0b1c1f1e',
    '27204102130c05060708090e0b0c0d0f0f101116031415169738591e0b1c1d1e',
    '56204106030c07068728090a0b040f0f8f101116031c17179718591a1b141f1e',
  ];
  for (int i = 0; i < 4; i++) {
    final int ts = 1765600000 + i;
    _eq(
      'AesV3(branch=${ts & 3})',
      hexStr(AesV3(
        hexBytes('f1593376766ea98d34f31b057a9d5be4'),
        ts,
      ).encrypt(src, hexBytes('1fe109a4125283f418de9e051a969e12'))).substring(0, 64),
      aesExpected[i],
    );
  }

  // ── xmxor ──
  _eq(
    'xmxor',
    hexStr(s.xmxor(
      Uint8List.fromList(List<int>.generate(64, (int i) => (i * 7) & 0xff)),
      Uint8List.fromList(List<int>.generate(32, (int i) => (i * 13 + 5) & 0xff)),
    )),
    'ca9712d3d035cc9a1faa5438237d71b13fd84a86763d9a98d13f37e75171abbf'
        'fd1861b8c81a1d09c2efed20ec2f8c762c9b637cdcde1775a30d689ef44d5ffc',
  );

  // ── playbackV5AES 四个分支 ──
  final Uint8List packed =
      Uint8List.fromList(List<int>.generate(300, (int i) => (i * 3) & 0xff));
  final Uint8List aesKey = md5(playbackV5Key.sublist(0, 16));
  final Uint8List aesIv = md5(playbackV5Key.sublist(16, 32));
  const List<String> v5AesExpected = <String>[
    '38400306190c0f1014183b1e2120a72a2d301336293c3f4244084b464154d75a',
    '1500030e19080f1215183b1e2120a7282c30333e39383f4045086b4e4150d75a',
    '8b40030e090c8f1014183b1e3124a7282d70133639383f4245084b4e5154575a',
    '1400230609088f1014183b163124a7282d30133e393cbf4244086b4641505758',
  ];
  for (int i = 0; i < 4; i++) {
    final int ts = 1765600000 + i;
    _eq(
      'playbackV5AES(branch=${ts & 3})',
      hexStr(s.playbackV5AES(packed, ts, aesKey, aesIv)).substring(0, 64),
      v5AesExpected[i],
    );
  }

  // ── Argus（Simon64 + AES-CBC，含已注册分支）──
  const String qa =
      'aid=8662&app_name=novelread&version_code=74532&version_name=7.4.5.32'
      '&device_id=2000000000000002&iid=2000000000000001&_rticket=1765600000000';
  _eq('argus(plain,123456789)',
      s.playbackArgus(qa, body, 1765600000, nonce: 123456789).substring(0, 44),
      '8oGwZRLe2V38m+1gfqIeLa2MoV9ZBWosW5Y0NXKHAB2a');
  _eq('argus(plain,-987654321)',
      s.playbackArgus(qa, body, 1765600000, nonce: -987654321).substring(0, 44),
      '8oHAH26Sbp9WBxIQWA8MN9eox+aFcBalk7RNICCaGHil');
  _eq('argus(reg,123456789)',
      s.playbackArgus(qa, body, 1765600000,
              nonce: 123456789, registered: true)
          .substring(0, 44),
      'PMxgwBGTyTyTyVyMS+7eO8hBqpiBOtOuuCq8Ja1rv/qa');
  _eq('argus(reg,-987654321)',
      s.playbackArgus(qa, body, 1765600000,
              nonce: -987654321, registered: true)
          .substring(0, 44),
      'PMw9YFFxQvnBdpAk38eY06bGr0znageoe3Z7wshHDidK');

  // ── Medusa（proto + xmxor + AesV3 全链路）──
  final String medusa =
      s.medusa(q1, body, 1765600000, 123456789, null, 987654321);
  // 551 旧信封 medusa：长度固定（nonce 走固定形参）。
  _eq('medusa.len', medusa.length, 1004);
  _eq('medusa.head', medusa.substring(0, 60),
      'A+s8afcDY5PXPOBS1sH0GVckXXEVzQAB3jW5CKMmAyCNOGAWXQSJYiE0vBVu');

  // ── V5 签名装配 ──
  final SignedRequest r = s.signPlaybackV5(
    'https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_model/player/v1',
    _signer().identity.toQueryValues(),
    body,
  );
  _eq('v5.url.keys', r.url.split('?')[1].split('&').length, 14);
  _eq('v5.rticket.locked',
      s.v5LockIndex(r.url.split('?')[1], bodyMd5, 1765600000),
      kMobileV5Branch & 15);
  _eq('v5.ss-stub', r.headers['X-SS-STUB'] ?? '<missing>', hexUpper(bodyMd5));
  _eq('v5.helios.len', r.headers['X-Helios']!.length, 48);
  // V5 的 X-Medusa 长度随随机 nonce 的 varint 宽度浮动，只断言结构合法。
  final int v5MedusaLen = r.headers['X-Medusa']!.length;
  _eq('v5.medusa.len%4', v5MedusaLen % 4, 0);
  _eq('v5.medusa.len>600', v5MedusaLen > 600, true);

  print('\n通过 $_pass / ${_pass + _fail}');
  if (_fail > 0) {
    throw StateError('$_fail 项不通过');
  }
}
