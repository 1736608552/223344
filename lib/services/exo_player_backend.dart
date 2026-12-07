// v2.2.0: ExoPlayer (AndroidX Media3) 版本的 [PlayerBackend] 实现.
//
//   走 Flutter 官方 [video_player] package, Android 端底层就是
//   androidx.media3 ExoPlayer 1.4.x (跟 build.gradle.kts 显式列的
//   media3-exoplayer 1.4.1 是同一份, video_player transitive 依赖).
//   iOS 端走 AVPlayer.
//
//   v2.3.11 ~ v2.3.13 卸了 video_player 改自研 [CustomExoPlayer]
//   (CustomExoPlayerChannel.kt + custom_exo_player.dart), 走自配
//   DefaultLoadControl (min=30s / max=90s). 用户反馈 "卡顿时
//   buffer 时间短, 频繁 rebuffer" 是这个根因.
//
//   v2.3.14: 卸自研 CustomExoPlayer, 回到 video_player Flutter package.
//   - 走 video_player 2.10.1 内部 ExoPlayer (1.4.x), DefaultLoadControl
//     用 video_player 默认值 (min=15s / max=50s / bufferForPlaybackMs=2.5s
//     / bufferForPlaybackAfterRebufferMs=5s).
//   - 视频输出走 video_player 的 [VideoPlayer] widget, 渲染逻辑跟 v2.3.0
//     一致, 详见 [exo_player_view.dart].
//   - 状态同步走 video_player [VideoPlayerController] 内部 listener
//     (VideoPlayerValue 推送 isPlaying / position / duration / size).
//
//   v2.3.0 视频加速 (VideoProxyServer / CfOptimizer) 整个删了, 跟现在无关.

import 'dart:async';

import 'package:flutter/foundation.dart' show VoidCallback;
import 'package:video_player/video_player.dart';

import 'package:luna_tv/services/diary_service.dart';
import 'package:luna_tv/services/fast_proxy_server.dart';
import 'package:luna_tv/services/hls_quality_selector.dart';
import 'package:luna_tv/services/player_backend.dart';
import 'package:luna_tv/services/ua_pool.dart';

class ExoPlayerBackend implements PlayerBackend {
  // ── 内部 state ──────────────────────────────────────
  VideoPlayerController? _controller;
  // v2.3.15: video_player 2.10.1 的 addListener() 返回 void (没有
  //   StreamSubscription), 这里改成存 VoidCallback 自身, dispose 时
  //   调 removeListener. 之前 v2.3.0 用 StreamSubscription 包装是
  //   误用 API, 编译会报 "This expression has type 'void' and can't be used".
  VoidCallback? _valueListener;
  // 保留旧字段以兼容 (v2.3.14 的代码, 现在置空, dispose 兜底)

  // ── 缓存的状态 ────────────────────────────────────────
  bool _isPlaying = false;
  bool _isBuffering = false;
  bool _isCompleted = false;
  Duration _position = Duration.zero;
  Duration _duration = Duration.zero;
  double _volume = 1.0;
  double _speed = 1.0;
  int _width = 0;
  int _height = 0;

  // ── 流控制器 (broadcast 多订阅) ────────────────────────
  final _playingCtl = StreamController<bool>.broadcast();
  final _bufferingCtl = StreamController<bool>.broadcast();
  final _completedCtl = StreamController<bool>.broadcast();
  final _positionCtl = StreamController<Duration>.broadcast();
  final _durationCtl = StreamController<Duration>.broadcast();
  final _bandwidthCtl = StreamController<BandwidthSample>.broadcast();

  // ── 内部辅助 ────────────────────────────────────────
  bool _disposed = false;
  // v2.5.24: Generation guard — prevents the "dual audio" bug.
  //   open() is re-entrant (fire-and-forget _playEpisode callers,
  //   DLNA stop-cast + episode tap overlap, etc). Without this,
  //   two concurrent open() calls each create a VideoPlayerController,
  //   one becomes an orphan that keeps playing audio but can never be
  //   paused/disposed (pause/stop/dispose only touch _controller).
  //   Each open() increments this counter; after initialize() completes,
  //   the loser checks gen != _openGeneration and disposes its controller.
  int _openGeneration = 0;

  ExoPlayerBackend();

  /// 工厂 — 创建空 backend, [open] 时再实际初始化 VideoPlayerController.
  ///  v2.3.0 行为: 不在工厂里就创建 controller, 因为 [open] 可能要
  ///  传不同 URL, 提前创建再 dispose 浪费资源. _PlayerScreenState
  ///  _initPlayerAsync 拿 backend 后调 [open] 才会实际建 controller.
  static Future<ExoPlayerBackend> create({
    Map<String, String>? defaultHeaders,
  }) async {
    final backend = ExoPlayerBackend();
    DiaryService.add(
        '[ExoPlayer] init OK: video_player=^2.10.1, headers=${defaultHeaders?.keys.join(",") ?? "none"}');
    return backend;
  }

  void _onValue(VideoPlayerValue v) {
    if (_disposed) return;
    final c = _controller;
    if (c == null) return;

    if (v.isPlaying != _isPlaying) {
      _isPlaying = v.isPlaying;
      _safeAdd(_playingCtl, v.isPlaying);
    }
    if (v.isBuffering != _isBuffering) {
      _isBuffering = v.isBuffering;
      _safeAdd(_bufferingCtl, v.isBuffering);
    }
    final dur = v.duration;
    if (dur > Duration.zero && dur != _duration) {
      _duration = dur;
      _safeAdd(_durationCtl, dur);
    }
    final pos = v.position;
    if (pos != _position) {
      _position = pos;
      _safeAdd(_positionCtl, pos);
    }
    if (v.size.width > 0 && v.size.height > 0 &&
        (v.size.width.round() != _width || v.size.height.round() != _height)) {
      _width = v.size.width.round();
      _height = v.size.height.round();
    }
    if (v.isCompleted != _isCompleted) {
      _isCompleted = v.isCompleted;
      _safeAdd(_completedCtl, v.isCompleted);
    }
  }

  // ── PlayerBackend 实现 ────────────────────────────────────
  @override
  bool get isPlaying => _isPlaying;
  @override
  bool get isBuffering => _isBuffering;
  @override
  bool get isCompleted => _isCompleted;
  @override
  Duration get position => _position;
  @override
  Duration get duration => _duration;
  @override
  double get volume => _volume;
  @override
  double get speed => _speed;
  @override
  int get width => _width;
  @override
  int get height => _height;

  @override
  Stream<bool> get playingStream => _playingCtl.stream;
  @override
  Stream<bool> get bufferingStream => _bufferingCtl.stream;
  @override
  Stream<Duration> get positionStream => _positionCtl.stream;
  @override
  Stream<Duration> get durationStream => _durationCtl.stream;
  @override
  Stream<bool> get completedStream => _completedCtl.stream;
  @override
  Stream<BandwidthSample> get bandwidthStream => _bandwidthCtl.stream;

  @override
  Future<void> open(
    String url, {
    Map<String, String>? headers,
    Duration? startAt,
    String? decryptionKey,
  }) async {
    if (_disposed) {
      throw StateError('ExoPlayerBackend disposed');
    }
    if (url.isEmpty) {
      throw ArgumentError('url is empty');
    }
    _isCompleted = false;
    _safeAdd(_completedCtl, false);

    // v2.5.24: Generation guard. Each open() gets a unique generation
    //   number. After initialize() (multi-second network op), if a newer
    //   open() was called, we dispose our controller and bail — the newer
    //   one wins. This prevents orphan VideoPlayerControllers that produce
    //   "dual audio" (zombie audio that pause/stop/dispose can't reach).
    final myGen = ++_openGeneration;

    // v2.9.0: 身份统一 + 本地环回加速。
    //
    //   身份：以前这里硬编码一个夸克 UA，其余 5 条链路（m3u8 解析、分片测速、
    //   延迟测速、fallback、API）各用一个。同一个源被不同身份访问，测速结论
    //   与播放可行性脱节。现在统一由 UaPool 按 host 决定，且**不接受调用方
    //   传入的 UA** —— player_screen 的 iPhone UA 一旦混进来，整条链路身份就变了。
    final provided = headers ?? const <String, String>{};
    final baseHeaders = UaPool.headersFor(url);
    final effectiveHeaders = <String, String>{...baseHeaders};
    for (final e in provided.entries) {
      final k = e.key.toLowerCase();
      if (k == 'user-agent') continue; // 身份只由 UaPool 决定
      // Referer 若 UaPool 已给出（防盗链需要与 UA 匹配的来源页）则不覆盖
      if (k == 'referer' && (baseHeaders['Referer']?.isNotEmpty ?? false)) {
        continue;
      }
      effectiveHeaders[e.key] = e.value;
    }

    // v2.7.83: 「所有源默认最高分辨率播放」
    //   若该地址是 HLS master playlist（多档 m3u8），先换写成最高档 variant 的
    //   URL 再交给 ExoPlayer。video_player 不暴露 trackSelector，无法在
    //   播放器内部强制选档，只能在 URL 层把「低档选项」直接去掉。
    //   2.5s 预算，失败/超时原样返回，不影响起播。
    //
    //   v2.9.0 顺序很重要：先在**原始地址**上选档，再交给代理。
    //   反过来（先代理后选档）会让选档器拿到 127.0.0.1 的地址直接跳过，
    //   于是退回 ExoPlayer 自带的 ABR，又会掉回低码率档。
    final bestUrl = await HlsQualitySelector.highest(url, headers: effectiveHeaders);

    // v2.9.0: 进本地环回代理（长短剧分级由 ShortFormPolicy 判定）。
    //   收益（相对 v2.3.0 移除代理后的纯直连）：
    //     · 多连接并发预取 —— 中小 CDN 按连接限速，6 路叠加
    //     · 边下边推 —— 首块到齐即开始解码，不等整片
    //     · 内存 LRU —— 后续分片 0 延迟
    //   短剧/红果/签名源由 playlistUrlFor 内部判定为豁免，返回 null，
    //   此时保持原地址直连，但 headers 依然是 UaPool 的正确身份。
    final proxiedUrl =
        FastProxyServer.instance?.playlistUrlFor(bestUrl) ?? bestUrl;
    final playUrl = proxiedUrl;
    // 「这次是否走了代理」：回退判据、超时判据都以它为准，
    // 而不是看 playUrl 与原始 url 是否相等（选档后两者本来就不同）。
    final isProxied = proxiedUrl != bestUrl;

    // 选档是一次网络请求，期间可能又有新的 open()（切集连点）把它顶掉，
    // 这里先做一次 generation 检查，避免白建一个 controller 再销毁。
    if (_disposed) {
      throw StateError('ExoPlayerBackend disposed during quality select');
    }
    if (myGen != _openGeneration) {
      DiaryService.add(
          '[ExoPlayer] open(gen=$myGen) superseded during quality select, abandoning');
      return;
    }

    // ★ v2.9.7：代理重新启用，但「代理失败也不影响能播」是硬约束。
    //
    //   v2.9.5 为了先恢复播放把代理关了；v2.9.7 修掉了代理里真正的缺陷
    //   （无后缀变体被当分片 → gzip 乱码交给播放器），重新打开。
    //   为了不再让「代理出问题 = 黑屏」，这里做两道保险：
    //     1) initialize 抛异常 → 用原始地址重建一次（异常分支，v2.9.5 没有）
    //     2) initialize 成功但时间轴为空 → 同样回退（v2.9.5 已有）
    //   两者都只在「当前地址不是用户原始地址」时触发，直连路径零成本。
    late VideoPlayerController c;
    var fellBackToDirect = false;
    try {
      c = await _createController(
        playUrl,
        effectiveHeaders,
        originUrl: bestUrl,
        // ★ v2.9.8：只有走代理时才设挂起超时。
        //   直连本来就可能是慢源（30s 才起播也是有的），不能因为慢就判死；
        //   代理是「增益项」，10s 还没 prepare 完就该让位给直连。
        hangTimeout: isProxied ? const Duration(seconds: 10) : null,
      );
    } catch (e) {
      if (playUrl == url) rethrow;
      final proxy = FastProxyServer.instance;
      DiaryService.add('[ExoPlayer] initialize 失败，回退原始地址重试'
          '\n  err=$e'
          '\n  from=$playUrl'
          '\n  to=$url'
          '\n  --- proxy diag ---\n'
          '${proxy?.recentLogText(limit: 24) ?? '(proxy not running)'}');
      c = await _createController(url, effectiveHeaders, originUrl: url);
      fellBackToDirect = true;
    }
    if (!fellBackToDirect && c.value.duration <= Duration.zero && playUrl != url) {
      final proxy = FastProxyServer.instance;
      DiaryService.add('[ExoPlayer] duration=0，回退原始地址重试'
          '\n  from=$playUrl'
          '\n  to=$url'
          '\n  --- proxy diag ---\n'
          '${proxy?.recentLogText(limit: 20) ?? '(proxy not running)'}');
      try {
        await c.dispose();
      } catch (_) {}
      c = await _createController(url, effectiveHeaders, originUrl: url);
      fellBackToDirect = true;
    }

    // Superseded by a newer open() or disposed during initialize → abandon.
    if (_disposed || myGen != _openGeneration) {
      try {
        await c.dispose();
      } catch (_) {}
      if (_disposed) {
        throw StateError('ExoPlayerBackend disposed during initialize');
      }
      DiaryService.add(
          '[ExoPlayer] open(gen=$myGen) superseded by gen=$_openGeneration, abandoning controller');
      return;
    }

    // We won the generation race. Dispose the old controller.
    // (Moved here from before create — old controller stays alive
    //  during initialize, which is fine: it's paused from stop() or
    //  still playing for DLNA resume, better UX than a black gap.)
    final old = _controller;
    if (old != null) {
      try {
        final listener = _valueListener;
        if (listener != null) {
          old.removeListener(listener);
        }
      } catch (_) {}
      _valueListener = null;
      try {
        await old.pause();
      } catch (_) {}
      try {
        await old.dispose();
      } catch (_) {}
    }

    // Re-check after dispose awaits — a newer open() may have
    // assigned its own controller during our old-dispose.
    if (myGen != _openGeneration) {
      try {
        await c.dispose();
      } catch (_) {}
      DiaryService.add(
          '[ExoPlayer] open(gen=$myGen) superseded during old-dispose, abandoning');
      return;
    }

    _controller = c;
    _width = c.value.size.width.round();
    _height = c.value.size.height.round();
    _duration = c.value.duration;

    // ★ v2.9.2：duration == 0 就是「黑屏 + 00:00 / 00:00」的确切判据。
    //
    //   initialize() **不会抛错**：manifest 解析成功、连接 200、UI 正常渲染
    //   出暂停按钮，但时间轴是空的。用户看到的就是截图里的形态，而日记里
    //   一个字都没有 —— 这条日志就是为这个形态加的。
    if (_duration <= Duration.zero) {
      final proxy = FastProxyServer.instance;
      DiaryService.add('[ExoPlayer] duration=0 → 黑屏 / 00:00:00'
          '\n  playUrl=$playUrl'
          '\n  proxied=${proxiedUrl != bestUrl}'
          '\n  fellBackToDirect=$fellBackToDirect'
          '\n  ua=${effectiveHeaders['User-Agent']}'
          '\n  size=${_width}x$_height'
          '\n  --- proxy diag ---\n'
          '${proxy?.recentLogText(limit: 20) ?? '(proxy not running)'}');
    } else {
      DiaryService.add('[ExoPlayer] open ok: '
          '${_duration.inMilliseconds}ms ${_width}x$_height '
          'proxied=${proxiedUrl != bestUrl} fellBackToDirect=$fellBackToDirect');
    }

    _position = Duration.zero;
    _safeAdd(_durationCtl, _duration);
    _safeAdd(_positionCtl, _position);

    // 订阅 listener, 同步 isPlaying / isBuffering / position / size
    // v2.3.15: video_player 2.10.1 addListener 返回 void, 不能赋值给
    //   StreamSubscription. 存 VoidCallback 自身, dispose 时
    //   removeListener. 之前 v2.3.0/v2.3.14 写法编译就挂.
    _valueListener = () => _onValue(c.value);
    c.addListener(_valueListener!);

    if (startAt != null && startAt > Duration.zero) {
      try {
        await c.seekTo(startAt);
        _position = startAt;
        _safeAdd(_positionCtl, _position);
      } catch (e) {
        DiaryService.add('[ExoPlayer] initial seekTo($startAt) err: $e');
      }
    }

    try {
      if (_volume != 1.0) {
        await c.setVolume(_volume);
      }
      if (_speed != 1.0) {
        await c.setPlaybackSpeed(_speed);
      }
    } catch (_) {}

    try {
      await c.play();
    } catch (e) {
      DiaryService.add('[ExoPlayer] play err: $e');
    }
  }

  /// 与 `FastProxyServer._isPlaylistLike` 同一套判定口径（这里必须独立实现：
  /// 播放后端不引代理的具体实现细节，只共用判定结论）。
  static bool _looksLikeHls(String url) {
    final u = url.toLowerCase();
    return u.contains('.m3u8') ||
        u.contains('.m3u') ||
        u.contains('/hls/') ||
        u.contains('live=1');
  }

  /// 建 controller 并 initialize，失败时带上代理诊断再抛。
  ///
  /// 抽出来是因为 v2.9.5 要在同一次 open() 里准备**两次**尝试
  /// （主路径 + duration==0 时的原始地址回退），失败日志必须两次都一致。
  /// [originUrl] 只用于日志里判断「这次是否走了改写地址」。
  ///
  /// [hangTimeout] 是 v2.9.8 新增的第三道保险：`initialize()` 有第三种失败形态 ——
  ///   **既不抛异常，也不返回**。此时 duration 判据永远等不到（代码根本走不到那），
  ///   界面就永远停在 00:00 / 00:00，日记里一个字都没有。手机端 v2.9.0~v2.9.7
  ///   被这个形态卡了整整 8 个版本（真因是清单地址没有 `.m3u8` 后缀，ExoPlayer
  ///   把 HLS 当 mp4 解），所以这一道必须补上：超时即当失败，交给调用方回退直连。
  Future<VideoPlayerController> _createController(
    String playUrl,
    Map<String, String> headers, {
    required String originUrl,
    Duration? hangTimeout,
  }) async {
    final c = VideoPlayerController.networkUrl(
      Uri.parse(playUrl),
      // ★ v2.9.8：显式声明 HLS，不再让平台层「按 URI 后缀猜」。
      //
      //   内置的 video_player 插件 HttpVideoAsset.getMediaItem() 只有在
      //   streamingFormat != UNKNOWN 时才 setMimeType(APPLICATION_M3U8)，而
      //   networkUrl 的 formatHint 默认是 null → mimeType 为 null →
      //   media3 退回 Util.inferContentTypeForUri（只看扩展名）。给出
      //   VideoFormat.hls 后，这条路彻底不依赖 URL 形态 —— 双保险：
      //     1) 代理入口带 .m3u8（playlistUrlFor）
      //     2) 这里直接把类型钉死成 HLS
      formatHint: (playUrl != originUrl || _looksLikeHls(playUrl))
          ? VideoFormat.hls
          : null,
      httpHeaders: headers,
      videoPlayerOptions: VideoPlayerOptions(mixWithOthers: true),
    );
    // 用局部 final 承接：类型提升在这里必须确定，否则 .timeout() 拿不到非空 Duration
    final hang = hangTimeout;
    try {
      if (hang == null) {
        await c.initialize();
      } else {
        await c.initialize().timeout(hang);
      }
    } on TimeoutException {
      final proxy = FastProxyServer.instance;
      DiaryService.add('[ExoPlayer] initialize 挂起 ${hang!.inMilliseconds}ms：'
          '不抛异常也不返回（黑屏 + 00:00 的第三种形态）'
          '\n  playUrl=$playUrl'
          '\n  proxied=${playUrl != originUrl}'
          '\n  ua=${headers['User-Agent']}'
          '\n  --- proxy diag ---\n'
          '${proxy?.recentLogText(limit: 24) ?? '(proxy not running)'}');
      try {
        await c.dispose();
      } catch (_) {}
      throw TimeoutException('initialize 挂起', hang);
    } catch (e) {
      // v2.9.2：失败时把代理层的最近事件一起落进日记。
      //   「initialize 失败」这句话本身没有任何定位价值 ——
      //   到底是源站 403、key 拿不到、m3u8 不是清单、还是上游超时，
      //   全在代理日志里。不带上它，用户只能反馈「没速度」。
      final proxy = FastProxyServer.instance;
      DiaryService.add('[ExoPlayer] initialize($playUrl) err: $e'
          '\n  proxied=${playUrl != originUrl}'
          '\n  ua=${headers['User-Agent']}'
          '\n  --- proxy diag ---\n'
          '${proxy?.recentLogText(limit: 24) ?? '(proxy not running)'}');
      try {
        await c.dispose();
      } catch (_) {}
      rethrow;
    }
    return c;
  }

  @override
  Future<void> play() async {
    final c = _controller;
    if (c == null) return;
    try {
      await c.play();
    } catch (_) {}
  }

  @override
  Future<void> pause() async {
    final c = _controller;
    if (c == null) return;
    try {
      await c.pause();
    } catch (_) {}
  }

  @override
  Future<void> stop() async {
    final c = _controller;
    if (c == null) return;
    try {
      await c.pause();
    } catch (_) {}
    try {
      await c.seekTo(Duration.zero);
    } catch (_) {}
    _isPlaying = false;
    _isBuffering = false;
    _isCompleted = false;
    _position = Duration.zero;
    _duration = Duration.zero;
    _safeAdd(_playingCtl, false);
    _safeAdd(_bufferingCtl, false);
    _safeAdd(_completedCtl, false);
    _safeAdd(_positionCtl, _position);
    _safeAdd(_durationCtl, _duration);
  }

  @override
  Future<void> seek(Duration position) async {
    final c = _controller;
    if (c == null) return;
    try {
      await c.seekTo(position);
    } catch (e) {
      DiaryService.add('[ExoPlayer] seekTo($position) err: $e');
    }
    _position = position;
    _safeAdd(_positionCtl, position);
    if (_isCompleted) {
      _isCompleted = false;
      _safeAdd(_completedCtl, false);
    }
  }

  @override
  Future<void> setVolume(double volume) async {
    final v = volume.clamp(0.0, 1.0);
    final c = _controller;
    if (c == null) {
      _volume = v;
      return;
    }
    try {
      await c.setVolume(v);
    } catch (_) {}
    _volume = v;
  }

  @override
  Future<void> setSpeed(double speed) async {
    final s = speed.clamp(0.25, 4.0);
    final c = _controller;
    if (c == null) {
      _speed = s;
      return;
    }
    try {
      await c.setPlaybackSpeed(s);
    } catch (e) {
      DiaryService.add('[ExoPlayer] setSpeed($s) err: $e');
    }
    _speed = s;
  }

  @override
  List<MediaTrackInfo> get audioTracks => const [];
  @override
  List<MediaTrackInfo> get subtitleTracks => const [];
  @override
  Future<void> selectAudioTrack(String id) async {}
  @override
  Future<void> selectSubtitleTrack(String id) async {}
  @override
  Future<void> setSubtitleTrackEnabled(bool enabled) async {}

  @override
  Future<void> dispose() async {
    _disposed = true;
    // v2.3.15: 用 removeListener 替代之前的 _valueSub?.cancel().
    //   addListener 返回 void, 不存 StreamSubscription, 改存
    //   VoidCallback 自身.
    final c = _controller;
    final listener = _valueListener;
    if (c != null && listener != null) {
      try {
        c.removeListener(listener);
      } catch (_) {}
    }
    _valueListener = null;
    if (c != null) {
      try {
        await c.pause();
      } catch (_) {}
      try {
        await c.dispose();
      } catch (_) {}
      _controller = null;
    }
    await _playingCtl.close();
    await _bufferingCtl.close();
    await _completedCtl.close();
    await _positionCtl.close();
    await _durationCtl.close();
    await _bandwidthCtl.close();
  }

  // ── 辅助 ──────────────────────────────────────────────
  /// 给 widget 层用, 拿到 VideoPlayerController 给 [VideoPlayer] widget.
  /// 没初始化完 (controller 还没 build) → null, widget 渲染黑屏兜底.
  VideoPlayerController? get controller => _controller;

  void _safeAdd<T>(StreamController<T> ctl, T value) {
    if (!ctl.isClosed) ctl.add(value);
  }
}
