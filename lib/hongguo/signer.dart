// 红果短剧签名器 —— 1:1 移植自 Kotlin `Signer.kt`（962 行）。
//
// 移植原则：
//   1. 逐行对应，函数名保持可对照（加下划线的是 Kotlin private）。
//   2. 所有 32 位运算显式掩码，禁止依赖 Dart 的 64 位行为。
//   3. 随机数与时钟可注入，方便做确定性回归测试。
//
// 关键约束（踩过的坑，别改）：
//   - `playbackV5Proto` 的 f21 必须是 369（sint），旧值 377 会被回空包。
//   - 版本坐标 74532 / 7.4.5.32 与 UA 必须自洽，混搭会被网关拒。
//   - `signPlaybackV5Keys` 的字段序必须与服务端重算顺序一致，少一个字段就空包。
import 'dart:convert';
import 'dart:math';
import 'dart:typed_data';

import 'package:crypto/crypto.dart' as crypto show sha256;

import 'aes.dart' as stdAes;
import 'aes_v3.dart';
import 'bytes.dart';
import 'md5.dart';
import 'sm3.dart';
import 'vendor_constants.dart';

class SignedRequest {
  const SignedRequest(this.url, this.headers, this.body);

  final String url;
  final Map<String, String> headers;
  final Uint8List? body;

  @override
  String toString() => 'SignedRequest($url, headers=${headers.keys.toList()})';
}

class _Field {
  const _Field(this.tag, this.value, [this.type = 'string']);

  final int tag;
  final Object value;
  final String type;
}

_Field _f(int tag, Object value, [String type = 'string']) =>
    _Field(tag, value, type);

class HongguoSigner {
  HongguoSigner({
    required this.identity,
    int Function()? clock,
    Random? random,
  })  : _clock = clock ?? (() => DateTime.now().millisecondsSinceEpoch),
        _random = random ?? Random();

  final DeviceIdentity identity;
  final int Function() _clock;
  final Random _random;

  // ── 基础工具 ──────────────────────────────────────────────

  int _rand() => s32((_random.nextDouble() * 4294967296.0).toInt());

  int _randSmall(int bound) => _random.nextInt(bound);

  static Uint8List _varint(int value) {
    final List<int> out = <int>[];
    int n = value;
    while (n > 127 || n < 0) {
      out.add((n & 127) | 128);
      n = n >>> 7;
    }
    out.add(n & 0xff);
    return Uint8List.fromList(out);
  }

  static Uint8List _floatLe(double v) {
    final ByteData bd = ByteData(4)..setFloat32(0, v, Endian.little);
    return bd.buffer.asUint8List();
  }

  static Uint8List _proto(List<_Field> fields) {
    final BytesBuilder bb = BytesBuilder();
    for (final _Field field in fields) {
      final int tag = field.tag;
      switch (field.type) {
        case 'sint':
          final int n = field.value as int;
          bb.add(_varint(tag << 3));
          bb.add(_varint(n < 0 ? -n * 2 - 1 : n * 2));
          break;
        case 'uint':
          final int n = (field.value as int) & m32;
          bb.add(_varint(tag << 3));
          bb.add(_varint(n));
          break;
        case 'float':
          bb.add(_varint((tag << 3) | 5));
          bb.add(_floatLe((field.value as num).toDouble()));
          break;
        case 'raw_bytes':
          final Uint8List bytes = field.value as Uint8List;
          bb.add(_varint((tag << 3) | 2));
          bb.add(_varint(bytes.length));
          bb.add(bytes);
          break;
        default:
          final Uint8List bytes = field.value is Uint8List
              ? field.value as Uint8List
              : Uint8List.fromList(utf8.encode(field.value.toString()));
          if (bytes.isNotEmpty) {
            bb.add(_varint((tag << 3) | 2));
            bb.add(_varint(bytes.length));
            bb.add(bytes);
          }
      }
    }
    return bb.toBytes();
  }

  static int _shl32(int v, int n) => (v << n) & m32;

  static int _getIv(int initial, List<int> data) {
    int value = initial & m32;
    for (int i = 0; i < data.length; i++) {
      final int d = data[i] & 0xff;
      if (i & 1 == 0) {
        value = (ushr(value, 4) ^ value ^ _shl32(value, 6) ^ d) & m32;
      } else {
        value = (~(ushr(value, 7) ^ value ^ (d | _shl32(value, 12)))) & m32;
      }
    }
    return value;
  }

  static int _iv(List<int> query, List<int> body, int ts) =>
      _getIv(_getIv(_getIv(0x20230928, query), body), le32(ts));

  static int _sumMd5(List<int> data) {
    int check = 0x20220420;
    for (int i = 0; i < 12; i++) {
      final int temp = ushr(check, i & 1 == 0 ? 3 : 5) ^ check;
      final int d = data[i] & 0xff;
      check = i & 1 == 0 ? d ^ _shl32(check, 7) : ~(d | _shl32(check, 11));
      check = (check ^ temp) & m32;
    }
    return (check | 4) ^ 0x1000000;
  }

  /// F13 分支摘要（20 字节），`hashF13` 与 V5 的 `playbackV5F13` 是两套不同实现。
  Uint8List hashF13(Uint8List query, Uint8List body, int ts) {
    final int rawIv = _iv(query, body, ts);
    final int index = (rawIv & 15) ~/ 3;
    const List<int> ivV1Table = <int>[
      0xc4a78580,
      0xb3c0fd39,
      0xc58c5686,
      0xc9aa3ba7,
      0xf5a7adf2,
      0x963c2ed1,
    ];
    final int ivV1 = ivV1Table[index];
    final int count = add32(ivV1, ts);

    final List<int> tt = <int>[
      for (final int it in hashTable) ror32(it, (count + 1) & 255),
    ];
    final int shift = (count + 2) & 7;
    final Uint8List pad = Uint8List.fromList(<int>[
      for (final int it in <int>[0xfa, 0x45, 0x61, 0xd7])
        (shr(it | _shl32(it, 8), shift)) & 0xff,
    ]);

    final Uint8List data = concat(<List<int>>[
      query,
      body,
      le32(ts),
      pad,
      hexBytes('00000000000001a0'),
    ]);

    final List<int> di = <int>[
      for (int at = 0; at < data.length; at += 4) readI32be(data, at),
    ];

    for (int i = 0; i < 112; i++) {
      final int x = di[i + 1];
      final int y = di[i + 14];
      di.add(add32(
        add32(add32(di[i], di[i + 9]),
            rol32(x, 14) ^ rol32(x, 25) ^ ushr(x, 3)),
        rol32(y, 13) ^ rol32(y, 15) ^ ushr(y, 10),
      ));
    }

    final List<int> initial = <int>[
      for (final int it in <int>[
        0x7aba4fc8,
        0x67166507,
        0x6403fa00,
        0x340f512f,
        984304912,
        3005047866,
        2874125293,
        2152413264,
      ])
        ror32(it, count),
    ];

    const List<List<int>> chosenTable = <List<int>>[
      <int>[101, 5, 7, 6, 3, 2, 1, 0, 5, 4, 3],
      <int>[96, 0, 6, 7, 5, 3, 2, 1, 5, 4, 4],
      <int>[96, 7, 6, 2, 1, 4, 0, 5, 4, 3, 5],
      <int>[99, 3, 6, 2, 4, 5, 1, 0, 0, 7, 6],
      <int>[96, 0, 5, 6, 7, 3, 1, 2, 5, 4, 4],
      <int>[100, 2, 0, 3, 5, 4, 6, 7, 2, 1, 5],
    ];
    final List<int> chosen = chosenTable[index];

    final List<int> d = List<int>.from(initial);
    for (int i = 0; i < chosen[0]; i++) {
      final int base = add32(ivV1, i);
      final int n1 = ((d[chosen[3]] ^ d[chosen[4]]) & d[chosen[1]]) ^ d[chosen[3]];
      final int n2 = rol32(d[chosen[1]], 26) ^
          rol32(d[chosen[1]], 21) ^
          rol32(d[chosen[1]], 7);
      final int n4 = add32(
        add32(add32(add32(di[base & 127], n1), n2), tt[base & 63]),
        d[chosen[5]],
      );
      final int n5 = rol32(d[chosen[2]], 30) ^
          rol32(d[chosen[2]], 19) ^
          rol32(d[chosen[2]], 10);
      final int n6 = (d[chosen[2]] & d[chosen[6]]) |
          ((d[chosen[2]] | d[chosen[6]]) & d[chosen[7]]);
      final int old = d[chosen[9]];
      // Kotlin: d.add(0, d.removeAt(7))
      d.insert(0, d.removeAt(7));
      d[chosen[10]] = add32(add32(n5, n6), n4);
      d[chosen[8]] = add32(old, n4);
    }

    final Uint8List ret = Uint8List(32);
    for (int i = 0; i < 8; i++) {
      ret.setRange(i * 4, i * 4 + 4, be32(add32(d[i], initial[i])));
    }
    final Uint8List folded =
        xorRepeat(ret.sublist(0, 16), ret.sublist(16, 32));
    return concat(<List<int>>[folded, le32(_sumMd5(folded))]);
  }

  // ── X-Gorgon（551 旧信封）────────────────────────────────

  String gorgon(String query, Uint8List? body, int ts, int random) {
    final Uint8List qh = md5(utf8.encode(query));
    final Uint8List bh = body != null ? md5(body) : Uint8List(4);
    final Uint8List input = concat(<List<int>>[
      qh.sublist(0, 4),
      body != null ? bh.sublist(0, 4) : Uint8List(4),
      Uint8List(4),
      le32(67503104),
      be32(ts),
    ]);

    final List<int> key = <int>[
      0x4a,
      0x40,
      0x16,
      shr(random, 8) & 255,
      0x47,
      0x6c,
      1,
      random & 255,
    ];

    final List<int> s = List<int>.generate(256, (int i) => i);
    int j = 0;
    for (int i = 0; i < 256; i++) {
      j = (j + s[i] + key[i % 8]) & 255;
      s[i] = s[j];
    }

    j = 0;
    final Uint8List out = Uint8List(input.length);
    for (int n = 0; n < input.length; n++) {
      final int i = n + 1;
      j += s[i];
      final int y = s[j & 255];
      s[i] = y;
      out[n] = (input[n] ^ s[(y + y) & 255]) & 0xff;
    }

    for (int i = 0; i < out.length; i++) {
      final int value = ((out[i] >> 4) | (out[i] << 4)) & 255;
      final int next = out[i + 1 < out.length ? i + 1 : 0];
      final int reversed = rev32((next ^ value) & 255) >> 24;
      out[i] = ((~(reversed ^ 20)) & 0xff);
    }

    return hexStr(concat(<List<int>>[
      hexBytes('8404'),
      Uint8List.fromList(<int>[
        random & 0xff,
        shr(random, 8) & 0xff,
        0x40,
        1,
      ]),
      out,
    ]));
  }

  // ── 设备指纹 protobuf ────────────────────────────────────

  Uint8List _deviceProto([Map<String, String>? values]) {
    final String devId = _pick(values, 'device_id', identity.installDeviceId);
    return _proto(<_Field>[
      _f(1, 1, 'sint'),
      _f(2, 2, 'sint'),
      _f(3, '8662'),
      _f(4, devId),
      _f(5, identity.processNonce),
      _f(6, '!noperm!'),
      _f(7, -888888, 'sint'),
      _f(8, -888888, 'sint'),
      _f(9, 3, 'sint'),
      _f(10, -888888, 'sint'),
      _f(11, '!notset!'),
      _f(12, 'Asia/Shanghai,8'),
      _f(13, 'zh_CN'),
      _f(14, 4, 'sint'),
      _f(16, 255.24993896484375, 'float'),
      _f(17, 35.58599090576172, 'float'),
      _f(18, 3.467449188232422, 'float'),
      _f(19, 3.467449188232422, 'float'),
      _f(20, 255.1754913330078, 'float'),
      _f(21, 42.17544174194336, 'float'),
      _f(22, '14'),
      _f(23, 41, 'sint'),
      _f(24, 34, 'sint'),
      _f(25, identity.processStarted, 'sint'),
      _f(26, identity.processStarted, 'sint'),
      _f(27, identity.processStarted, 'sint'),
      _f(28, identity.processStarted + 2, 'sint'),
      _f(29, -1, 'sint'),
      _f(30, '23049RAD8C'),
      _f(31, 'Redmi'),
      _f(32, '23049RAD8C'),
      _f(33, '23049RAD8C'),
      _f(34, 'Xiaomi'),
      _f(35, 'Redmi'),
      _f(36, 'Redmi'),
      _f(38, 31, 'sint'),
    ]);
  }

  static String _pick(Map<String, String>? values, String key, String fallback) {
    final String? v = values?[key];
    if (v == null || v.isEmpty) return fallback;
    return v;
  }

  Uint8List xmxor(Uint8List data, Uint8List key) {
    final List<int> encoded = List<int>.filled(data.length, 0);
    for (int i = 0; i < data.length; i++) {
      final int at = (i * 4) & 28;
      final int d0 = key[at] & 0xff;
      final int d1 = key[at + 1] & 0xff;
      final int v = data[i] & 0xff;
      int d2 = (((v << 4) | (v >> 4)) & 255) + d0;
      d2 = (~d2 & m32) ^ d1;
      d2 = (((d2 & 255) << 3) | ((d2 & 255) >> 5)) & 255;
      d2 = (d2 + d1) & 255;
      d2 = (d2 ^ d0) & 255;
      encoded[data.length - i - 1] = (~d2) & 255;
    }

    final int last = encoded.last ^ encoded[encoded.length - 2];
    final int first = encoded[0];
    encoded[0] = (first - last - 1) & 255;
    encoded[1] = ((encoded[0] ^ encoded.last ^ 254) + encoded[1]) & 255;
    encoded[2] = (encoded[2] +
            ((last - first) ^
                (((encoded[1] << 3) | (encoded[1] >> 5)) & 255) ^
                2)) &
        255;
    for (int i = 0; i < encoded.length - 4; i++) {
      final int temp = (((encoded[i + 2] << 3) | (encoded[i + 2] >> 5)) & 255) ^
          encoded[i + 1] ^
          (i + 3);
      encoded[i + 3] = (encoded[i + 3] - temp - 1) & 255;
    }
    encoded[encoded.length - 1] =
        encoded[encoded.length - 1] ^ encoded[encoded.length - 2];

    int sum = 0;
    for (int i = 0; i < encoded.length - 1; i++) {
      sum += encoded[i + 1];
    }
    encoded[0] = ((encoded[0] ^ encoded[1]) + sum) & 255;

    return Uint8List.fromList(encoded.map((int e) => e & 0xff).toList());
  }

  // ── X-Medusa（551 旧信封）────────────────────────────────

  String medusa(
    String query,
    Uint8List? body,
    int ts,
    int random, [
    Map<String, String>? values,
    int? innerNonce,
  ]) {
    final Uint8List bodyMd5 = body != null ? md5(body) : Uint8List(16);
    final Uint8List querySm3 = sm3(utf8.encode(query));
    final Uint8List queryBodyTs = hashF13(querySm3, bodyMd5, ts);

    final String devId = _pick(values, 'device_id', identity.installDeviceId);
    final String verName =
        _pick(values, 'version_name', kMobileV5VersionName);

    final Uint8List env = _proto(<_Field>[
      _f(1, 114, 'sint'),
      _f(2, 146331399, 'sint'),
      _f(3, 146331396, 'sint'),
      _f(5, 7, 'sint'),
      _f(6, 'v04.06.04.03-bugfix'),
      _f(7, 11309, 'sint'),
      _f(12, _deviceProto(values), 'message'),
      _f(
        13,
        _proto(<_Field>[
          _f(1, ts, 'sint'),
          _f(2, -2, 'sint'),
          _f(4, 200, 'sint'),
        ]),
        'message',
      ),
      _f(14, verName),
    ]);

    final Uint8List message = _proto(<_Field>[
      _f(1, hexBytes('f7e85ffad7d7dc3bd62ac87057cf6118'), 'bytes'),
      _f(2, 3, 'sint'),
      _f(3, innerNonce ?? _rand(), 'sint'),
      _f(4, '8662'),
      _f(5, devId),
      _f(6, '1588093228'),
      _f(7, verName),
      _f(8, 'v04.06.04-ml-android'),
      _f(9, 67503104, 'sint'),
      _f(10, hexBytes('4001000000000000'), 'bytes'),
      _f(12, ts, 'sint'),
      _f(13, queryBodyTs, 'bytes'),
      _f(14, querySm3.sublist(0, 6), 'bytes'),
      _f(
        15,
        _proto(<_Field>[
          _f(1, 111, 'sint'),
          _f(2, 10, 'sint'),
          _f(3, 694367, 'sint'),
          _f(5, 586952199, 'sint'),
        ]),
        'message',
      ),
      _f(16, 'AXYQOS6n2m60x1fVZHIrH3iol'),
      _f(17, ts, 'sint'),
      _f(19, sm3(concat(<List<int>>[utf8.encode(query), bodyMd5, utf8.encode('none')])), 'bytes'),
      _f(20, 'none'),
      _f(21, 312, 'sint'),
      _f(23, env, 'message'),
      _f(
        24,
        '{"cmr":16777216,"cmr2":16777216,"un_h":1879194040,"vpn":0,"kd":0,'
            '"fkd":3672518972,"pd":-1872573247,"dyn":"","do":0,"tk":true}',
      ),
    ]);

    final Uint8List signKey = hexBytes(
      '8ebdfa3806ecc5cee79423e6029ed82540bc2218bb7eaef71cb691f7aa8aa2f5',
    );
    final Uint8List hash = sm3(concat(<List<int>>[
      signKey,
      le32(random),
      signKey,
    ]));

    final int d1 = shr(random, 16) & 255;
    final Uint8List seed = le32(
      ~(((d1 << 11) | ushr(random, 24)) ^ (d1 >> 5) ^ d1),
    );

    final Uint8List mask = Uint8List(message.length + 8);
    for (int it = 0; it < mask.length; it++) {
      mask[it] = seed[(~it) & 3];
    }
    final Uint8List transformed = xorRepeat(
      reversed(concat(<List<int>>[
        hexBytes('4001000000000000'),
        xmxor(message, hash),
      ])),
      mask,
    );

    final int check = ((querySm3[0] & 63) << 14) |
        0x18000001 |
        ((queryBodyTs[0] & 63) << 8);

    final Uint8List packed = concat(<List<int>>[
      Uint8List.fromList(<int>[0x35]),
      le32(_rand()),
      le32(check),
      transformed,
      Uint8List.fromList(<int>[shr(random, 16) & 0xff, shr(random, 24) & 0xff]),
    ]);

    final Uint8List encrypted = AesV3(
      hexBytes('f1593376766ea98d34f31b057a9d5be4'),
      ts,
    ).encrypt(packed, hexBytes('1fe109a4125283f418de9e051a969e12'));

    final Uint8List prefix = Uint8List(20);
    final Uint8List prefixSrc =
        hexBytes('03000000f7e85ffad7d7dc3bd62ac87057cf6118');
    for (int i = 0; i < 5; i++) {
      prefix.setRange(
        i * 4,
        i * 4 + 4,
        le32(readI32le(prefixSrc, i * 4) ^ ts),
      );
    }

    return base64.encode(concat(<List<int>>[
      prefix,
      Uint8List.fromList(<int>[
        random & 0xff,
        shr(random, 8) & 0xff,
        0,
        1,
      ]),
      encrypted,
    ]));
  }

  // ── X-Helios（551 旧信封）────────────────────────────────

  String helios(int ts, {int? nonce}) {
    final int random = nonce ?? _rand();
    final Uint8List ascii = Uint8List.fromList(
      utf8.encode(hexStr(md5(concat(<List<int>>[
        le32(random),
        utf8.encode('8662'),
      ])))),
    );

    final List<int> words = <int>[
      for (int i = 0; i < 4; i++) readU64le(ascii, i * 8),
    ];

    final List<int> table = <int>[words[0]];
    int b0 = words[0];
    int b8 = words[1];
    words.removeAt(0);
    words.removeAt(0);

    for (int i = 0; i < 34; i++) {
      final int x8 = (rotr64(b8, 8) + b0) ^ i;
      words.add(x8);
      final int x8New = x8 ^ rotr64(b0, 61);
      table.add(x8New);
      b0 = x8New;
      b8 = words.removeAt(0);
    }

    final Uint8List text = Uint8List.fromList(utf8.encode('$ts-1588093228-8662'));
    final int padLen = (text.length ~/ 16 + 1) * 16;
    final Uint8List pad = Uint8List(padLen)..setRange(0, text.length, text);
    final int fill = 16 - text.length % 16;
    for (int i = text.length; i < padLen; i++) {
      pad[i] = fill & 0xff;
    }

    final BytesBuilder out = BytesBuilder();
    for (int at = 0; at < pad.length; at += 16) {
      int a = readU64le(pad, at);
      int b = readU64le(pad, at + 8);
      for (int i = 0; i < 34; i++) {
        b = table[i] ^ (a + rotr64(b, 8));
        a = b ^ rotr64(a, 61);
      }
      out.add(le64(a));
      out.add(le64(b));
    }

    return base64.encode(concat(<List<int>>[le32(random), out.toBytes()]));
  }

  // ── X-Argus / X-Ladon（551 与 single-registered 信封）────

  static Uint8List _playbackPad(Uint8List data) {
    final int n = 16 - (data.length % 16);
    final Uint8List out = Uint8List(data.length + n);
    out.setRange(0, data.length, data);
    for (int i = data.length; i < out.length; i++) {
      out[i] = n & 0xff;
    }
    return out;
  }

  static String _playbackParam(String query, String name) {
    for (final String part in query.split('&')) {
      final int at = part.indexOf('=');
      final String k = at < 0 ? part : part.substring(0, at);
      final String v = at < 0 ? '' : part.substring(at + 1);
      try {
        if (_urlDecode(k) == name) return _urlDecode(v);
      } catch (_) {}
    }
    return '';
  }

  static String _urlDecode(String s) =>
      Uri.decodeComponent(s.replaceAll('+', ' '));

  static List<int> _playbackSimonKeys(Uint8List? seed) {
    final Uint8List raw = seed ??
        hexBytes(
          'fc78e0a9657a0c748ce51559903ccf03510e51d3cff232d71343e88a321c5304',
        );
    const int sequence = 0x3dc94c3a046d678b;
    final List<int> keys = List<int>.filled(72, 0);
    for (int i = 0; i < 4; i++) {
      keys[i] = readU64le(raw, i * 8);
    }
    for (int i = 4; i < 72; i++) {
      final int x = rotr64(keys[i - 1], 3) ^ keys[i - 3];
      final int bit = rotr64(sequence, (i - 4) % 62) & 1;
      keys[i] = (~keys[i - 4]) ^ x ^ rotr64(x, 1) ^ (bit ^ 3);
    }
    return keys;
  }

  String playbackArgus(
    String query,
    Uint8List? body,
    int ts, {
    int? nonce,
    bool registered = false,
  }) {
    final int n = nonce ?? _rand();
    final Uint8List bodyHashInput =
        (body != null && body.isNotEmpty) ? md5(body) : Uint8List(16);
    final Uint8List queryHashInput =
        query.isNotEmpty ? Uint8List.fromList(utf8.encode(query)) : Uint8List(16);

    final Uint8List counters = _proto(<_Field>[
      _f(1, 1, 'uint'),
      _f(2, 1, 'uint'),
      _f(3, 1, 'uint'),
      _f(7, 0xc792eccc, 'uint'),
    ]);

    final Uint8List device = registered
        ? _proto(<_Field>[
            _f(1, '23049RAD8C'),
            _f(2, '14'),
            _f(3, 'update_64'),
            _f(4, 2147483648, 'uint'),
          ])
        : _proto(<_Field>[
            _f(1, 'NX551J'),
            _f(2, 8196, 'uint'),
            _f(4, 0x80e0d800, 'uint'),
          ]);

    final int nonceForField = registered ? (n & 0x7fffffff) : n;
    final Uint8List pBytes = _proto(<_Field>[
      _f(1, 1077940818, 'uint'),
      _f(2, 2, 'uint'),
      _f(3, nonceForField & m32, 'uint'),
      _f(4, _playbackParam(query, 'aid').isEmpty ? '1967' : _playbackParam(query, 'aid')),
      _f(5, Uint8List.fromList(utf8.encode(_playbackParam(query, 'device_id'))), 'raw_bytes'),
      _f(6, '1611921764'),
      _f(7, Uint8List.fromList(utf8.encode(_playbackParam(query, 'version_name'))), 'raw_bytes'),
      _f(8, registered ? 'v04.07.01-ml-android' : 'v04.04.05-ov-android'),
      _f(9, registered ? 135135744 : 134744640, 'uint'),
      _f(10, Uint8List(8), 'raw_bytes'),
      _f(11, 0, 'uint'),
      _f(12, (ts << 1) & m32, 'uint'),
      _f(13, sm3(bodyHashInput).sublist(0, 6), 'raw_bytes'),
      _f(14, sm3(queryHashInput).sublist(0, 6), 'raw_bytes'),
      _f(15, counters, 'raw_bytes'),
      _f(16, Uint8List.fromList(utf8.encode(registered ? '' : _playbackParam(query, 'iid'))), 'raw_bytes'),
      _f(20, 'none'),
      _f(21, 738, 'uint'),
      _f(23, device, 'raw_bytes'),
      _f(25, 2, 'uint'),
    ]);

    final Uint8List registeredKey = hexBytes(
      'ac1adaae95a7af94a5114ab3b3a97dd80050aa0a39314c40528caec95256c28c',
    );
    final Uint8List plain = _playbackPad(pBytes);
    final List<int> keys = _playbackSimonKeys(registered
        ? sm3(concat(<List<int>>[
            registeredKey,
            hexBytes('3ccc567b'),
            registeredKey,
          ]))
        : null);

    for (int at = 0; at < plain.length; at += 16) {
      int a = readU64le(plain, at);
      int b = readU64le(plain, at + 8);
      for (int i = 0; i < keys.length; i++) {
        final int r1 = rotl64(b, 1);
        final int r8 = rotl64(b, 8);
        final int next = a ^ (r1 & r8) ^ rotl64(b, 2) ^ keys[i];
        a = b;
        b = next;
      }
      writeU64le(plain, at, a);
      writeU64le(plain, at + 8, b);
    }

    if (registered) {
      final Uint8List registeredMask = hexBytes('d04ffdffd04ffdff');
      for (int i = 0; i < plain.length; i++) {
        plain[i] = (plain[i] ^ registeredMask[i % 8]) & 0xff;
      }
      final Uint8List revFrame =
          reversed(concat(<List<int>>[registeredMask, plain]));
      final Uint8List paddedFrame = _playbackPad(concat(<List<int>>[
        hexBytes('a6e783ee7001100918'),
        revFrame,
        hexBytes('567b'),
      ]));
      final Uint8List enc = stdAes.aesCbcEncrypt(
        md5(registeredKey.sublist(0, 16)),
        md5(registeredKey.sublist(16, 32)),
        paddedFrame,
      );
      return base64.encode(concat(<List<int>>[hexBytes('3ccc'), enc]));
    }

    final Uint8List mask = hexBytes('f2f7fcfff2f7fcff');
    final Uint8List frame = concat(<List<int>>[
      mask,
      plain,
      hexBytes('eafb2cfe8568519154'),
    ]);
    for (int i = 8; i < frame.length; i++) {
      frame[i] = (frame[i] ^ mask[i % 8]) & 0xff;
    }
    final Uint8List revFrame = reversed(frame);
    final Uint8List paddedFrame = _playbackPad(concat(<List<int>>[
      revFrame,
      Uint8List.fromList(<int>[0x61, 0x6f]),
    ]));
    final Uint8List enc = stdAes.aesCbcEncrypt(
      hexBytes('d31e3718288a1027baab59f146a09a9c'),
      hexBytes('ea180a0336ed352fcd24e4d50018ae54'),
      paddedFrame,
    );
    return base64.encode(concat(<List<int>>[
      Uint8List.fromList(<int>[0xf2, 0x81]),
      enc,
    ]));
  }

  String playbackLadon(int ts, {String aid = '8662', int? nonce}) {
    final int n = nonce ?? _rand();
    final Uint8List seed = le32(n);
    final Uint8List raw = Uint8List.fromList(
      utf8.encode(hexStr(md5(concat(<List<int>>[seed, utf8.encode(aid)])))),
    );

    int k = readU64le(raw, 0);
    final List<int> pending = <int>[
      readU64le(raw, 8),
      readU64le(raw, 16),
      readU64le(raw, 24),
    ];

    final List<int> keys = List<int>.filled(34, 0);
    for (int i = 0; i < 34; i++) {
      keys[i] = k;
      final int x = (rotr64(pending[0], 8) + k) ^ i;
      pending[0] = pending[1];
      pending[1] = pending[2];
      pending[2] = x;
      k = x ^ rotl64(k, 3);
    }

    final Uint8List plain = _playbackPad(
      Uint8List.fromList(utf8.encode('$ts-1611921764-$aid')),
    );
    for (int at = 0; at < plain.length; at += 16) {
      int a = readU64le(plain, at);
      int b = readU64le(plain, at + 8);
      for (int i = 0; i < keys.length; i++) {
        b = keys[i] ^ (a + rotr64(b, 8));
        a = b ^ rotl64(a, 3);
      }
      writeU64le(plain, at, a);
      writeU64le(plain, at + 8, b);
    }
    return base64.encode(concat(<List<int>>[seed, plain]));
  }

  // ── Mobile V5（v04.10.03）────────────────────────────────
  // 这条链路才是 PC / iOS 缺的那一块：video_detail 与 player/v1 只认 V5。

  /// V5 用来锁定 branch 12 的原始索引（`_iv & 15`），便于诊断与断言。
  int v5LockIndex(String query, Uint8List bodyMd5, int ts) =>
      _iv(sm3(utf8.encode(query)), bodyMd5, ts) & 15;

  int branch(String query, Uint8List? body, int ts) {
    final Uint8List q = sm3(utf8.encode(query));
    final Uint8List b = body != null ? md5(body) : Uint8List(16);
    return (_iv(q, b, ts) & 15) % 3;
  }

  Uint8List playbackV5F13(Uint8List q, Uint8List m, int ts) {
    const int seed = 0x9d4a97c2;
    final int count = add32(seed, ts);
    final int shift = (count + 2) & 7;
    final Uint8List pad = Uint8List.fromList(<int>[
      for (final int it in <int>[0xfa, 0x45, 0x61, 0xd7])
        ushr(it * 257, shift) & 0xff,
    ]);
    final Uint8List data = concat(<List<int>>[
      copyOf(q, 32),
      copyOf(m, 16),
      le32(ts),
      pad,
      hexBytes('00000000000001a0'),
    ]);

    final List<int> words = List<int>.filled(128, 0);
    for (int i = 0; i < 16; i++) {
      words[i] = readI32be(data, i * 4);
    }
    for (int i = 0; i < 112; i++) {
      final int x = words[i + 1];
      final int y = words[i + 14];
      words[i + 16] = add32(
        add32(add32(words[i], words[i + 9]),
            rol32(x, 14) ^ rol32(x, 25) ^ ushr(x, 3)),
        rol32(y, 13) ^ rol32(y, 15) ^ ushr(y, 10),
      );
    }

    final List<int> initial = <int>[
      for (final int it in <int>[
        0x7aba4fc8,
        0x67166507,
        0x6403fa00,
        0x340f512f,
        984304912,
        3005047866,
        2874125293,
        2152413264,
      ])
        ror32(it, count & 31),
    ];

    final List<int> d = List<int>.from(initial);
    for (int i = 0; i < 96; i++) {
      final int base = add32(seed, i);
      final int n1 = ((d[4] ^ d[0]) & d[1]) ^ d[4];
      final int n2 = rol32(d[1], 26) ^ rol32(d[1], 21) ^ rol32(d[1], 7);
      final int n4 = add32(
        add32(add32(add32(words[base & 127], n1), n2),
            ror32(hashTable[base & 63], (count + 1) & 31)),
        d[6],
      );
      final int n5 = rol32(d[3], 30) ^ rol32(d[3], 19) ^ rol32(d[3], 10);
      final int n6 = (d[3] & d[5]) | ((d[3] | d[5]) & d[2]);
      final int old = d[7];
      for (int j = 7; j >= 1; j--) {
        d[j] = d[j - 1];
      }
      d[7] = add32(add32(n5, n6), n4);
      d[0] = add32(old, n4);
    }

    final Uint8List ret = Uint8List(32);
    for (int i = 0; i < 8; i++) {
      ret.setRange(i * 4, i * 4 + 4, be32(add32(d[i], initial[i])));
    }
    final Uint8List out =
        Uint8List.fromList(<int>[for (int i = 0; i < 16; i++) ret[i] ^ ret[i + 16]]);

    int check = 0x20220420;
    for (int i = 0; i < 12; i++) {
      final int x = out[i] & 0xff;
      if (i & 1 == 0) {
        check = (ushr(check, 3) ^ check ^ x ^ _shl32(check, 7)) & m32;
      } else {
        check = (ushr(check, 5) ^ check ^ (~(x | _shl32(check, 11)) & m32)) & m32;
      }
    }
    return concat(<List<int>>[out, le32(((check | 4) ^ 0x1000000) | 0x20)]);
  }

  /// 真实设备 Medusa 明文（对齐 Kotlin `Signer.playbackV5DeviceProto` /
  /// 1736608552/hongguo-android-cast `PlaybackSignerV5` realDevice 布局）。
  ///
  /// 服务端 2026-12 起验的是这份带 `SHA-256("medusa-device\0" + did)` 派生
  /// 存储/内存/安装时间与计数器的设备块；只改 classic 明文的 f21/画像会被
  /// 静默回 HTTP 200 + 空包。
  Uint8List _playbackV5DeviceProto(
    Map<String, String> values,
    int ts,
    int nonce,
    Uint8List q,
    Uint8List f13,
  ) {
    final String did = values['device_id'] ?? '';
    final String appVersion = values['version_name'] ?? '7.4.5.32';
    final String channel = values['channel'] ?? 'update_64';
    final String osVersion = values['os_version'] ?? '16';
    final String deviceType = values['device_type'] ?? '25053RT47C';
    final String deviceBrand = values['device_brand'] ?? 'Redmi';
    final Uint8List h = Uint8List.fromList(
      crypto.sha256.convert(utf8.encode('medusa-device\u0000$did')).bytes,
    );
    int pick(int wordIndex, int bound) =>
        (readI32le(h, wordIndex * 4) & 0xffffffff) % bound;
    const List<double> storageChoices = <double>[
      106.83,
      108.57,
      229.36,
      233.91,
      487.62,
    ];
    const List<double> memoryChoices = <double>[5.37, 7.42, 11.18, 15.07];
    final double storageGb =
        storageChoices[pick(0, storageChoices.length)] + pick(1, 400) / 1000.0;
    final double storageFreeGb = storageGb * (0.25 + pick(5, 500) / 1000.0);
    final double memoryGb =
        memoryChoices[pick(2, memoryChoices.length)] + pick(3, 90) / 1000.0;
    final double memoryFreeGb = 0.35 + pick(6, 900) / 1000.0;
    final int anchorMs = max(kMedusaInstallAnchorMs, identity.processStarted);
    final int installMs =
        anchorMs - 24 * 60 * 60 * 1000 - pick(4, 20 * 86400) * 1000;
    final int nonceU = nonce & 0xffffffff;
    final int nowMillis = ts * 1000 + (nonceU % 1000);
    final int uptime = max(1, ts - identity.processStarted ~/ 1000);
    const int noPerm = -888888;

    final Uint8List deviceBlock = _proto(<_Field>[
      _f(1, 1, 'sint'),
      _f(3, '8662'),
      _f(4, did),
      _f(5, '!notset!'),
      _f(6, '!noperm!'),
      _f(7, noPerm, 'sint'),
      _f(8, noPerm, 'sint'),
      _f(9, 2, 'sint'),
      _f(10, noPerm, 'sint'),
      _f(11, '!notset!'),
      _f(12, 'Asia/Shanghai,8'),
      _f(13, 'zh_CN'),
      _f(14, 8, 'sint'),
      _f(16, storageGb, 'float'),
      _f(17, storageFreeGb, 'float'),
      _f(18, memoryGb, 'float'),
      _f(19, memoryFreeGb, 'float'),
      _f(20, storageGb * 2, 'float'),
      _f(21, storageFreeGb * 2, 'float'),
      _f(22, osVersion),
      _f(23, 60, 'sint'),
      _f(24, 10, 'sint'),
      _f(25, installMs, 'sint'),
      _f(26, identity.processStarted + 540, 'sint'),
      _f(27, installMs, 'sint'),
      _f(28, nowMillis, 'sint'),
      _f(29, 1, 'sint'),
      _f(30, deviceType),
      _f(31, deviceBrand),
      _f(32, '!notset!'),
      _f(33, '!notset!'),
      _f(34, '!notset!'),
      _f(35, deviceBrand),
      _f(36, '!notset!'),
      _f(38, 3, 'sint'),
      _f(40, identity.processStarted, 'sint'),
    ]);

    final Uint8List env = _proto(<_Field>[
      _f(1, uptime, 'sint'),
      _f(6, 'v04.10.03.04-bugfix'),
      _f(7, 4321, 'sint'),
      _f(8, channel),
      _f(12, deviceBlock, 'raw_bytes'),
      _f(13, Uint8List(0), 'raw_bytes'),
      _f(14, appVersion),
      _f(15, 1234, 'sint'),
      _f(18, ts + 766353820, 'sint'),
      _f(19, ts + 16, 'sint'),
      _f(20, ts - 1072050540, 'sint'),
    ]);

    final int count = nextMedusaCounter();
    final Uint8List counters = _proto(<_Field>[
      _f(1, count, 'sint'),
      _f(2, 5, 'sint'),
      _f(3, 694367, 'sint'),
      _f(5, 694367, 'sint'),
    ]);

    return _proto(<_Field>[
      _f(1, playbackV5Magic, 'raw_bytes'),
      _f(2, 5, 'sint'),
      _f(3, nonceU, 'sint'),
      _f(4, '8662'),
      _f(5, did),
      _f(6, kMobileV5License),
      _f(7, appVersion),
      _f(8, 'v04.10.03-ml-android'),
      _f(9, 0x040a0300, 'sint'),
      _f(10, Uint8List(8), 'raw_bytes'),
      _f(12, ts & m32, 'sint'),
      _f(13, f13, 'raw_bytes'),
      _f(14, q.sublist(0, 6), 'raw_bytes'),
      _f(15, counters, 'raw_bytes'),
      _f(17, ts & m32, 'sint'),
      _f(20, 'none'),
      _f(21, 369, 'sint'),
      _f(23, env, 'raw_bytes'),
      _f(24, kV5DeviceEnvJson),
    ]);
  }

  Uint8List _playbackV5Proto(
    Map<String, String> values,
    int ts,
    int nonce,
    Uint8List q,
    Uint8List f13,
  ) {
    final String devId = values['device_id'] ?? '';
    final String osVer = values['os_version'] ?? '12';
    final String devType = values['device_type'] ?? 'PGT-AN10';
    final String channel = values['channel'] ?? 'vivo_8662_64';
    final String verName = values['version_name'] ?? '7.4.5.32';

    final Uint8List device = _proto(<_Field>[
      _f(1, 1, 'sint'),
      _f(2, 2, 'sint'),
      _f(3, '8662'),
      _f(4, devId),
      _f(5, identity.processNonce),
      _f(6, '!noperm!'),
      _f(12, 'Asia/Shanghai,8'),
      _f(13, 'zh_CN'),
      _f(22, osVer),
      _f(25, identity.processStarted, 'sint'),
      _f(30, devType),
      _f(31, 'HONOR'),
      _f(32, devType),
      _f(34, 'HONOR'),
    ]);

    final Uint8List env = _proto(<_Field>[
      _f(6, 'v04.10.03.04-bugfix'),
      _f(8, channel),
      _f(12, device, 'raw_bytes'),
      _f(14, verName),
    ]);

    final Uint8List count = _proto(<_Field>[
      _f(1, 1, 'sint'),
      _f(2, 1, 'sint'),
      _f(3, 1, 'sint'),
      _f(5, 1, 'sint'),
    ]);

    return _proto(<_Field>[
      _f(1, playbackV5Magic, 'raw_bytes'),
      _f(2, 5, 'sint'),
      _f(3, nonce & m32, 'sint'),
      _f(4, '8662'),
      _f(5, devId),
      _f(6, '646637794'),
      _f(7, verName),
      _f(8, 'v04.10.03-ml-android'),
      _f(9, 0x040a0300, 'sint'),
      _f(10, Uint8List(8), 'raw_bytes'),
      _f(12, ts & m32, 'sint'),
      _f(13, f13, 'raw_bytes'),
      _f(14, q.sublist(0, 6), 'raw_bytes'),
      _f(15, count, 'raw_bytes'),
      _f(17, ts & m32, 'sint'),
      _f(20, 'none'),
      // proof marker：v04.10.03 期望线值 738（sint 369）。改成 377 会直接空包。
      _f(21, 369, 'sint'),
      _f(23, env, 'raw_bytes'),
      _f(
        24,
        '{"cmr":16777216,"cmr2":16777216,"un_h":11,"vpn":0,"kd":0,"dyn":"",'
            '"do":1,"tk":true}',
      ),
    ]);
  }

  Uint8List playbackV5AES(
    Uint8List data,
    int ts,
    Uint8List key,
    Uint8List iv,
  ) {
    if (data.length < 248) {
      throw ArgumentError('signature payload too short: ${data.length}');
    }
    final int branch = ts & 3;
    final Uint8List box =
        playbackV5SBox.sublist(branch * 256, (branch + 1) * 256);
    final List<int> con = <List<int>>[
      <int>[2, 0, 3, 1],
      <int>[1, 3, 2, 0],
      <int>[3, 2, 1, 0],
      <int>[2, 3, 1, 0],
    ][branch];
    final List<int> order = <List<int>>[
      <int>[0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11],
      <int>[0, 9, 14, 11, 4, 13, 2, 3, 8, 1, 6, 15, 12, 5, 10, 7],
      <int>[0, 9, 14, 3, 4, 13, 2, 15, 8, 1, 6, 11, 12, 5, 10, 7],
      <int>[0, 9, 14, 15, 4, 13, 2, 3, 8, 1, 6, 11, 12, 5, 10, 7],
    ][branch];
    final int initVal = <int>[
      0xbbb5de72,
      0xd4638d5b,
      0x92a5f73b,
      0x89f8a1c9,
    ][branch];

    final List<int> mk = List<int>.filled(48, 0);
    for (int j = 0; j < 16; j++) {
      mk[j] = (key[j] & 0xff) ^ (ushr(initVal, (j % 4) * 8) & 255);
    }
    int r = 8;
    for (int j = 4; j < 12; j++) {
      List<int> prev = <int>[mk[j * 4 - 4], mk[j * 4 - 3], mk[j * 4 - 2], mk[j * 4 - 1]];
      if (j % 4 == 0) {
        prev = <int>[
          (ushr(initVal, r & 24) & 255) ^ box[prev[1]],
          box[prev[2]],
          box[prev[3]],
          box[prev[0]],
        ];
      }
      r += 2;
      for (int k = 0; k < 4; k++) {
        mk[j * 4 + k] = prev[k] ^ mk[j * 4 + k - 16];
      }
    }

    Uint8List block(Uint8List src) {
      final List<int> b = List<int>.generate(16, (int i) => src[i] & 0xff);

      void add(int base) {
        for (int j = 0; j < 16; j++) {
          b[j] = (b[j] ^ mk[base + (j ~/ 4) * 4 + con[j % 4]]) & 0xff;
        }
      }

      add(0);
      for (int round = 1; round <= 2; round++) {
        List<int> prev = List<int>.from(b);
        for (int j = 0; j < 16; j++) {
          final int idx = order[j];
          b[j] = box[prev[con[idx ~/ 4] * 4 + (idx % 4)]];
        }
        if (round == 1) {
          prev = List<int>.from(b);
          for (int j = 0; j < 16; j++) {
            b[j] = prev[(j ~/ 4) * 4 + con[j % 4]];
          }
          int xt(int x) =>
              (x & 128) != 0 ? ((x << 1) ^ 0x1b) & 255 : (x << 1) & 255;
          for (int col = 0; col < 4; col++) {
            final int a = b[col];
            final int c = b[4 + col];
            final int d = b[8 + col];
            final int e = b[12 + col];
            final int t = a ^ c ^ d ^ e;
            b[col] = b[col] ^ t ^ xt(a ^ c);
            b[4 + col] = b[4 + col] ^ t ^ xt(c ^ d);
            b[8 + col] = b[8 + col] ^ t ^ xt(d ^ e);
            b[12 + col] = b[12 + col] ^ t ^ xt(e ^ a);
          }
        }
        add(round * 16);
      }
      for (int j = 0; j < 16; j++) {
        b[j] = (b[j] ^ mk[16 + j]) & 0xff;
      }
      return Uint8List.fromList(b);
    }

    const List<int> wire = <int>[6, 5, 3, 4, 2, 7, 1, 0];
    const List<int> compact = <int>[1, 7, 3, 6, 2, 0, 4, 5];
    final Uint8List plain = Uint8List(32);
    for (int j = 0; j < 31; j++) {
      int acc = 0;
      for (int k = 0; k < 8; k++) {
        acc = acc | ((((data[j * 8 + k] & 0xff) >> wire[k]) & 1) << compact[k]);
      }
      plain[j] = acc & 0xff;
    }
    plain[31] = 1;

    Uint8List previous = Uint8List.fromList(iv);
    final Uint8List encrypted = Uint8List(32);
    for (int j = 0; j < 32; j += 16) {
      for (int k = 0; k < 16; k++) {
        plain[j + k] = (plain[j + k] ^ previous[k]) & 0xff;
      }
      previous = block(plain.sublist(j, j + 16));
      encrypted.setRange(j, j + 16, previous);
    }

    final Uint8List out = Uint8List(data.length + 1);
    out[0] = encrypted[31];
    out.setRange(1, out.length, data);
    for (int j = 0; j < 31; j++) {
      final int encByte = encrypted[j] & 0xff;
      for (int k = 0; k < 8; k++) {
        final int at = 1 + j * 8 + k;
        final int cleared = (out[at] & 0xff) & (~(1 << wire[k]) & 0xff);
        final int bit = ((encByte >> compact[k]) & 1) << wire[k];
        out[at] = (cleared | bit) & 0xff;
      }
    }
    return out;
  }

  String playbackV5Medusa(
    Map<String, String> values,
    int ts,
    Uint8List q,
    Uint8List m, {
    int? n0,
    int? n1,
    int? n2,
    bool realDevice = false,
  }) {
    final int a0 = n0 ?? _rand();
    final int a1 = n1 ?? _rand();
    final int a2 = n2 ?? _rand();

    final Uint8List f13 = playbackV5F13(q, m, ts);
    final Uint8List message = realDevice
        ? _playbackV5DeviceProto(values, ts, a0, q, f13)
        : _playbackV5Proto(values, ts, a0, q, f13);

    final Uint8List key = sm3(concat(<List<int>>[
      playbackV5Key,
      le32(a1),
      playbackV5Key,
    ]));
    final int high = ushr(a1, 16) & 255;
    final Uint8List seed = le32(
      ~(((high << 11) | ushr(a1, 24)) ^ (high >> 5) ^ high),
    );

    final Uint8List p = reversed(concat(<List<int>>[
      Uint8List(8),
      xmxor(message, key),
    ]));
    for (int i = 0; i < p.length; i++) {
      p[i] = (p[i] ^ seed[(~i) & 3]) & 0xff;
    }

    final int check = 0x18000001 |
        ((q[0] & 63) << 14) |
        ((f13[0] & 63) << 8);

    final Uint8List n1Bytes = le32(a1);
    final Uint8List packed = concat(<List<int>>[
      Uint8List.fromList(<int>[0xca]),
      le32(a2),
      le32(check),
      p,
      n1Bytes.sublist(2, 4),
    ]);

    final Uint8List aesKey = md5(playbackV5Key.sublist(0, 16));
    final Uint8List aesIv = md5(playbackV5Key.sublist(16, 32));
    final Uint8List encrypted = playbackV5AES(packed, ts, aesKey, aesIv);

    final Uint8List tsBytes = le32(ts);
    final Uint8List header = concat(<List<int>>[le32(5), playbackV5Magic]);
    for (int i = 0; i < header.length; i++) {
      header[i] = (header[i] ^ tsBytes[i & 3]) & 0xff;
    }

    return base64.encode(concat(<List<int>>[
      header,
      Uint8List.fromList(<int>[n1Bytes[0], n1Bytes[1], 0, 1]),
      encrypted,
    ]));
  }

  String playbackV5Helios(int ts, {int? nonce}) {
    final int n = nonce ?? _rand();
    final Uint8List seed = le32(n);
    final Uint8List raw = Uint8List.fromList(utf8.encode(hexStr(md5(
      concat(<List<int>>[seed, utf8.encode('8662')]),
    ))));

    int k = readU64le(raw, 0);
    final List<int> pending = <int>[
      readU64le(raw, 8),
      readU64le(raw, 16),
      readU64le(raw, 24),
    ];

    final List<int> rounds = List<int>.filled(34, 0);
    for (int i = 0; i < 34; i++) {
      rounds[i] = k;
      final int x = (rotr64(pending[0], 8) + k) ^ i;
      pending[0] = pending[1];
      pending[1] = pending[2];
      pending[2] = x;
      k = x ^ rotl64(k, 3);
    }

    final Uint8List plain = _playbackPad(
      Uint8List.fromList(utf8.encode('$ts-$kMobileV5License-8662')),
    );
    for (int at = 0; at < plain.length; at += 16) {
      int a = readU64le(plain, at);
      int b = readU64le(plain, at + 8);
      for (int i = 0; i < rounds.length; i++) {
        b = rounds[i] ^ (a + rotr64(b, 8));
        a = b ^ rotl64(a, 3);
      }
      writeU64le(plain, at, a);
      writeU64le(plain, at + 8, b);
    }
    return base64.encode(concat(<List<int>>[seed, plain]));
  }

  /// video_detail / multi_video_model 的签名 query 字段序（14 个）。
  static const List<String> playbackV5QueryKeys = <String>[
    'aid',
    'app_name',
    'version_code',
    'version_name',
    'manifest_version_code',
    'channel',
    'device_platform',
    'device_type',
    'os_version',
    'update_version_code',
    'iid',
    'cdid',
    'device_id',
    '_rticket',
  ];

  /// video_tab 恢复通道的签名 query 字段序（23 个）。
  static const List<String> playbackV5VideoTabKeys = <String>[
    'aid',
    'app_name',
    'version_code',
    'version_name',
    'manifest_version_code',
    'channel',
    'device_platform',
    'device_type',
    'os_version',
    'update_version_code',
    'iid',
    'cdid',
    'device_id',
    'video_id',
    'video_id_type',
    'device_level',
    'need_all_video_definition',
    'need_mp4_align',
    'use_os_player',
    'video_platform',
    'source',
    'from_video_id',
    '_rticket',
  ];

  SignedRequest signPlaybackV5(
    String base,
    Map<String, String> values,
    Uint8List body,
  ) =>
      signPlaybackV5Keys(base, values, body, playbackV5QueryKeys);

  SignedRequest signPlaybackV5VideoTab(
    String base,
    Map<String, String> values,
  ) =>
      signPlaybackV5Keys(base, values, Uint8List(0), playbackV5VideoTabKeys);

  SignedRequest signPlaybackV5Keys(
    String base,
    Map<String, String> values,
    Uint8List body,
    List<String> orderedKeys, {
    bool realDevice = false,
  }) {
    final int stamp = _clock();
    final int ts = stamp ~/ 1000;
    final Uint8List bodyMd5 = md5(body);

    String query = '';
    Uint8List querySm3 = Uint8List(32);
    for (int offset = 0; offset < 1024; offset++) {
      final String ticket = '${stamp + offset}';
      query = orderedKeys.map((String k) {
        final String v = k == '_rticket' ? ticket : (values[k] ?? '');
        return '$k=${_urlEncode(v)}';
      }).join('&');
      final Uint8List qHash = sm3(utf8.encode(query));
      if ((_iv(qHash, bodyMd5, ts) & 15) == (kMobileV5Branch & 15)) {
        querySm3 = qHash;
        break;
      }
    }

    final Map<String, String> headers = <String, String>{
      'X-Khronos': '$ts',
      'X-Helios': playbackV5Helios(ts),
      'X-Medusa':
          playbackV5Medusa(values, ts, querySm3, bodyMd5, realDevice: realDevice),
      'X-SS-STUB': hexUpper(bodyMd5),
    };
    return SignedRequest('$base?$query', headers, body);
  }

  // ── 旧信封入口 ───────────────────────────────────────────

  Map<String, String> signHongguo(String query, Uint8List? body, int nowMs) {
    final int ts = nowMs ~/ 1000;
    final Uint8List queryHash = md5(utf8.encode(query));
    final Uint8List payload = Uint8List(20);
    payload.setRange(0, 4, queryHash.sublist(0, 4));

    String bodyStub = '';
    if (body != null && body.isNotEmpty) {
      final Uint8List bodyHash = md5(body);
      payload.setRange(4, 8, bodyHash.sublist(0, 4));
      bodyStub = hexUpper(bodyHash);
    }

    payload[12] = 0;
    payload[13] = 6;
    payload[14] = 11;
    payload[15] = 28;
    payload.setRange(16, 20, be32(ts));

    const List<int> key = <int>[
      0x44, 0xb9, 0xb9, 0xd9, 0xa4, 0xae, 0xf9, 0xfc, 0xa4, 0x93, //
      0xaa, 0x75, 0x7c, 0xa3, 0xc2, 0xc4, 0xa4, 0x96, 0x93, 0x8f, //
    ];
    for (int i = 0; i < 20; i++) {
      payload[i] = (payload[i] ^ key[i]) & 0xff;
    }
    for (int i = 0; i < 20; i++) {
      final int cur = payload[i] & 0xff;
      final int rot = ((cur << 4) | (cur >> 4)) & 0xff;
      final int mixed = rot ^ (payload[(i + 1) % 20] & 0xff);
      final int rev = rev32(mixed) >> 24;
      payload[i] = (rev ^ 0xff ^ 20) & 0xff;
    }

    final String gorgonHex = hexStr(concat(<List<int>>[
      hexBytes('8404401c0000'),
      payload,
    ]));

    final Map<String, String> headers = <String, String>{
      'X-Khronos': '$ts',
      'X-Gorgon': gorgonHex,
      'X-SS-Req-Ticket': '$nowMs',
    };
    if (bodyStub.isNotEmpty) headers['X-SS-STUB'] = bodyStub;
    return headers;
  }

  SignedRequest signStandard(
    String base,
    Map<String, String> values, [
    Uint8List? body,
  ]) {
    final int now = _clock();
    final String query = _encodeAll(<String, String>{
      ...values,
      '_rticket': '$now',
    });
    final Map<String, String> headers = <String, String>{
      'User-Agent': body != null ? kVideoUa : kAppUa,
      'Accept': 'application/json',
      'Content-Type': 'application/json; charset=utf-8',
      'X-XS-From-Web': '0',
      'Sdk-Version': '2',
      ...signHongguo(query, body, now),
    };
    return SignedRequest('$base?$query', headers, body);
  }

  /// 已注册设备调用 `/novel/player/video_model/v1/`：3ccc 帧头 + Argus + Ladon。
  SignedRequest signSingleRegistered(
    String base,
    Map<String, String> values, [
    Uint8List? body,
  ]) {
    final int stamp = _clock();
    final int ts = stamp ~/ 1000;
    final List<String> keys = <String>[...values.keys, '_rticket']..sort();
    final Map<String, String> merged = <String, String>{
      ...values,
      '_rticket': '$stamp',
    };
    final String query = keys
        .map((String k) => '${_urlEncode(k)}=${_urlEncode(merged[k] ?? '')}')
        .join('&');

    final Map<String, String> baseSig = signHongguo(query, body, stamp);
    final Map<String, String> headers = <String, String>{
      'User-Agent': kMobileV5Ua,
      'Accept': 'application/json',
      'Content-Type': 'application/json; charset=utf-8',
      'X-XS-From-Web': '0',
      'Sdk-Version': '2',
      'X-Argus': playbackArgus(query, body, ts, registered: true),
      'X-Ladon': playbackLadon(ts, aid: values['aid'] ?? '8662'),
      'X-Gorgon': baseSig['X-Gorgon'] ?? '',
      'X-Khronos': '$ts',
      'X-SS-Req-Ticket': '$stamp',
    };
    final String? stub = baseSig['X-SS-STUB'];
    if (stub != null) headers['X-SS-STUB'] = stub;
    return SignedRequest('$base?$query', headers, body);
  }

  SignedRequest signPlayback(
    String base,
    Map<String, String> values, [
    Uint8List? body,
  ]) {
    final int now = _clock();
    final int ts = now ~/ 1000;
    int ticket = now;
    String query = '';
    for (int offset = 0; offset < 256; offset++) {
      ticket = now + offset;
      final List<String> keys =
          <String>[...values.keys, 'ts', '_rticket']..sort();
      final Map<String, String> merged = <String, String>{
        ...values,
        'ts': '$ts',
        '_rticket': '$ticket',
      };
      query = keys
          .map((String k) => '${_urlEncode(k)}=${_urlEncode(merged[k] ?? '')}')
          .join('&');
      if (branch(query, body, ts) == 2) break;
    }

    final int random = _randSmall(65536);
    final String aid = (values['aid']?.isNotEmpty ?? false) ? values['aid']! : '8662';
    final Map<String, String> headers = <String, String>{
      'User-Agent': body != null ? kVideoUa : kAppUa,
      'Accept': 'application/json; charset=utf-8,application/x-protobuf',
      'X-SS-Req-Ticket': '$ticket',
      'X-Tt-Request-Tag': 't=0;n=0',
      'Sdk-Version': '2',
      'Passport-Sdk-Version': '50561',
      'X-Xs-From-Web': '0',
      'X-Khronos': '$ts',
      'X-Argus': playbackArgus(query, body, ts),
      'X-Ladon': playbackLadon(ts, aid: aid),
      'X-Gorgon': gorgon(query, body, ts, random),
      'X-Helios': helios(ts),
      'X-Tt-Dt': '',
      'X-Tt-Store-Region': 'cn',
      'X-Tt-Store-Region-Src': 'did',
    };
    if (body != null) {
      headers['Content-Type'] = 'application/json; charset=UTF-8';
      headers['X-Vc-Bdturing-Sdk-Version'] = '3.7.2.cn';
      headers['X-SS-STUB'] = hexUpper(md5(body));
    }
    return SignedRequest('$base?$query', headers, body);
  }

  /// 通用签名（branch == 0），全签名头。
  SignedRequest sign(
    String base,
    Map<String, String> values, [
    Uint8List? body,
  ]) {
    final int now = _clock();
    final int ts = now ~/ 1000;
    int ticket = now;
    String query = '';
    bool found = false;

    for (int offset = 0; offset < 128; offset++) {
      ticket = now + offset;
      query = _encodeAll(<String, String>{
        ...values,
        'ts': '$ts',
        '_rticket': '$ticket',
      });
      if (branch(query, body, ts) == 0) {
        found = true;
        break;
      }
    }
    if (!found) {
      for (int retry = 0; retry < 256; retry++) {
        ticket = now + 128 + (_random.nextDouble() * 20000).toInt();
        query = _encodeAll(<String, String>{
          ...values,
          'ts': '$ts',
          '_rticket': '$ticket',
        });
        if (branch(query, body, ts) == 0) break;
      }
    }

    final int random = _randSmall(65536);
    final String aid = (values['aid']?.isNotEmpty ?? false) ? values['aid']! : '8662';
    final Map<String, String> headers = <String, String>{
      'User-Agent': body != null ? kVideoUa : kAppUa,
      'Accept': 'application/json; charset=utf-8,application/x-protobuf',
      'x-ss-req-ticket': '$ticket',
      'x-tt-request-tag': 't=0;n=0',
      'sdk-version': '2',
      'passport-sdk-version': '50561',
      'x-xs-from-web': '0',
      'x-khronos': '$ts',
      'x-ladon': playbackLadon(ts, aid: aid),
      'x-argus': playbackArgus(query, body, ts),
      'x-gorgon': gorgon(query, body, ts, random),
      'x-helios': helios(ts),
      'x-medusa': medusa(query, body, ts, _rand(), values),
      'x-tt-dt': '',
    };
    if (body != null) {
      headers['Content-Type'] = 'application/json; charset=UTF-8';
      headers['x-vc-bdturing-sdk-version'] = '3.7.2.cn';
      headers['x-ss-stub'] = hexUpper(md5(body));
    }
    return SignedRequest('$base?$query', headers, body);
  }

  // ── URL 编码（对齐 Java URLEncoder + 三次 replace）────────

  static String _urlEncode(String value) {
    final Uint8List bytes = Uint8List.fromList(utf8.encode(value));
    final StringBuffer sb = StringBuffer();
    for (final int b in bytes) {
      final bool safe = (b >= 0x30 && b <= 0x39) ||
          (b >= 0x41 && b <= 0x5a) ||
          (b >= 0x61 && b <= 0x7a) ||
          b == 0x2e ||
          b == 0x2d ||
          b == 0x5f ||
          b == 0x7e;
      if (safe) {
        sb.writeCharCode(b);
      } else {
        sb.write('%${b.toRadixString(16).padLeft(2, '0').toUpperCase()}');
      }
    }
    return sb.toString();
  }

  static String _encodeAll(Map<String, String> values) => values.entries
      .map((MapEntry<String, String> e) =>
          '${_urlEncode(e.key)}=${_urlEncode(e.value)}')
      .join('&');
}
