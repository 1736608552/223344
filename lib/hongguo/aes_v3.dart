// 协议私有的 AES 变体（对齐 Kotlin `AesV3.kt`）。
//
// 注意：这**不是**标准 AES。它是按 `timestamp & 3` 选分支的混淆变换，
// 只有 S 盒、MixColumns 的 xtime 与标准 AES 同源，密钥扩展和轮结构都改过。
// 因此不能用 aes.dart 里的标准实现替代。
import 'dart:typed_data';

import 'bytes.dart';
import 'vendor_constants.dart';

const List<List<int>> _con = <List<int>>[
  <int>[1, 0, 2, 3],
  <int>[2, 0, 3, 1],
  <int>[0, 1, 3, 2],
  <int>[1, 0, 2, 3],
];

const List<List<int>> _order = <List<int>>[
  <int>[0, 9, 14, 11, 4, 13, 2, 7, 8, 1, 6, 15, 12, 5, 10, 3],
  <int>[0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11],
  <int>[0, 9, 14, 7, 4, 13, 2, 11, 8, 1, 6, 3, 12, 5, 10, 15],
  <int>[0, 9, 14, 11, 4, 13, 2, 7, 8, 1, 6, 15, 12, 5, 10, 3],
];

const List<int> _initial = <int>[
  0xca025ddc,
  0x823dc546,
  0xc9420583,
  0xc298225f,
];

class AesV3 {
  AesV3(Uint8List key, int timestamp) : _word = timestamp & 3 {
    _box = sbox.sublist(_word * 256, (_word + 1) * 256);
    _conSel = _con[_word];
    _orderSel = _order[_word];

    final int init = _initial[_word];
    final Uint8List seed = concat(<List<int>>[
      le32(init),
      le32(init),
      le32(init),
      le32(init),
    ]);
    // Kotlin: xor(seed, key) + ByteArray(32) → 48 个字节
    final Uint8List mixed = xorRepeat(seed, key);
    final Uint8List expandedBytes = concat(<List<int>>[
      mixed,
      Uint8List(32),
    ]);
    final List<int> expanded =
        List<int>.generate(48, (int i) => expandedBytes[i] & 0xff);

    int rounds = 8;
    for (int i = 4; i < 12; i++) {
      final int at = 4 * (i - 1);
      int a = expanded[at];
      int b = expanded[at + 1];
      int c = expanded[at + 2];
      int d = expanded[at + 3];
      if (i & 3 == 0) {
        final int t = ((shr(init, rounds & 24)) ^ _box[b]) & 255;
        b = _box[c];
        c = _box[d];
        d = _box[a];
        a = t;
      }
      rounds += 2;
      expanded[at + 4] = a ^ expanded[at - 12];
      expanded[at + 5] = b ^ expanded[at - 11];
      expanded[at + 6] = c ^ expanded[at - 10];
      expanded[at + 7] = d ^ expanded[at - 9];
    }
    _keys = List<List<int>>.generate(
      12,
      (int i) => expanded.sublist(i * 4, i * 4 + 4),
    );
  }

  final int _word;
  late final Uint8List _box;
  late final List<int> _conSel;
  late final List<int> _orderSel;
  late final List<List<int>> _keys;

  Uint8List _block(Uint8List value) {
    final List<List<int>> rows = List<List<int>>.generate(
      4,
      (int i) => List<int>.generate(4, (int j) => value[i * 4 + j] & 0xff),
    );

    void addCon(int offset) {
      for (int i = 0; i < 4; i++) {
        for (int j = 0; j < 4; j++) {
          rows[i][j] = rows[i][j] ^ _keys[offset + i][_conSel[j]];
        }
      }
    }

    addCon(0);

    for (int round = 1; round <= 2; round++) {
      for (int i = 0; i < 4; i++) {
        for (int j = 0; j < 4; j++) {
          rows[i][j] = _box[rows[i][j]];
        }
      }

      final List<List<int>> before =
          List<List<int>>.generate(4, (int i) => List<int>.from(rows[i]));
      for (int i = 0; i < 4; i++) {
        rows[i] = List<int>.from(before[_conSel[i]]);
      }

      final List<int> flat = <int>[
        ...rows[0],
        ...rows[1],
        ...rows[2],
        ...rows[3],
      ];
      for (int i = 0; i < 16; i++) {
        rows[i ~/ 4][i % 4] = flat[_orderSel[i]];
      }

      if (round == 1) {
        for (int i = 0; i < 4; i++) {
          final List<int> old = List<int>.from(rows[i]);
          rows[i] = List<int>.generate(4, (int it) => old[_conSel[it]]);
        }
        int xt(int x) =>
            ((x << 1) ^ ((x & 128) != 0 ? 0x1b : 0)) & 255;
        for (int i = 0; i < 4; i++) {
          final int t = rows[0][i] ^ rows[1][i] ^ rows[2][i] ^ rows[3][i];
          final int u = rows[0][i];
          rows[0][i] = rows[0][i] ^ t ^ xt(rows[0][i] ^ rows[1][i]);
          rows[1][i] = rows[1][i] ^ t ^ xt(rows[1][i] ^ rows[2][i]);
          rows[2][i] = rows[2][i] ^ t ^ xt(rows[2][i] ^ rows[3][i]);
          rows[3][i] = rows[3][i] ^ t ^ xt(rows[3][i] ^ u);
        }
      }
      addCon(round * 4);
    }

    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 4; j++) {
        rows[i][j] = rows[i][j] ^ _keys[4 + i][j];
      }
    }

    final Uint8List out = Uint8List(16);
    for (int i = 0; i < 4; i++) {
      for (int j = 0; j < 4; j++) {
        out[i * 4 + j] = rows[i][j] & 0xff;
      }
    }
    return out;
  }

  /// 加密：输出长度为 `source.length + 1`。
  Uint8List encrypt(Uint8List source, Uint8List iv) {
    if (source.length < 248) {
      throw ArgumentError('source must be >= 248 bytes, got ${source.length}');
    }

    final Uint8List plaintext = Uint8List(32);
    for (int i = 0; i < 31; i++) {
      final int at = i * 8;
      plaintext[i] = (((source[at] & 0xff) >> 4) & 2) |
          ((source[at + 1] & 0xff) & 64) |
          (((source[at + 2] & 0xff) >> 2) & 1) |
          (((source[at + 3] & 0xff) << 3) & 128) |
          (((source[at + 4] & 0xff) >> 1) & 4) |
          (((source[at + 5] & 0xff) << 3) & 16) |
          (((source[at + 6] & 0xff) << 5) & 32) |
          (((source[at + 7] & 0xff) >> 4) & 8);
    }
    plaintext[31] = 1;

    final Uint8List first =
        _block(xorRepeat(plaintext.sublist(0, 16), iv));
    final Uint8List second = _block(xorRepeat(plaintext.sublist(16, 32), first));
    final Uint8List key = concat(<List<int>>[first, second]);

    final Uint8List out = Uint8List.fromList(source);
    for (int i = 0; i < 31; i++) {
      final int at = i * 8;
      final int k = key[i] & 0xff;
      out[at] = ((out[at] & 0xdf) | ((k << 4) & 32)) & 0xff;
      out[at + 1] = ((out[at + 1] & 0xbf) | (k & 64)) & 0xff;
      out[at + 2] = ((out[at + 2] & 0xfb) | ((k << 2) & 4)) & 0xff;
      out[at + 3] = ((out[at + 3] & 0xef) | ((k >> 3) & 16)) & 0xff;
      out[at + 4] = ((out[at + 4] & 0xf7) | ((k + k) & 8)) & 0xff;
      out[at + 5] = ((out[at + 5] & 0xfd) | ((k >> 3) & 2)) & 0xff;
      out[at + 6] = ((out[at + 6] & 0xfe) | ((k >> 5) & 1)) & 0xff;
      out[at + 7] = ((out[at + 7] & 0x7f) | ((k << 4) & 128)) & 0xff;
    }

    final Uint8List result = Uint8List(out.length + 1);
    result[0] = key[31];
    result.setRange(1, result.length, out);
    return result;
  }
}
