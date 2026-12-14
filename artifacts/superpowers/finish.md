# 交付总结（Finish Report）

## 修改概览

1. **DoH 功能双端对齐（各取好处）**
   - **手机端补齐 TV 端容错能力 + 原生图片通道**：
     - 1.5s 快速 DoH 请求超时 + **60 秒失败熔断** + **多 IP 返回依次建连** + 5 分钟缓存。
     - Android 原生 `ImageHttpChannel` 接入 `MobileDohDns`，实时读取 Flutter SharedPreferences 配置，覆盖手机端原生图片请求。
   - **TV 端补齐手机端全链路覆盖**：
     - 保留 TV 端 `DohDns` 默认关闭（避免裸网开箱增加开销）、1.5s 超时、60 秒熔断与多 IP 特性。
     - 将 Coil 图片（`SeleneApplication`）、`MasterPlaylist`、`FastStreamProxy`（代理回源）、`ApiService`、`AuthHelper`、`SubscriptionService`、`LiveService`、`DoubanService`、`TmdbService`、`BangumiService`、`IntroSkipService` 全部统一至 `MediaHttp`（挂载 `DohDns` 并复用连接池），仅红果短剧原直连链保持独立不变。

2. **剧集/电影/动漫/综艺搜源严禁混入短剧源（双端零误杀）**
   - 严格区分「短剧源/短剧栏目」与「综合站普通影视」（绝不检 `class`/`classType` 题材标签，绝不用 `name.contains("短剧")` 误杀综合影视站，吸取 `v2.9.41` 教训）。
   - **TV 端**：常规影视详情页调用 `SearchService.startSearch(query, includeShortDrama = false)`，彻底停止额外触发红果短剧搜索并跳过短剧专源；`DetailScreen`、`DetailSourceResolver` 与 `SearchService` 过滤掉红果与 CMS 短剧分类条目（`typeName` 为短剧或以短剧结尾）；搜索页的独立短剧卡片与短剧专区不受影响。
   - **手机端**：常规影视进入 `PlayerScreen._loadSources` 时，前置过滤、直连 `SearchService.searchStream(..., excludeShortDrama: true)` 与 `SearchResultRanker.pickPlayableSources(..., excludeShortDrama: true)` 全链路剔除短剧源；`AggregatedSearchResult` 与 `SearchResultAggGrid` 将同名 CMS 短剧拆成独立 `#sd` 卡片，避免混入常规影视卡片。

## 自检与验证清单

- [x] `python3 .git/hooks/pre-commit`：词法 AST 闭合审查 100% 通过
- [x] `python3 tool/tv_api_level_probe.py --self-test`：12/12 通过；`--verbose`：174 个文件 0 处 API 24+ 违规
- [x] 30 个变更/新增 Dart 与 Kotlin 文件括号平衡校验全部通过
- [x] 回归测试已编写并接入 `.github/workflows/verify.yml`
- [ ] 待远端 CI / 完整 SDK 环境实跑：`flutter analyze`、`dart run tool/doh_and_shortdrama_probe.dart`、`:app:compileStandardTvReleaseKotlin` / `:app:compileHisenseTvReleaseKotlin` 与 `ShortDramaIsolationTest`（本机无 Flutter/JDK/Android SDK，且 `origin` 所存凭证返回 401 暂未推送）
