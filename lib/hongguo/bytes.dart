// 字节与位运算工具 —— 对齐 Kotlin 侧 Bytes.kt 语义。
//
// 关键约束：Kotlin 的 Int 是 32 位回绕，Dart 的 int 是 64 位。凡是从 Kotlin
// Int 翻译过来的运算，必须显式 `& 0xffffffff` 掩码，否则进位会溢出到高位，
// 导致签名与服务端重算结果不一致（表现为 HTTP 200 + 空 body，无任何报错）。
import 'dart:typed_data';

const int m32 = 0xffffffff;

/// 视作无符号 32 位（结果落在 [0, 2^32)）。
int u32(int v) => v & m32;

/// 视作有符号 32 位（结果落在 [-2^31, 2^31)）。
int s32(int v) {
  final int x = v & m32;
  return x >= 0x80000000 ? x - 0x100000000 : x;
}

/// 32 位回绕加法，对应 Kotlin 的 `+` on Int。
int add32(int a, int b) => (a + b) & m32;

/// Kotlin `ushr`：逻辑右移。
int ushr(int v, int n) => (v & m32) >> n;

/// Kotlin `shr`：算术右移（负数高位补 1）。
int shr(int v, int n) => s32(v) >> n;

/// Kotlin `Integer.rotateLeft`。n 自动取模 32。
int rol32(int v, int n) {
  final int k = n & 31;
  final int x = v & m32;
  if (k == 0) return x;
  return ((x << k) | (x >> (32 - k))) & m32;
}

/// Kotlin `Integer.rotateRight`。n 自动取模 32。
int ror32(int v, int n) {
  final int k = n & 31;
  final int x = v & m32;
  if (k == 0) return x;
  return ((x >> k) | (x << (32 - k))) & m32;
}

/// Kotlin `Integer.reverse`：按位翻转 32 位。
int rev32(int v) {
  int x = v & m32;
  x = ((x & 0x55555555) << 1) | ((x >> 1) & 0x55555555);
  x = ((x & 0x33333333) << 2) | ((x >> 2) & 0x33333333);
  x = ((x & 0x0f0f0f0f) << 4) | ((x >> 4) & 0x0f0f0f0f);
  x = ((x & 0x00ff00ff) << 8) | ((x >> 8) & 0x00ff00ff);
  x = ((x << 16) | (x >> 16)) & m32;
  return x;
}

// ── 64 位无符号语义（Dart int 本身就是 64 位回绕，用 >>> 保证逻辑移位）──

int rotl64(int x, int n) {
  final int k = n & 63;
  if (k == 0) return x;
  return (x << k) | (x >>> (64 - k));
}

int rotr64(int x, int n) {
  final int k = n & 63;
  if (k == 0) return x;
  return (x >>> k) | (x << (64 - k));
}

// ── 十六进制 ──────────────────────────────────────────────

Uint8List hexBytes(String value) {
  if (value.length % 2 != 0) {
    throw ArgumentError('hex string must have even length: ${value.length}');
  }
  final Uint8List out = Uint8List(value.length ~/ 2);
  for (int i = 0; i < out.length; i++) {
    out[i] = int.parse(value.substring(i * 2, i * 2 + 2), radix: 16);
  }
  return out;
}

String hexStr(List<int> bytes) {
  final StringBuffer sb = StringBuffer();
  for (final int b in bytes) {
    sb.write((b & 0xff).toRadixString(16).padLeft(2, '0'));
  }
  return sb.toString();
}

String hexUpper(List<int> bytes) => hexStr(bytes).toUpperCase();

// ── 整数与字节序 ──────────────────────────────────────────

Uint8List le32(int n) => Uint8List.fromList(<int>[
      n & 0xff,
      (n >> 8) & 0xff,
      (n >> 16) & 0xff,
      (n >> 24) & 0xff,
    ]);

Uint8List be32(int n) => Uint8List.fromList(<int>[
      (n >> 24) & 0xff,
      (n >> 16) & 0xff,
      (n >> 8) & 0xff,
      n & 0xff,
    ]);

Uint8List le64(int n) {
  final Uint8List out = Uint8List(8);
  for (int i = 0; i < 8; i++) {
    out[i] = (n >>> (i * 8)) & 0xff;
  }
  return out;
}

/// Kotlin `ByteArray.i32(at)`（默认大端，有符号）。
int readI32be(List<int> b, int at) {
  final int v = ((b[at] & 0xff) << 24) |
      ((b[at + 1] & 0xff) << 16) |
      ((b[at + 2] & 0xff) << 8) |
      (b[at + 3] & 0xff);
  return s32(v);
}

int readI32le(List<int> b, int at) {
  final int v = ((b[at + 3] & 0xff) << 24) |
      ((b[at + 2] & 0xff) << 16) |
      ((b[at + 1] & 0xff) << 8) |
      (b[at] & 0xff);
  return s32(v);
}

int readU32be(List<int> b, int at) => u32(readI32be(b, at));

int readU64le(List<int> b, int at) {
  int v = 0;
  for (int i = 7; i >= 0; i--) {
    v = (v << 8) | (b[at + i] & 0xff);
  }
  return v;
}

void writeU64le(Uint8List b, int at, int v) {
  for (int i = 0; i < 8; i++) {
    b[at + i] = (v >>> (i * 8)) & 0xff;
  }
}

// ── 拼接 / 异或 ───────────────────────────────────────────

Uint8List concat(List<List<int>> parts) {
  int total = 0;
  for (final List<int> p in parts) {
    total += p.length;
  }
  final Uint8List out = Uint8List(total);
  int at = 0;
  for (final List<int> p in parts) {
    out.setRange(at, at + p.length, p);
    at += p.length;
  }
  return out;
}

/// Kotlin `xor(a, b)`：以 b 为循环密钥异或。
Uint8List xorRepeat(List<int> a, List<int> b) {
  final Uint8List out = Uint8List(a.length);
  for (int i = 0; i < a.length; i++) {
    out[i] = (a[i] & 0xff) ^ (b[i % b.length] & 0xff);
  }
  return out;
}

Uint8List reversed(List<int> a) {
  final Uint8List out = Uint8List(a.length);
  for (int i = 0; i < a.length; i++) {
    out[i] = a[a.length - 1 - i];
  }
  return out;
}

/// Kotlin `ByteArray.copyOf(n)`：截断或补零。
Uint8List copyOf(List<int> a, int n) {
  final Uint8List out = Uint8List(n);
  final int take = a.length < n ? a.length : n;
  out.setRange(0, take, a);
  return out;
}
