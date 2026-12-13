// SM3 密码杂凑算法（GB/T 32905-2016）纯 Dart 实现。
//
// 仓库原本依赖 BouncyCastle 的 SM3Digest，Dart 生态没有等价物（crypto 包只有
// MD5/SHA 家族），所以这里自带一份，避免引入 pointycastle 这种重依赖。
//
// 自检向量：
//   SM3("abc")            = 66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0
//   SM3("abcd" * 16)      = debe9ff92275b8a138604889c18e5a4d6fdb70e5387e5765293dcba39c0c5732
import 'dart:typed_data';

import 'bytes.dart';

const List<int> _iv = <int>[
  0x7380166f,
  0x4914b2b9,
  0x172442d7,
  0xda8a0600,
  0xa96f30bc,
  0x163138aa,
  0xe38dee4d,
  0xb0fb0e4e,
];

int _t(int j) => j <= 15 ? 0x79cc4519 : 0x7a879d8a;

int _ff(int j, int x, int y, int z) =>
    j <= 15 ? (x ^ y ^ z) : ((x & y) | (x & z) | (y & z));

int _gg(int j, int x, int y, int z) =>
    j <= 15 ? (x ^ y ^ z) : ((x & y) | ((~x & m32) & z));

int _p0(int x) => (x ^ rol32(x, 9) ^ rol32(x, 17)) & m32;

int _p1(int x) => (x ^ rol32(x, 15) ^ rol32(x, 23)) & m32;

Uint8List sm3(List<int> input) {
  final int bitLen = input.length * 8;

  // padding: 0x80 + 0x00* + 8 字节大端比特长度
  final int padLen = ((input.length + 9 + 63) ~/ 64) * 64;
  final Uint8List msg = Uint8List(padLen);
  msg.setRange(0, input.length, input);
  msg[input.length] = 0x80;
  for (int i = 0; i < 8; i++) {
    msg[padLen - 1 - i] = (bitLen >>> (i * 8)) & 0xff;
  }

  final List<int> v = List<int>.from(_iv);
  final List<int> w = List<int>.filled(68, 0);
  final List<int> w1 = List<int>.filled(64, 0);

  for (int off = 0; off < padLen; off += 64) {
    for (int j = 0; j < 16; j++) {
      w[j] = readI32be(msg, off + j * 4);
    }
    for (int j = 16; j < 68; j++) {
      w[j] = (_p1((w[j - 16] ^ w[j - 9] ^ rol32(w[j - 3], 15)) & m32) ^
              rol32(w[j - 13], 7) ^
              w[j - 6]) &
          m32;
    }
    for (int j = 0; j < 64; j++) {
      w1[j] = (w[j] ^ w[j + 4]) & m32;
    }

    int a = v[0], b = v[1], c = v[2], d = v[3];
    int e = v[4], f = v[5], g = v[6], h = v[7];

    for (int j = 0; j < 64; j++) {
      final int a12 = rol32(a, 12);
      final int ss1 = rol32(add32(add32(a12, e), rol32(_t(j), j)), 7);
      final int ss2 = ss1 ^ a12;
      final int tt1 = add32(add32(add32(_ff(j, a, b, c), d), ss2), w1[j]);
      final int tt2 = add32(add32(add32(_gg(j, e, f, g), h), ss1), w[j]);
      d = c;
      c = rol32(b, 9);
      b = a;
      a = tt1;
      h = g;
      g = rol32(f, 19);
      f = e;
      e = _p0(tt2);
    }

    v[0] = (v[0] ^ a) & m32;
    v[1] = (v[1] ^ b) & m32;
    v[2] = (v[2] ^ c) & m32;
    v[3] = (v[3] ^ d) & m32;
    v[4] = (v[4] ^ e) & m32;
    v[5] = (v[5] ^ f) & m32;
    v[6] = (v[6] ^ g) & m32;
    v[7] = (v[7] ^ h) & m32;
  }

  final Uint8List out = Uint8List(32);
  for (int i = 0; i < 8; i++) {
    out.setRange(i * 4, i * 4 + 4, be32(v[i]));
  }
  return out;
}
