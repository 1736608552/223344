// lib/danmaku/intro_derive.dart
// 从弹幕语料推断片头结束 / 片尾开始（纯函数，无 IO，可单测）。
//
// 为什么走这条路
// ---------------------------------------------------------------------------
// 爱优腾的「片头片尾秒数」没有公开字段，它藏在带签名的播放初始化接口里
// （爱奇艺 /vps?tvid=&bid=、腾讯 vd.l.qq.com/proxyhttp 需 cKey、优酷 ups 需 client_id）。
// 但这三家的**弹幕接口本仓库已经全部打通**（iqiyi cmts.iqiyi.com / tencent
// bullet.video.qq.com / youku acs.youku.com mtop），ID 映射与签名都不用再逆向。
//
// 弹幕在「片头结束」「片尾开始」这两个时刻有极强的语言标记：
//   片头结束 → 「正片开始」「开始了」「进入正片」
//   片尾开始 → 「片尾」「下集预告」「完结撒花」
// 而且同一部剧整季会在几乎相同的秒数重复出现 → 跨集一致性极高。
// 于是：用弹幕语料做统计推断，覆盖率 == 弹幕覆盖率，零新增接口。

import '../models/skip_segment.dart';
import 'models/danmaku_comment.dart';

/// 单集推断结果。introEndMs = 「正片开始」，即片头结束点。
class DerivedIntro {
  final int? introEndMs;
  final int? outroStartMs;
  final double confidence;
  final String reason;

  const DerivedIntro({
    this.introEndMs,
    this.outroStartMs,
    this.confidence = 0.0,
    this.reason = '',
  });

  bool get isEmpty => introEndMs == null && outroStartMs == null;

  /// 转成本仓库通用的 SkipSegment 列表。
  /// 片头段固定从 0 开始（App 的「跳过片头」= 直接跳到正片），
  /// 片尾段用 Long.MAX 语义（这里用 durationMs 夹住）。
  List<SkipSegment> toSegments(int durationMs) {
    final out = <SkipSegment>[];
    if (introEndMs != null && introEndMs! > 0) {
      out.add(SkipSegment(
        type: SkipSegmentType.intro,
        startMs: 0,
        endMs: introEndMs!,
        confidence: confidence,
      ));
    }
    if (outroStartMs != null && durationMs > 0 && outroStartMs! < durationMs) {
      out.add(SkipSegment(
        type: SkipSegmentType.outro,
        startMs: outroStartMs!,
        endMs: durationMs,
        confidence: confidence,
      ));
    }
    return out;
  }

  @override
  String toString() =>
      'DerivedIntro(introEnd=${introEndMs}ms, outroStart=${outroStartMs}ms, '
      'conf=${confidence.toStringAsFixed(2)}, ${reason})';
}

/// 整季聚合结果。
class DerivedSeason {
  final int? introEndMs;
  final int? outroStartMs;
  final double confidence;
  final int supportEpisodes;
  final String reason;

  const DerivedSeason({
    this.introEndMs,
    this.outroStartMs,
    this.confidence = 0.0,
    this.supportEpisodes = 0,
    this.reason = '',
  });

  bool get isEmpty => introEndMs == null && outroStartMs == null;

  List<SkipSegment> toSegments(int durationMs) {
    final out = <SkipSegment>[];
    if (introEndMs != null) {
      out.add(SkipSegment(
        type: SkipSegmentType.intro,
        startMs: 0,
        endMs: introEndMs!,
        confidence: confidence,
      ));
    }
    if (outroStartMs != null && durationMs > 0) {
      out.add(SkipSegment(
        type: SkipSegmentType.outro,
        startMs: outroStartMs!,
        endMs: durationMs,
        confidence: confidence,
      ));
    }
    return out;
  }
}

class DanmakuIntroDeriver {
  const DanmakuIntroDeriver._();

  // ---- 可调参数（集中放这里，便于按线上反馈微调）----------------------------

  /// 少于这个弹幕量不做推断（样本不足会放大噪声）。
  static const int minComments = 200;

  /// 关键词窗口命中数下限（5s 窗口内的条数）。
  static const int minWindowHits = 5;

  /// 峰值窗口在该类总命中中的占比下限，挡掉「全片零散吐一句」。
  static const double minPeakShare = 0.30;

  static const int _windowMs = 5000;
  static const int _bucketMs = 1000;

  /// 正片开始最晚不超过片长的 18%，且不超过 5 分钟（超过就是误判）。
  static const int _introEndMaxMs = 300000;
  static const double _introEndMaxRatio = 0.18;

  /// 片尾最早不早于片长 55%（网红剧偶尔 40 分就进片尾，再早大概率是误判）。
  static const double _outroMinRatio = 0.55;

  /// 片头结束到片尾之间至少要有 2 分钟正片。
  static const int _minBodyMs = 120000;

  // ---- 关键词库 -------------------------------------------------------------

  /// 片头结束（正片开始）——强标记。
  static const List<String> _introEndStrong = [
    '正片开始',
    '进入正片',
    '正式开始',
    '片头结束',
    'op结束',
    'OP结束',
    '主题曲结束',
    '开始啦',
    '开始了',
    '开始辣',
  ];

  /// 片头结束——弱标记（含大量刷屏词，靠窗口集中度取胜）。
  static const List<String> _introEndWeak = [
    '来了',
    '打卡',
    '前排',
    '就位',
    '沙发',
  ];

  /// 片尾开始——强标记。
  static const List<String> _outroStrong = [
    '片尾',
    '片尾曲',
    '结尾曲',
    '本集完',
    '下集预告',
    '下集见',
    '完结撒花',
    '全剧终',
    '剧终',
    'ed开始',
    'ED开始',
  ];

  /// 片尾开始——弱标记。
  static const List<String> _outroWeak = [
    '撒花',
    '结束了',
    '结束',
    '完了',
    '没了',
    '期待下集',
  ];

  // ---- 主入口 ---------------------------------------------------------------

  /// 单集推断。
  /// @param comments  该集弹幕（任意源，只要 timeMs 相对视频起点）
  /// @param durationMs 片长；0 表示未知（此时只推断片头，不推断片尾）
  static DerivedIntro derive(
    List<DanmakuComment> comments, {
    int durationMs = 0,
  }) {
    if (comments.length < minComments) {
      return DerivedIntro(reason: '弹幕样本不足 ${comments.length}/$minComments');
    }

    final maxTime = comments.fold<int>(0, (m, c) => c.timeMs > m ? c.timeMs : m);
    final effDuration = durationMs > 0 ? durationMs : maxTime;
    if (effDuration < 60000) {
      return DerivedIntro(reason: '片长过短 ${effDuration}ms');
    }

    var conf = 0.0;
    final reasons = <String>[];

    // ---- 片头结束 ----
    final strongIntro = _peakCenter(
      comments,
      _introEndStrong,
      fromMs: 10000,
      toMs: _introEndLimit(effDuration),
      minHits: minWindowHits,
    );
    final weakIntro = _peakCenter(
      comments,
      _introEndWeak,
      fromMs: 10000,
      toMs: _introEndLimit(effDuration),
      minHits: minWindowHits + 2, // 弱词要求更集中
    );

    int? introEnd;
    if (strongIntro != null) {
      introEnd = strongIntro;
      conf = 0.85;
      reasons.add('强词命中@${_s(strongIntro)}');
    } else if (weakIntro != null) {
      introEnd = weakIntro;
      conf = 0.60;
      reasons.add('弱词命中@${_s(weakIntro)}');
    } else {
      // 密度回退：片头期通常几乎无弹幕，正片一开弹幕量台阶式抬升
      final byDensity = _densityStepUp(comments, effDuration);
      if (byDensity != null) {
        introEnd = byDensity;
        conf = 0.45;
        reasons.add('密度台阶@${_s(byDensity)}');
      }
    }

    // 片头结束必须在合理区间，且后面还留得下正片
    if (introEnd != null) {
      final okRange = introEnd >= 10000 &&
          introEnd <= _introEndLimit(effDuration) &&
          (effDuration - introEnd) >= _minBodyMs;
      if (!okRange) {
        reasons.add('片头区间越界，丢弃');
        introEnd = null;
        conf = 0.0;
      }
    }

    // ---- 片尾开始 ----
    int? outroStart;
    if (durationMs > 0) {
      final fromMs = (durationMs * _outroMinRatio).round();
      final strongOutro = _peakCenter(
        comments,
        _outroStrong,
        fromMs: fromMs,
        toMs: durationMs,
        minHits: minWindowHits,
        preferEarliest: true,
      );
      final weakOutro = strongOutro == null
          ? _peakCenter(
              comments,
              _outroWeak,
              fromMs: fromMs,
              toMs: durationMs,
              minHits: minWindowHits + 2,
              preferEarliest: true,
            )
          : null;

      if (strongOutro != null) {
        outroStart = strongOutro;
        conf = conf == 0 ? 0.85 : (conf + 0.85) / 2;
        reasons.add('片尾强词@${_s(strongOutro)}');
      } else if (weakOutro != null) {
        outroStart = weakOutro;
        conf = conf == 0 ? 0.55 : (conf + 0.55) / 2;
        reasons.add('片尾弱词@${_s(weakOutro)}');
      } else {
        final drop = _densityDropOut(comments, durationMs);
        if (drop != null) {
          outroStart = drop;
          conf = conf == 0 ? 0.45 : (conf + 0.45) / 2;
          reasons.add('密度骤降@${_s(drop)}');
        }
      }

      if (outroStart != null && introEnd != null &&
          (outroStart - introEnd) < _minBodyMs) {
        reasons.add('片尾与片头间距过小，丢弃片尾');
        outroStart = null;
      }
    } else {
      reasons.add('片长未知，跳过片尾推断');
    }

    return DerivedIntro(
      introEndMs: introEnd,
      outroStartMs: outroStart,
      confidence: double.parse(conf.toStringAsFixed(2)),
      reason: reasons.join(' / '),
    );
  }

  /// 整季聚合：同剧每集片头片尾长度基本固定，中位数 + 极差判稳。
  /// @param episodes 各集推断结果（顺序无关，空结果会被忽略）
  static DerivedSeason aggregateSeason(
    List<DerivedIntro> episodes, {
    int durationMs = 0,
  }) {
    final intros = episodes.map((e) => e.introEndMs).whereType<int>().toList()
      ..sort();
    final outros = episodes.map((e) => e.outroStartMs).whereType<int>().toList()
      ..sort();

    const maxSpreadMs = 20000; // 极差 ≤20s 判稳（前情提要会导致个别集偏长）

    int? introEnd;
    int? outroStart;
    var support = 0;
    final reasons = <String>[];

    if (intros.isNotEmpty) {
      final med = _median(intros);
      final spread = intros.last - intros.first;
      if (intros.length >= 2 && spread <= maxSpreadMs) {
        introEnd = med;
        support = intros.length;
        reasons.add('片头 ${intros.length} 集中位 ${_s(med)} 极差 ${_s(spread)}');
      } else if (intros.length == 1) {
        // 单集也收，但置信度低（只用于「按钮提示」不自动跳）
        introEnd = med;
        support = 1;
        reasons.add('片头仅 1 集样本 ${_s(med)}');
      } else {
        reasons.add('片头跨集极差 ${_s(spread)} 超限，丢弃');
      }
    }

    if (outros.isNotEmpty) {
      final med = _median(outros);
      final spread = outros.last - outros.first;
      if (outros.length >= 2 && spread <= maxSpreadMs) {
        outroStart = med;
        support = support == 0 ? outros.length : support;
        reasons.add('片尾 ${outros.length} 集中位 ${_s(med)} 极差 ${_s(spread)}');
      } else if (outros.length == 1) {
        outroStart = med;
        support = support == 0 ? 1 : support;
        reasons.add('片尾仅 1 集样本 ${_s(med)}');
      } else {
        reasons.add('片尾跨集极差 ${_s(spread)} 超限，丢弃');
      }
    }

    var conf = 0.0;
    if (support >= 2) {
      conf = 0.5 + 0.1 * support;
      final spreadOfAll = [intros, outros]
          .where((l) => l.length >= 2)
          .map((l) => l.last - l.first)
          .fold<int>(0, (m, s) => s > m ? s : m);
      if (spreadOfAll <= 6000) conf += 0.1;
      if (conf > 0.95) conf = 0.95;
    } else if (support == 1) {
      conf = 0.45; // 低于自动跳阈值，只提示
    }

    // 片尾必须晚于片头，且中间留够正片
    if (introEnd != null && outroStart != null &&
        (outroStart - introEnd) < _minBodyMs) {
      outroStart = null;
      reasons.add('聚合后间距过小，丢弃片尾');
    }
    if (durationMs > 0 && outroStart != null && outroStart >= durationMs) {
      outroStart = null;
    }

    return DerivedSeason(
      introEndMs: introEnd,
      outroStartMs: outroStart,
      confidence: double.parse(conf.toStringAsFixed(2)),
      supportEpisodes: support,
      reason: reasons.join(' / '),
    );
  }

  // ---- 内部工具 -------------------------------------------------------------

  static int _introEndLimit(int durationMs) {
    final byRatio = (durationMs * _introEndMaxRatio).round();
    return byRatio < _introEndMaxMs ? byRatio : _introEndMaxMs;
  }

  /// 在 [fromMs, toMs] 内按 5s 窗口找关键词峰值中心。
  /// preferEarliest=true 时，取「命中数 ≥ 0.5×最大窗口」的最早窗口（片尾常有多段刷屏，
  /// 取最早的那个才是片尾起点；片头结束则取最强窗口，因为前面可能已有零星「来了」）。
  static int? _peakCenter(
    List<DanmakuComment> comments,
    List<String> cues, {
    required int fromMs,
    required int toMs,
    required int minHits,
    bool preferEarliest = false,
  }) {
    final hits = <int>[]; // 每个 _windowMs 窗口的命中数
    final count = ((toMs - fromMs) ~/ _windowMs) + 1;
    for (var i = 0; i < count; i++) {
      hits.add(0);
    }

    var total = 0;
    for (final c in comments) {
      if (c.timeMs < fromMs || c.timeMs > toMs) continue;
      if (!_matchAny(c.content, cues)) continue;
      final idx = (c.timeMs - fromMs) ~/ _windowMs;
      if (idx < 0 || idx >= hits.length) continue;
      hits[idx]++;
      total++;
    }
    if (total == 0 || hits.isEmpty) return null;

    var maxHits = 0;
    for (final h in hits) {
      if (h > maxHits) maxHits = h;
    }
    if (maxHits < minHits) return null;
    if (maxHits / total < minPeakShare && maxHits < minHits * 2) return null;

    final bar = preferEarliest ? (maxHits * 0.5).ceil() : maxHits;
    for (var i = 0; i < hits.length; i++) {
      if (hits[i] >= bar) {
        // 窗口内首个命中点的位置更接近真实切点，用窗口中心近似（±2.5s）
        return fromMs + i * _windowMs + _windowMs ~/ 2;
      }
    }
    return null;
  }

  /// 弹幕密度台阶：找「前 60s 很冷、后 60s 明显变热」的第一处。
  static int? _densityStepUp(List<DanmakuComment> comments, int durationMs) {
    final limit = _introEndLimit(durationMs);
    final density = _densityPerMinute(comments, durationMs);
    // 用 ±15s 的窄窗定位台阶：宽窗会把「未来」的密度提前拉进来，
    // 导致切点系统性偏早（实测 ±60s 窗把 120s 的台阶报成 90s，±30s 报成 100s）。
    for (var t = 30000; t <= limit; t += 5000) {
      final before = _avgDensity(density, t - 15000, t);
      final after = _avgDensity(density, t, t + 15000);
      if (before <= 1.5 && after >= 5 && after >= before * 3) return t;
    }
    return null;
  }

  /// 片尾密度骤降：片尾字幕期往往从高密度掉到接近 0，持续 ≥30s。
  static int? _densityDropOut(List<DanmakuComment> comments, int durationMs) {
    final density = _densityPerMinute(comments, durationMs);
    final global = _avgDensity(density, 0, durationMs);
    if (global <= 0) return null;
    final from = (durationMs * _outroMinRatio).round();
    for (var t = from; t <= durationMs - 40000; t += 5000) {
      final win = _avgDensity(density, t, t + 40000);
      final before = _avgDensity(density, t - 60000, t);
      if (before >= global * 0.6 && win <= global * 0.25) return t;
    }
    return null;
  }

  /// 每 10s 的弹幕条数。
  static List<int> _densityPerMinute(List<DanmakuComment> comments, int durationMs) {
    const step = 10000;
    final n = (durationMs ~/ step) + 1;
    final d = List<int>.filled(n, 0);
    for (final c in comments) {
      final idx = c.timeMs ~/ step;
      if (idx >= 0 && idx < n) d[idx]++;
    }
    return d;
  }

  static double _avgDensity(List<int> density, int fromMs, int toMs) {
    const step = 10000;
    final a = (fromMs < 0 ? 0 : fromMs) ~/ step;
    final b = (toMs ~/ step).clamp(0, density.length - 1);
    if (b < a) return 0;
    var sum = 0;
    for (var i = a; i <= b; i++) {
      sum += density[i];
    }
    return sum / (b - a + 1);
  }

  static bool _matchAny(String raw, List<String> cues) {
    final s = raw.replaceAll(RegExp(r'\s+'), '').toLowerCase();
    if (s.isEmpty) return false;
    for (final c in cues) {
      if (s.contains(c.toLowerCase())) return true;
    }
    return false;
  }

  static int _median(List<int> sorted) => sorted[sorted.length ~/ 2];

  static String _s(int ms) => '${(ms / 1000).toStringAsFixed(1)}s';
}
