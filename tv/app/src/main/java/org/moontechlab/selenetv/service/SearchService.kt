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
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.moontechlab.selenetv.model.SearchResource
import org.moontechlab.selenetv.model.SearchResult
import org.moontechlab.selenetv.model.isShortDramaResource
import org.moontechlab.selenetv.model.isStrictShortDramaSource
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
    // 中位 2.4~3.9s；真正没有响应的是 TLS 握手被重置/域名无法解析这一类。
    //
    // v2.9.42（自 36 起重做）：TV 直连模式的整轮预算 8s → 25s，单源 6s → 12s。
    //   实测（软路由关闭、国内裸网直连）21 个采集源的到达时序：
    //     前 14 源 8s 内到齐；量子专线 19.2s（130 条）；暴风专线 33.0s（178 条）。
    //   8s 硬砍等于把两个「大源」整批扔掉，这正是「36 之后源变少」的一个来源。
    //   结果本来就是边到边 emit（SearchEvent.Results），预算加长不会让首屏变慢，
    //   只让后到的源能追加进来。
    private const val SEARCH_TIMEOUT_MS = 25_000L
    private const val SINGLE_SOURCE_TIMEOUT_MS = 12_000L
    // v2.9.42：单次建连 4s。健康时 TCP+TLS 只要 0.24+0.49s，4s 足够；
    //   黑洞时（实测最长 91s 无响应）4s 就放弃换新连接，比死等 15s 划算。
    private const val SSE_CONNECT_TIMEOUT_MS = 4000
    // v2.9.42：服务端建连重试次数。国内直连 Vercel 是间歇性黑洞（20 次采样挂 1 次），
    //   换一条新连接往往就好了，所以连接层失败优先重连，绝不再降级本地直连
    //   （国内直连 21 个采集源只有 6 个能建连，降级等于「又慢又少」）。
    private const val SSE_CONNECT_ATTEMPTS = 3
    // v2.9.42：首源兜底窗口。连上了但 12s 内一个源都没回（连 completedSources 都是 0），
    //   才判定这条连接是死的、换新连接重连。**只要有任何一个源出来，就永不掐断 SSE**。
    //   旧值 2.5s 在裸网冷连接场景（实测首源 4.19s）必然误触发，把好好的服务端聚合
    //   掐掉换成「21 源国内只有 6 个能连」的直连。
    private const val FIRST_RESULT_FALLBACK_MS = 12_000L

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

    // v2.9.42：与网页端一致的连接模型（这是「网页端又快又准」的真正原因）。
    //   接口本来就完全相同（都是 /api/search/ws），差别只在连接：浏览器页面一开
    //   就握着一条 HTTP/2 长连接，搜索时 TLS 直接复用 —— 实测同一进程两次请求
    //   time_appconnect=0.000s、TTFB 0.26s；而每次新建连接要 TCP 0.24s + TLS 0.49s，
    //   抖动到 1.2~1.5s，20 次采样还挂过 1 次（最长 91s 黑洞）。
    //   - 从 MediaHttp.httpClient newBuilder 派生：继承**同一个 ConnectionPool**，
    //     所以 Application 里预热出来的连接会被搜索直接复用。
    //   - 显式声明 HTTP/2 优先 + pingInterval(25s)，避免 NAT/光猫把空闲连接悄悄回收。
    private val sseClient: OkHttpClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .connectTimeout(SSE_CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            // SSE 长连接：读超时 0（不设上限），靠 Call.cancel() / disconnect 终止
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
    // 本轮服务端聚合已收到的结果条数（首源兜底判据之一，0 才算「真的一条都没回」）
    private val _serverResultsCount = AtomicInteger(0)
    // 首源兜底是否由本协程主动取消引起（用于 catch 里区分「真错误」与「自己掐的」）
    @Volatile private var _fallbackFired = false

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
    suspend fun startSearch(query: String, includeShortDrama: Boolean = true) {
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

        val origin = AppDataService.getSearchOriginSync()
        Log.d(TAG, "startSearch query=\"$trimmedQuery\" origin=${origin.key} includeShortDrama=$includeShortDrama")
        _searchJob = serviceScope.launch {
            try {
                when (origin) {
                    AppDataService.SearchOrigin.TV_DIRECT ->
                        localSearch(trimmedQuery, includeShortDrama = includeShortDrama)
                    AppDataService.SearchOrigin.SERVER_AGGREGATED ->
                        serverAggregatedSearch(
                            trimmedQuery,
                            skipShortDrama = !includeShortDrama,
                            excludeShortDramaResults = !includeShortDrama,
                        )
                }
            } catch (e: CancellationException) {
                Log.d(TAG, "搜索被取消")
            } catch (e: Exception) {
                _eventFlow.emit(SearchEvent.Error("搜索失败: ${e.message}"))
                _isSearching = false
            }
        }
    }

    /**
     * 本地搜索（并发搜索所有资源）
     */
    private suspend fun localSearch(query: String, includeShortDrama: Boolean = true) = coroutineScope {
        try {
            // 获取搜索资源列表
            val allResources = org.moontechlab.selenetv.data.Repositories.sources().getSearchResources()
            val resources = allResources.filter {
                !it.disabled && (includeShortDrama || !isShortDramaResource(it))
            }

            if (resources.isEmpty()) {
                _eventFlow.emit(SearchEvent.Error("没有可用的搜索资源"))
                _isSearching = false
                return@coroutineScope
            }

            _totalSources = if (includeShortDrama) resources.size + 1 else resources.size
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
            // 仅在全部搜索（includeShortDrama = true）时并行搜索短剧源；常规影视详情页搜源直接跳过。
            val shortDramaJob: Job = if (includeShortDrama) {
                launch { searchShortDramaResource(query) }
            } else {
                launch { }
            }

            // 设置超时（只约束采集源）
            val searchWithTimeout = async {
                withTimeout(SEARCH_TIMEOUT_MS) {
                    // 并发搜索所有常规采集源
                    resources.map { resource ->
                        async { searchSingleResource(resource, query, excludeShortDrama = !includeShortDrama) }
                    }.awaitAll()
                }
            }

            try {
                searchWithTimeout.await()
            } catch (e: TimeoutCancellationException) {
                handleTimeout()
                shortDramaJob.cancel()
                return@coroutineScope
            }

            // 采集源已定格：短剧最多再等 4.5s（它自带 connect/read 超时，这里只是
            // 不让它把「搜索结果已出齐」这件事拖住）。超时就放弃，不报错。
            withTimeoutOrNull(SHORT_DRAMA_WAIT_MS) { shortDramaJob.join() }
            shortDramaJob.cancel()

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
    private suspend fun searchSingleResource(
        resource: SearchResource,
        query: String,
        excludeShortDrama: Boolean = false,
    ) {
        try {
            // v2.9.42：单个采集源上限 12s（量子专线 19.2s / 暴风专线 33.0s 靠总预算兜住）
            val rawResults = withTimeout(SINGLE_SOURCE_TIMEOUT_MS) {
                DownstreamService.searchFromApi(resource, query)
            }
            val results = if (excludeShortDrama) {
                rawResults.filter { !it.isStrictShortDramaSource }
            } else {
                rawResults
            }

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
            handleSourceError(resource, "搜索超时（12秒）")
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
        _eventFlow.emit(SearchEvent.Error("搜索超时（${SEARCH_TIMEOUT_MS / 1000}秒）"))
        _eventFlow.emit(SearchEvent.Complete)
        _isSearching = false
    }

    /**
     * 服务端聚合搜索（SSE 流式）
     * 命中条件由调用方在 startSearch 中读 SearchOrigin 决定
     */
    private suspend fun serverAggregatedSearch(
        query: String,
        /** v2.9.42：第几次建连尝试（1 起）。连不上服务端就换新连接重试。 */
        attempt: Int = 1,
        /** v2.9.42：重试时短剧那一路已经跑过，不重复请求红果接口。 */
        skipShortDrama: Boolean = false,
        /** 常规影视详情页搜源时传 true，拦截服务端返回的短剧源条目。 */
        excludeShortDramaResults: Boolean = false,
        // v2.9.42：**必须显式标注 Unit**。本函数在 catch 里递归调用自己，
        //   若靠 `= withContext(...) {}` 推断返回类型，Kotlin 会报
        //   「Type checking has run into a recursive problem」编译失败。
    ): Unit = withContext(Dispatchers.IO) {
        // ★ v2.9.17：服务端聚合搜索（SSE）过去**完全没有短剧这一路** ——
        //   而 `defaultSearchOrigin()` 的逻辑是「配了服务器地址就默认走服务端聚合」，
        //   于是绝大多数联网 TV 用户的搜索结果里永远没有「精品短剧」。
        //
        //   红果短剧本来就是直连官方接口、不经过服务端聚合，所以这里单独并发补一路。
        //   进度由服务端 SSE 报（totalSources 也只算采集源），短剧只补结果，
        //   reportProgress=false 避免把进度条写成 1/0。
        val shortDramaJob: Job = if (skipShortDrama) {
            // v2.9.42 重试路径：短剧那一路在第一次尝试里已经跑过、结果也已 emit。
            //   这里用一个立刻完成的空协程顶位，join() 立刻返回、cancel() 无副作用
            //   （不要用 Job()，它不保证立即完成）。短剧本身的逻辑一行没动。
            launch { }
        } else {
            launch { searchShortDramaResource(query, reportProgress = false) }
        }
        _serverResultsCount.set(0)
        _fallbackFired = false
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
            val newCall = sseClient.newCall(request)
            call = newCall
            _serverCall = newCall

            newCall.execute().use { resp ->
                val code = resp.code
                if (code == 401) {
                    // ★ v2.9.17：短剧是直连红果官方接口的，不依赖服务端登录态。
                    //   服务端鉴权失败不该连带把短剧结果一起丢掉 —— 先把短剧那一路
                    //   等回来（它自己的 Results 事件已经 emit 给 UI 了），再报服务端错误。
                    withTimeoutOrNull(SHORT_DRAMA_TAIL_WAIT_MS) { shortDramaJob.join() }
                    _eventFlow.emit(SearchEvent.Error("登录状态失效，请重新登录"))
                    _eventFlow.emit(SearchEvent.Complete)
                    _isSearching = false
                    return@withContext
                }
                if (code < 200 || code >= 300) {
                    withTimeoutOrNull(SHORT_DRAMA_TAIL_WAIT_MS) { shortDramaJob.join() }
                    // v2.9.42：5xx / 429 是服务端「暂时不可用」（Vercel 边缘限流或回源失败），
                    //   换条连接往往就好；4xx（除 429）是明确拒绝，重试也无用。
                    if ((code >= 500 || code == 429) && attempt < SSE_CONNECT_ATTEMPTS) {
                        Log.w(TAG, "服务端聚合返回 $code，第 $attempt/${SSE_CONNECT_ATTEMPTS} 次，换新连接重试")
                        delay(400L * attempt)
                        serverAggregatedSearch(
                            query,
                            attempt + 1,
                            skipShortDrama = true,
                            excludeShortDramaResults = excludeShortDramaResults,
                        )
                        return@withContext
                    }
                    val msg = if (code == 404)
                        "服务端不支持流式聚合搜索，请检查后端版本"
                    else
                        "服务端搜索失败 ($code)"
                    _eventFlow.emit(SearchEvent.Error(msg))
                    _eventFlow.emit(SearchEvent.Complete)
                    _isSearching = false
                    return@withContext
                }

                val body = resp.body ?: throw IOException("服务端返回空响应体")
                Log.d(TAG, "服务端 SSE 已连接 code=$code attempt=$attempt url=$url")

                // v2.9.42 首源兜底：连上了但 12s 内**一个源都没回**（结果 0 且完成数 0）
                //   → 判定这条连接是死的，cancel 掉换新连接重连。
                //   这里**只打断 SSE**（cancel 让阻塞的 readLine 立刻抛异常），
                //   真正的重连由主协程在 catch 分支里发起 —— 否则重连会跑在这个
                //   fallbackJob 里，被 finally 的 cancel 一起杀掉。
                //   旧值 2.5s 在裸网冷连接首源 4.19s 的场景下必然误触发，要改的就是它。
                fallbackJob = launch {
                    delay(FIRST_RESULT_FALLBACK_MS)
                    if (_serverResultsCount.get() == 0 && _completedSources.get() == 0) {
                        _fallbackFired = true
                        Log.w(
                            TAG,
                            "服务端聚合 ${FIRST_RESULT_FALLBACK_MS}ms 内无任何源返回（结果 0 / 完成 0），换新连接重连",
                        )
                        try { newCall.cancel() } catch (_: Exception) {}
                    }
                }

                var completedNormally = false
                body.charStream().buffered().use { reader ->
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
                                    }.let { list ->
                                        if (excludeShortDramaResults) {
                                            list.filter { !it.isStrictShortDramaSource }
                                        } else {
                                            list
                                        }
                                    }
                                    if (parsed.isNotEmpty()) {
                                        _serverResultsCount.addAndGet(parsed.size)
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
                                // ★ v2.9.17：短剧通常 1~2s 就回，但遇到慢网可能晚于 SSE。
                                //   收尾前等它一小段，避免「短剧卡刚好和 Complete 擦肩而过」
                                //   导致结果被 finally 里的 cancel 掐掉。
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
                }
                if (_fallbackFired) {
                    // 兜底主动 cancel 掉的连接，readLine 只会抛 IOException 并被上面吞成 EOF，
                    //   这里必须显式抛出，交给 catch 里的「换新连接重连」处理。
                    //   否则会误走下面的 !completedNormally 分支，直接发 Complete 结束搜索
                    //   —— v2.9.40 的 2.5s 兜底就是这么把搜索「静默收尾」成半截的。
                    throw IOException("首源兜底：SSE 已主动取消")
                }
                if (!completedNormally) {
                    // 流被外部关闭或自然 EOF，未收到 complete：补一个收尾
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (_fallbackFired) {
                // 首源兜底自己 cancel 的 SSE：不是真错误 —— 换新连接重连，
                //   重试用尽才报错。绝不像 v2.9.40 那样直接甩给本地直连。
                Log.w(TAG, "首源兜底触发（SSE 已取消：${e.message}），第 $attempt/${SSE_CONNECT_ATTEMPTS} 次")
                if (attempt < SSE_CONNECT_ATTEMPTS) {
                    _fallbackFired = false
                    delay(400L * attempt)
                    serverAggregatedSearch(
                        query,
                        attempt + 1,
                        skipShortDrama = true,
                        excludeShortDramaResults = excludeShortDramaResults,
                    )
                } else {
                    _eventFlow.emit(SearchEvent.Error("服务端 ${FIRST_RESULT_FALLBACK_MS / 1000} 秒无响应，请检查网络后重试"))
                    _eventFlow.emit(SearchEvent.Complete)
                    _isSearching = false
                }
                return@withContext
            }
            withTimeoutOrNull(SHORT_DRAMA_TAIL_WAIT_MS) { shortDramaJob.join() }

            // v2.9.42：服务端**连接层**失败（超时 / 不可达 / 流中断）→ 换新连接重试。
            //
            //   这正回答了「不是走服务器搜索吗，和本地有啥关系」：
            //   国内直连 21 个采集源只有 6 个能建连（实测 glgl / 1ljx / hongniuzy2 /
            //   jyzyapi / guangsuapi / hhzyapi），所以「降级本地」实际是
            //   「把还能用的服务端聚合换成残废的本地搜索」。Vercel 那条路是间歇性黑洞，
            //   换条连接常常就通了 —— 先重连，不要降级。
            if (attempt < SSE_CONNECT_ATTEMPTS) {
                Log.w(TAG, "服务端 SSE 第 $attempt/${SSE_CONNECT_ATTEMPTS} 次建连/读取失败（${e.message}），换新连接重试")
                delay(400L * attempt)
                serverAggregatedSearch(
                    query,
                    attempt + 1,
                    skipShortDrama = true,
                    excludeShortDramaResults = excludeShortDramaResults,
                )
                return@withContext
            }

            Log.w(TAG, "服务端聚合连 $SSE_CONNECT_ATTEMPTS 次均失败（${e.message}）")
            _eventFlow.emit(SearchEvent.Error("服务端连接失败，请重试（${e.message}）"))
            _eventFlow.emit(SearchEvent.Complete)
            _isSearching = false
        } finally {
            try { fallbackJob?.cancel() } catch (_: Exception) {}
            try { call?.cancel() } catch (_: Exception) {}
            _serverCall = null
            // 搜索已结束：短剧那一路不再继续占用连接
            shortDramaJob.cancel()
        }
    }

    /**
     * 停止搜索
     */
    fun stopSearch() {
        // 先 cancel 才能让阻塞中的 readLine 立即抛异常返回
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
