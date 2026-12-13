package org.moontechlab.selenetv.service

import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.moontechlab.selenetv.model.SearchResource
import org.moontechlab.selenetv.model.SearchResult
import org.moontechlab.selenetv.model.isShortDrama
import okhttp3.Call
import okhttp3.Protocol
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 搜索进度信息
 */
data class SearchProgress(
    val totalSources: Int,
    val completedSources: Int,
    val currentSource: String?,
    val isComplete: Boolean,
    val error: String? = null
)

/**
 * 搜索事件
 */
sealed class SearchEvent {
    data class Results(val results: List<SearchResult>) : SearchEvent()
    data class Progress(val progress: SearchProgress) : SearchEvent()
    data class Error(val message: String) : SearchEvent()
    data object Complete : SearchEvent()
}

/**
 * 流式搜索服务
 * 实现增量搜索结果推送
 */
object SearchService {
    private const val TAG = "SearchService"
    // 实测（21 个 CMS 站并发、两个关键词各一轮）：正常返回的站点全部在 4.25s 内给响应，
    // 中位 2.4~3.9s；真正没有响应的是 TLS 握手被重置/域名无法解析这一类，旧上限给了 13s，
    // 它们会一直挂到那时才报错，把整轮搜索的「定格时刻」拖到 6~7s 甚至更久。
    // 因此单站上限收到 6s（对最慢正常站留 1.4 倍余量），整轮 8s 封顶：
    // 正常情况下 4~4.5s 全部到齐，最迟 8s 必定定格，不再被死站拖尾。
    // 整轮取 8s 而非 6s，是给「精品短剧」专网源留余量——它和常规源共享同一个总预算。
    // v2.9.41：直连模式下把整轮预算从 8s 抬到 25s —— 对齐网页端「读到底」。
    //   实测（软路由关闭、国内直连）21 个采集源的到达时序：
    //     前 14 源 8s 内到齐；量子专线 19.2s（130 条）；暴风专线 33.0s（178 条）。
    //   8s 硬砍等于把两个「大源」整批扔掉，这就是用户说的「网页端源比 TV 多」。
    //   结果本来就是边到边 emit（SearchEvent.Results），预算加长不会让首屏变慢，
    //   只让后到的源能追加进来。
    private const val SEARCH_TIMEOUT_MS = 25_000L
    private const val SINGLE_SOURCE_TIMEOUT_MS = 12_000L
    // v2.9.41：单次建连 4s。健康时 TCP+TLS 只要 0.24+0.49s，4s 足够；
    //   黑洞时（实测最长 91s 无响应）4s 就放弃换新连接，比死等 6s 再降级划算。
    private const val SSE_CONNECT_TIMEOUT_MS = 4000
    // v2.9.41：服务端建连重试次数。
    //   国内直连 Vercel 是间歇性黑洞（20 次采样挂 1 次），**换一条新连接往往就好了**，
    //   所以连接层失败必须优先重连，而不是降级本地直连 —— 国内直连 21 个源只有
    //   6 个能建连，降级等于「又慢又少」。
    private const val SSE_CONNECT_ATTEMPTS = 3

    // ★ v2.9.17：短剧单独计时，不再和采集源共用同一个 8s 总预算。
    //
    //   红果是**直连官方接口**（hongguoduanju.com），慢的时候一个请求就能吃掉
    //   整轮预算；旧实现里 `withTimeout(8s) { tasks.awaitAll() }` 一旦超时就走
    //   handleTimeout() → 只发 Error，把已经搜到的采集源结果也一起判死。
    //   用户的体感就是「搜短剧名什么都没有」。
    private const val SHORT_DRAMA_WAIT_MS = 4500L      // TV 直连：采集源结束后最多再等 4.5s
    // ★ v2.9.17：服务端聚合收尾等待必须 >= 短剧自身的 readTimeout（ShortDramaService
    //   搜索接口 4000/4500），否则会出现「短剧还在跑、等待窗口先到点、finally 把它 cancel 掉」
    //   —— 短剧接口慢 1~2s 就必然丢结果，表现为「聚合搜不到短剧」而直连能搜到。
    //   注意 join() 是「完成即返回」，提高上限不会让正常情况多等，只在短剧真的慢时才多等。
    private const val SHORT_DRAMA_TAIL_WAIT_MS = 4500L // 服务端聚合：SSE 收尾前最多再等 4.5s

    // v2.9.41：与网页端一致的连接模型。
    //   浏览器之所以「又快又准」，不是接口不同（都是这个 /api/search/ws），而是页面常驻
    //   一条 HTTP/2 长连接，搜索时 TLS 复用（实测复用后 time_appconnect=0.000s、
    //   TTFB 0.26s；新建连接 0.49s~91s 剧烈抖动，20 次采样还挂过 1 次）。
    //   - 从 MediaHttp.httpClient newBuilder 派生：继承**同一个 ConnectionPool**，
    //     所以预热的连接会被搜索直接复用（改用 httpClientNoDoh 会另起一个池，预热就失效）。
    //   - DoH 风险已由 DohDns 的 60s 失败熔断兜住：一次解析失败后全部走系统 DNS，
    //     不会让每个域名各白等一次超时。
    //   - 显式声明 HTTP/2 优先 + pingInterval，避免 NAT 把空闲连接悄悄回收。
    private val sseClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .connectTimeout(SSE_CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .pingInterval(25, TimeUnit.SECONDS)
            .build()
    }

    // 搜索运行在服务自有的 scope 上，stopSearch 才能真正持有并取消 Job
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    @Volatile private var _isSearching = false
    @Volatile private var _currentQuery: String? = null
    private val _completedSources = AtomicInteger(0)
    @Volatile private var _totalSources = 0
    private val _sourceErrors = ConcurrentHashMap<String, String>()
    @Volatile private var _searchJob: Job? = null
    // 服务端聚合搜索的 SSE 调用，stopSearch 时需主动 cancel 才能让阻塞的 readLine 退出
    @Volatile private var _serverCall: Call? = null

    // v2.9.41：服务端聚合首个结果超时兜底（**只在真的没戏时才切**）。
    //
    //   v2.9.40 这条阈值定的是 2500ms，在关掉软路由的国内直连环境下是错的：
    //   实测冷连接 TCP 0.24s + TLS 0.49s（抖动时 1.2~1.5s，偶发 4.3s / 91s），
    //   `start` 事件 2.36~3.50s，首个有结果的源 4.19s —— 也就是说 2.5s 时
    //   **正常路径还没出结果**，兜底就把它掐了，切到 TV 直连（21 个采集源里
    //   国内只有 6 个能建连），于是「更慢 + 源更少」。
    //
    //   改成 12s：只有「连上了、12 秒一个结果都没有」才判定服务端这条路废了。
    //   一旦有任一结果到达（_serverResultsCount > 0），兜底协程直接不再触发。
    private val FIRST_RESULT_FALLBACK_MS = 12_000L
    @Volatile private var _serverResultsCount = 0
    @Volatile private var _fellBackToLocal = false

    // 事件流
    private val _eventFlow = MutableSharedFlow<SearchEvent>(extraBufferCapacity = 64)
    val eventFlow: SharedFlow<SearchEvent> = _eventFlow.asSharedFlow()

    val isSearching: Boolean get() = _isSearching
    val currentQuery: String? get() = _currentQuery
    val sourceErrors: Map<String, String> get() = _sourceErrors.toMap()

    /**
     * 别名与口语化搜词智能纠偏字典（自动对齐 CMS 官方入库剧名）
     */
    private fun resolveSearchAlias(raw: String): String {
        var q = raw.trim()
        if (q.contains("欢迎光临龙餐馆")) {
            q = q.replace("欢迎光临龙餐馆", "欢迎来龙餐馆")
        }
        // v2.8.23: 采集站标题几乎不带「第一季」（无季标注的条目就是第一季），
        //   关键词里带「第一季」会让站点直接 0 命中 —— 实测「海贼王真人版第一季」
        //   在 4 个站全部返回 0 条，剥成「海贼王真人版」后返回 2 条。
        //   第二季及以后保留季数，避免两季混成一次搜索。
        val stripped = q
            .replace(Regex("第[1一]季"), "")
            .replace(Regex("(?i)season\\s*1(?![0-9])"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (stripped.isNotEmpty()) q = stripped
        return q
    }

    /**
     * 开始搜索
     */
    suspend fun startSearch(query: String) {
        val trimmedQuery = resolveSearchAlias(query.trim())
        if (trimmedQuery.isEmpty()) {
            throw IllegalArgumentException("搜索查询不能为空")
        }

        // 取消上一次仍在进行的搜索并等待其结束，避免新旧结果交叉污染
        _searchJob?.cancelAndJoin()

        _currentQuery = trimmedQuery
        _isSearching = true
        _completedSources.set(0)
        _totalSources = 0
        _sourceErrors.clear()
        _serverResultsCount = 0
        _fellBackToLocal = false

        val origin = AppDataService.getSearchOriginSync()
        Log.d(TAG, "startSearch query=\"$trimmedQuery\" origin=${origin.key}")
        _searchJob = serviceScope.launch {
            try {
                when (origin) {
                    AppDataService.SearchOrigin.TV_DIRECT -> localSearch(trimmedQuery)
                    AppDataService.SearchOrigin.SERVER_AGGREGATED -> serverAggregatedSearch(trimmedQuery)
                }
            } catch (e: CancellationException) {
                Log.d(TAG, "搜索被取消")
            } catch (e: Exception) {
                _eventFlow.emit(SearchEvent.Error("搜索失败: ${e.message}"))
                _isSearching = false
            }
        }
    }

    private fun isShortDramaResource(resource: SearchResource): Boolean {
        val k = resource.key.trim().lowercase()
        val n = resource.name.trim().lowercase()
        // v2.9.41：只认短剧**专源**（虚拟短剧源 key、或名称明确是「精品短剧 / 红果短剧」）。
        //   删掉 v2.9.37 加的宽匹配 `k.contains("hongguo")` / `n.contains("短剧")` ——
        //   `n.contains("短剧")` 会把名称里带「短剧」二字的**正常综合站整站摘掉**，
        //   等于凭空少一个源；直连模式下源本来就只有 6 个可用，经不起这么删。
        return k == "hongguo" ||
            k == "shortdrama" ||
            k == "__shortdrama__" ||
            n.contains("精品短剧") ||
            n.contains("红果短剧")
    }

    /**
     * 本地搜索（并发搜索所有常规资源 + 独立精品短剧源）
     *
     * @param skipShortDrama 服务端聚合降级回退时置 true：短剧那一路已经跑过了，
     *   不再重复请求红果接口。
     */
    private suspend fun localSearch(query: String, skipShortDrama: Boolean = false) = coroutineScope {
        try {
            // 获取搜索资源列表并排除普通站内的短剧专站
            val tResList0 = android.os.SystemClock.elapsedRealtime()
            val allResources = org.moontechlab.selenetv.data.Repositories.sources().getSearchResources()
            Log.d(TAG, "源列表耗时 ${android.os.SystemClock.elapsedRealtime() - tResList0}ms，共 ${allResources.size} 源")
            val resources = allResources.filter { !it.disabled && !isShortDramaResource(it) }

            if (resources.isEmpty()) {
                _eventFlow.emit(SearchEvent.Error("没有可用的搜索资源"))
                _isSearching = false
                return@coroutineScope
            }

            _totalSources = resources.size + 1
            _completedSources.set(0)

            // 发送初始进度
            _eventFlow.emit(
                SearchEvent.Progress(
                    SearchProgress(
                        totalSources = _totalSources,
                        completedSources = 0,
                        currentSource = null,
                        isComplete = false
                    )
                )
            )

            // ★ v2.9.17：短剧独立起一路，不再塞进采集源的 8s 预算里。
            //
            //   旧写法：tasks.add(async { searchShortDramaResource(query) }) 然后
            //   一起 awaitAll() 在同一个 withTimeout(8s) 内 —— 红果接口慢 1s 就
            //   挤掉整个预算，超时后 handleTimeout() 直接发 Error，采集源结果也废了。
            val shortDramaJob = if (skipShortDrama) null else launch { searchShortDramaResource(query) }

            // 设置超时（只约束采集源）
            val searchWithTimeout = async {
                withTimeout(SEARCH_TIMEOUT_MS) {
                    // 并发搜索所有常规采集源
                    resources.map { resource ->
                        async { searchSingleResource(resource, query) }
                    }.awaitAll()
                }
            }

            try {
                searchWithTimeout.await()
            } catch (e: TimeoutCancellationException) {
                handleTimeout()
                shortDramaJob?.cancel()
                return@coroutineScope
            }

            // 采集源已定格：短剧最多再等 4.5s（它自带 connect/read 超时，这里只是
            // 不让它把「搜索结果已出齐」这件事拖住）。超时就放弃，不报错。
            withTimeoutOrNull(SHORT_DRAMA_WAIT_MS) { shortDramaJob?.join() }
            shortDramaJob?.cancel()

            // 发送完成事件
            _eventFlow.emit(
                SearchEvent.Progress(
                    SearchProgress(
                        totalSources = _totalSources,
                        completedSources = _totalSources,
                        currentSource = null,
                        isComplete = true
                    )
                )
            )
            _eventFlow.emit(SearchEvent.Complete)
            _isSearching = false

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _eventFlow.emit(SearchEvent.Error("本地搜索异常: ${e.message}"))
            _isSearching = false
        }
    }

    /**
     * 搜索单个资源
     */
    private suspend fun searchSingleResource(resource: SearchResource, query: String) {
        try {
            // 单个资源超时控制，过滤掉常规采集站内混入的短剧条目
            val rawResults = withTimeout(SINGLE_SOURCE_TIMEOUT_MS) {
                DownstreamService.searchFromApi(resource, query)
            }
            val results = rawResults.filter { !it.isShortDrama }

            val completed = _completedSources.incrementAndGet()

            // 发送结果事件（只发送增量结果）
            if (results.isNotEmpty()) {
                _eventFlow.emit(SearchEvent.Results(results))
            }

            // 发送进度更新
            _eventFlow.emit(
                SearchEvent.Progress(
                    SearchProgress(
                        totalSources = _totalSources,
                        completedSources = completed,
                        currentSource = resource.name,
                        isComplete = false
                    )
                )
            )
        } catch (e: TimeoutCancellationException) {
            handleSourceError(resource, "搜索超时（6秒）")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleSourceError(resource, e.message ?: "未知错误")
        }
    }

    /**
     * 处理单个资源搜索错误
     */
    private suspend fun handleSourceError(resource: SearchResource, errorMessage: String) {
        val completed = _completedSources.incrementAndGet()
        _sourceErrors[resource.key] = errorMessage

        _eventFlow.emit(
            SearchEvent.Progress(
                SearchProgress(
                    totalSources = _totalSources,
                    completedSources = completed,
                    currentSource = resource.name,
                    isComplete = false,
                    error = errorMessage
                )
            )
        )
    }

    /**
     * 搜索独立红果精品短剧专网源
     */
    private suspend fun searchShortDramaResource(
        query: String,
        reportProgress: Boolean = true,
    ) {
        try {
            val dramaResults = ShortDramaService.searchDramas(query)
            val completed =
                if (reportProgress) _completedSources.incrementAndGet() else _completedSources.get()

            if (dramaResults.isNotEmpty()) {
                _eventFlow.emit(SearchEvent.Results(dramaResults))
            }

            if (reportProgress) {
                _eventFlow.emit(
                    SearchEvent.Progress(
                        SearchProgress(
                            totalSources = _totalSources,
                            completedSources = completed,
                            currentSource = "精品短剧",
                            isComplete = false
                        )
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "精品短剧搜索失败: ${e.message}")
            if (reportProgress) {
                val completed = _completedSources.incrementAndGet()
                _eventFlow.emit(
                    SearchEvent.Progress(
                        SearchProgress(
                            totalSources = _totalSources,
                            completedSources = completed,
                            currentSource = "精品短剧",
                            isComplete = false,
                            error = "精品短剧搜索失败"
                        )
                    )
                )
            }
        }
    }

    /**
     * 处理超时
     */
    private suspend fun handleTimeout() {
        if (_completedSources.get() < _totalSources) {
            _completedSources.set(_totalSources)
        }

        _eventFlow.emit(
            SearchEvent.Progress(
                SearchProgress(
                    totalSources = _totalSources,
                    completedSources = _completedSources.get(),
                    currentSource = null,
                    isComplete = true
                )
            )
        )
        _eventFlow.emit(SearchEvent.Error("搜索超时（8秒）"))
        _eventFlow.emit(SearchEvent.Complete)
        _isSearching = false
    }

    /**
     * 服务端聚合搜索（SSE 流式）
     * 命中条件由调用方在 startSearch 中读 SearchOrigin 决定
     */
    private suspend fun serverAggregatedSearch(
        query: String,
        /** v2.9.41：第几次建连尝试（1 起）。连不上服务端时换新连接重试，不降级本地。 */
        attempt: Int = 1,
        /** v2.9.41：重试时短剧那一路已经跑过，不重复请求红果接口。 */
        skipShortDrama: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        // ★ v2.9.17：服务端聚合搜索（SSE）过去**完全没有短剧这一路** ——
        //   而 `defaultSearchOrigin()` 的逻辑是「配了服务器地址就默认走服务端聚合」，
        //   于是绝大多数联网 TV 用户的搜索结果里永远没有「精品短剧」。
        //
        //   红果短剧本来就是直连官方接口、不经过服务端聚合，所以这里单独并发补一路。
        //   进度由服务端 SSE 报（totalSources 也只算采集源），短剧只补结果，
        //   reportProgress=false 避免把进度条写成 1/0。
        val shortDramaJob: Job = if (skipShortDrama) {
            // 重试路径：短剧已出过结果。用一个立刻完成的空协程顶位，
            // join() 立刻返回、cancel() 无副作用（不要用 Job()，它不一定立即完成）。
            launch { }
        } else {
            launch { searchShortDramaResource(query, reportProgress = false) }
        }
        var call: Call? = null
        var fallbackJob: Job? = null
        try {
            val baseUrl = AppDataService.getServerUrlSync()
                ?: throw IllegalStateException("未配置服务器地址")
            val cookies = AppDataService.getCookiesSync()
                ?: throw IllegalStateException("未登录，请先登录")
            val cleanBase = if (baseUrl.endsWith("/")) baseUrl.dropLast(1) else baseUrl
            val url = "$cleanBase/api/search/ws?q=${URLEncoder.encode(query, "UTF-8")}"

            val request = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "text/event-stream")
                .header("Cache-Control", "no-cache")
                .header("Cookie", cookies)
                .build()
            call = sseClient.newCall(request)
            _serverCall = call

            call.execute().use { resp ->
                val code = resp.code
                if (code == 401) {
                    // 服务端登录态失效：提示一下，但**不能让整页没源** —— 降级 TV 直连继续搜。
                    // 短剧那一路已跑过（结果已 emit），回退时置 skipShortDrama 避免重复请求。
                    withTimeoutOrNull(SHORT_DRAMA_TAIL_WAIT_MS) { shortDramaJob.join() }
                    _eventFlow.emit(SearchEvent.Error("服务端登录已失效，已改用 TV 直连"))
                    Log.w(TAG, "服务端聚合 401，降级 TV 直连搜索")
                    shortDramaJob.cancel()
                    localSearch(query, skipShortDrama = true)
                    return@withContext
                }
                if (code < 200 || code >= 300) {
                    withTimeoutOrNull(SHORT_DRAMA_TAIL_WAIT_MS) { shortDramaJob.join() }
                    // v2.9.41：5xx / 429 是服务端「暂时不可用」（Vercel 边缘限流或回源失败），
                    //   重连往往就好，不当成永久性故障降级本地。
                    if ((code >= 500 || code == 429) && attempt < SSE_CONNECT_ATTEMPTS) {
                        Log.w(TAG, "服务端聚合返回 $code，第 $attempt/${SSE_CONNECT_ATTEMPTS} 次，换新连接重试")
                        shortDramaJob.cancel()
                        delay(500L * attempt)
                        serverAggregatedSearch(query, attempt + 1, skipShortDrama = true)
                        return@withContext
                    }
                    // 4xx（除 429）/ 重试用尽 → 服务端明确拒绝或持续故障，降级直连并告知
                    Log.w(TAG, "服务端聚合不可用 (code=$code)，降级 TV 直连搜索")
                    shortDramaJob.cancel()
                    _eventFlow.emit(SearchEvent.Error("服务端搜索不可用（HTTP $code），已改用直连，结果可能较少"))
                    localSearch(query, skipShortDrama = true)
                    return@withContext
                }

                val body = resp.body ?: throw IOException("服务端返回空响应体")
                Log.d(TAG, "服务端 SSE 已连接 code=$code url=$url")

                // v2.9.40 首源兜底：连上了但迟迟不出结果 → 2.5s 后放弃 SSE，改本地直连。
                //   这里**只打断 SSE**（cancel 让阻塞的 readLine 立刻抛异常），
                //   真正的直连切换在 catch 分支里由主协程执行 —— 否则直连会跑在这个
                //   fallbackJob 里，被 finally 的 cancel 一起杀掉。
                fallbackJob = launch {
                    delay(FIRST_RESULT_FALLBACK_MS)
                    if (_serverResultsCount == 0 && _completedSources.get() == 0) {
                        _fellBackToLocal = true
                        Log.w(
                            TAG,
                            "服务端聚合 ${FIRST_RESULT_FALLBACK_MS}ms 内无任何结果，放弃 SSE 改走本地直连",
                        )
                        try { call?.cancel() } catch (_: Exception) {}
                    }
                }
                body.charStream().buffered().use { reader ->
                    var completedNormally = false
                    while (isActive) {
                        val line = try {
                            reader.readLine()
                        } catch (_: IOException) {
                            null
                        } ?: break

                        if (!line.startsWith("data:")) continue
                        val payload = line.removePrefix("data:").trim()
                        if (payload.isEmpty()) continue

                        val obj = try {
                            json.parseToJsonElement(payload).jsonObject
                        } catch (_: Exception) {
                            continue
                        }

                        when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                            "start" -> {
                                _totalSources = obj["totalSources"]?.jsonPrimitive?.intOrNull ?: 0
                                _completedSources.set(0)
                                _eventFlow.emit(SearchEvent.Progress(SearchProgress(
                                    totalSources = _totalSources,
                                    completedSources = 0,
                                    currentSource = null,
                                    isComplete = false
                                )))
                            }
                            "source_result" -> {
                                val sourceName = obj["sourceName"]?.jsonPrimitive?.contentOrNull
                                val arr = obj["results"]?.jsonArray
                                if (arr != null && arr.isNotEmpty()) {
                                    val parsed = arr.mapNotNull { el ->
                                        try {
                                            json.decodeFromJsonElement(SearchResult.serializer(), el)
                                        } catch (e: Exception) {
                                            Log.w(TAG, "服务端搜索条目解析失败: ${e.message} payload=$el")
                                            null
                                        }
                                    }.filter { !it.isShortDrama }
                                    if (parsed.isNotEmpty()) {
                                        _serverResultsCount += parsed.size
                                        _eventFlow.emit(SearchEvent.Results(parsed))
                                    }
                                }
                                val completed = _completedSources.incrementAndGet()
                                _eventFlow.emit(SearchEvent.Progress(SearchProgress(
                                    totalSources = _totalSources,
                                    completedSources = completed,
                                    currentSource = sourceName,
                                    isComplete = false
                                )))
                            }
                            "source_error" -> {
                                val sourceKey = obj["source"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                val sourceName = obj["sourceName"]?.jsonPrimitive?.contentOrNull ?: sourceKey
                                val errMsg = obj["error"]?.jsonPrimitive?.contentOrNull ?: "未知错误"
                                if (sourceKey.isNotEmpty()) _sourceErrors[sourceKey] = errMsg
                                val completed = _completedSources.incrementAndGet()
                                _eventFlow.emit(SearchEvent.Progress(SearchProgress(
                                    totalSources = _totalSources,
                                    completedSources = completed,
                                    currentSource = sourceName,
                                    isComplete = false,
                                    error = errMsg
                                )))
                            }
                            "complete" -> {
                                withTimeoutOrNull(SHORT_DRAMA_TAIL_WAIT_MS) { shortDramaJob.join() }
                                _eventFlow.emit(SearchEvent.Progress(SearchProgress(
                                    totalSources = _totalSources,
                                    completedSources = _totalSources,
                                    currentSource = null,
                                    isComplete = true
                                )))
                                _eventFlow.emit(SearchEvent.Complete)
                                _isSearching = false
                                completedNormally = true
                                return@withContext
                            }
                        }
                    }
                    if (!completedNormally) {
                        _eventFlow.emit(SearchEvent.Progress(SearchProgress(
                            totalSources = _totalSources,
                            completedSources = _completedSources.get(),
                            currentSource = null,
                            isComplete = true
                        )))
                        _eventFlow.emit(SearchEvent.Complete)
                        _isSearching = false
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (_fellBackToLocal) {
                // 首源兜底自己 cancel 的 SSE：不是真错误。
                //   v2.9.41：不再直接甩给本地直连 —— 先换新连接重试服务端；
                //   3 次都拿不到结果才降级（并明确告知用户结果会少）。
                Log.w(TAG, "首源兜底触发（SSE 已取消：${e.message}）")
                shortDramaJob.cancel()
                if (attempt < SSE_CONNECT_ATTEMPTS) {
                    _fellBackToLocal = false
                    delay(400L * attempt)
                    serverAggregatedSearch(query, attempt + 1, skipShortDrama = true)
                } else {
                    _eventFlow.emit(SearchEvent.Error("服务端聚合不稳定（${SSE_CONNECT_ATTEMPTS} 次无结果），已改用直连，结果可能较少"))
                    shortDramaJob.cancel()
                    localSearch(query, skipShortDrama = true)
                }
                return@withContext
            }
            withTimeoutOrNull(SHORT_DRAMA_TAIL_WAIT_MS) { shortDramaJob.join() }

            // v2.9.41：服务端**连接层**失败（超时 / 不可达 / 流中断）→ 换新连接重试。
            //
            //   这正回答了「不是走服务器搜索吗，和本地有啥关系」：
            //   v2.9.40 里连接一失败就 localSearch()，而国内直连 21 个采集源
            //   只有 6 个能建连（实测 glgl/1ljx/hongniuzy2/jyzyapi/guangsuapi/hhzyapi），
            //   所以「降级」实际是「把还能用的服务端搜索换成残废的本地搜索」。
            //   现在改为重连：Vercel 那条路是间歇性黑洞，换条连接常常就通了。
            if (attempt < SSE_CONNECT_ATTEMPTS) {
                Log.w(TAG, "服务端 SSE 第 $attempt/$SSE_CONNECT_ATTEMPTS 次建连/读取失败（${e.message}），换新连接重试")
                shortDramaJob.cancel()
                delay(400L * attempt)
                serverAggregatedSearch(query, attempt + 1, skipShortDrama = true)
                return@withContext
            }

            // 3 次都失败：才降级本地直连，并明确告知（本地直连在国内源很少）
            Log.w(TAG, "服务端聚合连 $SSE_CONNECT_ATTEMPTS 次均失败（${e.message}），降级直连搜索")
            shortDramaJob.cancel()
            _eventFlow.emit(SearchEvent.Error("服务端连接失败，已改用直连搜索，结果可能较少"))
            localSearch(query, skipShortDrama = true)
        } finally {
            try { fallbackJob?.cancel() } catch (_: Exception) {}
            try { call?.cancel() } catch (_: Exception) {}
            _serverCall = null
            shortDramaJob.cancel()
        }
    }

    /**
     * 停止搜索
     */
    fun stopSearch() {
        try { _serverCall?.cancel() } catch (_: Exception) {}
        _serverCall = null
        _searchJob?.cancel()
        _searchJob = null
        _isSearching = false
        _currentQuery = null
    }

    /**
     * 合并和去重搜索结果
     */
    fun deduplicateResults(results: List<SearchResult>): List<SearchResult> {
        val seen = mutableSetOf<String>()
        return results.filter { result ->
            val key = "${result.source}+${result.id}"
            if (seen.contains(key)) {
                false
            } else {
                seen.add(key)
                true
            }
        }
    }

    /**
     * 清理资源
     */
    fun dispose() {
        stopSearch()
    }
}
