# 实施方案：DoH 双端对齐 + 剧集/电影/动漫/综艺搜源严禁混入短剧源

> 基线分支：`origin/main` (`v2.9.47`, `31b2eae`)  
> 工作分支：`work/doh-shortdrama-align`

## 一、目标与约束

1. **DoH 功能双端对齐（各取好处）**
   - **手机端取 TV 端之长**：
     - 1.5s 快速 DoH bootstrap 超时（原 2.5s）。
     - **60 秒失败熔断**：一次超时/失败/空 Answer 后 60s 内直接走系统 DNS，防止多源首搜串行卡死；解析成功立即清除熔断。
     - **多 IP 返回与依次试连**：`DohService.resolveHostAll` 返回全部 IPv4 列表，`main.dart` 的 `connectionFactory` 按序尝试各个 IP（5s 超时 + 保留原域名 SNI），全部失败再回退域名直连（8s 超时）。
     - **补齐 Android 原生图片通道**：新增 `MobileDohDns.kt` 供 `ImageHttpChannel.kt` 使用，读取 Flutter SharedPreferences（`flutter.doh_enabled` / `flutter.doh_provider`），同样具备 5 分钟缓存、1.5s bootstrap、60s 熔断、多 IP 返回。
   - **TV 端取手机端之长（全链路覆盖）**：
     - 保留 `DohDns.kt` 现有 1.5s bootstrap、60s 熔断、多 IP 返回及默认关闭策略（不给裸网盒开箱增加额外 DNS 往返开销）。
     - 在 `MediaHttp.kt` 提供复用的衍生客户端/辅助请求方法，补齐此前走系统 DNS 的常规链路：
       - `SeleneApplication.kt`（Coil 图片加载 `OkHttpClient` 挂载 `.dns(DohDns)`）
       - `MasterPlaylist.kt`（派生自 `MediaHttp.httpClient.newBuilder()`）
       - `FastStreamProxy.kt`（分片拉取与字节拉取切至 `MediaHttp.httpClient` 衍生客户端，保留 301/302/307/308 手动重定向与 API 23 兼容逻辑）
       - `ApiService.kt`、`AuthHelper.kt`、`DoubanService.kt`、`TmdbService.kt`、`BangumiService.kt`、`SubscriptionService.kt`、`LiveService.kt`、`IntroSkipService.kt`（将裸 `HttpURLConnection` 迁至 `MediaHttp.httpClient` 衍生调用，既走 `DohDns` 又复用连接池与 trust-all）。

2. **剧集/电影/动漫/综艺搜源严禁混入短剧源（双端零误杀）**
   - **吸取 `v2.9.41` 教训**：绝不对 `class` / `classType` 题材串做 `contains("短剧")` 宽匹配，绝不对源站 `name` 做 `contains("短剧")` 宽匹配，不改变 `SearchResult.generateAggregateKey()` 的正常影视聚合口径。
   - **双端统一精准判定口径**：
     - **资源站级别 (`isShortDramaResource`)**：`key`（小写）为 `hongguo` / `shortdrama` / `__shortdrama__` / `duanju`，或 `from`（小写）为 `shortdrama` / `hongguo`，或 `name` 精确为 `精品短剧`/`红果短剧`/`番茄短剧`/`红果`/`短剧` 或以 `短剧` 结尾且不含 `影视`/`综合`/`电影`/`电视`/`剧集`/`动漫`/`综艺`。
     - **结果条目级别 (`isShortDramaResult`)**：满足以下任一精确条件（仅看 `source`/`sourceName`/`typeName`，**不看 `class`/`classType`**）：
       1. `source`（小写）属于 `{"hongguo", "shortdrama", "__shortdrama__", "duanju"}`；
       2. `sourceName` 精确属于 `{"精品短剧", "红果短剧", "番茄短剧", "红果", "短剧"}`，或以 `短剧` 结尾且不含 `影视`/`综合`/`电影`/`电视`/`剧集`/`动漫`/`综艺`；
       3. `typeName`（trim 后）精确等于 `"短剧"` 或以 `"短剧"` 结尾（如 `"微短剧"`、`"精品短剧"`、`"爽文短剧"`、`"抖音短剧"`、`"快手短剧"` 等）。
   - **TV 端隔离点**：
     - `SearchService.startSearch(query, includeShortDrama = true)`：默认 `true`（供全部搜索页使用）；`DetailScreen.kt` 常规影视详情页调用时传 `includeShortDrama = false`，不启动红果短剧请求并在 `localSearch` 跳过 `isShortDramaResource`。
     - `DetailScreen.kt`（非短剧入口）：`accept(result)`、`/api/search` 批量摄入、`DetailEntry.SearchAggregate` 均过滤 `!result.isShortDramaEntry`；`DetailSourceResolver.historyVotePool` 亦排除短剧源参与常规片投票。
   - **手机端隔离点**：
     - `SearchService.searchStream(query, excludeShortDrama = false)`：常规影片搜源传入 `excludeShortDrama = true`，跳过 `isShortDramaResource` 并过滤短剧结果条目。
     - `SearchResultRanker.pickPlayableSources(..., excludeShortDrama = false)`：当 `excludeShortDrama = true` 时前置剔除短剧结果条目。
     - `player_screen.dart` `_loadSources`：非短剧入口下，过滤掉 `applyBatch` 的短剧条目、`searchStream` 跳过短剧源、`pickPlayableSources` 传 `excludeShortDrama: true`。
     - `search_result_agg_grid.dart`：全部搜索页聚合分组时，对短剧条目（含 CMS `typeName` 以 `短剧` 结尾的条目）均追加 `#sd` 后缀单独成卡，防止同名短剧混入普通影视聚合卡的 `originalResults`。

## 二、验证计划

1. 为手机端编写纯 Dart 回归测试（DoH 60s 熔断/多 IP/缓存 + `SearchResultRanker` 短剧源隔离）。
2. 为 TV 端编写 JUnit 单元测试（`DohDns` 熔断/多 IP + `SourceFilter` 常规影视拒绝短剧源且不误杀含题材串的综合站结果）。
3. 本地运行 Python 词法括号闭合校验 + 静态审计，并同步维护 `.github/workflows/verify.yml`（如有新增 TV 测试类需加入白名单）。
