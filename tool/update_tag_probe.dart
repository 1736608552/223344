// v2.9.4 回归：更新链路「版本来源」判定。
//
// 事故背景（用户侧原话：「tv 端怎么不能更新到 2.9.2」）：
//   更新检查走 CDN 分支时，拿 pubspec.yaml@main 的 version 当最新版本，直接拼
//   releases/download/v$它/...。但 pubspec 是**代码版本**：tag 推上去后 CI 还要跑
//   6~10 分钟才产出 Release，窗口期内资产全部 404；而且这条分支一旦读到 pubspec
//   就短路返回，永远不回退真实的 GitHub API。表现就是「提示有新版本、点了装不上」。
//
// 修复后的硬规则：/releases/latest 的 302 Location 是**唯一事实来源**，pubspec 只能当
// 探测不到时的降级候选，且必须通过资产存在性校验。本探针只测纯解析层（离线、确定性）。
//
// 运行：dart run tool/update_tag_probe.dart
import 'dart:io';

import '../lib/services/update_tag.dart';

int _pass = 0, _fail = 0;
void _log(String s) => stderr.writeln(s);

void _check(String name, bool ok, String detail) {
  if (ok) {
    _pass++;
    _log('  PASS  $name  ($detail)');
  } else {
    _fail++;
    _log('  FAIL  $name  ($detail)');
  }
}

void main() {
  _log('== Release tag 解析 ==');

  const direct = 'https://github.com/1736608552/LunaTV-Release/releases/tag/v2.9.2';
  _check('A1. 直连 302 Location', extractReleaseTag(direct) == 'v2.9.2', '${extractReleaseTag(direct)}');

  const proxied =
      'https://ghfast.top/https://github.com/1736608552/LunaTV-Release/releases/tag/v2.9.3';
  _check('A2. 加速线 302 Location（双层 URL）', extractReleaseTag(proxied) == 'v2.9.3', '${extractReleaseTag(proxied)}');

  const ghProxyHtml =
      '<html><head><title>Release v2.9.2</title></head>'
      '<body><a href="/1736608552/LunaTV-Release/releases/tag/v2.9.2">v2.9.2</a></body></html>';
  _check('A3. gh-proxy 200 HTML 正文', extractReleaseTag(ghProxyHtml) == 'v2.9.2', '${extractReleaseTag(ghProxyHtml)}');

  const withQuote = 'href="/o/r/releases/tag/v2.9.2"';
  _check('A4. 尾随引号剥离', extractReleaseTag(withQuote) == 'v2.9.2', '${extractReleaseTag(withQuote)}');

  const noPrefix = 'https://github.com/o/r/releases/tag/2.9.2';
  _check('A5. 无 v 前缀也接受', extractReleaseTag(noPrefix) == '2.9.2', '${extractReleaseTag(noPrefix)}');

  _log('== 误命中防护 ==');

  _check('B1. 非 tag 页面拒绝', extractReleaseTag('https://github.com/o/r/releases') == null, 'null');
  _check('B2. 导航链接 latest 拒绝', extractReleaseTag('https://github.com/o/r/releases/tag/latest') == null, 'null');
  _check('B3. null 安全', extractReleaseTag(null) == null, 'null');
  _check('B4. 空串安全', extractReleaseTag('') == null, 'null');
  _check(
    'B5. 文档链接里的 releases/tag/ 不带数字时拒绝',
    extractReleaseTag('https://docs.example.com/api/releases/tag/{tag}') == null,
    'null',
  );

  _log('== 版本 tag 合法性 ==');

  _check('C1. v2.9.2 合法', isNumericReleaseTag('v2.9.2'), 'true');
  _check('C2. 2.9.2+20930 合法', isNumericReleaseTag('2.9.2+20930'), 'true');
  _check('C3. 2.9.2-car 合法', isNumericReleaseTag('2.9.2-car'), 'true');
  _check('C4. latest 非法', !isNumericReleaseTag('latest'), 'false');
  _check('C5. 空串非法', !isNumericReleaseTag(''), 'false');
  _check('C6. null 非法', !isNumericReleaseTag(null), 'false');

  _log('\npassed=$_pass failed=$_fail');
  exit(_fail == 0 ? 0 : 1);
}
