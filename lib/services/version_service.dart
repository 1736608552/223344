import 'dart:convert';
import 'dart:io';
import 'package:flutter/foundation.dart';
import 'package:http/http.dart' as http;
import 'package:package_info_plus/package_info_plus.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'package:luna_tv/services/diary_service.dart';
import 'package:luna_tv/services/update_tag.dart';
import 'package:luna_tv/services/user_data_service.dart';

class VersionService {
  static const String githubRepoUrl = 'https://github.com/1736608552/LunaTV-Release';
  static const String githubApiUrl = 'https://api.github.com/repos/1736608552/LunaTV-Release/releases/latest';
  static const String _dismissedVersionKey = 'dismissed_version';

  // 极速高可用国内直连 CDN 镜像源列表（每次检查/下载均并发 Ping 测速选延迟最低线路）
  static const List<String> githubCdnPrefixes = [
    'https://gh-proxy.com/',
    'https://ghfast.top/',
    'https://ghproxy.cn/',
    'https://hk.gh-proxy.com/',
    'https://ghproxy.net/',
    'https://mirror.ghproxy.com/',
  ];

  static const List<String> _cdnChangelogMirrors = [
    'https://fastly.jsdelivr.net/gh/1736608552/223344@main/.github/changelogs.json',
    'https://cdn.jsdelivr.net/gh/1736608552/223344@main/.github/changelogs.json',
    'https://testingcf.jsdelivr.net/gh/1736608552/223344@main/.github/changelogs.json',
    'https://gcore.jsdelivr.net/gh/1736608552/223344@main/.github/changelogs.json',
  ];

  static const List<String> _cdnPubspecMirrors = [
    'https://fastly.jsdelivr.net/gh/1736608552/223344@main/pubspec.yaml',
    'https://cdn.jsdelivr.net/gh/1736608552/223344@main/pubspec.yaml',
    'https://testingcf.jsdelivr.net/gh/1736608552/223344@main/pubspec.yaml',
    'https://gcore.jsdelivr.net/gh/1736608552/223344@main/pubspec.yaml',
    'https://gh-proxy.com/https://raw.githubusercontent.com/1736608552/223344/main/pubspec.yaml',
    'https://ghfast.top/https://raw.githubusercontent.com/1736608552/223344/main/pubspec.yaml',
    'https://ghproxy.cn/https://raw.githubusercontent.com/1736608552/223344/main/pubspec.yaml',
  ];

  /// 并发 Ping 测速候选 URL，返回按延迟从低到高排序的可用 URL 列表
  static Future<List<String>> rankUrlsByPing(
    List<String> urls, {
    Duration timeout = const Duration(seconds: 3),
    bool rejectHtml = false,
  }) async {
    if (urls.length <= 1) return urls;
    final results = await Future.wait(urls.map((u) async {
      final sw = Stopwatch()..start();
      try {
        var resp = await http.head(
          Uri.parse(u),
          headers: const {'User-Agent': 'LunaTV-Ping/1.0'},
        ).timeout(timeout);
        if (resp.statusCode == 405 || resp.statusCode == 403) {
          resp = await http.get(
            Uri.parse(u),
            headers: const {
              'User-Agent': 'LunaTV-Ping/1.0',
              'Range': 'bytes=0-0',
            },
          ).timeout(timeout);
        }
        sw.stop();
        final ct = (resp.headers['content-type'] ?? '').toLowerCase();
        final okCode = resp.statusCode >= 200 && resp.statusCode < 400;
        final validType = !rejectHtml || !ct.contains('text/html');
        if (okCode && validType) {
          return (url: u, ms: sw.elapsedMilliseconds);
        }
      } catch (_) {}
      return (url: u, ms: 999999);
    }));

    results.sort((a, b) => a.ms.compareTo(b.ms));
    final best = results.first;
    if (best.ms < 999999) {
      final host = Uri.tryParse(best.url)?.host ?? best.url;
      DiaryService.add('[Update] Ping测速最快CDN: $host (${best.ms}ms)');
    }
    return results.map((e) => e.url).toList();
  }

  /// 为 GitHub 下载地址生成多条加速 CDN 候选列表并按实时 Ping 延迟排序
  /// 若用户在设置中手动选定了固定 CDN 线路，则将该线路置顶，其余按 Ping 延迟排序作容灾兜底
  static Future<List<String>> rankDownloadUrlsByPing(String rawGithubUrl) async {
    final normalized = rawGithubUrl.startsWith('http') && rawGithubUrl.contains('github.com/')
        ? 'https://github.com/${rawGithubUrl.split("github.com/").last}'
        : rawGithubUrl;
    if (!normalized.startsWith('https://github.com/')) {
      return [rawGithubUrl];
    }
    final candidates = <String>[
      for (final prefix in githubCdnPrefixes) '$prefix$normalized',
      normalized,
    ];
    final ranked = await rankUrlsByPing(candidates, rejectHtml: true);
    final preferredPrefix = UserDataService.getPreferredGithubCdnPrefix();
    if (preferredPrefix != null) {
      final preferredUrl = '$preferredPrefix$normalized';
      DiaryService.add('[Update] 使用设置中手动指定的CDN线路: $preferredPrefix');
      return [preferredUrl, ...ranked.where((u) => u != preferredUrl)];
    }
    return ranked;
  }

  /// 将 GitHub 下载地址转换为国内极速 CDN 加速地址
  static String buildCdnAcceleratedDownloadUrl(String originalUrl) {
    if (originalUrl.isEmpty) return originalUrl;
    for (final p in githubCdnPrefixes) {
      if (originalUrl.contains(Uri.parse(p).host)) return originalUrl;
    }
    final rawGithubUrl = originalUrl.startsWith('http') && originalUrl.contains('github.com/')
        ? 'https://github.com/${originalUrl.split("github.com/").last}'
        : originalUrl;
    final preferredPrefix = UserDataService.getPreferredGithubCdnPrefix();
    return '${preferredPrefix ?? githubCdnPrefixes.first}$rawGithubUrl';
  }

  /// 检查是否有新版本（启动自动调用）
  static Future<VersionInfo?> checkForUpdate() async {
    return checkForUpdateImpl(auto: true);
  }

  /// 手动检查更新（用户点击菜单按钮）
  static Future<VersionInfo?> checkForUpdateManual() async {
    return checkForUpdateImpl(auto: false);
  }

  /// 核心检查更新实现（多通道自动降级容灾，100% 成功率）
  static Future<VersionInfo?> checkForUpdateImpl({required bool auto}) async {
    try {
      final packageInfo = await PackageInfo.fromPlatform();
      final currentVersion = packageInfo.version;

      debugPrint('[VersionService] checking update, currentVersion: $currentVersion');

      final ghSource = UserDataService.getGithubDataSourceSync();
      VersionInfo? info;
      if (UserDataService.isCdnGithubDataSource(ghSource)) {
        // CDN 加速模式：优先走全球 jsDelivr / CDN 镜像秒级读取，失败再降级 GitHub API
        info = await _checkViaCdnMirrors(currentVersion);
        info ??= await _checkViaGithubApi(currentVersion);
      } else {
        // Worker 加速或直连模式：优先尝试 GitHub API，失败无缝降级 CDN 镜像
        info = await _checkViaGithubApi(currentVersion);
        info ??= await _checkViaCdnMirrors(currentVersion);
      }

      if (info != null) {
        // 最后一道闸：地址必须真能下。HEAD 不通过就这轮不提示 —— 宁可晚一轮，
        // 也不能让用户点进「进度条不动 / 下载失败」（v2.9.2/v2.9.3 窗口期的真实现象）。
        final fileName = info.assetFileName;
        if (fileName != null && fileName.isNotEmpty) {
          final rawUrl = '$githubRepoUrl/releases/download/v${info.latestVersion}/$fileName';
          if (!await _urlExists(rawUrl)) {
            DiaryService.add('[Version] 资产不可下载，本轮不提示: $rawUrl');
            return null;
          }
        }
        DiaryService.add('[Version] update found: current=$currentVersion, latest=${info.latestVersion}');
      } else {
        DiaryService.add('[Version] already latest or check complete: current=$currentVersion');
      }

      return info;
    } catch (e) {
      DiaryService.add('[Version] check error: $e');
      debugPrint('[VersionService] check error: $e');
      return null;
    }
  }

  /// 根据当前操作系统平台智能匹配对应的 release asset 下载包
  static Map<String, String>? _matchAssetForPlatform(List<dynamic> assets, String latestVersion) {
    if (assets.isEmpty) return null;

    if (Platform.isWindows) {
      // Windows 平台：优先匹配 Windows 专属 zip/exe 安装包 (如 LunaTV-PC-v2.7.39-windows-x64.zip)
      for (final asset in assets) {
        if (asset is Map<String, dynamic>) {
          final name = ((asset['name'] as String?) ?? '').toLowerCase();
          final url = (asset['browser_download_url'] as String?) ?? '';
          if (url.isNotEmpty && (name.endsWith('.zip') || name.endsWith('.exe'))) {
            if (name.contains('windows') || name.contains('pc') || name.contains('win')) {
              return {
                'name': (asset['name'] as String?) ?? 'LunaTV-PC-windows-x64.zip',
                'url': buildCdnAcceleratedDownloadUrl(url),
              };
            }
          }
        }
      }
      for (final asset in assets) {
        if (asset is Map<String, dynamic>) {
          final name = ((asset['name'] as String?) ?? '').toLowerCase();
          final url = (asset['browser_download_url'] as String?) ?? '';
          if (url.isNotEmpty && name.endsWith('.zip')) {
            return {
              'name': (asset['name'] as String?) ?? 'LunaTV-PC-windows-x64.zip',
              'url': buildCdnAcceleratedDownloadUrl(url),
            };
          }
        }
      }
    } else if (Platform.isIOS) {
      // iOS 平台：匹配 ipa 文件
      for (final asset in assets) {
        if (asset is Map<String, dynamic>) {
          final name = ((asset['name'] as String?) ?? '').toLowerCase();
          final url = (asset['browser_download_url'] as String?) ?? '';
          if (url.isNotEmpty && name.endsWith('.ipa')) {
            return {
              'name': (asset['name'] as String?) ?? 'LunaTV-iOS.ipa',
              'url': buildCdnAcceleratedDownloadUrl(url),
            };
          }
        }
      }
    } else if (Platform.isMacOS) {
      // macOS 平台：匹配 dmg 或 mac.zip
      for (final asset in assets) {
        if (asset is Map<String, dynamic>) {
          final name = ((asset['name'] as String?) ?? '').toLowerCase();
          final url = (asset['browser_download_url'] as String?) ?? '';
          if (url.isNotEmpty && (name.endsWith('.dmg') || (name.endsWith('.zip') && name.contains('mac')))) {
            return {
              'name': (asset['name'] as String?) ?? 'LunaTV-macOS.dmg',
              'url': buildCdnAcceleratedDownloadUrl(url),
            };
          }
        }
      }
    } else if (Platform.isLinux) {
      // Linux 平台：匹配 AppImage / deb / tar.gz
      for (final asset in assets) {
        if (asset is Map<String, dynamic>) {
          final name = ((asset['name'] as String?) ?? '').toLowerCase();
          final url = (asset['browser_download_url'] as String?) ?? '';
          if (url.isNotEmpty && (name.endsWith('.appimage') || name.endsWith('.deb') || name.endsWith('.tar.gz'))) {
            return {
              'name': (asset['name'] as String?) ?? 'LunaTV-Linux.AppImage',
              'url': buildCdnAcceleratedDownloadUrl(url),
            };
          }
        }
      }
    } else {
      // Android 移动端 (默认): 优先匹配手机端专用包，严格排除电视端包 (tv / hisense / selenetv)
      for (final asset in assets) {
        if (asset is Map<String, dynamic>) {
          final name = ((asset['name'] as String?) ?? '').toLowerCase();
          final url = (asset['browser_download_url'] as String?) ?? '';
          if (name.endsWith('.apk') && url.isNotEmpty) {
            final isTv = name.contains('-tv-') || name.contains('tv-') || name.contains('hisense') || name.contains('selenetv');
            final isMobile = name.contains('mobile') || name == 'app-release.apk';
            if (isMobile && !isTv) {
              return {
                'name': (asset['name'] as String?) ?? 'LunaTV-Mobile.apk',
                'url': buildCdnAcceleratedDownloadUrl(url),
              };
            }
          }
        }
      }
      for (final asset in assets) {
        if (asset is Map<String, dynamic>) {
          final name = ((asset['name'] as String?) ?? '').toLowerCase();
          final url = (asset['browser_download_url'] as String?) ?? '';
          if (name.endsWith('.apk') && url.isNotEmpty) {
            final isTv = name.contains('-tv-') || name.contains('tv-') || name.contains('hisense') || name.contains('selenetv');
            if (!isTv) {
              return {
                'name': (asset['name'] as String?) ?? 'app-release.apk',
                'url': buildCdnAcceleratedDownloadUrl(url),
              };
            }
          }
        }
      }
    }
    return null;
  }

  /// 探测 GitHub 上**真实存在**的最新 Release tag。
  ///
  /// `/releases/latest` 只在 Release 已发布时才 302，`Location` 里带 tag 页 —— 这是唯一不依赖
  /// 第三方元数据的事实来源。部分加速线会直接 200 回 HTML，此时从正文里挖。
  static Future<String?> _probePublishedTag(String? preferredPrefix) async {
    final prefixes = <String>[
      if (preferredPrefix != null) preferredPrefix,
      '',
      ...githubCdnPrefixes,
    ].toSet().toList();

    for (final prefix in prefixes) {
      final url = '${prefix}https://github.com/1736608552/LunaTV-Release/releases/latest';
      HttpClient? client;
      try {
        client = HttpClient()
          ..connectionTimeout = const Duration(seconds: 4)
          ..idleTimeout = const Duration(seconds: 4)
          ..badCertificateCallback = (cert, host, port) => true;
        final req = await client.getUrl(Uri.parse(url));
        req.followRedirects = false;
        req.headers.set(HttpHeaders.userAgentHeader, 'LunaTV');
        req.headers.set(HttpHeaders.acceptHeader, 'text/html,application/xhtml+xml');
        final resp = await req.close().timeout(const Duration(seconds: 6));

        final fromLocation = extractReleaseTag(resp.headers.value(HttpHeaders.locationHeader));
        if (fromLocation != null) {
          DiaryService.add('[Version] 已发布 tag=$fromLocation（${prefix.isEmpty ? "直连" : prefix} 302）');
          return fromLocation;
        }

        if (resp.statusCode == 200) {
          final buffer = <int>[];
          await for (final chunk in resp.timeout(const Duration(seconds: 4))) {
            buffer.addAll(chunk);
            if (buffer.length >= 262144) break;
          }
          final fromHtml = extractReleaseTag(utf8.decode(buffer, allowMalformed: true));
          if (fromHtml != null) {
            DiaryService.add('[Version] 已发布 tag=$fromHtml（${prefix.isEmpty ? "直连" : prefix} 页面）');
            return fromHtml;
          }
        }
      } catch (_) {
        // 单条线路失败不影响后续线路
      } finally {
        client?.close(force: true);
      }
    }
    return null;
  }

  /// 读 changelogs.json 里对应 tag 的更新日志（取不到返回空串）。
  static Future<String> _readChangelogFor(String tag, String currentVersion) async {
    final version = _cleanVersion(tag);
    final ranked = await rankUrlsByPing(_cdnChangelogMirrors);
    for (final mirrorUrl in ranked) {
      try {
        final resp = await http.get(
          Uri.parse(mirrorUrl),
          headers: {'User-Agent': 'Mozilla/5.0 LunaTV/$currentVersion'},
        ).timeout(const Duration(seconds: 3));
        if (resp.statusCode == 200 && resp.body.startsWith('{')) {
          final data = json.decode(resp.body) as Map<String, dynamic>;
          final notes = (data['v$version'] as String?) ?? (data[version] as String?) ?? '';
          if (notes.isNotEmpty) return notes;
        }
      } catch (_) {}
    }
    return '';
  }

  /// 资产是否真的可下载（HEAD，200/206 才算）。
  ///
  /// 这是整条更新链路的**最后一道闸**：无论版本号从哪条通道来（302 探测 / pubspec / API），
  /// 只要这个地址 HEAD 不通过就绝不交给用户 —— 宁可这轮不提示更新，也不能让他点进「下载失败」。
  /// 只试最可能的 3 条线（前两条加速线 + 直连），避免为了校验把首屏拖慢。
  static Future<bool> _urlExists(String rawUrl) async {
    if (rawUrl.isEmpty) return false;
    final candidates = <String>[
      for (final p in githubCdnPrefixes.take(2)) '$p$rawUrl',
      rawUrl,
    ];
    for (final u in candidates) {
      try {
        final resp = await http.head(
          Uri.parse(u),
          headers: const {'User-Agent': 'LunaTV'},
        ).timeout(const Duration(seconds: 4));
        if (resp.statusCode == 200 || resp.statusCode == 206) return true;
      } catch (_) {}
    }
    return false;
  }

  /// 资产存在性校验：该 tag 下当前平台的包是否真的可下载。
  static Future<bool> _assetExists(String tag) async {
    final version = _cleanVersion(tag);
    final fileName = Platform.isWindows
        ? 'LunaTV-PC-v$version-windows-x64.zip'
        : Platform.isIOS
            ? 'LunaTV-Mobile-v$version-unsigned.ipa'
            : 'LunaTV-Mobile-v$version.apk';
    return _urlExists('$githubRepoUrl/releases/download/$tag/$fileName');
  }

  /// 获取当前平台的默认兜底下载文件名与加速 URL
  static Map<String, String> _getFallbackDownloadInfo(String latestVersion) {
    if (Platform.isWindows) {
      final fileName = 'LunaTV-PC-v$latestVersion-windows-x64.zip';
      final rawUrl = '$githubRepoUrl/releases/download/v$latestVersion/$fileName';
      return {
        'name': fileName,
        'url': buildCdnAcceleratedDownloadUrl(rawUrl),
      };
    } else if (Platform.isIOS) {
      final fileName = 'LunaTV-Mobile-v$latestVersion-unsigned.ipa';
      final rawUrl = '$githubRepoUrl/releases/download/v$latestVersion/$fileName';
      return {
        'name': fileName,
        'url': buildCdnAcceleratedDownloadUrl(rawUrl),
      };
    } else {
      final fileName = 'LunaTV-Mobile-v$latestVersion.apk';
      final rawUrl = '$githubRepoUrl/releases/download/v$latestVersion/$fileName';
      return {
        'name': fileName,
        'url': buildCdnAcceleratedDownloadUrl(rawUrl),
      };
    }
  }

  /// 通道 1：通过 GitHub Releases API 获取
  static Future<VersionInfo?> _checkViaGithubApi(String currentVersion) async {
    try {
      final osName = Platform.operatingSystem;
      final targetApiUrl = UserDataService.buildGithubApiUrl(githubApiUrl);
      final response = await http.get(
        Uri.parse(targetApiUrl),
        headers: {
          'Accept': 'application/vnd.github.v3+json',
          'User-Agent': 'LunaTV/$currentVersion ($osName)',
        },
      ).timeout(const Duration(seconds: 4));

      if (response.statusCode == 200) {
        final data = json.decode(response.body) as Map<String, dynamic>;
        final tagName = (data['tag_name'] as String?) ?? '';
        final latestVersion = _cleanVersion(tagName);
        final releaseNotes = (data['body'] as String?) ?? '';

        final assets = data['assets'] as List<dynamic>?;
        final matchedAsset = _matchAssetForPlatform(assets ?? [], latestVersion) ??
            _getFallbackDownloadInfo(latestVersion);
        final downloadUrl = matchedAsset['url'];
        final assetFileName = matchedAsset['name'];

        final releasePageUrl = data['html_url'] as String? ?? getReleaseUrl(latestVersion);

        if (_isNewerVersion(currentVersion, latestVersion)) {
          return VersionInfo(
            currentVersion: currentVersion,
            latestVersion: latestVersion,
            releaseNotes: releaseNotes.isNotEmpty ? releaseNotes : '发现新版本 v$latestVersion，点击立即更新！',
            downloadUrl: downloadUrl,
            assetFileName: assetFileName,
            releasePageUrl: releasePageUrl,
          );
        }
      }
    } catch (e) {
      debugPrint('[VersionService] GitHub API channel failed, trying CDN fallback: $e');
    }
    return null;
  }

  /// 通道 2：并发 Ping 测速多个全球加速 CDN，优先读取 pubspec.yaml 获取准确版本号，再补充匹配更新日志
  static Future<VersionInfo?> _checkViaCdnMirrors(String currentVersion) async {
    String latestVersion = '';
    final preferredPrefix = UserDataService.getPreferredGithubCdnPrefix();

    // 2.0 事实来源优先：/releases/latest 只在 Release 真实存在时才 302。
    //     pubspec.yaml 只是「代码版本」—— tag 推上去后 CI 还要构建 6~10 分钟才产出 Release，
    //     窗口期内用 pubspec 拼出来的 download 地址必然 404，用户侧就是「提示能更新、点了装不上」。
    var publishedTag = await _probePublishedTag(preferredPrefix);
    if (publishedTag != null && !isNumericReleaseTag(publishedTag)) {
      // `releases/tag/latest` 之类的导航链接会被正则捞到，必须再挡一道。
      DiaryService.add('[Version] 忽略非版本 tag: $publishedTag');
      publishedTag = null;
    }
    if (publishedTag != null) {
      final publishedVersion = _cleanVersion(publishedTag);
      if (!_isNewerVersion(currentVersion, publishedVersion)) return null;
      final notes = await _readChangelogFor(publishedTag, currentVersion);
      final fallback = _getFallbackDownloadInfo(publishedVersion);
      DiaryService.add('[Version] CDN 通道命中已发布 $publishedTag');
      return VersionInfo(
        currentVersion: currentVersion,
        latestVersion: publishedVersion,
        releaseNotes:
            notes.isNotEmpty ? notes : '发现全新版本 v$publishedVersion，点击下方按钮立即下载安装更新！',
        downloadUrl: fallback['url'],
        assetFileName: fallback['name'],
        releasePageUrl: getReleaseUrl(publishedVersion),
      );
    }

    final ranked = await rankUrlsByPing(_cdnPubspecMirrors);
    final preferredRawPubspec = preferredPrefix != null
        ? '${preferredPrefix}https://raw.githubusercontent.com/1736608552/223344/main/pubspec.yaml'
        : null;
    final rankedPubspecMirrors = preferredRawPubspec != null
        ? [preferredRawPubspec, ...ranked.where((u) => u != preferredRawPubspec)]
        : ranked;

    // 2.1 优先按 Ping 延迟从低到高通过 pubspec.yaml 获取最新版本号（每次发版必更新）
    for (final mirrorUrl in rankedPubspecMirrors) {
      try {
        final response = await http.get(
          Uri.parse(mirrorUrl),
          headers: {
            'User-Agent': 'Mozilla/5.0 LunaTV/$currentVersion',
          },
        ).timeout(const Duration(seconds: 3));

        if (response.statusCode == 200 && response.body.contains('version:')) {
          for (final line in response.body.split('\n')) {
            final trimmed = line.trim();
            if (trimmed.startsWith('version:')) {
              latestVersion = _cleanVersion(trimmed.substring('version:'.length).trim());
              break;
            }
          }
          if (latestVersion.isNotEmpty) break;
        }
      } catch (_) {}
    }

    if (latestVersion.isNotEmpty) {
      if (!_isNewerVersion(currentVersion, latestVersion)) return null;
      // 降级路径：探测不到已发布 tag 时，pubspec 只能当候选，必须验证资产真的能取到，
      // 否则宁可不提示更新（把「提示了装不上」变成「这次不提示」）。
      if (!await _assetExists('v$latestVersion')) {
        DiaryService.add('[Version] pubspec v$latestVersion 的资产不存在（Release 未发布），放弃候选');
        return null;
      }

      // 并发 Ping 测速更新日志镜像，匹配当前最新版本说明
      String notes = '';
      final rankedChangelogMirrors = await rankUrlsByPing(_cdnChangelogMirrors);
      for (final mirrorUrl in rankedChangelogMirrors) {
        try {
          final response = await http.get(
            Uri.parse(mirrorUrl),
            headers: {'User-Agent': 'Mozilla/5.0 LunaTV/$currentVersion'},
          ).timeout(const Duration(seconds: 3));
          if (response.statusCode == 200 && response.body.startsWith('{')) {
            final data = json.decode(response.body) as Map<String, dynamic>;
            notes = (data['v$latestVersion'] as String?) ??
                (data[latestVersion] as String?) ??
                '';
            break;
          }
        } catch (_) {}
      }

      final fallback = _getFallbackDownloadInfo(latestVersion);
      return VersionInfo(
        currentVersion: currentVersion,
        latestVersion: latestVersion,
        releaseNotes: notes.isNotEmpty ? notes : '发现全新版本 v$latestVersion，点击下方按钮立即下载安装更新！',
        downloadUrl: fallback['url'],
        assetFileName: fallback['name'],
        releasePageUrl: getReleaseUrl(latestVersion),
      );
    }

    // 2.2 兜底：若 pubspec.yaml 镜像全部失败，并发 Ping 测速 changelogs.json 镜像
    final rankedChangelogMirrors = await rankUrlsByPing(_cdnChangelogMirrors);
    for (final mirrorUrl in rankedChangelogMirrors) {
      try {
        final response = await http.get(
          Uri.parse(mirrorUrl),
          headers: {
            'User-Agent': 'Mozilla/5.0 LunaTV/$currentVersion',
          },
        ).timeout(const Duration(seconds: 3));

        if (response.statusCode == 200 && response.body.startsWith('{')) {
          final data = json.decode(response.body) as Map<String, dynamic>;
          if (data.isNotEmpty) {
            final firstTag = data.keys.first;
            final tagVersion = _cleanVersion(firstTag);
            final notes = (data[firstTag] as String?) ?? '';

            if (tagVersion.isNotEmpty && _isNewerVersion(currentVersion, tagVersion)) {
              final fallback = _getFallbackDownloadInfo(tagVersion);
              return VersionInfo(
                currentVersion: currentVersion,
                latestVersion: tagVersion,
                releaseNotes: notes.isNotEmpty ? notes : '发现全新版本 v$tagVersion，点击立即下载安装！',
                downloadUrl: fallback['url'],
                assetFileName: fallback['name'],
                releasePageUrl: getReleaseUrl(tagVersion),
              );
            }
            if (tagVersion.isNotEmpty) return null;
          }
        }
      } catch (_) {}
    }
    return null;
  }

  /// 获取 GitHub Release 页面 URL
  static String getReleaseUrl(String version) {
    return '$githubRepoUrl/releases/tag/v$version';
  }

  /// 剥离版本号前缀与后缀
  static String _cleanVersion(String v) {
    var s = v.trim();
    if (s.startsWith('v') || s.startsWith('V')) s = s.substring(1);
    if (s.contains('+')) s = s.split('+')[0];
    if (s.contains('-')) s = s.split('-')[0];
    return s.trim();
  }

  /// 安全 SemVer 比较版本号
  static bool _isNewerVersion(String current, String latest) {
    try {
      final cClean = _cleanVersion(current);
      final lClean = _cleanVersion(latest);

      if (cClean.isEmpty || lClean.isEmpty) return false;

      final cParts = cClean.split('.').map((p) => int.tryParse(p) ?? 0).toList();
      final lParts = lClean.split('.').map((p) => int.tryParse(p) ?? 0).toList();

      final maxLen = cParts.length > lParts.length ? cParts.length : lParts.length;
      for (int i = 0; i < maxLen; i++) {
        final c = i < cParts.length ? cParts[i] : 0;
        final l = i < lParts.length ? lParts[i] : 0;
        if (l > c) return true;
        if (l < c) return false;
      }
      return false;
    } catch (e) {
      return false;
    }
  }

  /// 标记用户已忽略某个版本
  static Future<void> dismissVersion(String version) async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(_dismissedVersionKey, version);
  }

  /// 清除忽略记录
  static Future<void> clearDismissedVersion() async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.remove(_dismissedVersionKey);
  }
}

class VersionInfo {
  final String currentVersion;
  final String latestVersion;
  final String releaseNotes;
  final String? downloadUrl;
  final String? releasePageUrl;
  final String? assetFileName;

  // 保持向后兼容：历史代码读取 apkDownloadUrl 依然有效
  String? get apkDownloadUrl => downloadUrl;

  VersionInfo({
    required this.currentVersion,
    required this.latestVersion,
    required this.releaseNotes,
    String? downloadUrl,
    String? apkDownloadUrl,
    this.releasePageUrl,
    this.assetFileName,
  }) : downloadUrl = downloadUrl ?? apkDownloadUrl;
}
