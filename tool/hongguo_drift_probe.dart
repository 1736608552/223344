// 红果发版漂移探针（纯 dart:io，不依赖 flutter，可独立跑 / 可在 CI 跑）
//
// 目的：回答「红果更新了，我们为什么不知道」这个问题 —— 让它变成一条可断言的检查，
// 而不是等用户报「看不了」。
//
// 它做三件事：
//   1. 拉官方落地页，解析出当前 APK 直链（文件名内含 versionCode）
//   2. HEAD 直链，拿到体积与 Last-Modified（不下载 160MB）
//   3. 与客户端内所有版本锚点逐一比对，输出「是否漂移 + 漂移几代 + 锚点是否自相矛盾」
//
// 运行：dart run tool/hongguo_drift_probe.dart
// 退出码：0 = 一致；1 = 有断言失败；2 = 检测到漂移（CI 里可当告警，不当失败）

import 'dart:convert';
import 'dart:io';

const _landing = 'https://applink.novelquickapp.com/dppHr';

// 与 apkpure/apkmirror 相比，这个落地页是官方 CDN，实测可达且文件名带 versionCode。
const _ua =
    'Mozilla/5.0 (Linux; Android 14; 23049RAD8C) AppleWebKit/537.36 '
    '(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36';

var _pass = 0;
var _fail = 0;

void check(String name, bool ok, [String detail = '']) {
  if (ok) {
    _pass++;
    stdout.writeln('  PASS  $name${detail.isEmpty ? '' : '   [$detail]'}');
  } else {
    _fail++;
    stdout.writeln('  FAIL  $name${detail.isEmpty ? '' : '   [$detail]'}');
  }
}

Future<(int, String, Map<String, String>)> httpGet(
  String url, {
  String method = 'GET',
  int maxBytes = 1 << 20,
}) async {
  final client = HttpClient()..connectionTimeout = const Duration(seconds: 20);
  try {
    final req = await client.openUrl(method, Uri.parse(url));
    req.headers.set(HttpHeaders.userAgentHeader, _ua);
    req.followRedirects = true;
    final res = await req.close().timeout(const Duration(seconds: 25));
    final headers = <String, String>{};
    res.headers.forEach((k, v) => headers[k.toLowerCase()] = v.join(','));
    final bytes = <int>[];
    if (method != 'HEAD') {
      await for (final chunk in res) {
        bytes.addAll(chunk);
        if (bytes.length >= maxBytes) break;
      }
    }
    return (res.statusCode, utf8.decode(bytes, allowMalformed: true), headers);
  } finally {
    client.close(force: true);
  }
}

/// 从 apk 直链里抠 versionCode。
///   实测文件名形如：novelread_52135907a_v12267_74732_7b78_1795780525.apk
///   其中 v12267 = 渠道/包序号，74732 = **versionCode**（7.4.7.32 → 74 7 32）。
///   判据：5 位、≥ 70000、≤ 79999 且能被解释成 major/minor/patch（末两位 = patch）。
int? versionCodeFromUrl(String url) {
  final name = Uri.parse(url).pathSegments.last;
  final cands = RegExp(r'(\d{5})(?!\d)')
      .allMatches(name)
      .map((m) => int.parse(m[1]!))
      .where((v) => v >= 70000 && v <= 79999)
      .toList();
  if (cands.isEmpty) return null;
  // 多个候选时取与「主版本 7」自洽且最大的那个
  cands.sort((a, b) => b.compareTo(a));
  return cands.first;
}

/// 74532 → "7.4.5.32"
String prettyVersion(int code) {
  final s = code.toString();
  if (s.length != 5) return '$code';
  return '${s[0]}.${s[1]}.${s.substring(2, 3)}.${s.substring(3)}';
}

/// 扫客户端源码，收集所有版本锚点。这是「红果升级后只有部分通道挂」的根因所在：
/// 同一份代码里存在多个互不相同的版本串，任何一个没跟上，对应通道就静默空包。
List<(String, int)> collectAnchors() {
  final roots = [
    'lib/services/duanju_core_bridge.dart',
    'android/app/src/main/kotlin/com/example/lunatv/hongguo/VendorConstants.kt',
    'android/app/src/main/kotlin/com/example/lunatv/hongguo/DeviceRegister.kt',
    'android/app/src/main/kotlin/com/example/lunatv/hongguo/HongguoStreamResolver.kt',
    'android/app/src/main/kotlin/com/example/lunatv/hongguo/Signer.kt',
    'tv/app/src/main/java/org/moontechlab/selenetv/hongguo/VendorConstants.kt',
    'tv/app/src/main/java/org/moontechlab/selenetv/hongguo/DeviceRegister.kt',
    'tv/app/src/main/java/org/moontechlab/selenetv/hongguo/PlaybackDeviceSession.kt',
  ];
  final hits = <(String, int)>[];
  final reCode = RegExp(r'(?:com\.phoenix\.read/|\bversion_code"?\s*(?:to|put\()?\s*"?)(\d{5})');
  final reDotted = RegExp(r'com\.phoenix\.read/(\d\.\d\.\d\.\d{2})');
  for (final rel in roots) {
    final f = File(rel);
    if (!f.existsSync()) continue;
    final lines = f.readAsLinesSync();
    for (var i = 0; i < lines.length; i++) {
      for (final m in reCode.allMatches(lines[i])) {
        final v = int.parse(m[1]!);
        if (v >= 70000 && v <= 79999) {
          hits.add(('$rel:${i + 1}', v));
        }
      }
      for (final m in reDotted.allMatches(lines[i])) {
        final p = m[1]!.split('.').map(int.parse).toList();
        hits.add(('$rel:${i + 1}', p[0] * 10000 + p[1] * 1000 + p[2] * 100 + p[3]));
      }
    }
  }
  return hits;
}

/// 从 so 二进制里找烧死的锚点（Go 编译产物，源码不在仓库，只能读字节）。
///   实测：libduanju_core.so 内烧死 com.phoenix.read/73532 与 v04.07.01-ml-android，
///   比 Kotlin 的 v04.10.03-ml-android 旧三代 —— 这是「改不动」的实证。
List<String> scanSoAnchors() {
  final out = <String>[];
  for (final abi in ['arm64-v8a', 'armeabi-v7a', 'x86_64']) {
    final f = File('android/app/src/main/jniLibs/$abi/libduanju_core.so');
    if (!f.existsSync()) continue;
    final bytes = f.readAsBytesSync();
    final text = latin1.decode(bytes, allowInvalid: true);
    final uas = RegExp(r'com\.phoenix\.read/\d+').allMatches(text).map((m) => m[0]!).toSet();
    final eng = RegExp(r'v\d\d\.\d\d\.\d\d(?:\.\d\d)?-[a-z]+-android')
        .allMatches(text)
        .map((m) => m[0]!)
        .toSet();
    out.add('$abi: ${uas.join("/")} | ${eng.join("/")}');
    break; // 三个 ABI 同源，看一个就够
  }
  return out;
}

Future<void> main() async {
  stdout.writeln('=== 红果发版漂移探针 ===\n');

  // ---------- 1. 落地页 ----------
  stdout.writeln('[1] 官方落地页');
  int code = 0;
  String apkUrl = '';
  int apkSize = 0;
  String lastMod = '';
  try {
    final (status, body, _) = await httpGet(_landing);
    check('落地页可达 (200)', status == 200, 'http=$status');
    // 原始字符串里反斜杠不转义，引号会直接终止字面量 —— 用 \x22/\x27 代替。
    final links = RegExp(r'https?://[^\x22\x27<>\s]+\.apk')
        .allMatches(body)
        .map((m) => m[0]!)
        .toSet();
    check('解析出 apk 直链', links.isNotEmpty, '${links.length} 个');
    if (links.isEmpty) {
      stdout.writeln('\n无法继续，退出。');
      exit(1);
    }
    apkUrl = links.first;
    final v = versionCodeFromUrl(apkUrl);
    check('从直链文件名解析 versionCode', v != null, 'code=$v');
    if (v == null) exit(1);
    code = v;
    stdout.writeln('      直链: $apkUrl');
  } on Object catch (e) {
    check('落地页可达 (200)', false, '$e');
    exit(1);
  }

  // ---------- 2. 直链 HEAD（不下载 160MB） ----------
  stdout.writeln('\n[2] 包体元信息（HEAD）');
  try {
    final (status, _, h) = await httpGet(apkUrl, method: 'HEAD');
    apkSize = int.tryParse(h['content-length'] ?? '') ?? 0;
    lastMod = h['last-modified'] ?? '';
    check('直链可达 (200)', status == 200, 'http=$status');
    check('体积可信 (>100MB)', apkSize > 100 * 1024 * 1024,
        '${(apkSize / 1048576).toStringAsFixed(1)} MB');
    check('有 Last-Modified', lastMod.isNotEmpty, lastMod);
  } on Object catch (e) {
    check('直链可达 (200)', false, '$e');
  }

  // ---------- 3. 客户端锚点 ----------
  stdout.writeln('\n[3] 客户端版本锚点');
  final anchors = collectAnchors();
  check('扫到版本锚点', anchors.isNotEmpty, '${anchors.length} 处');
  final codes = anchors.map((e) => e.$2).toSet()..removeWhere((v) => v < 70000);
  final distinct = codes.toList()..sort();
  stdout.writeln('      分布: ${distinct.map((c) => '${prettyVersion(c)}($c)').join(' / ')}');

  // 锚点自相矛盾 = 「有的通道能播、有的不能」的直接来源
  check('客户端内部版本锚点唯一', distinct.length <= 1,
      distinct.length <= 1 ? '${distinct.length} 个值' : '${distinct.length} 个值 -> 部分通道会静默空包');

  // ---------- 4. 漂移判定 ----------
  stdout.writeln('\n[4] 漂移判定');
  final mine = distinct.isEmpty ? 0 : distinct.reduce((a, b) => a > b ? a : b);
  final drift = code - mine;
  stdout.writeln('      官方: ${prettyVersion(code)} ($code)');
  stdout.writeln('      我们: ${prettyVersion(mine)} ($mine)');
  if (drift == 0) {
    stdout.writeln('      判定: OK —— 与官方同版');
  } else if (drift > 0) {
    // 74532 → 74732 就是 7.4.5.32 → 7.4.7.32，即 +2 个次版本；纯数字差 200 会误导。
    final a = prettyVersion(mine).split('.');
    final b = prettyVersion(code).split('.');
    final minorDelta = int.parse(b[2]) - int.parse(a[2]);
    final patchDelta = int.parse(b[3]) - int.parse(a[3]);
    final human = minorDelta != 0
        ? '$minorDelta 个次版本'
        : '$patchDelta 个修订版';
    stdout.writeln('      判定: DRIFT —— 落后 $human'
        '（${prettyVersion(mine)} → ${prettyVersion(code)}）');
  } else {
    stdout.writeln('      判定: AHEAD —— 我们比落地页还新（落地页可能缓存旧包）');
  }
  check('版本号可比较', mine > 0 && code > 0, 'official=$code ours=$mine');

  // ---------- 5. so 内烧死的锚点 ----------
  stdout.writeln('\n[5] libduanju_core.so 内烧死的锚点（Go 二进制，源码不在仓库）');
  final soAnchors = scanSoAnchors();
  if (soAnchors.isEmpty) {
    stdout.writeln('      (未找到 so，跳过)');
  } else {
    for (final s in soAnchors) {
      stdout.writeln('      $s');
    }
    final m = RegExp(r'com\.phoenix\.read/(\d+)').firstMatch(soAnchors.first);
    final soCode = m == null ? 0 : int.parse(m[1]!);
    check('so 内 UA 版本与 Kotlin 锚点一致', soCode == mine,
        'so=$soCode client=$mine${soCode == mine ? '' : ' -> 同一次运行里两条链版本不同，一方会被网关判版本错位'}');
  }

  // ---------- 汇总 ----------
  stdout.writeln('\n=== $_pass 通过, $_fail 失败 ===');
  if (_fail > 0) exit(1);
  if (drift > 0) exit(2); // 漂移不算失败，但要让 CI/定时任务能区分
  exit(0);
}
