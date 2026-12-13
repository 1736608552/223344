// AES-128 加密 + CBC（无填充），纯 Dart 实现。
//
// 只用于 playbackArgus 的 registered 分支（Kotlin 侧是
// `Cipher.getInstance("AES/CBC/NoPadding")`，密钥由 MD5 派生，长度恒为 16 字节）。
// 注意：`AesV3` / `playbackV5AES` 都不是标准 AES，是协议私有变换，各自单独实现。
//
// 自检（FIPS-197 C.1）：
//   key        = 000102030405060708090a0b0c0d0e0f
//   plaintext  = 00112233445566778899aabbccddeeff
//   ciphertext = 69c4e0d86a7b0430d8cdb78070b4c55a
import 'dart:typed_data';


final Uint8List _sbox = _buildSbox();

Uint8List _buildSbox() {
  final Uint8List s = Uint8List(256);
  // 用 GF(2^8) 求逆 + 仿射变换生成，避免手抄 256 个常量。
  int rotl8(int x, int n) => ((x << n) | (x >> (8 - n))) & 0xff;
  for (int i = 0; i < 256; i++) {
    final int inv = i == 0 ? 0 : _gfPow(i, 254);
    s[i] = inv ^ rotl8(inv, 1) ^ rotl8(inv, 2) ^ rotl8(inv, 3) ^ rotl8(inv, 4) ^ 0x63;
  }
  return s;
}

int _gfMul(int a, int b) {
  int p = 0;
  int x = a & 0xff;
  int y = b & 0xff;
  for (int i = 0; i < 8; i++) {
    if ((y & 1) != 0) p ^= x;
    final int hi = x & 0x80;
    x = (x << 1) & 0xff;
    if (hi != 0) x ^= 0x1b;
    y >>= 1;
  }
  return p & 0xff;
}

int _gfPow(int a, int e) {
  int r = 1;
  int base = a;
  int exp = e;
  while (exp > 0) {
    if ((exp & 1) != 0) r = _gfMul(r, base);
    base = _gfMul(base, base);
    exp >>= 1;
  }
  return r;
}

Uint8List _expandKey128(Uint8List key) {
  final Uint8List w = Uint8List(176);
  w.setRange(0, 16, key);
  int rcon = 1;
  for (int i = 16; i < 176; i += 4) {
    int t0 = w[i - 4], t1 = w[i - 3], t2 = w[i - 2], t3 = w[i - 1];
    if (i % 16 == 0) {
      // RotWord + SubWord + Rcon
      final int tmp = t0;
      t0 = _sbox[t1] ^ rcon;
      t1 = _sbox[t2];
      t2 = _sbox[t3];
      t3 = _sbox[tmp];
      rcon = _gfMul(rcon, 2);
    }
    w[i] = w[i - 16] ^ t0;
    w[i + 1] = w[i - 15] ^ t1;
    w[i + 2] = w[i - 14] ^ t2;
    w[i + 3] = w[i - 13] ^ t3;
  }
  return w;
}

void _encryptBlock(Uint8List w, Uint8List block) {
  final List<int> s = List<int>.generate(16, (int i) => block[i] ^ w[i]);

  int xt(int x) => ((x << 1) ^ ((x & 0x80) != 0 ? 0x1b : 0)) & 0xff;

  for (int round = 1; round <= 10; round++) {
    // SubBytes
    for (int i = 0; i < 16; i++) {
      s[i] = _sbox[s[i]];
    }
    // ShiftRows（列主序：state[r + 4c]）
    final List<int> t = List<int>.from(s);
    for (int r = 1; r < 4; r++) {
      for (int c = 0; c < 4; c++) {
        s[r + 4 * c] = t[r + 4 * ((c + r) % 4)];
      }
    }
    // MixColumns（最后一轮不做）
    if (round != 10) {
      for (int c = 0; c < 4; c++) {
        final int a0 = s[4 * c];
        final int a1 = s[4 * c + 1];
        final int a2 = s[4 * c + 2];
        final int a3 = s[4 * c + 3];
        s[4 * c] = xt(a0) ^ (xt(a1) ^ a1) ^ a2 ^ a3;
        s[4 * c + 1] = a0 ^ xt(a1) ^ (xt(a2) ^ a2) ^ a3;
        s[4 * c + 2] = a0 ^ a1 ^ xt(a2) ^ (xt(a3) ^ a3);
        s[4 * c + 3] = (xt(a0) ^ a0) ^ a1 ^ a2 ^ xt(a3);
      }
    }
    // AddRoundKey
    for (int i = 0; i < 16; i++) {
      s[i] = s[i] ^ w[round * 16 + i];
    }
  }
  for (int i = 0; i < 16; i++) {
    block[i] = s[i] & 0xff;
  }
}

/// AES-128 CBC 加密，无填充（数据长度必须是 16 的倍数）。
Uint8List aesCbcEncrypt(Uint8List key, Uint8List iv, Uint8List data) {
  if (key.length != 16) {
    throw ArgumentError('AES-128 requires 16-byte key, got ${key.length}');
  }
  if (iv.length != 16) {
    throw ArgumentError('CBC requires 16-byte iv, got ${iv.length}');
  }
  if (data.length % 16 != 0) {
    throw ArgumentError('data length must be a multiple of 16, got ${data.length}');
  }
  final Uint8List w = _expandKey128(key);
  final Uint8List out = Uint8List(data.length);
  Uint8List prev = Uint8List.fromList(iv);
  for (int off = 0; off < data.length; off += 16) {
    final Uint8List block = Uint8List(16);
    for (int i = 0; i < 16; i++) {
      block[i] = data[off + i] ^ prev[i];
    }
    _encryptBlock(w, block);
    out.setRange(off, off + 16, block);
    prev = block;
  }
  return out;
}
