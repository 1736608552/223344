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
import org.moontechlab.selenetv.model.FavoriteItem
import org.moontechlab.selenetv.model.LiveSource
import org.moontechlab.selenetv.model.PlayRecord
import org.moontechlab.selenetv.model.SearchResource
import org.moontechlab.selenetv.model.SearchResult
import java.io.BufferedReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import okhttp3.Request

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
     * 创建 HTTP 连接
     */
    private fun createConnection(
        url: String,
        method: String,
        includeAuth: Boolean = true
    ): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = TIMEOUT
        connection.readTimeout = TIMEOUT
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", "application/json")

        if (includeAuth) {
            val cookies = getCookies()
            connection.setRequestProperty("Cookie", cookies)
        }

        return connection
    }

    /**
     * 处理响应，失败时抛出 ApiException
     */
    private fun <T> handleResponse(
        connection: HttpURLConnection,
        transform: ((JsonObject) -> T)? = null
    ): T {
        val statusCode = connection.responseCode

        // 处理401未授权
        if (statusCode == 401) {
            throw ApiException("登录状态失效，请重新登录", statusCode)
        }

        // 处理其他错误状态码
        if (statusCode < 200 || statusCode >= 300) {
            val errorMessage = when (statusCode) {
                400 -> "请求参数错误"
                403 -> "没有权限访问"
                404 -> "请求的资源不存在"
                500 -> "服务器内部错误"
                else -> "网络请求失败 ($statusCode)"
            }
            throw ApiException(errorMessage, statusCode)
        }

        // 处理成功响应
        return try {
            val responseText = connection.inputStream.bufferedReader().use(BufferedReader::readText)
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
            throw ApiException("响应数据解析失败: ${e.message}", statusCode)
        } finally {
            connection.disconnect()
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

        val connection = createConnection(url, "GET")
        return handleResponse(connection, transform)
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
        val connection = createConnection(url, "POST")
        connection.doOutput = true

        if (body != null) {
            val jsonBody = json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject(body)
            )
            OutputStreamWriter(connection.outputStream).use { writer ->
                writer.write(jsonBody)
                writer.flush()
            }
        }

        return handleResponse(connection, transform)
    }

    /**
     * DELETE 请求
     */
    private fun <T> delete(
        endpoint: String,
        transform: ((JsonObject) -> T)? = null
    ): T {
        val url = buildUrl(endpoint)
        val connection = createConnection(url, "DELETE")
        return handleResponse(connection, transform)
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
        val connection = createConnection(url, "GET")
        
        val statusCode = connection.responseCode
        if (statusCode == 401) {
            throw ApiException("登录状态失效，请重新登录", statusCode)
        }
        if (statusCode < 200 || statusCode >= 300) {
            throw ApiException("网络请求失败 ($statusCode)", statusCode)
        }
        
        return try {
            val responseText = connection.inputStream.bufferedReader().use(BufferedReader::readText)
            json.decodeFromString<List<String>>(responseText)
        } catch (e: Exception) {
            throw ApiException("响应数据解析失败: ${e.message}", statusCode)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * 添加搜索历史
     * @throws ApiException 请求失败时抛出
     */
    fun addSearchHistory(query: String) {
        val url = buildUrl("/api/searchhistory")
        val connection = createConnection(url, "POST")
        connection.doOutput = true
        
        val jsonBody = json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject(mapOf("keyword" to query))
        )
        OutputStreamWriter(connection.outputStream).use { writer ->
            writer.write(jsonBody)
            writer.flush()
        }
        
        val statusCode = connection.responseCode
        if (statusCode == 401) {
            throw ApiException("登录状态失效，请重新登录", statusCode)
        }
        if (statusCode < 200 || statusCode >= 300) {
            throw ApiException("网络请求失败 ($statusCode)", statusCode)
        }
        connection.disconnect()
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
        val connection = createConnection(url, "GET")

        val statusCode = connection.responseCode
        if (statusCode == 401) {
            throw ApiException("登录状态失效，请重新登录", statusCode)
        }
        if (statusCode < 200 || statusCode >= 300) {
            throw ApiException("网络请求失败 ($statusCode)", statusCode)
        }

        return try {
            val responseText = connection.inputStream.bufferedReader().use(BufferedReader::readText)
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
            throw ApiException("响应数据解析失败: ${e.message}", statusCode)
        } finally {
            connection.disconnect()
        }
    }

    // ==================== 搜索资源 API ====================

    /**
     * 获取搜索资源列表
     * @throws ApiException 请求失败时抛出
     */
    fun getSearchResources(): List<SearchResource> {
        val url = buildUrl("/api/search/resources")
        val connection = createConnection(url, "GET")
        
        val statusCode = connection.responseCode
        if (statusCode == 401) {
            throw ApiException("登录状态失效，请重新登录", statusCode)
        }
        if (statusCode < 200 || statusCode >= 300) {
            throw ApiException("网络请求失败 ($statusCode)", statusCode)
        }
        
        return try {
            val responseText = connection.inputStream.bufferedReader().use(BufferedReader::readText)
            val list = json.decodeFromString<List<SearchResource>>(responseText)
            org.moontechlab.selenetv.data.local.LocalStore.saveServerSourcesBackup(list)
            list
        } catch (e: Exception) {
            throw ApiException("响应数据解析失败: ${e.message}", statusCode)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * v2.9.42：源表「短超时 + 走共享连接池」拉取。
     *
     * [getSearchResources] 走的是 30s 超时的 HttpURLConnection —— 服务端慢 / 不通时，
     * 任何在搜索首帧同步调它的地方都会被卡住最多 30 秒，一个源都不出，
     * 现场表现就是「一直转圈、很久才出源」，且切换 DoH 开关毫无改善（这是 HTTP 超时，不是 DNS）。
     *
     * 这里改成走 [MediaHttp.httpClient]（与 SSE 搜索共用同一个 OkHttp ConnectionPool）：
     *   · 4s 封顶，失败就抛，调用方回退本地备份；
     *   · 顺带把 TCP/TLS 连接养在池子里，下一次搜索直接复用（实测复用后 time_appconnect=0.000s）。
     */
    fun getSearchResourcesFast(timeoutMs: Long = 4_000L): List<SearchResource> {
        val url = buildUrl("/api/search/resources")
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Cookie", getCookies())
            .build()
        val call = MediaHttp.httpClient.newCall(request)
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        call.execute().use { resp ->
            val code = resp.code
            if (code == 401) throw ApiException("登录状态失效，请重新登录", code)
            if (code < 200 || code >= 300) throw ApiException("网络请求失败 ($code)", code)
            val text = resp.body?.string().orEmpty()
            if (text.isBlank()) throw ApiException("响应为空", code)
            val list = json.decodeFromString<List<SearchResource>>(text)
            if (list.isNotEmpty()) {
                org.moontechlab.selenetv.data.local.LocalStore.saveServerSourcesBackup(list)
            }
            return list
        }
    }

    /**
     * v2.9.43：详情页源搜索主路 —— 对齐网页端/手机端播放页的「/api/search 全量聚合」。
     *
     * 网页端与手机端播放页（详情页点开剧集后的源列表）从来不用 SSE：
     * 一次 `GET /api/search?q=` 拿后端聚合好的全量结果（20s 超时），
     * 源数 <5 时带时间戳绕过 Vercel 边缘缓存重取（v2.8.18 同款现场：
     * 后端把「部分采集站 15s 内没返回」的残缺结果也标了 2h 的 public 缓存，
     * 之后所有人搜同一部片都只有那几条源）。TV 详情页此前走 SSE 逐源流，
     * 用户看到的就是「手机/网页端快而准，TV 又慢源又少」。
     *
     * 走 [MediaHttp.httpClient]：与 SSE/保活共用同一个 OkHttp ConnectionPool，
     * 热连接复用（time_appconnect=0.000s）。
     */
    fun fetchAggregatedSearch(
        query: String,
        bypassCache: Boolean = false,
        timeoutMs: Long = 20_000L,
    ): List<SearchResult> {
        val normalized = normalizeSearchQuery(query)
        if (normalized.isBlank()) return emptyList()
        val url = buildUrl("/api/search") +
            "?q=" + URLEncoder.encode(normalized, "UTF-8") +
            (if (bypassCache) "&_t=${System.currentTimeMillis()}" else "")
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .header("Cookie", getCookies())
            .build()
        val call = MediaHttp.httpClient.newCall(request)
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        call.execute().use { resp ->
            val code = resp.code
            if (code == 401) throw ApiException("登录状态失效，请重新登录", code)
            if (code < 200 || code >= 300) throw ApiException("网络请求失败 ($code)", code)
            val text = resp.body?.string().orEmpty()
            if (text.isBlank()) return emptyList()
            val root = json.parseToJsonElement(text).jsonObject
            val arr = root["results"]?.jsonArray ?: return emptyList()
            return arr.mapNotNull { el ->
                runCatching { json.decodeFromJsonElement(SearchResult.serializer(), el) }.getOrNull()
            }.distinctBy { "${it.source}+${it.id}" }
        }
    }

    /**
     * 与手机端 api_service._normalizeSearchQuery 1:1 的搜索词归一化
     * （v2.5.77/79/81 全套）：全角→半角、剥装饰性符号与 emoji/零宽字符、
     * 中文标点映射、连续空白 collapse、小写化。后端 LunaTV 对
     * 「ＭＥ！」和「ME!」是两个串，不归一化会落不到同一条目。
     */
    fun normalizeSearchQuery(query: String): String {
        if (query.isEmpty()) return ""
        val buf = StringBuilder()
        var i = 0
        while (i < query.length) {
            val c = query[i]
            val rune: Int = if (Character.isHighSurrogate(c) && i + 1 < query.length &&
                Character.isLowSurrogate(query[i + 1])
            ) {
                val cp = Character.toCodePoint(c, query[i + 1])
                i += 2
                cp
            } else {
                i++
                c.code
            }
            if (rune < 0x80) {
                // 控制字符（保留普通空格）跳过
                if (rune < 0x20 && rune != 0x20) continue
                // 剥装饰性符号（不动字母/数字/空格/连字符/句点）
                if (rune in DECORATIVE_ASCII) continue
                buf.appendCodePoint(rune)
                continue
            }
            // 全角空格 → 半角空格
            if (rune == 0x3000) {
                buf.append(' ')
                continue
            }
            // 全角 ASCII 可打印区 0xFF01..0xFF5E → 半角 0x21..0x7E（符号同样剥掉）
            if (rune in 0xFF01..0xFF5E) {
                val ascii = rune - 0xFEE0
                if (ascii in DECORATIVE_ASCII) continue
                buf.appendCodePoint(ascii)
                continue
            }
            when (rune) {
                0xFF0C -> buf.append(',')
                0x3002 -> buf.append('.')
                0xFF1F, 0xFF01 -> {}
                0xFF1A -> buf.append(':')
                0xFF1B -> buf.append(';')
                0x200B, 0x200C, 0x200D, 0xFEFF, 0x2060 -> {}
                in 0x1F300..0x1FAFF, in 0x2600..0x27BF,
                in 0x1F000..0x1F1FF, in 0x1F200..0x1F2FF -> {}
                else -> buf.appendCodePoint(rune)
            }
        }
        return buf.toString()
            .replace(Regex("\\s+"), " ")
            .lowercase()
            .trim()
    }

    private val DECORATIVE_ASCII = intArrayOf(
        0x21, 0x3F, 0x27, 0x22, 0x26, 0x2B, 0x28, 0x29, 0x2A, 0x23,
        0x40, 0x7E, 0x5E, 0x60, 0x7C, 0x5C, 0x2F, 0x3C, 0x3E, 0x3D,
    )
}
