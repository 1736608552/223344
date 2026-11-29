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

  static bool isDohEndpointHost(String host) {
    return _endpointHosts.contains(host.toLowerCase());
  }

  static final Map<String, _CacheEntry> _cache = {};
  static const Duration _cacheTtl = Duration(minutes: 5);

  static void clearCache() {
    _cache.clear();
  }

  static Future<String?> resolveHost(String host) async {
    if (!UserDataService.getDohEnabledSync()) return null;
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
