# 执行记录（Execution Log）

> 分支：`work/doh-shortdrama-align`（基于 `origin/main` `v2.9.47` `31b2eae`）

## 已完成步骤

1. **规划落盘**：写入 `artifacts/superpowers/plan.md`
2. **手机端 + Android 原生 DoH 对齐**：
   - `lib/services/doh_core.dart`（新增纯 Dart 内核）：1.5s bootstrap 超时、60 秒失败熔断（`_coolDownUntil`）、返回全部 IPv4 列表、5 分钟缓存。
   - `lib/services/doh_service.dart`：委托 `DohCore`，保持对外 API 兼容并新增 `resolveHostAll`。
   - `lib/main.dart`：`_AllowBadCertsOverrides` 使用 `DohService.resolveHostAll`，按序尝试多 IP 建连（5s 超时 + 保留原域名 SNI），全部失败回退系统域名直连（8s 超时）。
   - `android/app/src/main/kotlin/com/example/lunatv/MobileDohDns.kt`（新建）：为原生 OkHttp 图片通道提供读取 `FlutterSharedPreferences` 的 DoH 解析（5 分钟缓存、1.5s 超时、60 秒熔断、多 IP 返回）。
   - `android/app/src/main/kotlin/com/example/lunatv/ImageHttpChannel.kt` 与 `MainActivity.kt`：注入应用上下文并挂载 `MobileDohDns`。
3. **TV 端 DoH 全链路补齐**：
   - `tv/.../service/MediaHttp.kt`：新增 `newClient(...)` 与 `httpGet(...)` 复用衍生客户端与连接池。
   - `tv/.../SeleneApplication.kt`：Coil 图片客户端挂载 `.dns(DohDns)`。
   - `tv/.../service/MasterPlaylist.kt`：切至 `MediaHttp.newClient(...)`。
   - `tv/.../proxy/FastStreamProxy.kt`：切片拉取与清单下载切至 `MediaHttp.newClient(..., followRedirects = false)`。
   - `tv/.../service/ApiService.kt`、`AuthHelper.kt`、`LiveService.kt`、`SubscriptionService.kt`、`IntroSkipService.kt`、`TmdbService.kt`、`BangumiService.kt`、`DoubanService.kt`：全部迁移至 `MediaHttp`，覆盖常规 HTTP 与重定向链路。
4. **双端常规影片（剧集/电影/动漫/综艺）搜源短剧隔离**：
   - TV 端：`tv/.../model/SearchResult.kt`（`isShortDramaResource`、`isStrictShortDramaSource`）、`SearchService.kt`（`includeShortDrama` 控制）、`DetailSourceResolver.kt`、`DetailScreen.kt`。
   - 手机端：`lib/utils/short_drama_filter.dart`、`lib/services/search_service.dart`、`lib/services/search_result_ranker.dart`、`lib/screens/player_screen.dart`、`lib/models/aggregated_search_result.dart`、`lib/widgets/search_result_agg_grid.dart`。
5. **回归测试与验证脚本**：
   - `tool/doh_and_shortdrama_probe.dart`
   - `tv/app/src/test/java/org/moontechlab/selenetv/screen/detail/ShortDramaIsolationTest.kt`
   - `.github/workflows/verify.yml`：接入新探针与 `ShortDramaIsolationTest:4` 白名单。

## 本地验证结果

- `python3 .git/hooks/pre-commit`：通过（全部改动 Kotlin 文件词法 AST 闭合审查 100% 通过）
- `python3 tool/tv_api_level_probe.py --self-test && python3 tool/tv_api_level_probe.py --verbose`：12/12 self-test 通过，174 个源文件扫描 0 处 FAIL
- 全量 30 个修改/新增 `.dart` / `.kt` 文件括号引号闭合检查：30/30 通过
- 本机未安装 Dart/Flutter/JDK/Android SDK，Dart 运行测试与 Kotlin Gradle 编译/单测待推送至 `verify/**` 由 GitHub Actions 执行。
