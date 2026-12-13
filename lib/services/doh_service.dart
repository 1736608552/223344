import 'dart:convert';
import 'dart:io';

import 'user_data_service.dart';

class DohProviderInfo {
  final String id;
  final String name;
  final String endpoint;

  const DohProviderInfo({
    required this.id,
    required this.name,
    required this.endpoint,
  });
}

class DohService {
  static const List<DohProviderInfo> providers = [
    DohProviderInfo(
      id: 'ali',
      name: '阿里云 DNS (国内推荐)',
      endpoint: 'https://dns.alidns.com/resolve',
    ),
    DohProviderInfo(
      id: 'dnspod',
      name: '腾讯云 DNSPod (国内推荐)',
      endpoint: 'https://doh.pub/resolve',
    ),
    DohProviderInfo(
      id: '360',
      name: '360 安全 DNS',
      endpoint: 'https://doh.360.cn/resolve',
    ),
    DohProviderInfo(
      id: 'cloudflare',
      name: 'Cloudflare DNS',
      endpoint: 'https://cloudflare-dns.com/dns-query',
    ),
    DohProviderInfo(
      id: 'google',
      name: 'Google DNS',
      endpoint: 'https://dns.google/resolve',
    ),
  ];

  static DohProviderInfo getProvider(String? id) {
    return providers.firstWhere(
      (p) => p.id == id,
      orElse: () => providers.first,
    );
  }

  static final Set<String> _endpointHosts = {
    'dns.alidns.com',
    'doh.pub',
    'doh.360.cn',
    'cloudflare-dns.com',
    'dns.google',
  };

  /// 短剧相关域名（字节系 CDN / 红果 / 番茄短剧）：直接走系统 DNS，不绕 DoH
  static const List<String> _shortDramaBypassSuffixes = [
    'hongguoduanju.com',
    'fanqienovel.com',
    'fanqieapi.com',
    'zjcdn.com',
    'douyinvod.com',
    'bytecdntp.com',
    'bytetos.com',
    'ibytedtos.com',
    'pstatp.com',
    'snssdk.com',
    'byteimg.com',
    'douyinpic.com',
    'douyinstatic.com',
  ];

  static bool isDohEndpointHost(String host) {
    return _endpointHosts.contains(host.toLowerCase());
  }

  /// 判断请求 URI 是否属于短剧链路（短剧直连域名或后端 /api/shortdrama 接口）
  static bool isShortDramaBypassUri(Uri uri) {
    final h = uri.host.toLowerCase();
    for (final suffix in _shortDramaBypassSuffixes) {
      if (h == suffix || h.endsWith('.$suffix')) {
        return true;
      }
    }
    final path = uri.path.toLowerCase();
    if (path.contains('/api/shortdrama')) {
      return true;
    }
    return false;
  }

  static final Map<String, _CacheEntry> _cache = {};
  static const Duration _cacheTtl = Duration(minutes: 5);

  static void clearCache() {
    _cache.clear();
  }

  static Future<String?> resolveHost(String host) async {
    if (!UserDataService.getDohEnabledSync()) return null;
    final h = host.toLowerCase();
    for (final suffix in _shortDramaBypassSuffixes) {
      if (h == suffix || h.endsWith('.$suffix')) return null;
    }
    if (host == 'localhost' ||
        host == '127.0.0.1' ||
        RegExp(r'^\d+\.\d+\.\d+\.\d+$').hasMatch(host) ||
        host.contains(':')) {
      return null;
    }

    final provider = getProvider(UserDataService.getDohProviderSync());
    final key = '${provider.id}:$host';
    final cached = _cache[key];
    final now = DateTime.now();
    if (cached != null && now.isBefore(cached.expireAt)) {
      return cached.ip;
    }

    final client = HttpClient()
      ..connectionTimeout = const Duration(milliseconds: 2500);
    try {
      final uri = Uri.parse('${provider.endpoint}?name=$host&type=A');
      final req = await client.getUrl(uri);
      req.headers.set('Accept', 'application/dns-json');
      final resp = await req.close().timeout(const Duration(milliseconds: 2500));
      if (resp.statusCode != 200) return null;
      final body = await resp.transform(utf8.decoder).join();
      if (body.isEmpty) return null;
      final jsonMap = jsonDecode(body);
      if (jsonMap is! Map<String, dynamic>) return null;
      final answers = jsonMap['Answer'];
      if (answers is! List) return null;
      for (final item in answers) {
        if (item is Map && item['type'] == 1) {
          final ip = (item['data'] ?? '').toString().trim();
          if (ip.isNotEmpty) {
            _cache[key] = _CacheEntry(ip: ip, expireAt: now.add(_cacheTtl));
            return ip;
          }
        }
      }
      return null;
    } catch (_) {
      return null;
    } finally {
      client.close(force: true);
    }
  }
}

class _CacheEntry {
  final String ip;
  final DateTime expireAt;
  _CacheEntry({required this.ip, required this.expireAt});
}
