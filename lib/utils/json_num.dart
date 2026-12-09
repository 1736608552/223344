// lib/utils/json_num.dart
//
// 采集站（maccms）JSON 里的数字字段并不总是 num。
//
// 实测（2026-12-09，api.guangsuapi.com / ?ac=videolist）：
//   {"code":1,"page":"1","pagecount":126,"limit":"20","total":2510,"list":[...]}
//   page / limit 是**字符串**，pagecount / total 是整数 —— 同一个响应里两种写法。
//   而同一个站点的 ?ac=list 返回的是 {"page":1,...,"limit":"20"}（page 又是整数）。
//
// 旧代码：
//   page: (json['page'] as num?)?.toInt() ?? 1
// 字符串 `"1" as num?` 直接抛 TypeError（`as T?` 只放过 null，不放过别的类型），
//   _fetchPage 抛异常 → _loadPage 的 catch 把结果置 null →
//   界面显示「加载失败 (源 API 错误 / 网络不通)」。
//   特征：**分类能出来（?ac=list 的 page 恰好是整数），一选分类就报错**。
//
// 这里统一成宽松取整，接受：
//   int / double / 数字字符串 / 带空格或千分位的字符串（"1 234" / "1,234"）/
//   带单位的字符串（"20 集" / "第1页"）/ bool / null。
// 取不到数字时用调用方给的 fallback，绝不抛异常。

/// 宽松取整。取不到数字时返回 [fallback]，不抛异常。
int jsonInt(dynamic value, {int fallback = 0}) {
  if (value == null) return fallback;
  if (value is int) return value;
  if (value is num) {
    if (value.isNaN || value.isInfinite) return fallback;
    return value.toInt();
  }
  if (value is bool) return value ? 1 : 0;

  final raw = value.toString().trim();
  if (raw.isEmpty) return fallback;

  // 纯数字（含正负号）优先，走 int 解析，避免 double 大数精度丢失
  final direct = int.tryParse(raw);
  if (direct != null) return direct;

  // "1,234" / "1 234" / " 20 " 这类先去掉分隔符
  final cleaned = raw.replaceAll(RegExp(r'[,\s_]'), '');
  final cleanedInt = int.tryParse(cleaned);
  if (cleanedInt != null) return cleanedInt;

  // "20集" / "第1页" / "1.0" 这类取出第一段数字
  final match = RegExp(r'-?\d+(?:\.\d+)?').firstMatch(cleaned);
  if (match == null) return fallback;
  final parsed = double.tryParse(match.group(0)!);
  if (parsed == null || parsed.isNaN || parsed.isInfinite) return fallback;
  return parsed.toInt();
}

/// 宽松取浮点，规则同 [jsonInt]。
double jsonDouble(dynamic value, {double fallback = 0}) {
  if (value == null) return fallback;
  if (value is double) return value;
  if (value is num) {
    if (value.isNaN || value.isInfinite) return fallback;
    return value.toDouble();
  }
  if (value is bool) return value ? 1 : 0;

  final raw = value.toString().trim();
  if (raw.isEmpty) return fallback;

  final direct = double.tryParse(raw);
  if (direct != null) return direct;

  final cleaned = raw.replaceAll(RegExp(r'[,\s_]'), '');
  final cleanedDouble = double.tryParse(cleaned);
  if (cleanedDouble != null) return cleanedDouble;

  final match = RegExp(r'-?\d+(?:\.\d+)?').firstMatch(cleaned);
  if (match == null) return fallback;
  return double.tryParse(match.group(0)!) ?? fallback;
}

/// 宽松取字符串：null → ''，其它走 toString 并 trim。
String jsonStr(dynamic value, {String fallback = ''}) {
  if (value == null) return fallback;
  final s = value.toString().trim();
  return s.isEmpty ? fallback : s;
}
