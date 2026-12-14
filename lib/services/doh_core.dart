import 'dart:convert';
import 'dart:io';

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

/// 纯 Dart DoH 解析与熔断内核（无 Flutter/SharedPreferences 依赖，支持独立探针回归）。
class DohCore {
  DohCore._();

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
  static const Duration cacheTtl = Duration(minutes: 5);
  static const Duration dohTimeout = Duration(milliseconds: 1500);
  static const Duration coolDownDuration = Duration(seconds: 60);
  static DateTime? _coolDownUntil;

  static void clearCache() {
    _cache.clear();
    _coolDownUntil = null;
  }

  /// 是否当前处于 60s 失败熔断期（可注入时间以便测试）。
  static bool isInCoolDown({DateTime? now}) {
    final t = now ?? DateTime.now();
    return _coolDownUntil != null && t.isBefore(_coolDownUntil!);
  }

  /// 解析域名对应的全部 IPv4 地址；支持失败熔断与 5 分钟缓存。
  static Future<List<String>> resolveHostAll(
    String host, {
    required bool enabled,
    required String providerId,
    DateTime? nowOverride,
    Future<List<String>> Function(DohProviderInfo provider, String host)?
        fetcherOverride,
  }) async {
    if (!enabled) return const [];
    if (host == 'localhost' ||
        host == '127.0.0.1' ||
        RegExp(r'^\d+\.\d+\.\d+\.\d+$').hasMatch(host) ||
        host.contains(':')) {
      return const [];
    }

    final provider = getProvider(providerId);
    final key = '${provider.id}:$host';
    final now = nowOverride ?? DateTime.now();
    final cached = _cache[key];
    if (cached != null && now.isBefore(cached.expireAt) && cached.ips.isNotEmpty) {
      return cached.ips;
    }

    if (_coolDownUntil != null && now.isBefore(_coolDownUntil!)) {
      return const [];
    }

    try {
      final ips = fetcherOverride != null
          ? await fetcherOverride(provider, host)
          : await _queryDoh(provider, host);
      if (ips.isNotEmpty) {
        final frozen = List<String>.unmodifiable(ips);
        _cache[key] = _CacheEntry(ips: frozen, expireAt: now.add(cacheTtl));
        _coolDownUntil = null;
        return frozen;
      }
    } catch (_) {
      // 落入下方熔断
    }

    _coolDownUntil = now.add(coolDownDuration);
    return const [];
  }

  static Future<List<String>> _queryDoh(
    DohProviderInfo provider,
    String host,
  ) async {
    final client = HttpClient()..connectionTimeout = dohTimeout;
    try {
      final uri = Uri.parse('${provider.endpoint}?name=$host&type=A');
      final req = await client.getUrl(uri).timeout(dohTimeout);
      req.headers.set('Accept', 'application/dns-json');
      final resp = await req.close().timeout(dohTimeout);
      if (resp.statusCode != 200) return const [];
      final body = await resp.transform(utf8.decoder).join().timeout(dohTimeout);
      if (body.isEmpty) return const [];
      final jsonMap = jsonDecode(body);
      if (jsonMap is! Map<String, dynamic>) return const [];
      final answers = jsonMap['Answer'];
      if (answers is! List) return const [];
      final ips = <String>[];
      for (final item in answers) {
        if (item is Map && item['type'] == 1) {
          final ip = (item['data'] ?? '').toString().trim();
          if (ip.isNotEmpty && !ips.contains(ip)) {
            ips.add(ip);
          }
        }
      }
      return ips;
    } finally {
      client.close(force: true);
    }
  }
}

class _CacheEntry {
  final List<String> ips;
  final DateTime expireAt;
  _CacheEntry({required this.ips, required this.expireAt});
}
