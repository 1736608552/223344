// MD5（RFC 1321）纯 Dart 实现。
//
// 仓库原本用 `package:crypto`，这里自带一份是为了让移植代码零外部依赖 ——
// 签名模块不允许因为依赖版本差异产生任何字节偏差。
//
// 自检：MD5("abc") = 900150983cd24fb0d6963f7d28e17f72
import 'dart:typed_data';

import 'bytes.dart';

const List<int> _s = <int>[
  7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, //
  5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, //
  4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, //
  6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, //
];

const List<int> _k = <int>[
  0xd76aa478, 0xe8c7b756, 0x242070db, 0xc1bdceee, 0xf57c0faf, 0x4787c62a,
  0xa8304613, 0xfd469501, 0x698098d8, 0x8b44f7af, 0xffff5bb1, 0x895cd7be,
  0x6b901122, 0xfd987193, 0xa679438e, 0x49b40821, 0xf61e2562, 0xc040b340,
  0x265e5a51, 0xe9b6c7aa, 0xd62f105d, 0x02441453, 0xd8a1e681, 0xe7d3fbc8,
  0x21e1cde6, 0xc33707d6, 0xf4d50d87, 0x455a14ed, 0xa9e3e905, 0xfcefa3f8,
  0x676f02d9, 0x8d2a4c8a, 0xfffa3942, 0x8771f681, 0x6d9d6122, 0xfde5380c,
  0xa4beea44, 0x4bdecfa9, 0xf6bb4b60, 0xbebfbc70, 0x289b7ec6, 0xeaa127fa,
  0xd4ef3085, 0x04881d05, 0xd9d4d039, 0xe6db99e5, 0x1fa27cf8, 0xc4ac5665,
  0xf4292244, 0x432aff97, 0xab9423a7, 0xfc93a039, 0x655b59c3, 0x8f0ccc92,
  0xffeff47d, 0x85845dd1, 0x6fa87e4f, 0xfe2ce6e0, 0xa3014314, 0x4e0811a1,
  0xf7537e82, 0xbd3af235, 0x2ad7d2bb, 0xeb86d391,
];

Uint8List md5(List<int> input) {
  final int bitLen = input.length * 8;
  final int padLen = ((input.length + 9 + 63) ~/ 64) * 64;
  final Uint8List msg = Uint8List(padLen);
  msg.setRange(0, input.length, input);
  msg[input.length] = 0x80;
  // 注意：MD5 的长度字段是**小端**（SM3 是大端，两者写法不同，别抄错）。
  for (int i = 0; i < 8; i++) {
    msg[padLen - 8 + i] = (bitLen >>> (i * 8)) & 0xff;
  }

  int a0 = 0x67452301;
  int b0 = 0xefcdab89;
  int c0 = 0x98badcfe;
  int d0 = 0x10325476;

  for (int off = 0; off < padLen; off += 64) {
    final List<int> m = List<int>.filled(16, 0);
    for (int i = 0; i < 16; i++) {
      final int at = off + i * 4;
      m[i] = (msg[at] & 0xff) |
          ((msg[at + 1] & 0xff) << 8) |
          ((msg[at + 2] & 0xff) << 16) |
          ((msg[at + 3] & 0xff) << 24);
    }

    int a = a0, b = b0, c = c0, d = d0;

    for (int i = 0; i < 64; i++) {
      int f;
      int g;
      if (i < 16) {
        f = (b & c) | ((~b & m32) & d);
        g = i;
      } else if (i < 32) {
        f = (d & b) | ((~d & m32) & c);
        g = (5 * i + 1) % 16;
      } else if (i < 48) {
        f = b ^ c ^ d;
        g = (3 * i + 5) % 16;
      } else {
        f = c ^ (b | (~d & m32));
        g = (7 * i) % 16;
      }
      f = (f + a + _k[i] + m[g]) & m32;
      a = d;
      d = c;
      c = b;
      b = (b + rol32(f, _s[i])) & m32;
    }

    a0 = (a0 + a) & m32;
    b0 = (b0 + b) & m32;
    c0 = (c0 + c) & m32;
    d0 = (d0 + d) & m32;
  }

  final Uint8List out = Uint8List(16);
  final List<int> finals = <int>[a0, b0, c0, d0];
  for (int i = 0; i < 4; i++) {
    out.setRange(i * 4, i * 4 + 4, le32(finals[i]));
  }
  return out;
}
