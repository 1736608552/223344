import 'doh_core.dart';
import 'user_data_service.dart';

export 'doh_core.dart' show DohProviderInfo;

class DohService {
  static List<DohProviderInfo> get providers => DohCore.providers;

  static DohProviderInfo getProvider(String? id) => DohCore.getProvider(id);

  static bool isDohEndpointHost(String host) => DohCore.isDohEndpointHost(host);

  static void clearCache() => DohCore.clearCache();

  static Future<List<String>> resolveHostAll(String host) {
    return DohCore.resolveHostAll(
      host,
      enabled: UserDataService.getDohEnabledSync(),
      providerId: UserDataService.getDohProviderSync(),
    );
  }

  static Future<String?> resolveHost(String host) async {
    final ips = await resolveHostAll(host);
    return ips.isNotEmpty ? ips.first : null;
  }
}
