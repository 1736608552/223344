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
    private const val SEARCH_TIMEOUT_MS = 8000L
    private const val SINGLE_SOURCE_TIMEOUT_MS = 6000L
    private const val SSE_CONNECT_TIMEOUT_MS = 15000

    private val sseClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .connectTimeout(SSE_CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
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
        return k == "hongguo" ||
            k == "shortdrama" ||
            k == "__shortdrama__" ||
            k.contains("hongguo") ||
            k.contains("shortdrama") ||
            n.contains("精品短剧") ||
            n.contains("红果") ||
            n.contains("短剧")
    }

    /**
     * 本地搜索（仅搜常规影视源，短剧源完全独立于短剧专区）
     */
    private suspend fun localSearch(query: String) = coroutineScope {
        try {
            // 获取搜索资源列表并排除短剧专站
            val allResources = org.moontechlab.selenetv.data.Repositories.sources().getSearchResources()
            val resources = allResources.filter { !it.disabled && !isShortDramaResource(it) }

            if (resources.isEmpty()) {
                _eventFlow.emit(SearchEvent.Error("没有可用的搜索资源"))
                _isSearching = false
                return@coroutineScope
            }

            _totalSources = resources.size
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

            // 设置超时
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
                return@coroutineScope
            }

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
            // 单个资源 6 秒超时，并过滤剔除混入的短剧条目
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
     * 独立精品短剧搜索（专供短剧专区调用，绝不混入常规影视搜索）
     */
    suspend fun searchShortDramaOnly(query: String): List<SearchResult> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext emptyList()
        ShortDramaService.searchDramas(q)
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
     * 服务端聚合搜索（SSE 流式，经 MediaHttp 走 DohDns 解析，且剔除短剧源保持独立）
     */
    private suspend fun serverAggregatedSearch(query: String) = withContext(Dispatchers.IO) {
        var call: Call? = null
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
                    _eventFlow.emit(SearchEvent.Error("登录状态失效，请重新登录"))
                    _eventFlow.emit(SearchEvent.Complete)
                    _isSearching = false
                    return@withContext
                }
                if (code < 200 || code >= 300) {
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
                Log.d(TAG, "服务端 SSE 已连接 code=$code url=$url")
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
            _eventFlow.emit(SearchEvent.Error("服务端搜索异常: ${e.message}"))
            _eventFlow.emit(SearchEvent.Complete)
            _isSearching = false
        } finally {
            try { call?.cancel() } catch (_: Exception) {}
            _serverCall = null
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
