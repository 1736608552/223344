import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:http/http.dart' as http;
import 'package:provider/provider.dart';
import 'package:media_kit/media_kit.dart';

import 'package:luna_tv/screens/bilibili_screen.dart';
import 'package:luna_tv/screens/douban_detail_screen.dart';
import 'package:luna_tv/screens/favorites_screen.dart';
import 'package:luna_tv/screens/filter_settings_screen.dart';
import 'package:luna_tv/screens/history_screen.dart';
import 'package:luna_tv/screens/home_screen.dart';
import 'package:luna_tv/screens/login_screen.dart';
import 'package:luna_tv/screens/m3u_import_screen.dart';
import 'package:luna_tv/screens/netdisk_search_screen.dart';
import 'package:luna_tv/screens/play_stats_screen.dart';
import 'package:luna_tv/screens/release_calendar_screen.dart';
import 'package:luna_tv/screens/short_drama_screen.dart';
import 'package:luna_tv/screens/youtube_screen.dart';
import 'package:luna_tv/services/api_service.dart';
import 'package:luna_tv/services/content_filter_service.dart';
import 'package:luna_tv/services/diary_service.dart';
import 'package:luna_tv/services/doh_service.dart';
import 'package:luna_tv/services/douban_cache_service.dart';
import 'package:luna_tv/services/fast_proxy_server.dart';
import 'package:luna_tv/services/local_mode_storage_service.dart';
import 'package:luna_tv/services/subscription_service.dart';
import 'package:luna_tv/services/theme_service.dart';
import 'package:luna_tv/services/user_data_service.dart';
import 'package:luna_tv/services/version_service.dart';
// v2.5.78: 启动时自动检查更新, 弹 UpdateDialog
import 'package:luna_tv/widgets/update_dialog.dart';

/// v2.9.5：手机端本地环回加速代理的总开关。
///
/// 默认 `false` —— 播放链路与 v2.8.26 完全一致（纯直连 + 固定夸克 UA）。
/// 2.9.0~2.9.3 的代理链路在真实采集源上会导致「黑屏 + 00:00 / 00:00」，
/// 用户对照实验已确认 2.8.26 无此问题。代码保留，便于随时置 `true` 复跑
/// A/B（诊断面板里会显示代理端口与最近 40 条事件）。
const bool kEnableLocalAccel = false;

void main() async {
  WidgetsFlutterBinding.ensureInitialized();
  MediaKit.ensureInitialized();

  // v2.4.4: 全局信任所有 SSL 证书 (跟 web Node.js undici 默认行为对齐).
  //   之前 source_browser_service.dart:44 注释撒谎说"main() 全局 HttpOverrides
  //   关 badCertificate", 但其实根本没设. 实际效果:
  //   - 自签名证书 / 过期证书 / hostname 不匹配 → HandshakeException
  //   - CF edge zone TLS 1.3 cipher 跟 dart:io OpenSSL 不兼容
  //     (luna_image_http.dart:1-14 已记录此问题, 图片走 MethodChannel+OkHttp
  //      绕开, 但 SourceBrowser / Downstream 都没绕)
  //   全部被 service 层 catch 吞成 null, UI 显示「加载失败」,
  //   这就是用户反馈「很多源都这样」(v2.4.1/v2.4.2/v2.4.3 都没修干净) 的根因.
  //   web Node.js undici 用自带 TLS 栈, cipher 支持更全, 不挂.
  //   修: 跟 web 对齐, 全局信任所有证书. 安全风险可接受 — app 只读源 API,
  //   不传敏感信息, 用户主动配的源.
  HttpOverrides.global = _AllowBadCertsOverrides();

  // ★ v2.9.5：本地环回加速代理默认**关闭**，播放链路回到 v2.8.26 的纯直连。
  //
  //   证据链：2.8.26 播放/速度均正常 → 2.9.0 引入 /m 代理后「直接播放没速度」
  //   → 2.9.1~2.9.3 修了队头阻塞、gzip、签名 query、类型门禁 → 用户仍报
  //   「黑屏 + 00:00 / 00:00」。代理这条链路在自建限速上游上能测出 9ms，
  //   但在真实采集源上拿不到一份可播放的清单 —— 收益是实验室里的，
  //   代价是整个源不可用。所以默认关掉，代码保留（诊断面板会显示
  //   「未启动，当前为直连」），需要 A/B 时把 kEnableLocalAccel 置 true。
  //
  //   同时 2.9.0 的第二处回归也在这里恢复：UA 从「固定夸克」变成了
  //   `fnv1a(host) % 4` 轮换，3/4 的源会拿到非白名单身份 → 被 WAF 拦 →
  //   m3u8 拿不到 → video_player 不抛错，只给空时间轴（就是那张截图）。
  if (kEnableLocalAccel) {
    try {
      await FastProxyServer.boot();
      // v2.9.2：把代理层事件汇进播放日记。
      //
      //   出问题时用户能提供的线索只有「没速度」「黑屏 + 00:00 / 00:00」，
      //   而根因可能在源站 403、m3u8 被 gzip、空清单、上游超时里的任意一个。
      //   代理把每次 playlist/分片/密钥的结果都记进环形缓冲，这里接到 Diary，
      //   播放器的「播放日志」面板就能直接看到是哪一跳断的。
      FastProxyServer.instance?.logSink = DiaryService.add;
      DiaryService.add(
        '[FastProxy] listening 127.0.0.1:'
        '${FastProxyServer.instance?.port}',
      );
    } catch (e) {
      // 端口被占 / 系统限制时不阻断启动，只是退回直连（行为等同 v2.3.0）
      DiaryService.add('[FastProxy] boot failed, fallback to direct: $e');
    }
  } else {
    DiaryService.add('[FastProxy] 未启用（直连模式，与 v2.8.26 一致）');
  }

  // v2.2.0: ExoPlayer (AndroidX Media3) 是 AndroidX Java 库, 不需要
  //   Dart 端 ensureInitialized. 之前 media_kit 的 MediaKit.ensureInitialized()
  //   是因为 libmpv .so 走 FFI 加载, 现在 ExoPlayer 走 platform channel, 启动
  //   时 Android 进程自己加载 Media3 类, Dart 端零额外动作.

  // v2.1.22: 启动时加载日记配置 (容量/退出清空/持久化) + 可选加载历史日记.
  // 必须在 add() 被任何地方调之前 load, 不然 SharedPreferences 里的配置
  // 会被默认 _maxEntries=500 / _clearOnExit=true / _persist=false 覆盖.
  await DiaryService.loadConfig();

  // 初始化豆瓣缓存服务
  final cacheService = DoubanCacheService();
  await cacheService.init();

  // 启动定期清理
  cacheService.startPeriodicCleanup();

  // 异步初始化 ThemeService,恢复上次保存的主题模式
  final themeService = await ThemeService.create();

  // v2.3.0: 只删视频加速 warmup, 保留用户配置 warmup.
  //   TMDB 幻灯片 / 详情页大背景 / GitHub 更新代理都依赖同步 getter
  //   (getTmdbApiKeySync / getTmdbProxyDomainSync), 这些字段必须启动时
  //   先从 SharedPreferences 缓存到内存; 否则首页 Hero Banner 会以为
  //   TMDB API Key 没配, 直接跳过 TMDB backdrop 升级.
  await UserDataService.warmupUserDataConfig();

  runApp(LunaTVApp(themeService: themeService));
}

class LunaTVApp extends StatelessWidget {
  final ThemeService themeService;
  static final GlobalKey<NavigatorState> navigatorKey =
      GlobalKey<NavigatorState>();

  const LunaTVApp({super.key, required this.themeService});

  @override
  Widget build(BuildContext context) {
    return ChangeNotifierProvider<ThemeService>.value(
      value: themeService,
      child: Consumer<ThemeService>(
        builder: (context, themeService, child) {
          return MaterialApp(
            navigatorKey: LunaTVApp.navigatorKey,
            title: 'LunaTV',
            debugShowCheckedModeBanner: false,
            theme: themeService.lightTheme,
            darkTheme: themeService.darkTheme,
            themeMode: themeService.themeMode,
            routes: {
              '/filter-settings': (_) => const FilterSettingsScreen(),
              '/m3u-import': (_) => const M3uImportScreen(),
              '/douban-detail': (ctx) => DoubanDetailScreen.fromArgs(ctx),
              '/favorites': (_) => const FavoritesScreen(),
              '/history': (_) => const HistoryScreen(),
              '/shortdrama': (_) => const ShortDramaScreen(),
              '/release-calendar': (_) => const ReleaseCalendarScreen(),
              '/play-stats': (_) => const PlayStatsScreen(),
              '/youtube': (_) => const YouTubeScreen(),
              '/bilibili': (_) => const BilibiliScreen(),
              '/netdisk': (_) => const NetdiskSearchScreen(),
            },
            home: const AppWrapper(),
          );
        },
      ),
    );
  }
}

class AppWrapper extends StatefulWidget {
  const AppWrapper({super.key});

  @override
  State<AppWrapper> createState() => _AppWrapperState();
}

class _AppWrapperState extends State<AppWrapper> {
  bool _isLoading = true;

  @override
  void initState() {
    super.initState();
    ContentFilterService.loadUserRules();
    _checkLoginStatus();
    // v2.5.78: 启动 1.5s 后调自动检查更新
    //   延后 1.5s 等首屏渲染完, 不阻塞 _checkLoginStatus 跑完
    //   弹 dialog 时机在用户进入 HomeScreen 后, 不会卡 loading 转圈
    //   节流在 [VersionService.checkForUpdate] 内部 (24h 内最多 1 次)
    Future.delayed(const Duration(milliseconds: 1500), () {
      if (mounted) _autoCheckUpdate();
    });
  }

  // v2.5.78: 启动时检查 GitHub release, 有新版本就弹 UpdateDialog
  //   跟 [VersionService] 的节流 + dismissed 机制联动:
  //   - 节流: 24h 内已查过 → return null, 不弹, 不写日志
  //   - dismissed == latest → return null, 不弹
  //   - current < latest && (dismissed != latest || 没设 dismissed) → 弹 dialog
  //   - 失败/网络异常 → 静默不弹, 不写 [dismissed]
  //   - 检查完后不 navigate (用户已通过 _checkLoginStatus 跳到 HomeScreen 或 LoginScreen)
  void _autoCheckUpdate() async {
    try {
      final versionInfo = await VersionService.checkForUpdate();
      if (versionInfo == null) return;
      if (!mounted) return;
      // 已经在 HomeScreen / LoginScreen 上, 弹 dialog 是 root navigator
      await UpdateDialog.show(context, versionInfo);
    } catch (_) {
      // 静默吞: 启动时检查失败不应该影响用户进 app, 万一真没网
    }
  }

  void _checkLoginStatus() async {
    try {
      // 检查是否是本地模式
      final isLocalMode = await UserDataService.getIsLocalMode();
      if (isLocalMode) {
        // 本地模式：尝试刷新订阅内容
        try {
          final subscriptionUrl =
              await LocalModeStorageService.getSubscriptionUrl();
          if (subscriptionUrl != null && subscriptionUrl.isNotEmpty) {
            final response = await http.get(Uri.parse(subscriptionUrl));
            if (response.statusCode == 200) {
              final content =
                  await SubscriptionService.parseSubscriptionContent(
                    response.body,
                  );
              if (content != null) {
                if (content.searchResources != null &&
                    content.searchResources!.isNotEmpty) {
                  await LocalModeStorageService.saveSearchSources(
                    content.searchResources!,
                  );
                }
              }
            }
          }
        } catch (e) {
          // 刷新失败也继续进入首页
        }
        // 无论刷新成功与否，都进入首页
        if (mounted) {
          Navigator.of(context).pushReplacement(
            MaterialPageRoute(builder: (context) => const HomeScreen()),
          );
        }
        return;
      }

      // 检查是否有自动登录所需的数据
      final hasAutoLoginData = await UserDataService.hasAutoLoginData();
      if (hasAutoLoginData && mounted) {
        // 尝试自动登录
        try {
          final resp = await ApiService.autoLogin();
          final success = resp.success;
          if (success && mounted) {
            Navigator.of(context).pushReplacement(
              MaterialPageRoute(builder: (context) => const HomeScreen()),
            );
          } else if (mounted) {
            _showLoginPage();
          }
        } catch (e) {
          if (mounted) _showLoginPage();
        }
      } else if (mounted) {
        _showLoginPage();
      }
    } catch (e) {
      if (mounted) _showLoginPage();
    }
  }

  void _showLoginPage() {
    if (mounted) {
      Navigator.of(context).pushReplacement(
        MaterialPageRoute(builder: (context) => const LoginScreen()),
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    return const Scaffold(body: Center(child: CircularProgressIndicator()));
  }
}

/// v2.4.4: 全局信任所有 SSL 证书, 解决:
///   - 自签名证书 / 过期证书 / hostname 不匹配 → HandshakeException
///   - CF edge zone TLS 1.3 cipher 跟 dart:io OpenSSL 不兼容
///   跟 web Node.js undici 默认行为对齐. 安全风险可接受 — app 只读源 API,
///   不传敏感信息, 用户主动配的源.
class _AllowBadCertsOverrides extends HttpOverrides {
  @override
  HttpClient createHttpClient(SecurityContext? context) {
    final client = super.createHttpClient(context)
      ..badCertificateCallback = (
        X509Certificate cert,
        String host,
        int port,
      ) => true;

    client.connectionFactory =
        (Uri uri, String? proxyHost, int? proxyPort) async {
          final targetPort = uri.hasPort
              ? uri.port
              : (uri.scheme == 'https' ? 443 : 80);
          final isHttps = uri.scheme == 'https' && proxyHost == null;

          if (proxyHost == null &&
              UserDataService.getDohEnabledSync() &&
              !DohService.isDohEndpointHost(uri.host)) {
            final ip = await DohService.resolveHost(uri.host);
            if (ip != null && ip.isNotEmpty) {
              if (isHttps) {
                Future<Socket> connectSecureWithFallback() async {
                  Socket raw;
                  try {
                    final addr = InternetAddress(
                      ip,
                      type: InternetAddressType.IPv4,
                    );
                    raw = await Socket.connect(
                      addr,
                      targetPort,
                      timeout: const Duration(seconds: 5),
                    );
                  } catch (_) {
                    raw = await Socket.connect(
                      uri.host,
                      targetPort,
                      timeout: const Duration(seconds: 8),
                    );
                  }
                  return SecureSocket.secure(
                    raw,
                    host: uri.host,
                    onBadCertificate: (_) => true,
                  );
                }

                return ConnectionTask.fromSocket(
                  connectSecureWithFallback(),
                  () {},
                );
              } else {
                Future<Socket> connectPlainWithFallback() async {
                  try {
                    final addr = InternetAddress(
                      ip,
                      type: InternetAddressType.IPv4,
                    );
                    return await Socket.connect(
                      addr,
                      targetPort,
                      timeout: const Duration(seconds: 5),
                    );
                  } catch (_) {
                    return await Socket.connect(
                      uri.host,
                      targetPort,
                      timeout: const Duration(seconds: 8),
                    );
                  }
                }

                return ConnectionTask.fromSocket(
                  connectPlainWithFallback(),
                  () {},
                );
              }
            }
          }

          if (isHttps) {
            return SecureSocket.startConnect(
              uri.host,
              targetPort,
              onBadCertificate: (_) => true,
            );
          }
          return Socket.startConnect(
            proxyHost ?? uri.host,
            proxyPort ?? targetPort,
          );
        };

    return client;
  }
}
