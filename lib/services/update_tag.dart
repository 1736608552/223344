/// Release tag 解析（纯 dart:core，零 Flutter 依赖）。
///
/// 为什么单独成文件：
/// `/releases/latest` 只在 Release **真实存在**时才 302，`Location` 里带 tag 页地址；
/// 个别加速线（gh-proxy.com 之类）不返回 302，而是 200 直接把 tag 页 HTML 回下来。
/// 两条路径都要能把 tag 挖出来，而这段逻辑是「更新能不能装上」的总闸门，
/// 必须能被 `dart run tool/update_tag_probe.dart` 直接回归（不能拖进 flutter 依赖树）。
///
/// 反面教材（v2.9.0–v2.9.3）：拿 `pubspec.yaml@main` 的 `version:` 当最新版本直接拼
/// `releases/download/vX/...`。tag 推上去到 Release 产出之间有 6~10 分钟的窗口，
/// 窗口期内所有资产都是 404 —— 用户看到的是「提示有新版本、点了下载一直失败」。
library;

/// `/releases/tag/<这里>`，要求版本段以数字开头，避免把 `releases/tag/latest`
/// 这类导航链接当成版本号。
final RegExp _releaseTagPattern =
    RegExp(r'/releases/tag/([vV]?[0-9][0-9A-Za-z.+-]*)');

/// 从 URL / HTML 片段里取出 Release tag；取不到返回 null。
///
/// 例：
/// - `https://github.com/o/r/releases/tag/v2.9.2`                      → `v2.9.2`
/// - `https://ghfast.top/https://github.com/o/r/releases/tag/v2.9.2`   → `v2.9.2`
/// - `<a href="/o/r/releases/tag/v2.9.2">`                            → `v2.9.2`
String? extractReleaseTag(String? text) {
  if (text == null || text.isEmpty) return null;
  final match = _releaseTagPattern.firstMatch(text);
  if (match == null) return null;
  var tag = match.group(1) ?? '';
  // 正则的字符类不含引号/斜杠，但 HTML 里紧跟 `"` 的情况仍在，统一剥一遍更稳。
  while (tag.isNotEmpty) {
    final last = tag[tag.length - 1];
    if (last == '/' || last == '"' || last == "'") {
      tag = tag.substring(0, tag.length - 1);
    } else {
      break;
    }
  }
  return tag.isEmpty ? null : tag;
}

/// 是否是「可用的版本 tag」：去掉前导 v 后每段都是纯数字。
bool isNumericReleaseTag(String? tag) {
  if (tag == null || tag.isEmpty) return false;
  final core = tag
      .trim()
      .replaceFirst(RegExp(r'^[vV]'), '')
      .split('+')
      .first
      .split('-')
      .first
      .trim();
  if (core.isEmpty) return false;
  for (final part in core.split('.')) {
    if (part.isEmpty || int.tryParse(part) == null) return false;
  }
  return true;
}
