package org.moontechlab.selenetv.service

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.moontechlab.selenetv.model.FavoriteItem
import org.moontechlab.selenetv.model.LiveSource
import org.moontechlab.selenetv.model.PlayRecord
import org.moontechlab.selenetv.model.SearchResource
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * API 异常类
 */
class ApiException(
    message: String,
    val statusCode: Int = -1
) : Exception(message)

/**
 * API 服务
 * 处理与后端服务器的所有 HTTP 通信
 * 注意：所有方法都是阻塞方法，需要在后台线程调用
 * 如果请求失败会抛出 ApiException
 */
object ApiService {
    private const val TAG = "ApiService"
    private const val TIMEOUT = 30000 // 30 seconds
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val apiClient: OkHttpClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .connectTimeout(TIMEOUT.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(TIMEOUT.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(TIMEOUT.toLong(), TimeUnit.MILLISECONDS)
            .build()
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    // ==================== 私有辅助方法 ====================

    /**
     * 获取基础URL
     */
    private fun getBaseUrl(): String {
        return AppDataService.getServerUrlSync()
            ?: throw ApiException("服务器地址未配置，请先登录")
    }

    /**
     * 获取认证cookies
     */
    private fun getCookies(): String {
        return AppDataService.getCookiesSync()
            ?: throw ApiException("未登录，请先登录")
    }

    /**
     * 构建完整URL
     */
    private fun buildUrl(endpoint: String): String {
        val baseUrl = getBaseUrl()
        getCookies() // 验证登录状态

        val cleanBaseUrl = if (baseUrl.endsWith("/")) baseUrl.dropLast(1) else baseUrl
        val cleanEndpoint = if (endpoint.startsWith("/")) endpoint else "/$endpoint"
        return "$cleanBaseUrl$cleanEndpoint"
    }

    /**
     * 执行 HTTP 请求并返回响应文本，失败时抛出 ApiException
     */
    private fun executeRequest(
        url: String,
        method: String,
        jsonBody: String? = null,
        includeAuth: Boolean = true,
        detailedError: Boolean = true,
    ): String {
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")

        if (includeAuth) {
            val cookies = getCookies()
            builder.header("Cookie", cookies)
        }

        val reqBody = when (method) {
            "POST" -> (jsonBody ?: "{}").toRequestBody(JSON_MEDIA_TYPE)
            "DELETE" -> "".toRequestBody(JSON_MEDIA_TYPE)
            else -> null
        }
        builder.method(method, reqBody)

        apiClient.newCall(builder.build()).execute().use { resp ->
            val statusCode = resp.code
            if (statusCode == 401) {
                throw ApiException("登录状态失效，请重新登录", statusCode)
            }
            if (statusCode !in 200..299) {
                val errorMessage = if (detailedError) {
                    when (statusCode) {
                        400 -> "请求参数错误"
                        403 -> "没有权限访问"
                        404 -> "请求的资源不存在"
                        500 -> "服务器内部错误"
                        else -> "网络请求失败 ($statusCode)"
                    }
                } else {
                    "网络请求失败 ($statusCode)"
                }
                throw ApiException(errorMessage, statusCode)
            }
            return resp.body?.string().orEmpty()
        }
    }

    private fun <T> parseResponse(
        responseText: String,
        transform: ((JsonObject) -> T)? = null
    ): T {
        return try {
            if (transform != null) {
                val jsonObject = json.parseToJsonElement(responseText).jsonObject
                transform(jsonObject)
            } else {
                @Suppress("UNCHECKED_CAST")
                responseText as T
            }
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            throw ApiException("响应数据解析失败: ${e.message}", 200)
        }
    }

    // ==================== HTTP 方法 ====================

    /**
     * GET 请求
     */
    private fun <T> get(
        endpoint: String,
        queryParameters: Map<String, String>? = null,
        transform: ((JsonObject) -> T)? = null
    ): T {
        var url = buildUrl(endpoint)
        if (!queryParameters.isNullOrEmpty()) {
            val params = queryParameters.entries.joinToString("&") { (key, value) ->
                "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
            }
            url = "$url?$params"
        }

        val responseText = executeRequest(url, "GET", detailedError = true)
        return parseResponse(responseText, transform)
    }

    /**
     * POST 请求
     */
    private fun <T> post(
        endpoint: String,
        body: Map<String, Any?>? = null,
        transform: ((JsonObject) -> T)? = null
    ): T {
        val url = buildUrl(endpoint)
        val jsonBody = if (body != null) {
            json.encodeToString(JsonObject.serializer(), buildJsonObject(body))
        } else null
        val responseText = executeRequest(url, "POST", jsonBody = jsonBody, detailedError = true)
        return parseResponse(responseText, transform)
    }

    /**
     * DELETE 请求
     */
    private fun <T> delete(
        endpoint: String,
        transform: ((JsonObject) -> T)? = null
    ): T {
        val url = buildUrl(endpoint)
        val responseText = executeRequest(url, "DELETE", detailedError = true)
        return parseResponse(responseText, transform)
    }

    /**
     * 构建 JsonObject
     */
    private fun buildJsonObject(map: Map<String, Any?>): JsonObject {
        return buildJsonObject {
            map.forEach { (key, value) ->
                when (value) {
                    is String -> put(key, JsonPrimitive(value))
                    is Number -> put(key, JsonPrimitive(value))
                    is Boolean -> put(key, JsonPrimitive(value))
                    is Map<*, *> -> {
                        @Suppress("UNCHECKED_CAST")
                        put(key, buildJsonObject(value as Map<String, Any?>))
                    }
                    null -> put(key, JsonNull)
                    else -> put(key, JsonPrimitive(value.toString()))
                }
            }
        }
    }

    // ==================== 收藏夹 API ====================

    /**
     * 获取收藏夹列表
     * @throws ApiException 请求失败时抛出
     */
    fun getFavorites(): List<FavoriteItem> {
        val data = get<JsonObject>("/api/favorites") { it }
        val favorites = mutableListOf<FavoriteItem>()
        data.forEach { (key, itemElement) ->
            val itemData = itemElement.jsonObject
            val parts = key.split("+")
            val source = if (parts.size > 1) parts[0] else ""
            val id = if (parts.size > 1) parts[1] else key

            favorites.add(
                FavoriteItem(
                    id = id,
                    source = source,
                    title = itemData["title"]?.jsonPrimitive?.contentOrNull ?: "",
                    sourceName = itemData["source_name"]?.jsonPrimitive?.contentOrNull ?: "",
                    year = itemData["year"]?.jsonPrimitive?.contentOrNull ?: "",
                    cover = itemData["cover"]?.jsonPrimitive?.contentOrNull ?: "",
                    totalEpisodes = itemData["total_episodes"]?.jsonPrimitive?.intOrNull ?: 0,
                    saveTime = itemData["save_time"]?.jsonPrimitive?.longOrNull ?: 0L,
                    origin = itemData["origin"]?.jsonPrimitive?.contentOrNull ?: ""
                )
            )
        }
        favorites.sortByDescending { it.saveTime }
        return favorites.filter { it.origin != "live" }
    }

    /**
     * 添加收藏
     * @throws ApiException 请求失败时抛出
     */
    fun addFavorite(source: String, id: String, favoriteData: Map<String, Any?>) {
        val key = "$source+$id"
        val body = mapOf("key" to key, "favorite" to favoriteData)
        post<JsonObject>("/api/favorites", body) { it }
    }

    /**
     * 取消收藏
     * @throws ApiException 请求失败时抛出
     */
    fun unfavorite(source: String, id: String) {
        val key = "$source+$id"
        val encodedKey = URLEncoder.encode(key, "UTF-8")
        delete<JsonObject>("/api/favorites?key=$encodedKey") { it }
    }

    // ==================== 搜索历史 API ====================

    /**
     * 获取搜索历史
     * @throws ApiException 请求失败时抛出
     */
    fun getSearchHistory(): List<String> {
        val url = buildUrl("/api/searchhistory")
        val responseText = executeRequest(url, "GET", detailedError = false)
        return try {
            json.decodeFromString<List<String>>(responseText)
        } catch (e: Exception) {
            throw ApiException("响应数据解析失败: ${e.message}", 200)
        }
    }

    /**
     * 添加搜索历史
     * @throws ApiException 请求失败时抛出
     */
    fun addSearchHistory(query: String) {
        val url = buildUrl("/api/searchhistory")
        val jsonBody = json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject(mapOf("keyword" to query))
        )
        executeRequest(url, "POST", jsonBody = jsonBody, detailedError = false)
    }

    /**
     * 清空搜索历史
     * @throws ApiException 请求失败时抛出
     */
    fun clearSearchHistory() {
        delete<JsonObject>("/api/searchhistory") { it }
    }

    /**
     * 删除单个搜索历史
     * @throws ApiException 请求失败时抛出
     */
    fun deleteSearchHistory(query: String) {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        delete<JsonObject>("/api/searchhistory?keyword=$encodedQuery") { it }
    }

    // ==================== 播放记录 API ====================

    /**
     * 获取播放记录
     * @throws ApiException 请求失败时抛出
     */
    fun getPlayRecords(): Map<String, PlayRecord> {
        val data = get<JsonObject>("/api/playrecords") { it }
        val playRecords = mutableMapOf<String, PlayRecord>()
        data.forEach { (key, itemElement) ->
            val itemData = itemElement.jsonObject
            val parts = key.split("+")
            val source = if (parts.size > 1) parts[0] else ""
            val id = if (parts.size > 1) parts[1] else key

            playRecords[key] = PlayRecord(
                id = id,
                source = source,
                title = itemData["title"]?.jsonPrimitive?.contentOrNull ?: "",
                sourceName = itemData["source_name"]?.jsonPrimitive?.contentOrNull ?: "",
                year = itemData["year"]?.jsonPrimitive?.contentOrNull ?: "",
                cover = itemData["cover"]?.jsonPrimitive?.contentOrNull ?: "",
                index = itemData["index"]?.jsonPrimitive?.intOrNull ?: 0,
                totalEpisodes = itemData["total_episodes"]?.jsonPrimitive?.intOrNull ?: 0,
                playTime = itemData["play_time"]?.jsonPrimitive?.longOrNull ?: 0L,
                totalTime = itemData["total_time"]?.jsonPrimitive?.longOrNull ?: 0L,
                saveTime = itemData["save_time"]?.jsonPrimitive?.longOrNull ?: 0L,
                searchTitle = itemData["search_title"]?.jsonPrimitive?.contentOrNull ?: ""
            )
        }
        return playRecords
    }

    /**
     * 保存播放记录
     * @throws ApiException 请求失败时抛出
     */
    fun savePlayRecord(playRecord: PlayRecord) {
        val key = "${playRecord.source}+${playRecord.id}"
        val body = mapOf(
            "key" to key,
            "record" to mapOf(
                "id" to playRecord.id,
                "source" to playRecord.source,
                "title" to playRecord.title,
                "source_name" to playRecord.sourceName,
                "year" to playRecord.year,
                "cover" to playRecord.cover,
                "index" to playRecord.index,
                "total_episodes" to playRecord.totalEpisodes,
                "play_time" to playRecord.playTime,
                "total_time" to playRecord.totalTime,
                "save_time" to playRecord.saveTime,
                "search_title" to playRecord.searchTitle
            )
        )
        post<JsonObject>("/api/playrecords", body) { it }
    }

    /**
     * 删除播放记录
     * @throws ApiException 请求失败时抛出
     */
    fun deletePlayRecord(source: String, id: String) {
        val key = "$source+$id"
        val encodedKey = URLEncoder.encode(key, "UTF-8")
        delete<JsonObject>("/api/playrecords?key=$encodedKey") { it }
    }

    /**
     * 清空播放记录
     * @throws ApiException 请求失败时抛出
     */
    fun clearPlayRecords() {
        delete<JsonObject>("/api/playrecords") { it }
    }

    // ==================== 直播源 API ====================

    /**
     * 获取直播源列表
     * @throws ApiException 请求失败时抛出
     */
    fun getLiveSources(): List<LiveSource> {
        val url = buildUrl("/api/live/sources")
        val responseText = executeRequest(url, "GET", detailedError = false)

        return try {
            val rootObj = json.parseToJsonElement(responseText).jsonObject
            val dataArray = rootObj["data"]?.jsonArray ?: return emptyList()

            dataArray.mapNotNull { element ->
                try {
                    val obj = element.jsonObject
                    val disabled = obj["disabled"]?.jsonPrimitive?.booleanOrNull ?: false
                    if (disabled) return@mapNotNull null
                    LiveSource(
                        key = obj["key"]?.jsonPrimitive?.contentOrNull ?: "",
                        name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "",
                        url = obj["url"]?.jsonPrimitive?.contentOrNull ?: "",
                        ua = obj["ua"]?.jsonPrimitive?.contentOrNull ?: "",
                        epg = obj["epg"]?.jsonPrimitive?.contentOrNull ?: "",
                        from = obj["from"]?.jsonPrimitive?.contentOrNull ?: "",
                        disabled = disabled
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "解析直播源条目失败: ${e.message}")
                    null
                }
            }.filter { it.key.isNotEmpty() && it.url.isNotEmpty() }
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            throw ApiException("响应数据解析失败: ${e.message}", 200)
        }
    }

    // ==================== 搜索资源 API ====================

    /**
     * 获取搜索资源列表
     * @throws ApiException 请求失败时抛出
     */
    fun getSearchResources(): List<SearchResource> {
        val url = buildUrl("/api/search/resources")
        val responseText = executeRequest(url, "GET", detailedError = false)

        return try {
            val list = json.decodeFromString<List<SearchResource>>(responseText)
            org.moontechlab.selenetv.data.local.LocalStore.saveServerSourcesBackup(list)
            list
        } catch (e: Exception) {
            throw ApiException("响应数据解析失败: ${e.message}", 200)
        }
    }

    /**
     * v2.9.40：带短超时的源列表拉取 —— 专给**搜索路径**用。
     *
     * 旧实现在搜索协程里直接调 [getSearchResources]，而它走的是 30s 超时的 [apiClient]。
     * 服务端慢 / 不通时，整个搜索在这一步被卡住最多 30 秒，一个源都不出 ——
     * 用户看到的就是「一直转圈、很久才出源」，且与 DoH 开关无关。
     * 源列表是「有本地备份、晚一点到也无所谓」的数据，绝不该阻塞搜索首帧。
     */
    fun getSearchResourcesFast(timeoutMs: Long = 4_000L): List<SearchResource> {
        val url = buildUrl("/api/search/resources")
        val fast = apiClient.newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
        val cookies = getCookies()
        if (cookies.isNotBlank()) builder.header("Cookie", cookies)
        fast.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw ApiException("获取源列表失败 (${resp.code})", resp.code)
            }
            val text = resp.body?.string().orEmpty()
            if (text.isBlank()) throw ApiException("源列表返回空响应", 200)
            val list = try {
                json.decodeFromString<List<SearchResource>>(text)
            } catch (e: Exception) {
                throw ApiException("源列表解析失败: ${e.message}", 200)
            }
            if (list.isNotEmpty()) {
                org.moontechlab.selenetv.data.local.LocalStore.saveServerSourcesBackup(list)
            }
            return list
        }
    }
}
