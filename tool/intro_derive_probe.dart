// tool/intro_derive_probe.dart
//
// 弹幕推断片头片尾的回归探针（纯 Dart，零网络）。
//
//   /tmp/dart-sdk/bin/dart tool/intro_derive_probe.dart
//
// 验的是「用弹幕语料代替平台接口」这条路径能不能稳定出数：
//   1. 正常剧集：90s「正片开始」+ 1480s「片尾」→ 两个切点都要抓到
//   2. 中段刷屏噪声（600s 一堆「来了」）不能把片头切点带偏
//   3. 无关键词时靠密度台阶兜底，但置信度必须低于自动跳阈值
//   4. 弹幕样本不足（<200 条）→ 直接放弃，不能猜
//   5. 片尾出现在片长 55% 之前 → 判误判，丢弃
//   6. 片长未知 → 只出片头，不猜片尾
//   7. 整季 3 集（88/90/92s）→ 中位 90s，置信度 ≥0.9
//   8. 整季离散（60/90/200s）→ 整季结论必须为空（不自动跳）
//   9. 单集样本 → 收但置信度 0.45（只提示不自动跳）
//  10. toSegments 的段边界（片头 0→切点、片尾 切点→片长）

import '../lib/danmaku/intro_derive.dart';
import '../lib/danmaku/models/danmaku_comment.dart';
import '../lib/models/skip_segment.dart';

int _passed = 0;
int _failed = 0;

void _check(String name, bool ok, [String extra = '']) {
  if (ok) {
    _passed++;
    print('  PASS  $name${extra.isEmpty ? '' : '  ($extra)'}');
  } else {
    _failed++;
    print('  FAIL  $name${extra.isEmpty ? '' : '  ($extra)'}');
  }
}

DanmakuComment _c(int ms, String content) =>
    DanmakuComment(timeMs: ms, mode: 1, color: 16777215, content: content);

/// 生成一集：均匀铺满的底噪 + 指定时刻的刷屏。
List<DanmakuComment> _episode({
  required int durationMs,
  Map<int, String> bursts = const {},
  Map<int, int> burstCount = const {},
  int noise = 1200,
  int noiseFromMs = 60000,
}) {
  final out = <DanmakuComment>[];
  final span = durationMs - noiseFromMs;
  for (var i = 0; i < noise; i++) {
    final t = noiseFromMs + (span * i ~/ noise);
    out.add(_c(t, '这段好看'));
  }
  bursts.forEach((ms, text) {
    final n = burstCount[ms] ?? 30;
    for (var i = 0; i < n; i++) {
      out.add(_c(ms, text));
    }
  });
  return out;
}

void main() {
  print('=== 弹幕推断片头片尾 · 回归探针 ===');

  const dur = 1560000; // 26 分钟

  // 1. 正常剧集
  final normal = _episode(
    durationMs: dur,
    bursts: {90000: '正片开始', 1480000: '片尾'},
  );
  final d1 = DanmakuIntroDeriver.derive(normal, durationMs: dur);
  _check(
    '正常剧集·片头切点 90s±4s',
    d1.introEndMs != null && (d1.introEndMs! - 90000).abs() <= 4000,
    '${d1.introEndMs}ms',
  );
  _check(
    '正常剧集·片尾切点 1480s±4s',
    d1.outroStartMs != null && (d1.outroStartMs! - 1480000).abs() <= 4000,
    '${d1.outroStartMs}ms',
  );
  _check('正常剧集·置信度 0.85', d1.confidence >= 0.8, '${d1.confidence}');

  // 2. 中段刷屏噪声
  final noisy = _episode(
    durationMs: dur,
    bursts: {90000: '正片开始', 600000: '来了', 1480000: '片尾'},
    burstCount: {90000: 25, 600000: 60, 1480000: 20},
  );
  final d2 = DanmakuIntroDeriver.derive(noisy, durationMs: dur);
  _check(
    '中段刷屏「来了」×60 不带偏片头',
    d2.introEndMs != null && (d2.introEndMs! - 90000).abs() <= 6000,
    '${d2.introEndMs}ms',
  );

  // 3. 无关键词 → 密度台阶兜底
  final densityOnly = _episode(
    durationMs: dur,
    noise: 1800,
    noiseFromMs: 120000,
  );
  final d3 = DanmakuIntroDeriver.derive(densityOnly, durationMs: dur);
  _check(
    '无关键词·密度台阶抓到 ~120s',
    d3.introEndMs != null && (d3.introEndMs! - 120000).abs() <= 10000,
    '${d3.introEndMs}ms',
  );
  _check('无关键词·置信度 <0.5（不自动跳）', d3.confidence < 0.5, '${d3.confidence}');

  // 4. 样本不足
  final few = List.generate(50, (i) => _c(i * 2000, '正片开始'));
  final d4 = DanmakuIntroDeriver.derive(few, durationMs: dur);
  _check('样本不足 50 条 → 空结果', d4.isEmpty, d4.reason);

  // 5. 片尾在 55% 之前 → 误判丢弃
  final earlyOutro = _episode(
    durationMs: dur,
    bursts: {90000: '正片开始', 600000: '片尾'},
  );
  final d5 = DanmakuIntroDeriver.derive(earlyOutro, durationMs: dur);
  _check('片尾出现在 600s（片长 38%）→ 丢弃', d5.outroStartMs == null,
      '${d5.outroStartMs}ms');

  // 6. 片长未知
  final d6 = DanmakuIntroDeriver.derive(normal, durationMs: 0);
  _check('片长未知 → 只出片头', d6.introEndMs != null && d6.outroStartMs == null,
      d6.reason);

  // 7. 整季稳定
  final seasonOk = DanmakuIntroDeriver.aggregateSeason([
    const DerivedIntro(introEndMs: 88000),
    const DerivedIntro(introEndMs: 90000, outroStartMs: 1480000),
    const DerivedIntro(introEndMs: 92000),
  ]);
  _check('整季三集 88/90/92s → 中位 90s',
      seasonOk.introEndMs != null && (seasonOk.introEndMs! - 90000).abs() <= 1000,
      '${seasonOk.introEndMs}ms');
  _check('整季稳定·置信度 ≥0.9', seasonOk.confidence >= 0.9,
      '${seasonOk.confidence} support=${seasonOk.supportEpisodes}');

  // 8. 整季离散 → 拒收
  final seasonBad = DanmakuIntroDeriver.aggregateSeason([
    const DerivedIntro(introEndMs: 60000),
    const DerivedIntro(introEndMs: 90000),
    const DerivedIntro(introEndMs: 200000),
  ]);
  _check('整季离散 60/90/200s → 片头为空', seasonBad.introEndMs == null,
      seasonBad.reason);
  _check('整季离散·置信度 0', seasonBad.confidence == 0, '${seasonBad.confidence}');

  // 9. 单集样本
  final single = DanmakuIntroDeriver.aggregateSeason([
    const DerivedIntro(introEndMs: 89000),
  ]);
  _check('单集样本·收但置信度 0.45',
      single.introEndMs == 89000 && single.confidence < 0.5,
      '${single.confidence}');

  // 10. toSegments 边界
  final segs = d1.toSegments(dur);
  final introSeg = segs.where((s) => s.type == SkipSegmentType.intro).toList();
  final outroSeg = segs.where((s) => s.type == SkipSegmentType.outro).toList();
  _check('片头段 0 → 切点',
      introSeg.length == 1 && introSeg.first.startMs == 0 && introSeg.first.endMs > 0,
      '${introSeg.map((e) => '${e.startMs}-${e.endMs}').join()}');
  _check('片尾段 切点 → 片长',
      outroSeg.length == 1 &&
          outroSeg.first.startMs >= 1400000 &&
          outroSeg.first.endMs == dur,
      '${outroSeg.map((e) => '${e.startMs}-${e.endMs}').join()}');

  print('');
  print('结果: $_passed passed, $_failed failed');
  if (_failed > 0) {
    throw StateError('探针失败 $_failed 项');
  }
}
