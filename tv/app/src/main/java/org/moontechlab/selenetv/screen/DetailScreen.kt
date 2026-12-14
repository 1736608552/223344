package org.moontechlab.selenetv.screen

import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.moontechlab.selenetv.model.PlayRecord
import org.moontechlab.selenetv.model.SearchResult
import org.moontechlab.selenetv.model.isShortDrama
import org.moontechlab.selenetv.model.isShortDramaSourceKey
import org.moontechlab.selenetv.model.isStrictShortDramaSource
import org.moontechlab.selenetv.model.titlesMatch
import org.moontechlab.selenetv.model.SourceSpeed
import org.moontechlab.selenetv.model.SpeedTestState
import org.moontechlab.selenetv.screen.detail.DetailSourceResolver
import org.moontechlab.selenetv.screen.detail.DetailUiState
import org.moontechlab.selenetv.screen.detail.SourceFilter
import org.moontechlab.selenetv.screen.detail.sourceKey
import org.moontechlab.selenetv.screen.player.PlayerLaunch
import org.moontechlab.selenetv.screen.player.PlayerScreen
import org.moontechlab.selenetv.data.Repositories
import org.moontechlab.selenetv.service.ApiResponse
import org.moontechlab.selenetv.service.ApiService
import org.moontechlab.selenetv.service.AppDataService
import org.moontechlab.selenetv.service.BangumiService
import org.moontechlab.selenetv.service.ContentFilterService
import org.moontechlab.selenetv.service.DoubanCacheService
import org.moontechlab.selenetv.service.DoubanService
import org.moontechlab.selenetv.service.DownstreamService
import org.moontechlab.selenetv.service.SearchEvent
import org.moontechlab.selenetv.service.SearchService
import org.moontechlab.selenetv.service.SpeedTestService
import org.moontechlab.selenetv.service.TmdbService

/** TMDB 剧照解析的触发参数：标题（原名或中文回退）+ 年份消歧。 */
private data class TmdbArtQuery(val originalTitle: String, val year: String)

/**
 * 内容（豆瓣/TMDB hero）入场动画时长：内容从 0.96 放大并淡入「落定」所需时间。
 * 加载 overlay 的撤场据此延后——数据就绪后，内容先在 overlay 之下跑完这段入场动画，overlay 再淡出
 * 揭示，确保揭示出来的是已落定的成品，而非动画中途/半成品（盖住→渲染完→揭示）。两处共用此常量，
 * 改动画时长时撤场等待自动同步。
 */
private const val CONTENT_ENTER_MS = 420

/**
 * TMDB 查询用标题：优先 original_title；为空时回退中文标题。
 * 国产内容豆瓣不返回 original_title，但 TMDB 以中文 original_name 收录，回退中文名可命中
 * （如「凡人修仙传」→ tv 106449）；外语片有 original_title 时仍优先原名，不受影响。两者皆空返回 null。
 */
private fun tmdbQueryTitle(originalTitle: String?, title: String?): String? =
    originalTitle?.takeIf { it.isNotBlank() } ?: title?.takeIf { it.isNotBlank() }

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
fun DetailScreen(entry: DetailEntry, onBack: () -> Unit, onGoToSearch: (String) -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val doubanService = remember { DoubanService.getInstance(context) }
    val bangumiService = remember { BangumiService.getInstance(context) }
    val doubanCacheService = remember { DoubanCacheService.getInstance(context) }

    var state by remember(entry) {
        val initialRecords = runCatching {
            org.moontechlab.selenetv.data.local.LocalStore.getCachedPlayRecords()
        }.getOrDefault(emptyMap())
        mutableStateOf(DetailUiState(entry = entry, playRecords = initialRecords))
    }
    // 搜索流累积的原始结果（Douban/Bangumi/History 用）
    var rawResults by remember(entry) { mutableStateOf<List<SearchResult>>(emptyList()) }
    // tier2 命中的 doubanId（>=2 相同）；一旦确定即稳定，供独立 effect 拉取豆瓣详情，
    // 避免把网络请求放在随 state.sources 变化而被取消的 effect 里（LeftCompositionCancellation）。
    var tier2Target by remember(entry) { mutableStateOf<String?>(null) }
    // History/收藏入口的「身份锚点」：用入口自带的 source+id 直取详情，把返回的
    // vod_douban_id 记下来。它比「标题宽松匹配 + 多数表决」可靠得多 ——
    // 后者一旦本次搜索结果里同名/近名影片的源更多，hero 与源列表都会被换成别的片
    // （用户反馈：历史里点《九门》打开变成别的影片，从剧集里打开却是对的）。
    // 直取通常 1~2s 内返回，早于标题搜索结束，所以多数情况下锚点在结算前就已就位。
    var anchorDoubanId by remember(entry) { mutableStateOf<String?>(null) }
    // Douban 入口拿到豆瓣详情、且有 original_title 后，待解析 TMDB 剧照的查询（仅 Douban 入口及其重试用）。
    // 设置后保持加载页直到下方 5C 结算，避免新布局在内容露出后才弹入造成跳变。
    // 注意：tier2/SearchAggregate 路径不走这里——它在 5B 内联解析 TMDB 并原子落定，
    // 以规避「5B 连跑两遍 + 命中缓存」时 tmdbTrigger null→Q 抖动被 5C 漏掉、加载页卡死的问题。
    var tmdbTrigger by remember(entry) { mutableStateOf<TmdbArtQuery?>(null) }

    // v2.9.34 豆瓣入口过滤锚年份（与历史入口同源对齐）：
    //   历史入口的 year 存的是详情级 hero（豆瓣详情 year=首播年）；分类入口的 entry.year
    //   却来自 DoubanItem.toDoubanMovie() 的 extractYear(card_subtitle) —— 列表卡副标题常是
    //   建档/备案年。实测（2026-12-11）：云初令(37069655) 列表卡 2025、详情 2026，采集站
    //   全标 2026 → 旧锚把 5 个未填豆瓣 ID 的源整批拒掉，分类点开只剩 2 个真 ID 源，
    //   而历史入口同剧 12 源。修法：Douban 入口先等详情结算，用详情 year 当锚（详情拉取
    //   失败/超时降级回 entry.year 保持现状）；等待点在主 effect 的 startSearch 之前，
    //   判定点在 accept() 与 rawResults 重过滤。详情页本来就在转圈等详情，零感知成本。
    var anchorYear by remember(entry) { mutableStateOf(entry.year) }
    var anchorYearSettled by remember(entry) { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { SearchService.stopSearch() }
    }

    BackHandler { onBack() }

    // 入口是否为短剧（首页热门短剧 / 短剧专区 / 历史里的红果短剧 / 搜索页短剧卡 / 历史直取证实为短剧的条目）
    var historyIsShortDrama by remember(entry) {
        mutableStateOf(entry is DetailEntry.History && isShortDramaSourceKey(entry.source))
    }
    val isSearchAggShortDrama = (entry as? DetailEntry.SearchAggregate)?.agg?.originalResults?.let { orig ->
        orig.any { it.source == "hongguo" || it.source == "shortdrama" || it.sourceName.contains("精品短剧") } ||
            (orig.isNotEmpty() && orig.all { it.isStrictShortDramaSource })
    } ?: false
    val isShortDramaEntry = historyIsShortDrama || isSearchAggShortDrama

    // 入口接受规则（仅常规影视入口严格拒绝短剧源条目；短剧入口全放行）
    fun accept(result: SearchResult): Boolean {
        if (!isShortDramaEntry && result.isStrictShortDramaSource) return false
        return when (entry) {
            is DetailEntry.Douban -> SourceFilter.matchesContent(result, entry.doubanId, entry.title, anchorYear)
            is DetailEntry.Bangumi -> SourceFilter.matchesByTitleYear(result, entry.title, entry.year)
            // History 用宽松匹配：记录里存的是 hero（豆瓣）标题，采集站 vod_name 是另一套命名，
            //   严格相等会把整部剧全丢掉（详见 SourceFilter.matchesHistory 注释）。
            //   已知锚点（入口 source+id 直取到的 doubanId）时，ID 优先于标题，杜绝串片。
            is DetailEntry.History ->
                SourceFilter.matchesHistory(result, entry.title, entry.year, anchorDoubanId)
            is DetailEntry.SearchAggregate -> false
        }
    }

    // 锚点自证统一走 SourceFilter.titlesLookSame（见 effect 0 的直取闸门与 5B 的末端自证）。
    //   v2.9.29 之前这里是一个裸 contains 的 titleOverlaps：
    //   「九门」⊂「九门2026」→ 判成同一部 → 错锚点若恰好是带后缀的近名片，
    //   5B 自证会放行、错海报直接上屏。这就是 v2.9.28 实测里「小概率仍串」的漏点。
    //   titlesLookSame 带「短方 >= 3 字 + 长度比 >= 0.6」门槛，与源列表同一口径。


    // 1) 源获取：SearchAggregate 直接快照；其余启动搜索累积
    LaunchedEffect(entry) {
        val dramaSourceFromSearch = (entry as? DetailEntry.SearchAggregate)?.agg?.originalResults?.firstOrNull {
            it.source == "hongguo" || it.source == "shortdrama" || it.sourceName.contains("精品短剧")
        }
        val isHistoryShortDrama = entry is DetailEntry.History && isShortDramaSourceKey(entry.source)
        val isShortDrama = isHistoryShortDrama || dramaSourceFromSearch != null

        if (isShortDrama) {
            val seriesId = if (isHistoryShortDrama) (entry as DetailEntry.History).id else dramaSourceFromSearch!!.id
            val title = if (isHistoryShortDrama) (entry as DetailEntry.History).title else dramaSourceFromSearch!!.title
            val poster = if (isHistoryShortDrama) (entry as DetailEntry.History).poster else dramaSourceFromSearch!!.poster
            val year = if (isHistoryShortDrama) (entry as DetailEntry.History).year.ifBlank { "2026" } else dramaSourceFromSearch!!.year.ifBlank { "2026" }
            val defaultEpCount = dramaSourceFromSearch?.episodes?.size?.coerceAtLeast(80) ?: 80
            val initialEps = List(defaultEpCount) { (it + 1).toString() }
            val initialTitles = List(defaultEpCount) { "第${it + 1}集" }
            val cachedIntro = org.moontechlab.selenetv.hongguo.HongguoStreamResolver.getCachedSeriesIntro(seriesId)
            val searchDesc = dramaSourceFromSearch?.desc?.takeIf {
                it.isNotBlank() && it != "精品短剧官方原画，多清晰度极速秒开"
            }
            val initialDesc = cachedIntro.ifEmpty { searchDesc ?: "精品短剧官方原画，多清晰度极速秒开" }
            val hongguoSource = SearchResult(
                id = seriesId,
                title = title,
                poster = poster,
                episodes = initialEps,
                episodesTitles = initialTitles,
                source = "hongguo",
                sourceName = "精品短剧",
                year = year,
                desc = initialDesc,
                typeName = "短剧"
            )
            rawResults = listOf(hongguoSource)
            state = state.copy(sourcesComplete = true)

            // 异步后台拉取真实剧集 vid 列表与精确章节数 (突破试看3集限制，对齐全量集数) 以及短剧剧情简介
            scope.launch(Dispatchers.IO) {
                try {
                    val vids = org.moontechlab.selenetv.hongguo.HongguoStreamResolver.fetchEpisodeVids(seriesId)
                    val realIntro = org.moontechlab.selenetv.hongguo.HongguoStreamResolver.getCachedSeriesIntro(seriesId).ifEmpty {
                        org.moontechlab.selenetv.hongguo.HongguoStreamResolver.fetchSeriesIntro(seriesId)
                    }.takeIf { it.isNotBlank() }

                    val realEpCount = if (vids.size > 3) vids.size else maxOf(defaultEpCount, vids.size)
                    val epList = if (vids.size > 3) {
                        vids
                    } else if (vids.isNotEmpty()) {
                        val list = vids.toMutableList()
                        while (list.size < realEpCount) {
                            list.add((list.size + 1).toString())
                        }
                        list
                    } else {
                        initialEps
                    }
                    val realEpTitles = List(realEpCount) { "第${it + 1}集" }
                    val finalDesc = realIntro ?: hongguoSource.desc
                    val updatedSource = hongguoSource.copy(
                        desc = finalDesc,
                        episodes = epList,
                        episodesTitles = realEpTitles
                    )
                    withContext(Dispatchers.Main) {
                        rawResults = listOf(updatedSource)
                    }
                } catch (e: Exception) {
                    Log.w("DetailScreen", "异步拉取短剧章节与简介异常: ${e.message}")
                }
            }
            return@LaunchedEffect
        }

        when (entry) {
            is DetailEntry.SearchAggregate -> {
                val orig = entry.agg.originalResults
                val isDedicatedShortAgg = orig.isNotEmpty() && orig.all { it.isStrictShortDramaSource }
                rawResults = orig.filter {
                    (isDedicatedShortAgg || !it.isStrictShortDramaSource) &&
                        !ContentFilterService.shouldFilter(it.typeName)
                }
                state = state.copy(sourcesComplete = true)
            }
            else -> {
                // 0) 历史 / 收藏入口：先用 source+id 精确补齐这一条，不等标题搜索（v2.9.10）。
                //
                //   记录本身就带着"哪个源的第几号片"，这是比标题强得多的标识；旧逻辑把这条
                //   保底补齐放在 SearchEvent.Complete 之后，并且还要过一遍严格标题校验 ——
                //   而记录里存的是 hero 标题、详情接口返回的是 vod_name，两者不等就直接被丢掉。
                //   结果：明明存着 source+id，历史页却一片源都出不来，起播入口等于不存在。
                //   现在置注入，页面首帧就有 1 个可播源 + 封面；标题搜索只用来补充其余源，
                //   且它带来的 doubanId 会让 tier2 成立 → hero 大海报随之出现。
                //
                //   用 scope.launch 并发而非顺序 await：死链源要 12s 才超时，
                //   顺序执行会把标题搜索也一起拖住，等于整页白等。
                if (entry is DetailEntry.History) {
                    val historyEntry = entry
                    scope.launch {
                        val localDetail = DownstreamService.getDetailBySourceId(
                            historyEntry.source,
                            historyEntry.id,
                        )
                        // 锚点必须先自证（v2.9.29）：
                        //   source+id 是播放记录里存的定位，但采集站的 id 会复用/漂移，
                        //   记录里的 title 与 source/id 也可能不是同一次响应写入的。
                        //   现场日志（v2.9.28 装包实测）：
                        //     入口「提欧奥特曼」 → ukuapi88/69775  → vod「ONE DAY 平安夜的风波」
                        //     入口「武林外传动画版」→ lzi/88438      → vod「为爱所困」
                        //     入口「家业」       → huyaapi/109047 → vod「星际杀手」
                        //   三例的 vod_name 与入口标题毫无交集，说明这条 source+id 指的不是这部片。
                        //   旧逻辑直接采信它的 vod_douban_id 当锚点，后果是：
                        //     错锚点无条件覆盖投票（投票原本是对的）→ 5B 自证失败 → hero 全丢。
                        //   净效果：从「可能正确的海报」退化成「没有海报」，用户看到的就是串剧。
                        //   判据复用 SourceFilter.titlesLookSame —— 与源列表同一口径，
                        //   否则「源列表拦住、锚点放行」会在末端叠出一张错海报。
                        val vodName = localDetail?.title.orEmpty()
                        val byTitle = SourceFilter.titlesLookSame(vodName, historyEntry.title)
                        val bySearchTitle = historyEntry.searchTitle.isNotBlank() &&
                            SourceFilter.titlesLookSame(vodName, historyEntry.searchTitle)
                        val credible = localDetail != null && (byTitle || bySearchTitle)
                        if (credible && localDetail != null && localDetail.isStrictShortDramaSource) {
                            historyIsShortDrama = true
                        }
                        if (localDetail != null && !credible) {
                            Log.w(
                                "DetailAnchor",
                                "⚠ 锚点不可信 source=${historyEntry.source} id=${historyEntry.id} " +
                                    "指向「$vodName」，而入口是「${historyEntry.title}」" +
                                    "（搜索词「${historyEntry.searchTitle}」）— 已作废锚点与该源，改走标题匹配",
                            )
                        }
                        if (localDetail != null && credible) {
                            // 无论剧集是否为空，先落锚点：vod_douban_id 是这部片在豆瓣的身份证，
                            //   后面 accept/展示/tier2 全部以它为准（见 anchorDoubanId 注释）。
                            //   注意这里是「自证通过之后」才落 —— 顺序不能反。
                            localDetail.doubanId?.toString()
                                ?.takeIf { it.isNotBlank() && it != "0" }
                                ?.let { id ->
                                    anchorDoubanId = id
                                    Log.d(
                                        "DetailAnchor",
                                        "历史入口锚定 doubanId=$id（source=${historyEntry.source} " +
                                            "id=${historyEntry.id} vod=$vodName）",
                                    )
                                }
                            if (localDetail.episodes.isNotEmpty()) {
                                // 只补 source+id 这一条，且已通过片名自证
                                rawResults = SearchService.deduplicateResults(rawResults + localDetail)
                                Log.d(
                                    "DetailFallback",
                                    "历史入口直取 source=${historyEntry.source} id=${historyEntry.id} -> " +
                                        "$vodName(${localDetail.episodes.size}集)",
                                )
                            } else {
                                Log.w(
                                    "DetailFallback",
                                    "历史入口直取无剧集 source=${historyEntry.source} id=${historyEntry.id}" +
                                        "（仅落锚点，源列表靠标题搜索）",
                                )
                            }
                        } else if (localDetail == null) {
                            Log.w(
                                "DetailFallback",
                                "历史入口直取失败 source=${historyEntry.source} id=${historyEntry.id}（仅靠标题搜索）",
                            )
                        }
                    }
                }
                SearchService.stopSearch()
                val query = when (entry) {
                    is DetailEntry.History -> entry.searchTitle.ifBlank { entry.title }
                    else -> entry.title
                }
                if (query.isBlank()) {
                    // 没有可用的搜索关键词：直接标记完成，不调用会抛异常的 startSearch
                    state = state.copy(sourcesComplete = true)
                    return@LaunchedEffect
                }
                // v2.9.34 豆瓣入口：等锚年份结算再开搜（最多 3s）。列表 card_subtitle 常是
                //   建档年（云初令列表卡 2025），采集站标首播年 2026 → 旧锚让年份闸门把
                //   未填 ID 的源整批拒掉。详情页本来就在转圈等详情，这里多等 0.5~1s 用户
                //   无感知，换来锚从首个源到达前就正确——已到的结果无需重过滤。
                //   超时/详情失败时 anchorYearSettled 也会置位（见豆瓣详情 effect），
                //   anchorYear 保持 entry.year，行为退回 v2.9.33。
                if (entry is DetailEntry.Douban) {
                    // v2.9.42：3s → 1.5s。锚年份只用来卡年份闸门，晚 1.5s 结算还有
                    //   Complete 之后的二次过滤兜底，不值得让首源晚出 1.5s。
                    withTimeoutOrNull(1_500) { snapshotFlow { anchorYearSettled }.first { it } }
                        ?: Log.w("DetailAnchor", "豆瓣详情锚年份结算超时（1.5s），降级用列表年份 ${entry.year} 开搜")
                }

                // ★ v2.9.43：详情页源搜索主路改走 /api/search 全量聚合 —— 对齐网页端/手机端。
                //
                //   网页端与手机端播放页（详情页点开剧集后的源列表）从来不用 SSE：
                //   一次 `GET /api/search?q=` 拿后端聚合好的全量结果，<5 源时带时间戳
                //   绕过 Vercel 边缘缓存重取一次（后端会把「部分采集站 15s 内没返回」的
                //   残缺结果也标 2h public 缓存，之后所有人搜同一部片都只有那几条源）。
                //   TV 端此前只有 SSE 逐源流这一条路，这就是「手机/网页端快而准、
                //   TV 又慢源又少」的结构性差异。
                //
                //   判定体一行不碰：REST 拿到的全量结果仍逐条过 accept() + ContentFilter，
                //   与 SSE 路径走完全同一条过滤链；<5 源时才回退到下面的 SSE 流式补搜。
                var restAccepted = 0
                suspend fun ingestAggregated(bypassCache: Boolean) {
                    val batch = runCatching {
                        ApiService.fetchAggregatedSearch(query, bypassCache = bypassCache)
                    }.getOrNull().orEmpty()
                    if (batch.isEmpty()) {
                        Log.w("DetailSource", "/api/search ${if (bypassCache) "绕缓存重取" else "首取"}为空/失败")
                        return
                    }
                    val accepted = batch
                        .filter { accept(it) }
                        .filter { !ContentFilterService.shouldFilter(it.typeName) }
                    Log.d(
                        "DetailSource",
                        "/api/search${if (bypassCache) "（绕缓存）" else ""} 原始=${batch.size} " +
                            "过闸=${accepted.size} 关键词=\"$query\"",
                    )
                    if (accepted.isNotEmpty()) {
                        restAccepted = accepted.size
                        rawResults = SearchService.deduplicateResults(rawResults + accepted)
                    }
                }
                ingestAggregated(bypassCache = false)
                if (restAccepted < 5) ingestAggregated(bypassCache = true)

                // 历史入口：直取的 source+id 还没进结果时不提前收尾，
                //   继续走 SSE 补搜 —— collect 的 Complete 分支里有第二步直取兜底。
                val historySatisfied = entry !is DetailEntry.History ||
                    rawResults.any { it.source == entry.source && it.id == entry.id }
                if (restAccepted >= 5 && historySatisfied) {
                    state = state.copy(sourcesComplete = true)
                    return@LaunchedEffect
                }

                SearchService.eventFlow
                    .onSubscription {
                        scope.launch(Dispatchers.IO) {
                            SearchService.startSearch(query, includeShortDrama = isShortDramaEntry)
                        }
                    }
                    .collect { event ->
                        when (event) {
                            is SearchEvent.Results -> {
                                val accepted = event.results
                                    .asSequence()
                                    .filter { accept(it) }
                                    .filter { !ContentFilterService.shouldFilter(it.typeName) }
                                    .toList()
                                if (accepted.isNotEmpty()) {
                                    rawResults = SearchService.deduplicateResults(rawResults + accepted)
                                }
                            }
                            is SearchEvent.Progress -> state = state.copy(sourcesProgress = event.progress)
                            is SearchEvent.Complete -> {
                                // 播放记录/收藏夹（带 source+id）：这里只做二次兜底 ——
                                //   第一步（effect 开头）直取失败时再试一次，可能是瞬时网络问题。
                                //   v2.9.10 起不再对它做标题校验：source+id 是强标识，
                                //   采信采集站自己的 vod_name 比拿 hero 标题去比更可信
                                //   （旧代码正是在这里用严格标题相等把「盗墓笔记之怒海潜沙&秦岭神树」
                                //    与「怒海潜沙&秦岭神树」判成两部片，唯一存着的源也被丢掉）。
                                if (entry is DetailEntry.History &&
                                    rawResults.none { it.source == entry.source && it.id == entry.id }
                                ) {
                                    val detail = DownstreamService.getDetailBySourceId(entry.source, entry.id)
                                    Log.d("DetailFallback", "补齐 source=${entry.source} id=${entry.id} -> ${detail?.let { "${it.title}(${it.episodes.size}集)" } ?: "null"}")
                                    // 与 effect 开头那次直取同一套闸门（v2.9.29）：先自证片名，再落锚点。
                                    //   否则瞬时网络抖动下这里会把一个「指错片的 source+id」的
                                    //   doubanId 补成锚点，前一步的自证就白做了。
                                    val fallbackVod = detail?.title.orEmpty()
                                    val fallbackByTitle = SourceFilter.titlesLookSame(fallbackVod, entry.title)
                                    val fallbackBySearch = entry.searchTitle.isNotBlank() &&
                                        SourceFilter.titlesLookSame(fallbackVod, entry.searchTitle)
                                    val fallbackCredible =
                                        detail != null && (fallbackByTitle || fallbackBySearch)
                                    if (detail != null && !fallbackCredible) {
                                        Log.w(
                                            "DetailAnchor",
                                            "⚠ 补取锚点不可信 source=${entry.source} id=${entry.id} " +
                                                "指向「$fallbackVod」，入口「${entry.title}」— 已作废",
                                        )
                                    }
                                    if (detail != null && fallbackCredible) {
                                        detail.doubanId?.toString()
                                            ?.takeIf { it.isNotBlank() && it != "0" }
                                            ?.let { anchorDoubanId = it }
                                        if (detail.episodes.isNotEmpty()) {
                                            rawResults = SearchService.deduplicateResults(rawResults + detail)
                                        }
                                    }
                                }
                                state = state.copy(sourcesComplete = true)
                            }
                            is SearchEvent.Error -> {}
                        }
                    }
            }
        }
    }

    // 2) 由 rawResults 派生展示源：History 收敛到包含 source+id 的聚合组。
    //    组未识别到之前展示空（此时仍在加载页，不暴露会「广→窄」收缩的全集，避免跳变）；
    //    搜索结束仍未识别到组，则回退展示全部命中结果。
    //    必须严格过滤标题，杜绝与当前剧目无关的异质源混入（如扫黑风暴混入龙餐馆）
    LaunchedEffect(rawResults, state.sourcesComplete, entry, anchorDoubanId, historyIsShortDrama) {
        val displayed = when (entry) {
            is DetailEntry.History -> {
                if (historyIsShortDrama && isShortDramaSourceKey(entry.source)) {
                    // 首页热门短剧 / 历史里的红果短剧：直接保留红果直解源，不可被常规短剧隔离过滤
                    rawResults
                } else {
                    val entryKey = "${entry.source}+${entry.id}"
                    val entrySearchTitle = entry.searchTitle
                    rawResults.filter {
                        if (!historyIsShortDrama && it.isStrictShortDramaSource) return@filter false
                        val looksLikeEntry = SourceFilter.titlesLookSame(it.title, entry.title) ||
                            (entrySearchTitle.isNotBlank() &&
                                SourceFilter.titlesLookSame(it.title, entrySearchTitle))
                        (sourceKey(it) == entryKey && looksLikeEntry) ||
                            SourceFilter.matchesHistory(it, entry.title, entry.year, anchorDoubanId)
                    }.sortedByDescending { sourceKey(it) == entryKey }
                }
            }
            is DetailEntry.SearchAggregate -> rawResults
            else -> rawResults.filter { accept(it) }
        }
        // 统一按 source+id 去重：SearchAggregate 快照与 History 回退未经搜索流的去重，
        // 同一源可能重复出现；distinctBy 幂等，对已去重的搜索结果无副作用。
        state = state.copy(sources = displayed.distinctBy { sourceKey(it) })

        // v2.9.35：剧集更新后，「继续观看」卡集数自动跟上。
        //   记录里的 totalEpisodes 是播放时的快照（昨天播时全 9 集，今天源已更新到 11 集），
        //   继续观看卡显示 index/totalEpisodes（VideoCard），只要不重新播放就永远停在旧值。
        //   搜索完成时 rawResults 里已接受源的最新集数已齐：对每条记录在同片结果里取
        //   最大集数，源更新了就静默回写存储。只刷 totalEpisodes，index/进度/saveTime
        //   全不动 —— 续播位置与首页排序都不变。返回首页时 homeRefreshKey++ 重载
        //   记录即显示新值（HomeTab 静默原地刷新，不切骨架屏）。
        //   判「同一部片」两道闸（防同名不同剧把集数刷错）：
        //   ① 同源同 vod_name —— 最强标识，rec.searchTitle 本就是播放时该源的 vod_name；
        //   ② hero 标题宽匹配 + 年份兼容 —— 跨源同名剧兜底，九门(2021) vs 九门(2026)
        //      这类同名不同剧被年份闸门拦下（同 matchesHistory 口径）。
        if (rawResults.isNotEmpty() && state.playRecords.isNotEmpty()) {
            val refreshed = state.playRecords.values.mapNotNull { rec ->
                val fresh = rawResults
                    .filter { sr ->
                        (sr.source == rec.source && sr.title.trim() == rec.searchTitle.trim()) ||
                            (SourceFilter.titlesLookSame(sr.title, rec.title) &&
                                SourceFilter.yearsCompatible(sr.year, rec.year))
                    }
                    .maxOfOrNull { it.episodes.size } ?: return@mapNotNull null
                if (fresh > rec.totalEpisodes) rec.copy(totalEpisodes = fresh) else null
            }
            if (refreshed.isNotEmpty()) {
                val byKey = state.playRecords.toMutableMap()
                refreshed.forEach { rec -> byKey["${rec.source}+${rec.id}"] = rec }
                state = state.copy(playRecords = byKey)
                Log.d("DetailRefresh", "剧集更新回写：${refreshed.map { "${it.title}→${it.totalEpisodes}集" }}")
                scope.launch(Dispatchers.IO) {
                    refreshed.forEach { rec ->
                        try {
                            Repositories.userData().savePlayRecord(rec)
                        } catch (e: Exception) {
                            Log.w("DetailRefresh", "集数回写失败 source=${rec.source} id=${rec.id}: ${e.message}")
                        }
                    }
                }
            }
        }
    }

    // 3) 拉豆瓣详情（Douban 入口）
    LaunchedEffect(entry) {
        if (entry is DetailEntry.Douban) {
            state = state.copy(detailsLoading = true, detailsError = null)
            when (val resp = doubanService.getDoubanDetails(entry.doubanId)) {
                is ApiResponse.Success -> {
                    // v2.9.34：详情 year（首播年）作为过滤锚年份，与历史入口的 hero 年份同源。
                    //   列表卡副标题常是建档年（云初令 列表2025 vs 详情2026），采集站统一标
                    //   首播年 → 旧锚让 matchesContent 年份闸门整批拒绝未填 ID 的源。
                    //   取 4 位数字兜底（详情 year 理论上是纯年份，防接口返回带括号备注）。
                    Regex("""\d{4}""").find(resp.data.year)?.value?.let { detailYear ->
                        if (detailYear != anchorYear) {
                            Log.d("DetailAnchor", "豆瓣入口锚年份以详情为准：${anchorYear} → $detailYear")
                            anchorYear = detailYear
                        }
                    }
                    anchorYearSettled = true
                    val q = tmdbQueryTitle(resp.data.originalTitle, resp.data.title)
                    if (q != null) {
                        // 有可用标题 → 保持加载页，交由 TMDB effect 结算 detailsLoading
                        state = state.copy(details = resp.data)
                        tmdbTrigger = TmdbArtQuery(q, resp.data.year)
                    } else {
                        state = state.copy(details = resp.data, detailsLoading = false)
                    }
                }
                // 豆瓣详情拉取失败时优雅降级，使用海报卡片/播放源信息正常展示详情与播放按钮，不再整页报错阻断观看
                is ApiResponse.Error -> {
                    // v2.9.34：详情失败也必须结算锚（否则搜索 effect 会白等 3s）——
                    // anchorYear 保持 entry.year，行为与 v2.9.33 一致。
                    anchorYearSettled = true
                    state = state.copy(detailsError = null, detailsLoading = false)
                }
            }
        }
    }

    // 4) 拉 bangumi 详情（Bangumi 入口）
    LaunchedEffect(entry) {
        if (entry is DetailEntry.Bangumi) {
            state = state.copy(detailsLoading = true, detailsError = null)
            when (val resp = bangumiService.getBangumiDetail(entry.bangumiId.toString())) {
                is ApiResponse.Success -> state = state.copy(bangumiDetails = resp.data, detailsLoading = false)
                is ApiResponse.Error -> state = state.copy(detailsError = null, detailsLoading = false)
            }
        }
    }

    // 5A) History/SearchAggregate 的结算判定（不发起网络请求，故可安全地随结果变化重算）：
    //    在「全部已命中结果」rawResults（而非收敛后的展示源 state.sources）上判定 tier2，
    //    使详情 hero 能在「目标源被找到」之前就解析出来——只要任意 2 个源认同同一 doubanId 即可，
    //    从而尽早撤掉加载页；源列表是否展示由 effect 2 独立控制（目标源未找到前持续骨架屏）。
    //    某 doubanId 出现 >= 2 次（tier2）→ 记下目标，交由 5B 拉取豆瓣详情（拉完前保持加载页）；
    //    搜索结束仍无 tier2 → 撤下加载页展示选中源自身信息；否则保持加载页等待后续结果。
    //    结算后锁定（!detailsLoading 直接返回），不因后续源流入而改变 hero，避免跳变。
    LaunchedEffect(entry) {
        if (entry !is DetailEntry.History && entry !is DetailEntry.SearchAggregate) return@LaunchedEffect
        // 历史记录/聚合入口最多等待 2.5s：若仍卡在加载页（例如前几个源都不带 doubanId），直接撤掉转圈遮罩秒开页面
        kotlinx.coroutines.delay(2500)
        if (state.detailsLoading && tier2Target == null) {
            state = state.copy(detailsLoading = false)
        }
    }

    LaunchedEffect(rawResults, state.sourcesComplete, entry, anchorDoubanId) {
        if (entry !is DetailEntry.History && entry !is DetailEntry.SearchAggregate) return@LaunchedEffect
        // History 入口且已锚定 doubanId：身份是确定的，不再做「>=2 个源认同」的多数表决。
        //   旧逻辑在「标题宽松匹配」的集合里投票，同名/近名的别的片源更多时票数赢，
        //   hero 被换成别的影片 —— 这就是「历史里点《九门》变成别的影片」。
        //   锚点一旦到达，即使之前已用错误 doubanId 结算过，也立刻改判到锚点（5B 会重新拉详情覆盖 hero）。
        val anchor = if (entry is DetailEntry.History) anchorDoubanId else null
        if (anchor != null) {
            if (tier2Target != anchor) {
                Log.d("DetailAnchor", "tier2 改判为锚点 doubanId=$anchor（原为 ${tier2Target ?: "无"}）")
                tier2Target = anchor
            }
            return@LaunchedEffect
        }
        // v2.9.28：History 入口的投票池必须先收敛到「可证明是同一部片」的子集。
        //   rawResults 是标题搜索返回的全集（几十个站），混进同名片/近名片是常态；
        //   v2.8.16 给 tier2 加了单票 fallback 之后，全集里任意一条异质片带的 doubanId
        //   都能当选 hero —— 用户看到的就是「历史里点《九门》打开变成别的影片」，
        //   而「剧集」（SearchAggregate 快照，池子天然同组）里点开是对的。
        //   收敛规则见 DetailSourceResolver.historyVotePool 的注释。
        val historyEntry = entry as? DetailEntry.History
        val votePool: List<SearchResult> = if (historyEntry != null) {
            DetailSourceResolver.historyVotePool(
                results = rawResults,
                source = historyEntry.source,
                id = historyEntry.id,
                title = historyEntry.title,
                searchTitle = historyEntry.searchTitle,
                year = historyEntry.year,
            )
        } else {
            rawResults
        }
        val tier2 = DetailSourceResolver.tier2DoubanId(votePool)
        if (tier2 != null && tier2Target == null) {
            tier2Target = tier2
        }
        if (!state.detailsLoading) return@LaunchedEffect // 已结算，锁定，避免后续跳变
        when {
            tier2 != null -> tier2Target = tier2 // 触发 5B 拉取（稳定 key，不会被 sources 变化取消）
            state.sourcesComplete -> state = state.copy(details = null, detailsLoading = false)
            // else：仍在搜索且暂无 tier2 → 保持加载页
        }
    }

    // 5B) 拉取 tier2 豆瓣详情，并在同一协程内顺带解析 TMDB 剧照，最后把 details + tmdbArt + detailsLoading=false
    //    一次性原子落定。仅依赖稳定的 tier2Target（不随 state.sources 变化被取消；tier2 winner 随流式结果
    //    改判 X→Y 时，本 effect 按新 target 重入，旧协程连同其 TMDB 请求一并取消，无残留写入）。
    //
    //    历史教训（务必保留合并结构）：曾把 TMDB 拆成独立的 LaunchedEffect(tmdbTrigger)，并在本 effect 开头
    //    重置 tmdbTrigger=null。当豆瓣详情命中缓存（同步返回）且本 effect 因上游 5A 抖动连跑两遍时，
    //    tmdbTrigger 会在一个重组窗口内 null→Q→null→Q 抖动，LaunchedEffect(tmdbTrigger) 只观察到中间的
    //    null 便提前返回，最终的 Q 不再触发它 → TMDB 那步永不执行 → detailsLoading 永远为 true → 加载页
    //    卡死（仅「第二次打开、豆瓣已缓存」时复现）。合并为单协程后，detailsLoading=false 必随每次 5B 末尾
    //    原子落定，最后一次写入即终态；且 tmdbArt 与 details 同帧写入，避免「先露豆瓣布局、后弹 TMDB 布局」
    //    的跳变与焦点丢失。
    LaunchedEffect(tier2Target) {
        val id = tier2Target ?: return@LaunchedEffect
        val resp = doubanService.getDoubanDetails(id)
        // tier2Target 改判/离开组合会取消本协程，但 getDoubanDetails 的 catch(Exception) 会把
        // CancellationException 吞成 ApiResponse.Error。若不显式校验，被取消的旧协程会继续走下面的
        // 分支抢写 state（提前撤加载页、details=null），紧接着胜出的新协程再写真数据 → 布局跳变 + 焦点丢失。
        // 故在写 state 前断言协程仍存活，被取消则在此抛出 CancellationException 干净退出、绝不写 state。
        ensureActive()
        when (resp) {
            is ApiResponse.Success -> {
                // 锚点自证：anchorDoubanId 取自采集站 vod_douban_id，个别源会**误填**
                //   （历史事故：把「扫黑风暴」错配给「龙餐馆」）。若豆瓣返回的片名与入口标题
                //   毫无交集，说明这个 ID 不是这部片 —— 宁可不显示 hero 剧照，也不能把别的片的
                //   海报/简介挂上来（用户看到的现象就是「打开后变成别的影片」）。
                // 自证对所有 History 入口生效（v2.9.28 起不限于锚点）：
                //   tier2Target 有两条来路 —— 锚点（source+id 直取）与投票（收敛池）。
                //   两条都可能拿到别的片的 doubanId：锚点是采集站误填，投票是同名片票数更高。
                //   在末端只拦一次即可覆盖全部来源，判据是「豆瓣片名与入口标题毫无交集」。
                //   （历史事故：把「扫黑风暴」错配给「龙餐馆」；本次：点《九门》变成别的影片。）
                if (entry is DetailEntry.History &&
                    !SourceFilter.titlesLookSame(resp.data.title, entry.title) &&
                    !SourceFilter.titlesLookSame(resp.data.originalTitle.orEmpty(), entry.title)
                ) {
                    Log.w(
                        "DetailAnchor",
                        "doubanId=$id（来源：${if (id == anchorDoubanId) "锚点" else "投票"}）" +
                            "与入口标题「${entry.title}」不符（豆瓣：${resp.data.title}），已丢弃 hero，仅展示源信息",
                    )
                    state = state.copy(details = null, detailsLoading = false)
                    return@LaunchedEffect
                }
                val q = tmdbQueryTitle(resp.data.originalTitle, resp.data.title)
                if (q != null) {
                    // 加载页背后解析 TMDB 剧照（成功/失败/超时/未配 key 都接受），与豆瓣详情同帧落定
                    val key = AppDataService.getTmdbApiKey()
                    val art = if (key.isNotBlank()) {
                        kotlinx.coroutines.withTimeoutOrNull(4000) {
                            TmdbService.resolveArt(q, resp.data.year, key, doubanCacheService)
                        }
                    } else null
                    val ref = if (key.isNotBlank()) {
                        kotlinx.coroutines.withTimeoutOrNull(4000) {
                            TmdbService.resolveMediaRef(q, resp.data.year, key, doubanCacheService)
                        }
                    } else null
                    ensureActive()
                    state = state.copy(details = resp.data, tmdbArt = art, tmdbRef = ref, detailsLoading = false)
                } else {
                    state = state.copy(details = resp.data, detailsLoading = false)
                }
            }
            is ApiResponse.Error -> state = state.copy(details = null, detailsLoading = false) // 失败兜底源信息
        }
    }

    // 5C) 解析 TMDB 剧照/logo —— 仅服务 Douban 入口（及其重试）设置的 tmdbTrigger。
    //    在加载页背后完成：拿到结果（成功/失败/超时/未配 key）才撤加载页，故新旧布局一次性落定，无跳变。
    //    Douban 入口 effect 按稳定的 entry 单次运行、不重置 tmdbTrigger，故无 tier2 路径那种抖动竞态。
    LaunchedEffect(tmdbTrigger) {
        val q = tmdbTrigger ?: return@LaunchedEffect
        val key = AppDataService.getTmdbApiKey()
        val art = if (key.isNotBlank()) {
            kotlinx.coroutines.withTimeoutOrNull(4000) {
                TmdbService.resolveArt(q.originalTitle, q.year, key, doubanCacheService)
            }
        } else null
        val ref = if (key.isNotBlank()) {
            kotlinx.coroutines.withTimeoutOrNull(4000) {
                TmdbService.resolveMediaRef(q.originalTitle, q.year, key, doubanCacheService)
            }
        } else null
        state = state.copy(tmdbArt = art, tmdbRef = ref, detailsLoading = false)
    }

    // 拉播放记录
    LaunchedEffect(entry) {
        try {
            val records = withContext(Dispatchers.IO) { Repositories.userData().getPlayRecords() }
            state = state.copy(playRecords = records)
        } catch (e: Exception) { android.util.Log.w("DetailScreen", "播放记录加载失败", e) }
    }

    // 拉收藏列表
    LaunchedEffect(entry) {
        try {
            val favs = withContext(Dispatchers.IO) { Repositories.userData().getFavorites() }
            val keys = favs.map { "${it.source}+${it.id}" }.toSet()
            state = state.copy(favoriteKeys = keys)
        } catch (e: Exception) { android.util.Log.w("DetailScreen", "收藏列表加载失败", e) }
    }

    // 默认选中源：History 优先选中来源 source+id；否则锚点豆瓣 ID 相同的源，
    // 再否则标题可自证同片（titlesLookSame），三级全空则**不选中**（v2.9.29）。
    // v2.9.24：原来只有「来源 source+id」一条判据，一旦那条源本次没取到（改名/限流/超时），
    //   就直接落到「最近播放过的源」或「第一个源」—— 历史里点《九门》播出别的影片就是这么来的。
    // v2.9.29：`state.sources.first()` 这一档彻底删掉。日志实锤：点「九门」→ lzi/149118
    //   本次搜不到 → 直接选中搜索第一个「九门2026」（另一部片）。宁可不选，也不替用户选错。
    LaunchedEffect(state.sources, state.playRecords, entry, anchorDoubanId) {
        val current = state.selectedSourceKey
        val stillValid = current != null && state.sources.any { sourceKey(it) == current }
        if (!stillValid && state.sources.isNotEmpty()) {
            val historyEntry = entry as? DetailEntry.History
            val historyPick = historyEntry?.let { h ->
                state.sources.firstOrNull { sourceKey(it) == "${h.source}+${h.id}" }
            }
            // 同一部片的其它源：豆瓣 ID 相同，或采集站标题与记录里的 vod_name 严格等价。
            //   这两条都只是「同一部片」的近似判据，比不上 source+id，但远比「第一个源」可靠。
            val sameFilmPick = historyEntry?.let { h ->
                state.sources.firstOrNull { src ->
                    (anchorDoubanId != null && src.doubanId?.toString() == anchorDoubanId) ||
                        (h.searchTitle.isNotBlank() && titlesMatch(src.title, h.searchTitle))
                }
            }
            val recordPick = state.sources
                .mapNotNull { src -> state.playRecords[sourceKey(src)]?.let { rec -> src to rec.saveTime } }
                .maxByOrNull { it.second }
                ?.first
            // v2.9.29：History 入口不再兜到 `state.sources.first()`。
            //   现场日志：点「九门」→ 记录里的 lzi/149118 本次搜不到 → old 逻辑直接选中
            //   搜索结果的第一个「九门2026」，那是另一部片。这是用户可感知的最直接的串剧
            //   （日志原文：⚠ 未定位到原源原片 … 已回退到「九门2026」）。
            //   改为三级：source+id → 锚点 ID / 记录标题严格等价 → 标题宽松同片（titlesLookSame）。
            //   三级全空则**不选中**：播放按钮自动降级为占位、源列表仍可手动点选，
            //   把「看哪一部」的决定权交回用户，而不是替他挑一个错片。
            val titlePick = historyEntry?.let { h ->
                state.sources.firstOrNull { src ->
                    SourceFilter.titlesLookSame(src.title, h.title) ||
                        (h.searchTitle.isNotBlank() &&
                            SourceFilter.titlesLookSame(src.title, h.searchTitle))
                }
            }
            val pick: SearchResult? = if (historyEntry != null) {
                historyPick ?: sameFilmPick ?: titlePick
            } else {
                recordPick ?: state.sources.first()
            }
            if (historyEntry != null && pick == null) {
                // 原源与原片都没定位到，且没有任何可信同名片源：明确留痕，并保持未选中。
                Log.w(
                    "DetailAnchor",
                    "⚠ 未定位到原源原片（source=${historyEntry.source} id=${historyEntry.id} " +
                        "anchor=${anchorDoubanId ?: "无"}），且无可信同名片源 — 保持未选中，请手动换源",
                )
            } else if (historyEntry != null && historyPick == null && sameFilmPick == null && pick != null) {
                // 退到「标题宽松同片」这一档：不是原源，但至少可证明是同一部片。
                Log.w(
                    "DetailAnchor",
                    "⚠ 未定位到原源原片（source=${historyEntry.source} id=${historyEntry.id} " +
                        "anchor=${anchorDoubanId ?: "无"}），已回退到同名源「${pick.title}」— 如内容不符请手动换源",
                )
            }
            if (pick != null) state = state.copy(selectedSourceKey = sourceKey(pick))
        }
    }

    // 是否真正展示加载层（延迟 150ms，避免命中缓存时闪屏）
    var showMoonOverlay by remember { mutableStateOf(false) }
    LaunchedEffect(state.detailsLoading) {
        if (state.detailsLoading) {
            kotlinx.coroutines.delay(150)
            if (state.detailsLoading) showMoonOverlay = true
        } else {
            // 数据就绪：内容已开始在 overlay 之下渲染并播放入场动画。若加载页正在显示，先继续盖住，
            // 等内容入场动画跑完(CONTENT_ENTER_MS)再淡出揭示成品，避免露出动画中途/半成品（盖住→渲染完→揭示）。
            // 加载页未显示（命中缓存的快路径）则不引入任何等待，内容入场动画照常可见。
            if (showMoonOverlay) {
                kotlinx.coroutines.delay(CONTENT_ENTER_MS.toLong())
            }
            showMoonOverlay = false
        }
    }

    val primaryFocus = remember { FocusRequester() }
    val summaryFocus = remember { FocusRequester() }
    val searchCtaFocus = remember { FocusRequester() }
    val speedTestFocus = remember { FocusRequester() }

    // 测速优选：并发测全部源 → 实时出分 → 全部完成后按分排序、自动选中冠军。
    var speedTestJob by remember { mutableStateOf<Job?>(null) }
    val startSpeedTest: () -> Unit = handler@{
        if (state.speedTesting) return@handler
        // 仅测有试播链接的源；其余跳过（不计入分母、不参与排序打分）
        val testable = state.sources.filter { SpeedTestService.testUrl(it) != null }
        if (testable.isEmpty()) return@handler
        val seed = testable.associate { sourceKey(it) to SourceSpeed(SpeedTestState.TESTING) }
        state = state.copy(speedTesting = true, speedResults = seed)
        speedTestJob = scope.launch {
            val jobScope = this
            // ConcurrentHashMap 承接 IO 线程并发回调，主线程仅用其快照刷新 UI，避免读改写竞态。
            // UI 刷新挂在 job 自身 scope 下，随取消一并停止，避免迟到刷新覆盖最终态。
            val acc = java.util.concurrent.ConcurrentHashMap<String, SourceSpeed>(seed)
            try {
                SpeedTestService.testAll(testable) { key, result ->
                    acc[key] = result
                    // 每出一条结果即实时重排：已完成按分降序居前，测速中留后(原序)，失败沉底
                    jobScope.launch(Dispatchers.Main) {
                        val snap = HashMap(acc)
                        val maxSpeed = SpeedTestService.maxSpeed(snap.values)
                        val ranked = state.sources.sortedByDescending { src -> speedRank(snap[sourceKey(src)], maxSpeed) }
                        state = state.copy(speedResults = snap, sources = ranked)
                    }
                }
                // 全部完成：按最终分定稿排序，自动选中冠军（失败源沉底）
                val maxSpeed = SpeedTestService.maxSpeed(acc.values)
                val ranked = state.sources.sortedByDescending { src -> speedRank(acc[sourceKey(src)], maxSpeed) }
                val winnerKey = ranked
                    .firstOrNull { acc[sourceKey(it)]?.state == SpeedTestState.DONE }
                    ?.let { sourceKey(it) }
                state = state.copy(
                    sources = ranked,
                    speedResults = HashMap(acc),
                    selectedSourceKey = winnerKey ?: state.selectedSourceKey,
                    speedTesting = false,
                )
            } catch (e: CancellationException) {
                // 用户打断：清掉未完成项（避免「测速中」角标冻结），保留已出结果，不重排、不改选中
                val settled = acc.filterValues { it.state != SpeedTestState.TESTING }
                state = state.copy(speedResults = HashMap(settled), speedTesting = false)
                throw e
            }
        }
    }
    val stopSpeedTest: () -> Unit = { speedTestJob?.cancel() }
    // 覆盖层根焦点捕获器：详情页绘制在仍存活的首页之上（见 HomeScreen 详情覆盖层），加载 overlay 期间
    // 或布局已出但播放源未解析完（无播放按钮可吸收焦点）时，覆盖层内没有任何可聚焦元素，焦点会留在
    // 背后的首页上，方向键便去驱动首页网格。入场即把焦点抓进这个零尺寸捕获器，并在根部统一 exit=Cancel，
    // 使焦点在任何加载阶段都钉在覆盖层内；真正内容就绪后由 primaryFocus/searchCta 接管，焦点移入内容后
    // 被内容 Column 自身的 exit=Cancel 留住，不再回到捕获器。
    val rootFocus = remember { FocusRequester() }
    val scrollState = rememberScrollState()
    // 向下指示器透明度：顶部满显，下滑前 ~160px 内线性淡出，过此完全隐藏（不与「播放源」重叠）。
    // 用 derivedStateOf 局部订阅 scrollState，避免每帧滚动牵动整页重组。
    val scrollDownHintAlpha by remember {
        derivedStateOf { (1f - scrollState.value / 160f).coerceIn(0f, 1f) }
    }
    // 焦点是否落在「播放源」区域：驱动 V2 固定剧照层的高斯模糊。焦点回到上方动作按钮即归零。
    var sourcesFocused by remember { mutableStateOf(false) }
    val backdropBlur by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (sourcesFocused) 1f else 0f,
        animationSpec = androidx.compose.animation.core.tween(250),
        label = "backdrop_blur",
    )

    // 入场抓焦：覆盖层随滑入动画挂载，requester 可能尚未就位，重试数帧直到成功。
    LaunchedEffect(Unit) {
        repeat(10) {
            kotlinx.coroutines.delay(30)
            try { rootFocus.requestFocus(); return@LaunchedEffect } catch (_: Exception) {}
        }
    }

    // 无可用播放源时，动作行为空，把焦点落到「去搜索」按钮，保证遥控器始终有落点
    val noSources = state.sourcesComplete && state.sources.isEmpty()
    LaunchedEffect(noSources, state.detailsLoading) {
        if (noSources && !state.detailsLoading) {
            kotlinx.coroutines.delay(280)
            try { searchCtaFocus.requestFocus() } catch (_: Exception) {}
        }
    }

    // 简介全文弹窗
    var summaryDialogVisible by remember { mutableStateOf(false) }
    var summaryEverOpened by remember { mutableStateOf(false) }
    val hasSummary = !state.heroInfo?.summary.isNullOrEmpty()
    // 关闭弹窗后把焦点交回简介块（首次进入不抢占播放按钮的初始焦点）
    LaunchedEffect(summaryDialogVisible) {
        if (!summaryDialogVisible && summaryEverOpened) {
            kotlinx.coroutines.delay(50)
            try { summaryFocus.requestFocus() } catch (_: Exception) {}
        }
    }

    val noVerticalAutoScroll = remember {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) = 0f
        }
    }

    // hero 出现后把焦点落到主按钮槽位：有源→播放按钮；源仍在加载→加载占位胶囊（两者都挂 primaryFocus）。
    // 源就绪、占位换成真实按钮时本 effect 因 selectedSource 变化重跑，把焦点原位移交给播放按钮。
    LaunchedEffect(state.detailsLoading, state.selectedSource != null, noSources) {
        if (!state.detailsLoading && !noSources) {
            kotlinx.coroutines.delay(260)
            try { primaryFocus.requestFocus() } catch (_: Exception) {}
            scrollState.scrollTo(0)
        }
    }

    // 当检测到当前源有续看记录时（无论是进页异步加载完成、还是换源、还是迁移完成）：
    // 强制将焦点派给主按钮「继续播放」，杜绝焦点残留在次要的「从头播放」按钮上。
    LaunchedEffect(state.selectedPlayRecord != null, state.selectedSourceKey) {
        if (state.selectedPlayRecord != null && !state.detailsLoading && !noSources) {
            repeat(6) {
                kotlinx.coroutines.delay(40)
                try {
                    primaryFocus.requestFocus()
                    return@LaunchedEffect
                } catch (_: Exception) {}
            }
        }
    }

    fun showToast(msg: String) {
        org.moontechlab.selenetv.ui.MoonToast.show(msg)
    }

    // 播放页覆盖层入口（内存覆盖层，不销毁详情）。launchPlayer 由选集/继续/播放触发。
    var playerLaunch by remember { mutableStateOf<PlayerLaunch?>(null) }
    var playerEverOpened by remember { mutableStateOf(false) }
    // 退出播放页后把焦点交回主动作按钮（播放页持有焦点，移除后详情页无落点会丢焦）。
    // 等淡出动画(240ms)结束、PlayerScreen 释放焦点后再请求。
    LaunchedEffect(playerLaunch == null) {
        if (playerLaunch == null && playerEverOpened) {
            kotlinx.coroutines.delay(300)
            try { primaryFocus.requestFocus() } catch (_: Exception) {}
            // 退出播放页后整体重拉播放记录，使详情页「继续播放」进度与服务端一致。
            // 播放页的保存/换源删记录均为 fire-and-forget（PlayProgressReporter），
            // 故再略等其落库后重拉；整体替换天然覆盖多次换源（新源记录 + 被删旧源记录）。
            kotlinx.coroutines.delay(400)
            try {
                val records = withContext(Dispatchers.IO) { Repositories.userData().getPlayRecords() }
                state = state.copy(playRecords = records)
            } catch (e: Exception) { android.util.Log.w("DetailScreen", "退出播放页刷新播放记录失败", e) }
        }
    }
    fun launchPlayer(source: SearchResult, episode: Int, startMs: Long, totalMs: Long) {
        playerEverOpened = true
        val epIndex = episode.coerceIn(0, source.episodes.lastIndex.coerceAtLeast(0))
        val isShortDrama = source.isShortDrama || source.source == "hongguo" || source.source == "shortdrama"
        val defaultDurationMs = if (isShortDrama) 120_000L else 45 * 60 * 1000L
        playerLaunch = PlayerLaunch(
            title = state.heroInfo?.title?.takeIf { it.isNotBlank() } ?: state.entry.title,
            heroInfo = state.heroInfo,
            sources = state.sources,
            selectedSourceKey = sourceKey(source),
            episodeIndex = epIndex,
            startPositionMs = startMs.coerceAtLeast(0),
            durationMs = if (totalMs > 0L) totalMs else defaultDurationMs,
            tmdbRef = state.tmdbRef,
        )
    }

    val onToggleFavorite: () -> Unit = lam@{
        val source = state.selectedSource ?: return@lam
        val key = sourceKey(source)
        val wasFav = state.isSelectedFavorite

        state = state.copy(
            favoriteKeys = if (wasFav) state.favoriteKeys - key else state.favoriteKeys + key
        )
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (wasFav) {
                        Repositories.userData().unfavorite(source.source, source.id)
                    } else {
                        val favData = mapOf<String, Any?>(
                            "title" to (state.heroInfo?.title ?: state.entry.title),
                            "source_name" to source.sourceName,
                            "year" to state.entry.year,
                            "cover" to source.poster,
                            "total_episodes" to source.episodes.size,
                            "save_time" to System.currentTimeMillis(),
                            "origin" to "",
                        )
                        Repositories.userData().addFavorite(source.source, source.id, favData)
                    }
                }
            } catch (e: Exception) {
                state = state.copy(
                    favoriteKeys = if (wasFav) state.favoriteKeys + key else state.favoriteKeys - key
                )
                showToast("收藏操作失败：${e.message ?: "未知错误"}")
            }
        }
    }

    val onDeleteRecord: () -> Unit = lam@{
        val source = state.selectedSource ?: return@lam
        val key = sourceKey(source)
        val backup = state.playRecords[key] ?: return@lam
        state = state.copy(playRecords = state.playRecords - key)
        // 删除后 hasRecord=false →「继续播放」「删除」两个按钮一并移除，承载焦点的「删除」按钮离开组合
        // 会让焦点悬空。删除后「播放」按钮接管 primaryFocus（见 DetailActionButtons），故重组稳定后把焦点
        // 改派给它；requester 在新布局挂载前 requestFocus 会抛异常，重试数帧直到成功。
        scope.launch {
            repeat(8) {
                kotlinx.coroutines.delay(30)
                try { primaryFocus.requestFocus(); return@launch } catch (_: Exception) {}
            }
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) { Repositories.userData().deletePlayRecord(source.source, source.id) }
                showToast("已删除播放记录")
            } catch (e: Exception) {
                state = state.copy(playRecords = state.playRecords + (key to backup))
                showToast("删除播放记录失败：${e.message ?: "未知错误"}")
            }
        }
    }

    val onContinue: () -> Unit = lam@{
        val source = state.selectedSource ?: return@lam
        val rec = state.selectedPlayRecord
        val isShortDrama = source.isShortDrama || source.source == "hongguo" || source.source == "shortdrama"
        // PlayRecord.index 为 1 基集号（与详情按钮/卡片 "N/总" 显示一致）；
        // 播放页 episodeIndex 为 0 基数组下标，故 -1。
        val epIndex = ((rec?.index ?: 1) - 1).coerceAtLeast(0)
        // 使用 PlayProgress.normalizePlayTimeMs 智能规整跨端进度单位 (兼容手机端毫秒与旧版TV秒)，
        // 彻底根除乘以 1000 放大导致起播越界挂死与 -19:15:34 倒数畸形。
        val rawStartMs = org.moontechlab.selenetv.screen.player.PlayProgress.normalizePlayTimeMs(rec?.playTime ?: 0L, isShortDrama)
        val totalMs = org.moontechlab.selenetv.screen.player.PlayProgress.normalizePlayTimeMs(rec?.totalTime ?: 0L, isShortDrama)
        // 临近片尾（剩余不足 3 秒）归零重播当前集，避免开播瞬间直接被末尾守卫跳过至下一集
        val startMs = if (rawStartMs > 0L && totalMs > 5000L && rawStartMs >= totalMs - 3000L) 0L else rawStartMs
        launchPlayer(source, epIndex, startMs, totalMs)
    }

    val onPlay: () -> Unit = lam@{
        val source = state.selectedSource ?: return@lam
        // 点击「播放 / 从头播放」一律直接从第 1 集 00:00 开播；选集由独立「选集」按钮打开
        launchPlayer(source, 0, 0L, 0L)
    }

    // ==================== 迁移播放记录 ====================
    // 候选 = 本片其他源（来自 state.sources，而非全局记录表）中有记录、且记录集号在当前源也存在的那些。
    // 仅当前源无记录时才提供迁移；候选为空则不出现「迁移记录」按钮。
    val migrateTarget = state.selectedSource
    val migrateCandidates: List<PlayRecord> =
        if (migrateTarget != null && state.selectedPlayRecord == null) {
            val targetKey = sourceKey(migrateTarget)
            val targetEpCount = migrateTarget.episodes.size.coerceAtLeast(1)
            state.sources
                .filter { sourceKey(it) != targetKey }
                .mapNotNull { src -> state.playRecords[sourceKey(src)] }
                .filter { rec -> rec.index in 1..targetEpCount } // 集号在当前源不存在则剔除
                .distinctBy { "${it.source}+${it.id}" }
                .sortedByDescending { it.saveTime }
        } else emptyList()

    var migratePickerVisible by remember { mutableStateOf(false) }
    var migratePickerEverOpened by remember { mutableStateOf(false) }
    var migrateDeleteRec by remember { mutableStateOf<PlayRecord?>(null) }
    var migrateDeleteVisible by remember { mutableStateOf(false) }
    var migrateDeleteEverOpened by remember { mutableStateOf(false) }

    // 关闭回焦：CardContextMenu/ConfirmDialog 是 focusable Popup，关闭有 ~150ms 收起动画，期间 Popup 仍持
    // 窗口焦点。必须等动画结束、Popup 移除后再 requestFocus，否则夺焦被吞（与 EpisodePickerDialog 同因，
    // 只是它用立即移除的 Dialog、本处用带动画的 Popup，故延迟更长）。用状态驱动而非关闭回调，避免选中分支
    // 的回焦与随后弹出的删除确认弹窗抢焦。
    LaunchedEffect(migratePickerVisible) {
        if (!migratePickerVisible && migratePickerEverOpened) {
            kotlinx.coroutines.delay(220)
            // 仅「取消选择」才手动回焦（仍无记录、也没要弹删除确认）；选中迁移由 onMigrateSelect 自行把焦点
            // 交给「继续」并随后打开删除确认弹窗，此处放手以免抢焦。
            if (state.selectedPlayRecord == null && !migrateDeleteVisible) {
                try { primaryFocus.requestFocus() } catch (_: Exception) {}
            }
        }
    }
    LaunchedEffect(migrateDeleteVisible) {
        if (!migrateDeleteVisible && migrateDeleteEverOpened) {
            kotlinx.coroutines.delay(220)
            // 删除确认关闭时当前源已有迁移记录，primaryFocus 已挂到「继续」按钮，回焦到它即可。
            try { primaryFocus.requestFocus() } catch (_: Exception) {}
        }
    }

    // 选中某条记录 → 立即写入当前源（乐观更新，使「继续」按钮与播放源列表即刻刷新）→ 落库成功后再问是否删原记录
    val onMigrateSelect: (PlayRecord) -> Unit = lam@{ rec ->
        val target = state.selectedSource ?: return@lam
        val targetKey = sourceKey(target)
        val migrated = PlayRecord(
            id = target.id,
            source = target.source,
            title = state.heroInfo?.title?.takeIf { it.isNotBlank() } ?: rec.title,
            sourceName = target.sourceName,
            year = target.year.ifBlank { rec.year },
            cover = target.poster.ifBlank { rec.cover },
            index = rec.index.coerceIn(1, target.episodes.size.coerceAtLeast(1)),
            totalEpisodes = target.episodes.size.coerceAtLeast(1),
            playTime = rec.playTime,
            totalTime = rec.totalTime,
            saveTime = System.currentTimeMillis(),
            // 回查关键词用目标源自己的 vod_name，不用 hero 标题（见 PlayProgress.buildRecord）
            searchTitle = target.title.ifBlank { state.heroInfo?.title ?: rec.searchTitle },
        )
        state = state.copy(playRecords = state.playRecords + (targetKey to migrated))
        // 迁移后当前源有记录 →「迁移记录」消失、「继续」接管 primaryFocus，重组稳定后把焦点改派给它
        scope.launch {
            repeat(8) {
                kotlinx.coroutines.delay(30)
                try { primaryFocus.requestFocus(); return@launch } catch (_: Exception) {}
            }
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) { Repositories.userData().savePlayRecord(migrated) }
            } catch (e: Exception) {
                // 回滚乐观记录会让承接焦点的「继续」按钮卸载；改派回主按钮槽位（此时复原为「播放/迁移」）
                state = state.copy(playRecords = state.playRecords - targetKey)
                showToast("迁移播放记录失败：${e.message ?: "未知错误"}")
                repeat(8) {
                    kotlinx.coroutines.delay(30)
                    try { primaryFocus.requestFocus(); return@launch } catch (_: Exception) {}
                }
                return@launch
            }
            showToast("已迁移播放记录")
            // 落库成功才追问是否删除原记录（失败时不应再诱导删源，避免数据双失）
            migrateDeleteRec = rec
            migrateDeleteEverOpened = true
            migrateDeleteVisible = true
        }
    }

    val onDeleteOriginalRecord: (PlayRecord) -> Unit = lam@{ rec ->
        val key = "${rec.source}+${rec.id}"
        val backup = state.playRecords[key] ?: return@lam
        state = state.copy(playRecords = state.playRecords - key)
        scope.launch {
            try {
                withContext(Dispatchers.IO) { Repositories.userData().deletePlayRecord(rec.source, rec.id) }
                showToast("已删除原记录")
            } catch (e: Exception) {
                state = state.copy(playRecords = state.playRecords + (key to backup))
                showToast("删除原播放记录失败：${e.message ?: "未知错误"}")
            }
        }
    }

    val gradientBrush = Brush.verticalGradient(
        0.0f to Color(0xFF0a0a0a),
        0.4f to Color(0xFF1a1a1a),
        0.7f to Color(0xFF0f0f0f),
        1.0f to Color(0xFF050505),
    )

    // 不透明全屏剧照在场时，根渐变被完全遮挡 → 跳过这层全屏绘制（详情页过度绘制 ~4×→~3×，无任何视觉变化）。
    // 仅当确有剧照且已加载完成时跳过；加载中/无剧照仍用渐变兜底背景。
    val heroBackdropCovers = state.useHeroV2 && !state.detailsLoading && state.heroInfo?.backdrop != null
    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(if (heroBackdropCovers) Modifier else Modifier.background(brush = gradientBrush))
            // 覆盖层根焦点组：始终禁止焦点逃逸到背后的首页（加载/源解析的空窗期亦然）。
            // 内部的播放页 / 选集弹窗 / 简介弹窗都是本组子节点，焦点在它们之间移动属组内移动，
            // 不触发 exit，故不受影响。
            .focusGroup()
            .focusProperties { exit = { FocusRequester.Cancel } },
    ) {
        // 零尺寸焦点捕获器：入场即承接焦点，使方向键在内容就绪前不外漏到首页。
        // 零尺寸不参与方向键的 2D 焦点搜索，故不干扰内容出现后的正常导航。
        Box(modifier = Modifier.focusRequester(rootFocus).focusable())

        // V2(Apple TV 式)布局的固定剧照层：铺满整屏、不随内容滚动，信息栈/播放源浮于其上。
        // 焦点进入播放源时整层渐进高斯模糊+压暗（backdropBlur）。仅内容就绪且确有剧照时绘制。
        state.heroInfo?.backdrop?.let { backdrop ->
            if (state.useHeroV2 && !state.detailsLoading) {
                org.moontechlab.selenetv.screen.detail.PinnedBackdrop(
                    backdrop = backdrop,
                    blur = backdropBlur,
                )
            }
        }

        androidx.compose.animation.AnimatedVisibility(
            visible = !state.detailsLoading,
            // 内容从 0.96 轻微放大并淡入「落定」。数据就绪后这段动画先在加载 overlay 之下跑完
            // （见上方 showMoonOverlay 控制），overlay 再淡出揭示已落定的成品。
            enter = androidx.compose.animation.fadeIn(animationSpec = androidx.compose.animation.core.tween(CONTENT_ENTER_MS)) +
                androidx.compose.animation.scaleIn(
                    initialScale = 0.96f,
                    animationSpec = androidx.compose.animation.core.tween(CONTENT_ENTER_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                ),
            exit = androidx.compose.animation.fadeOut(animationSpec = androidx.compose.animation.core.tween(0)),
        ) {
            val err = state.detailsError
            if (err != null && state.details == null && state.bangumiDetails == null) {
                HeroErrorState(
                    message = err,
                    onRetry = {
                        scope.launch {
                            state = state.copy(detailsLoading = true, detailsError = null)
                            when (val e = state.entry) {
                                is DetailEntry.Douban -> when (val resp = doubanService.getDoubanDetails(e.doubanId)) {
                                    is ApiResponse.Success -> {
                                        val q = tmdbQueryTitle(resp.data.originalTitle, resp.data.title)
                                        if (q != null) {
                                            state = state.copy(details = resp.data)
                                            tmdbTrigger = TmdbArtQuery(q, resp.data.year)
                                        } else {
                                            state = state.copy(details = resp.data, detailsLoading = false)
                                        }
                                    }
                                    is ApiResponse.Error -> state = state.copy(detailsError = resp.message, detailsLoading = false)
                                }
                                is DetailEntry.Bangumi -> when (val resp = bangumiService.getBangumiDetail(e.bangumiId.toString())) {
                                    is ApiResponse.Success -> state = state.copy(bangumiDetails = resp.data, detailsLoading = false)
                                    is ApiResponse.Error -> state = state.copy(detailsError = resp.message, detailsLoading = false)
                                }
                                else -> state = state.copy(detailsLoading = false)
                            }
                        }
                    },
                )
            } else {
                CompositionLocalProvider(LocalBringIntoViewSpec provides noVerticalAutoScroll) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .focusGroup()
                        // 平时禁止焦点逃逸到覆盖层下的首页；但任意会抢焦点的覆盖层（播放页 /
                        // 选集弹窗 / 简介弹窗）打开时需放行，否则其 requestFocus 无法把焦点从详情
                        // 内容里夺走，焦点钉死在播放按钮、弹窗收不到方向键。
                        .focusProperties {
                            exit = {
                                if (playerLaunch != null || state.episodePickerVisible || summaryDialogVisible) {
                                    FocusRequester.Default
                                } else {
                                    FocusRequester.Cancel
                                }
                            }
                        }
                        .verticalScroll(scrollState),
                ) {
                    // 操作按钮行：两种 hero 布局共用，故抽成 lambda 传入
                    val actionsRowContent: @Composable () -> Unit = {
                            val hasRecord = state.selectedPlayRecord != null
                            val hasSource = state.selectedSource != null
                            val record = state.selectedPlayRecord
                            val epCount = state.selectedSource?.episodes?.size
                                ?: record?.totalEpisodes ?: 1
                            Box(
                                modifier = Modifier.onFocusChanged {
                                    if (it.hasFocus) scope.launch { scrollState.animateScrollTo(0) }
                                },
                            ) {
                            org.moontechlab.selenetv.screen.detail.DetailActionButtons(
                                showContinue = hasSource && hasRecord,
                                showPlay = hasSource,
                                showDelete = hasSource && hasRecord,
                                showFavorite = hasSource,
                                isFavorite = state.isSelectedFavorite,
                                // 新 hero 布局把源名并入副信息行（见 DetailHeroV2），故按钮区不再显示
                                sourceName = if (state.useHeroV2) null else state.selectedSource?.sourceName,
                                onContinue = onContinue,
                                onPlay = onPlay,
                                onDelete = onDeleteRecord,
                                onToggleFavorite = onToggleFavorite,
                                primaryFocusRequester = primaryFocus,
                                upTarget = if (hasSummary) summaryFocus else null,
                                // hero 已出、但播放源仍在解析（非「搜完且无源」）→ 显示加载占位胶囊
                                sourcesLoading = !hasSource && !noSources,
                                // 续看：集数（总集>1 才显示）+ 进度，嵌进「继续播放」按钮
                                continueEpisode = if (record != null && epCount > 1 && record.index > 0) record.index else null,
                                continueProgress = if (record != null && record.totalTime > 0L) {
                                    val isShort = (state.selectedSource?.isShortDrama == true) || state.selectedSource?.source == "hongguo"
                                    val play = org.moontechlab.selenetv.screen.player.PlayProgress.normalizePlayTimeMs(record.playTime, isShort).toFloat()
                                    val total = org.moontechlab.selenetv.screen.player.PlayProgress.normalizePlayTimeMs(record.totalTime, isShort).toFloat()
                                    if (total > 0f) (play / total).coerceIn(0f, 1f) else 0f
                                } else 0f,
                                // 多集视频独立展示「选集」按钮，点击「播放」直接从第 1 集开播
                                showEpisodePicker = hasSource && epCount > 1,
                                onOpenEpisodePicker = { state = state.copy(episodePickerVisible = true) },
                                // 当前源无记录、且本片其他源有可迁移记录时显示「迁移记录」
                                showMigrate = hasSource && !hasRecord && migrateCandidates.isNotEmpty(),
                                onMigrate = { migratePickerEverOpened = true; migratePickerVisible = true },
                            )
                            }
                    }
                    // 拿到 TMDB 剧照 → Apple TV 式新布局；否则旧布局。两者参数一致。
                    if (state.useHeroV2) {
                        org.moontechlab.selenetv.screen.detail.DetailHeroV2(
                            entry = state.entry,
                            info = state.heroInfo,
                            sourceName = state.selectedSource?.sourceName,
                            summaryFocusRequester = if (hasSummary) summaryFocus else null,
                            onSummaryClick = { summaryEverOpened = true; summaryDialogVisible = true },
                            actionsRow = actionsRowContent,
                        )
                    } else {
                        org.moontechlab.selenetv.screen.detail.DetailHero(
                            entry = state.entry,
                            info = state.heroInfo,
                            summaryFocusRequester = if (hasSummary) summaryFocus else null,
                            onSummaryClick = { summaryEverOpened = true; summaryDialogVisible = true },
                            actionsRow = actionsRowContent,
                        )
                    }
                    Box(
                        modifier = Modifier.onFocusChanged {
                            // 焦点进入播放源 → 固定剧照层模糊；同时把列表滚到底露出全部源
                            sourcesFocused = it.hasFocus
                            if (it.hasFocus) scope.launch { scrollState.animateScrollTo(scrollState.maxValue) }
                        },
                    ) {
                        org.moontechlab.selenetv.screen.detail.DetailSourcesSection(
                            sources = state.sources,
                            selectedSourceKey = state.selectedSourceKey,
                            playRecords = state.playRecords,
                            progress = state.sourcesProgress,
                            complete = state.sourcesComplete,
                            onSelect = { key -> state = state.copy(selectedSourceKey = key) },
                            // 已是当前源时再按 OK：与主操作按钮一致——有记录则继续观看，否则播放（多集无记录走选集）
                            onPlaySelected = { if (state.selectedPlayRecord != null) onContinue() else onPlay() },
                            onSearch = { onGoToSearch(state.heroInfo?.title?.takeIf { it.isNotBlank() } ?: state.entry.title) },
                            searchFocusRequester = searchCtaFocus,
                            speedResults = state.speedResults,
                            speedTesting = state.speedTesting,
                            onSpeedTest = startSpeedTest,
                            onStopSpeedTest = stopSpeedTest,
                            speedTestFocusRequester = speedTestFocus,
                        )
                    }
                }
                }
            }
        }

        androidx.compose.animation.AnimatedVisibility(
            visible = showMoonOverlay,
            enter = androidx.compose.animation.fadeIn(animationSpec = androidx.compose.animation.core.tween(200)),
            // 月牙层退场：淡出同时轻微放大「化开」，与内容淡入交叠
            exit = androidx.compose.animation.fadeOut(animationSpec = androidx.compose.animation.core.tween(360)) +
                androidx.compose.animation.scaleOut(
                    targetScale = 1.06f,
                    animationSpec = androidx.compose.animation.core.tween(360, easing = androidx.compose.animation.core.FastOutSlowInEasing),
                ),
        ) {
            org.moontechlab.selenetv.screen.detail.MoonLoadingOverlay(title = state.entry.title)
        }

        // 向下指示器：hero 占满屏高、底部无内容外露时，钉在视口底部居中提示「下滑看播放源」。
        // 仅 V2(Apple TV 式)布局、内容就绪后出现；随下滑淡出，避免悬在「播放源」之上。
        if (state.useHeroV2 && !state.detailsLoading && !showMoonOverlay && state.heroInfo != null) {
            ScrollDownHint(
                alpha = scrollDownHintAlpha,
                modifier = Modifier.align(androidx.compose.ui.Alignment.BottomCenter),
            )
        }

        state.selectedSource?.let { source ->
            org.moontechlab.selenetv.screen.detail.EpisodePickerDialog(
                visible = state.episodePickerVisible,
                sourceName = source.sourceName,
                episodes = source.episodes,
                episodesTitles = source.episodesTitles,
                onSelect = { idx ->
                    state = state.copy(episodePickerVisible = false)
                    launchPlayer(source, idx, 0L, 0L)
                },
                onDismiss = {
                    state = state.copy(episodePickerVisible = false)
                    // 弹窗里被聚焦的剧集 chip 随之销毁，详情页会丢焦；把焦点交回主操作按钮。
                    scope.launch {
                        kotlinx.coroutines.delay(50)
                        try { primaryFocus.requestFocus() } catch (_: Exception) {}
                    }
                },
            )
        }

        org.moontechlab.selenetv.screen.detail.SummaryDialog(
            visible = summaryDialogVisible,
            title = state.heroInfo?.title?.takeIf { it.isNotBlank() } ?: state.entry.title,
            summary = state.heroInfo?.summary.orEmpty(),
            onDismiss = { summaryDialogVisible = false },
        )

        // 迁移记录·第一步：选择要从哪条记录迁移（每行：源名 · 第 N 集 · 已看时长/总时长）
        org.moontechlab.selenetv.ui.CardContextMenu(
            visible = migratePickerVisible,
            title = "选择要迁移的记录",
            items = migrateCandidates.map { rec ->
                val epPart = if (rec.totalEpisodes > 1) "第 ${rec.index} 集 · " else ""
                val timePart = if (rec.totalTime > 0L)
                    "${formatClock(rec.playTime)}/${formatClock(rec.totalTime)}" else formatClock(rec.playTime)
                org.moontechlab.selenetv.ui.CardMenuItem(label = "${rec.sourceName} · $epPart$timePart") {
                    onMigrateSelect(rec)
                }
            },
            // 回焦由上方 LaunchedEffect(migratePickerVisible) 统一处理（需等 Popup 收起动画结束）
            onClose = { migratePickerVisible = false },
        )

        // 迁移记录·第二步：迁移已完成，确认是否删除原记录（保留=两源各留一条；删除=真正「移动」）
        org.moontechlab.selenetv.ui.ConfirmDialog(
            visible = migrateDeleteVisible,
            title = "迁移完成",
            message = "已迁移到当前源。是否删除原「${migrateDeleteRec?.sourceName ?: ""}」的播放记录？",
            confirmLabel = "删除原记录",
            cancelLabel = "保留原记录",
            isDestructive = true,
            onConfirm = { migrateDeleteRec?.let { onDeleteOriginalRecord(it) } },
            // 回焦由上方 LaunchedEffect(migrateDeleteVisible) 统一处理
            onCancel = { migrateDeleteVisible = false },
        )

        // 车机触摸兜底：详情页左上角「返回」。
        // 遥控器仍走 BACK 键（BackHandler）；此按钮不挂 focusable / focusRequester，
        // 方向键永远不会停到它上面，焦点链与旧版逐节点一致。
        if (org.moontechlab.selenetv.ui.TouchMode.active) {
            org.moontechlab.selenetv.ui.TouchBackButton(
                onClick = onBack,
                modifier = Modifier
                    .align(androidx.compose.ui.Alignment.TopStart)
                    .padding(start = 40.dp, top = 30.dp),
            )
        }

        // 播放页覆盖层：用 Dialog 建立独立焦点域（与 EpisodePickerDialog / SummaryDialog 同理）。
        // 详情根 Box 是 focusGroup(exit=Cancel)，作为兄弟节点的播放页无法被跨焦点组的 requestFocus
        // 夺焦（焦点进不去 → 方向键全失效）；Dialog 是独立窗口，焦点天然隔离，进度条 requestFocus 即生效。
        // 返回键的分层逻辑（收面板/隐控制条/二次确认退出）由 PlayerScreen 自身 BackHandler 处理，
        // 故关闭 Dialog 默认的 back 消费。
        playerLaunch?.let { l ->
            androidx.compose.ui.window.Dialog(
                onDismissRequest = { playerLaunch = null },
                properties = androidx.compose.ui.window.DialogProperties(
                    usePlatformDefaultWidth = false,
                    dismissOnBackPress = false,
                    dismissOnClickOutside = false,
                ),
            ) {
                // v2.8.4：Dialog 是独立窗口，车机走真全屏后它没覆盖到的条带会直接透到下层。
                // 根因是窗口尺寸：默认 decorFitsSystemWindows=true + WRAP_CONTENT，播放页窗口
                // 只有「屏高 − 上栏 − 下栏」，居中后上下各露一条（竖屏短剧左右本来有黑边，看不出来）。
                // 先在窗口层铺满整屏（CarDialogFullscreen），再在里面垫一层不透明黑兜底。
                org.moontechlab.selenetv.ui.CarDialogFullscreen()
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                ) {
                    PlayerScreen(launch = l, onExit = { playerLaunch = null })
                }
            }
        }
    }
}

/**
 * 向下指示器：参照 vod 播放页的下拉提示（KeyboardArrowDown + 极淡文字，居中）。
 * hero 占满屏高、底部不再露出「播放源」，故用一个缓慢上下浮动的箭头暗示「可下滑」；
 * [alpha] 由滚动位置驱动，顶部满显、下滑即淡出。alpha≈0 时整体不渲染（连带停掉无限动画）。
 */
@Composable
private fun ScrollDownHint(alpha: Float, modifier: Modifier = Modifier) {
    if (alpha <= 0.01f) return
    val infinite = androidx.compose.animation.core.rememberInfiniteTransition(label = "scroll_hint")
    val bob by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            animation = androidx.compose.animation.core.tween(1200, easing = androidx.compose.animation.core.FastOutSlowInEasing),
            repeatMode = androidx.compose.animation.core.RepeatMode.Reverse,
        ),
        label = "scroll_hint_bob",
    )
    androidx.compose.foundation.layout.Column(
        modifier = modifier
            .padding(bottom = 14.dp)
            .graphicsLayer {
                this.alpha = alpha
                translationY = bob * 4.dp.toPx() // 向下浮动 ~4dp，暗示「往下」
            },
        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
    ) {
        androidx.tv.material3.Icon(
            imageVector = androidx.compose.material.icons.Icons.Default.KeyboardArrowDown,
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.35f),
            modifier = Modifier.size(16.dp),
        )
        androidx.tv.material3.Text(
            text = "播放源",
            color = Color.White.copy(alpha = 0.35f),
            fontSize = 11.sp,
        )
    }
}

// 智能转换时钟文案：<1h 显示 m:ss，≥1h 显示 h:mm:ss（自动规整毫秒与秒）
private fun formatClock(rawTime: Long): String {
    val seconds = if (rawTime > 20_000L) rawTime / 1000 else rawTime
    val s = seconds.coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

@Composable
private fun HeroErrorState(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    var focused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.foundation.layout.Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        androidx.compose.foundation.layout.Column(
            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp),
        ) {
            androidx.tv.material3.Text(
                text = "加载失败：$message",
                color = Color.White.copy(alpha = 0.6f),
                fontSize = 14.sp,
            )
            org.moontechlab.selenetv.ui.Surface(
                onClick = onRetry,
                shape = androidx.tv.material3.ClickableSurfaceDefaults.shape(shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp)),
                scale = androidx.tv.material3.ClickableSurfaceDefaults.scale(focusedScale = 1.05f),
                colors = androidx.tv.material3.ClickableSurfaceDefaults.colors(
                    containerColor = Color(0x14FFFFFF),
                    focusedContainerColor = Color(0xFF4CAF50),
                ),
                modifier = Modifier.onFocusChanged { focused = it.isFocused },
            ) {
                androidx.tv.material3.Text(
                    text = "重试",
                    color = if (focused) Color.White else Color.White.copy(alpha = 0.7f),
                    fontSize = 14.sp,
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 10.dp),
                )
            }
        }
    }
}

/**
 * 测速排序键（越大越靠前）：已完成→综合分(0~100)；测速中/未测→ -1（沉到已完成之后、保持原序）；
 * 失败→ -2（最底）。实时重排与最终定稿共用，保证两阶段排序口径一致。
 */
private fun speedRank(result: SourceSpeed?, maxSpeed: Double): Double =
    SpeedTestService.rank(result, maxSpeed)
