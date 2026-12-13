package org.moontechlab.selenetv.service

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.moontechlab.selenetv.model.SearchResource
import org.moontechlab.selenetv.model.SearchResult
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.Charset
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 分页搜索结果
 */
data class SearchPageResult(
    val results: List<SearchResult>,
    val pageCount: Int
)

/**
 * 下游搜索服务
 * 用于从第三方API搜索视频资源
 */
object DownstreamService {
    private const val TAG = "DownstreamService"
    private const val MAX_SEARCH_PAGES = 5
    private const val REQUEST_TIMEOUT = 12000 // 12秒超时
    private const val DETAIL_TIMEOUT = 12000 // 详情请求 12 秒超时
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    private val okClient: OkHttpClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .connectTimeout(REQUEST_TIMEOUT.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(REQUEST_TIMEOUT.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    
    // 信任所有证书的 TrustManager
    private val trustAllCerts = arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    })
    
    // 信任所有证书的 SSLContext
    private val trustAllSslContext: SSLContext by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, trustAllCerts, SecureRandom())
        }
    }

    /**
     * 咕噜咕噜官方专线映射表 (对齐 Web 端 downstream.ts 与官方 GuluGuluTV 架构)
     * 将代理解析接口（如 1ljx.com/?url=、jx.playerjy.com/?url=、jx.xmflv.com/?url= 等）
     * 自动映射为对应高可用直连秒播切片 CMS 接口
     */
    private data class GuluMapping(
        val match: (key: String, name: String, api: String) -> Boolean,
        val targetApi: String
    )

    private val GULUGULU_MAPPINGS = listOf(
        // 01_glgl_live: 咕噜直连切片代理 / glgl.tv (Live M3U8) -> 光速专线 (高并发节点)
        GuluMapping(
            match = { key, name, api ->
                api.contains("glgl.tv") || key.contains("glgl") ||
                name.contains("咕噜专线代理解析") || name.contains("咕噜直连切片")
            },
            targetApi = "https://api.guangsuapi.com/api.php/provide/vod/"
        ),
        // 02_1ljx_main & 03_1ljx_api: 咕噜1号官方专线 / 1ljx.com 主力解析及 API 直连 -> 量子专线 (秒播切片 / 新咕噜4K)
        GuluMapping(
            match = { key, name, api ->
                api.contains("1ljx.com") || key.contains("1ljx") ||
                name.contains("1号线路") || name.contains("咕噜1号")
            },
            targetApi = "https://cj.lziapi.com/api.php/provide/vod/"
        ),
        // 04_xmflv_jx: 虾米极速秒播解析 / xmflv.com -> 红牛资源 (超清综合 / 鲸宝4K)
        GuluMapping(
            match = { key, name, api ->
                api.contains("xmflv.com") || key.contains("xmflv") ||
                name.contains("虾米") || name.contains("极速秒播解析")
            },
            targetApi = "https://www.hongniuzy2.com/api.php/provide/vod/"
        ),
        // 05_playerjy_jx: 金鹰蓝光大片解析 / playerjy.com -> 金鹰影视 (蓝光大片 / VIP4K)
        GuluMapping(
            match = { key, name, api ->
                api.contains("playerjy.com") || key.contains("playerjy") ||
                name.contains("金鹰") || name.contains("优质蓝光解析")
            },
            targetApi = "https://jyzyapi.com/api.php/provide/vod/"
        ),
        // UC影音加速专线 / ucyy.cn -> 暴风专线 (高速秒播)
        GuluMapping(
            match = { key, name, api ->
                api.contains("ucyy.cn") || key.contains("ucyy") ||
                name.contains("uc影音") || name.contains("uc_speed")
            },
            targetApi = "https://bfzyapi.com/api.php/provide/vod/"
        ),
        // 07_jsonplayer_jx: M3U8切片聚合通用解析 / jsonplayer.com -> iKun资源
        GuluMapping(
            match = { key, name, api ->
                api.contains("jsonplayer.com") || key.contains("jsonplayer") ||
                name.contains("m3u8切片聚合")
            },
            targetApi = "https://ikunzyapi.com/api.php/provide/vod/"
        ),
        // api.ukuapi.com 301 重定向至 api.ukuapi88.com
        GuluMapping(
            match = { _, _, api -> api.contains("api.ukuapi.com") },
            targetApi = "https://api.ukuapi88.com/api.php/provide/vod/"
        ),
        // 其他未知 ?url= 网页解析站兜底
        GuluMapping(
            match = { _, _, api -> api.contains("?url=") },
            targetApi = "https://hhzyapi.com/api.php/provide/vod/"
        )
    )

    /**
     * 被墙采集源 → tmdb-proxy Worker /cms/{key} 反代映射表。
     *
     * 2026-12 国内电信裸网实测：21 个采集源里 15 个被 GFW 阻断，两层死因——
     * ① 域名 DNS 污染（解析到 Facebook/Twitter IP 段）；② 真实 IP TCP 黑洞。
     * DoH 只能救第①层救不了第②层，唯一出路是让客户端只连 CF 边缘（国内可达），
     * 由 Worker 从海外回源源站。Worker 端对应 tmdb-proxy 仓库的 /cms/{key} 路由。
     */
    private val CMS_PROXY_HOST_MAP = linkedMapOf(
        "cj.lziapi.com" to "lz",        // 量子专线
        "bfzyapi.com" to "bf",          // 暴风专线
        "api.xinlangapi.com" to "xl",   // 新浪资源
        "subocaiji.com" to "sb",        // 资源帝
        "api.ukuapi.com" to "uk",       // UK资源（301 → 88）
        "api.ukuapi88.com" to "uk",
        "jszyapi.com" to "js",          // 极速资源
        "m3u8.apiyhzy.com" to "yh",     // 影巢资源
        "ikunzyapi.com" to "ikun",      // iKun资源（时通时断，顺手走代理求稳）
        "zuidazy.me" to "zd"            // 资源最（同上）
    )

    /**
     * 若配置了 Worker 代理地址且域名命中被墙映射，把 API 地址重写为
     * {worker}/cms/{key}/...；未配置 Worker 或域名不在名单时原样返回（行为不变）。
     */
    fun rewriteWithCmsProxy(api: String): String {
        if (!AppDataService.isCmsProxyEnabledSync()) return api // 用户关闭开关：完全走原直连
        val worker = AppDataService.getWorkerProxyUrlSync().trim().trimEnd('/')
        if (worker.isEmpty() || worker.contains("127.0.0.1") || worker.contains("localhost")) return api
        if (api.contains("/cms/")) return api // 已是反代 URL，防重复包裹
        val host = runCatching { java.net.URI(api.trim()).host }.getOrNull() ?: return api
        val key = CMS_PROXY_HOST_MAP[host]
            ?: CMS_PROXY_HOST_MAP.entries.firstOrNull { host.endsWith(it.key) }?.value
            ?: return api
        val path = api.trim().substringAfter(host, "")
        return "$worker/cms/$key$path"
    }

    /**
     * 获取资源真实生效的 API 基础地址（支持专线映射解析）
     */
    fun resolveEffectiveApi(resource: SearchResource): String {
        val rawApi = resource.api.trim()
        val key = resource.key.lowercase()
        val name = resource.name.lowercase()
        val apiLower = rawApi.lowercase()

        for (m in GULUGULU_MAPPINGS) {
            if (m.match(key, name, apiLower)) {
                return rewriteWithCmsProxy(m.targetApi)
            }
        }
        return rewriteWithCmsProxy(rawApi)
    }

    /**
     * 安全构建请求 URL，避免 ?url= 或已含 ? 时拼出畸形 URL
     */
    private fun buildSafeUrl(api: String, queryParam: String): String {
        val trimmed = api.trim()
        val sep = if (trimmed.contains("?")) "&" else "?"
        return "$trimmed$sep$queryParam"
    }

    /**
     * 从指定的搜索资源API搜索
     */
    suspend fun searchFromApi(
        resource: SearchResource,
        query: String
    ): List<SearchResult> = withContext(Dispatchers.IO) {
        try {
            val apiBaseUrl = resolveEffectiveApi(resource)
            val apiUrl = buildSafeUrl(apiBaseUrl, "ac=videolist&wd=${URLEncoder.encode(query, "UTF-8")}")

            // 搜索第一页
            val firstPageResult = searchPage(resource, query, 1, apiUrl)
            val results = firstPageResult.results.toMutableList()
            val pageCountFromFirst = firstPageResult.pageCount

            // 计算需要获取的页数
            val pagesToFetch = minOf(pageCountFromFirst - 1, MAX_SEARCH_PAGES - 1)

            // 并发获取其他页面
            if (pagesToFetch > 0) {
                val additionalResults = (2..pagesToFetch + 1).map { page ->
                    async {
                        val pageUrl = buildSafeUrl(apiBaseUrl, "ac=videolist&wd=${URLEncoder.encode(query, "UTF-8")}&pg=$page")
                        searchPage(resource, query, page, pageUrl).results
                    }
                }.awaitAll()

                additionalResults.forEach { pageResults ->
                    if (pageResults.isNotEmpty()) {
                        results.addAll(pageResults)
                    }
                }
            }

            // 过滤包含黄色关键词的结果
            results.filter { result ->
                !ContentFilterService.shouldFilter(result.typeName)
            }
        } catch (e: Exception) {
            Log.e(TAG, "搜索失败: ${e.message}", e)
            emptyList()
        }
    }

    /**
     * 清理 HTML 标签
     */
    private fun cleanHtmlTags(text: String?): String {
        if (text.isNullOrBlank()) return ""
        return text
            .replace(Regex("<[^>]+>"), "\n")
            .replace(Regex("\n+"), "\n")
            .replace(Regex("[ \t]+"), " ")
            .replace(Regex("^\n+|\n+$"), "")
            .trim()
            .let { decodeHtmlEntities(it) }
    }

    /**
     * 解码 HTML 实体
     */
    private fun decodeHtmlEntities(text: String): String {
        return text
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
    }

    /**
     * 分页搜索
     */
    private fun searchPage(
        resource: SearchResource,
        query: String,
        page: Int,
        url: String
    ): SearchPageResult {
        // 先查缓存
        val cached = SearchCacheService.getCachedSearchPage(resource.key, query, page)
        if (cached != null) {
            return if (cached.status == CachedPageStatus.OK) {
                SearchPageResult(cached.data, cached.pageCount ?: 1)
            } else {
                SearchPageResult(emptyList(), 1)
            }
        }

        try {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", UA)
                .header("Accept", "application/json, text/plain, */*")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .build()

            val responseBody = okClient.newCall(req).execute().use { resp ->
                if (resp.code == 403) {
                    SearchCacheService.setCachedSearchPage(
                        resource.key, query, page,
                        CachedPageStatus.FORBIDDEN, emptyList()
                    )
                    return SearchPageResult(emptyList(), 1)
                }

                if (!resp.isSuccessful) {
                    return SearchPageResult(emptyList(), 1)
                }

                val contentType = resp.header("Content-Type")
                val charset = contentType?.let {
                    Regex("charset=([^;]+)").find(it)?.groupValues?.get(1)?.lowercase()?.trim()
                }
                val bytes = resp.body?.bytes() ?: return SearchPageResult(emptyList(), 1)
                when (charset) {
                    "gbk", "gb2312" -> {
                        try {
                            String(bytes, Charset.forName("GBK"))
                        } catch (e: Exception) {
                            String(bytes, Charsets.UTF_8)
                        }
                    }
                    else -> {
                        try {
                            String(bytes, Charsets.UTF_8)
                        } catch (e: Exception) {
                            try {
                                String(bytes, Charset.forName("GBK"))
                            } catch (e2: Exception) {
                                String(bytes)
                            }
                        }
                    }
                }
            }

            val data = json.parseToJsonElement(responseBody).jsonObject
            val list = data["list"]?.jsonArray

            if (list == null || list.isEmpty()) {
                return SearchPageResult(emptyList(), 1)
            }

            val allResults = list.mapNotNull { itemElement ->
                parseSearchResultItem(itemElement.jsonObject, resource)
            }

            // 过滤出有剧集的结果
            val results = allResults.filter { it.episodes.isNotEmpty() }
            val pageCount = if (page == 1) {
                data["pagecount"]?.jsonPrimitive?.intOrNull ?: 1
            } else 1

            // 缓存成功的搜索结果
            SearchCacheService.setCachedSearchPage(
                resource.key, query, page,
                CachedPageStatus.OK, results,
                if (page == 1) pageCount else null
            )

            return SearchPageResult(results, pageCount)
        } catch (e: java.net.SocketTimeoutException) {
            // 超时缓存 timeout 状态
            SearchCacheService.setCachedSearchPage(
                resource.key, query, page,
                CachedPageStatus.TIMEOUT, emptyList()
            )
            return SearchPageResult(emptyList(), 1)
        } catch (e: Exception) {
            // 其他异常不缓存，直接返回空结果
            Log.e(TAG, "搜索页面失败: ${e.message}", e)
            return SearchPageResult(emptyList(), 1)
        }
    }


    /**
     * 解析单个搜索结果项
     */
    private fun parseSearchResultItem(
        item: JsonObject,
        resource: SearchResource
    ): SearchResult? {
        var episodes = mutableListOf<String>()
        var titles = mutableListOf<String>()

        val vodPlayUrl = item["vod_play_url"]?.jsonPrimitive?.contentOrNull
        if (!vodPlayUrl.isNullOrBlank()) {
            val vodPlayUrlArray = vodPlayUrl.split("$$$")
            var bestScore = -1

            for (group in vodPlayUrlArray) {
                val matchEpisodes = mutableListOf<String>()
                val matchTitles = mutableListOf<String>()
                val titleUrlArray = group.split("#")

                for (titleUrl in titleUrlArray) {
                    val episodeTitleUrl = titleUrl.split("$")
                    val epUrl = if (episodeTitleUrl.size >= 2) episodeTitleUrl.last().trim() else titleUrl.trim()
                    val epTitle = if (episodeTitleUrl.size >= 2) episodeTitleUrl.first().trim() else "第${matchEpisodes.size + 1}集"

                    if (epUrl.startsWith("http://") || epUrl.startsWith("https://")) {
                        matchTitles.add(epTitle)
                        matchEpisodes.add(epUrl)
                    }
                }

                if (matchEpisodes.isNotEmpty()) {
                    // 画质加权选择：集数基础分 + m3u8直链加权 + 4K/原画/蓝光 极高加权 (对齐 Web 与手机端)
                    var score = matchEpisodes.size * 10
                    val groupText = group.take(300).lowercase()
                    if (groupText.contains(".m3u8")) {
                        score += 100 // 优先原生 m3u8 切片，防止误选 /share/ 网页
                    }
                    if (groupText.contains("4k") || groupText.contains("2160") ||
                        groupText.contains("原画") || groupText.contains("蓝光") ||
                        groupText.contains("uhd")) {
                        score += 500
                    } else if (groupText.contains("2k") || groupText.contains("1440")) {
                        score += 200
                    } else if (groupText.contains("1080") || groupText.contains("超清") || groupText.contains("fhd")) {
                        score += 50
                    }

                    if (score > bestScore) {
                        bestScore = score
                        episodes = matchEpisodes
                        titles = matchTitles
                    }
                }
            }
        }

        val vodYear = item["vod_year"]?.jsonPrimitive?.contentOrNull
        val year = if (!vodYear.isNullOrBlank()) {
            Regex("\\d{4}").find(vodYear)?.value ?: "unknown"
        } else "unknown"

        val vodId = item["vod_id"]?.jsonPrimitive?.contentOrNull ?: return null
        val vodName = item["vod_name"]?.jsonPrimitive?.contentOrNull ?: return null

        return SearchResult(
            id = vodId,
            title = vodName.trim().replace(Regex("\\s+"), " "),
            poster = item["vod_pic"]?.jsonPrimitive?.contentOrNull ?: "",
            episodes = episodes,
            episodesTitles = titles,
            source = resource.key,
            sourceName = resource.name,
            classType = item["vod_class"]?.jsonPrimitive?.contentOrNull,
            year = year,
            desc = cleanHtmlTags(item["vod_content"]?.jsonPrimitive?.contentOrNull),
            typeName = item["type_name"]?.jsonPrimitive?.contentOrNull,
            // v2.9.33：采集站用 vod_douban_id=0 表示「未填写」，此前 longOrNull 把 0
            // 当成真实 ID 存入，matchesContent 里 "0" != 锚 ID → else false 整批踢掉
            // （实锤：剧集分类点开《云初令》只剩 2 源 —— 9 站里 5 站填 0 全被踢；
            // 顺带污染投票池 tier2 的 doubanIds 多数表决）。归一为 null 走标题判定。
            doubanId = item["vod_douban_id"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0 }
        )
    }

    /**
     * 通过 source+id 直接向下游 API 精确拉取单条详情。
     * 用于：详情页来自播放记录/收藏夹（带 source+id），但按标题搜索未命中该具体源时，
     * 精确补齐这一条加入结果集。失败返回 null。
     * 迁移自 mobile SearchService.getDetailSync。
     */
    suspend fun getDetailBySourceId(source: String, id: String): SearchResult? =
        withContext(Dispatchers.IO) {
            try {
                val resource = org.moontechlab.selenetv.data.Repositories.sources().getSearchResources()
                    .firstOrNull { it.key == source }
                if (resource == null) {
                    Log.w(TAG, "getDetailBySourceId: 未找到源 key=$source")
                    return@withContext null
                }

                // 优先走标准 JSON 详情接口（?ac=videolist&ids=），绝大多数 CMS 源此接口可用，
                // 且能像搜索那样自动挑选 m3u8 播放组。仅当它拿不到剧集时再回退 HTML 抓取。
                // （mobile 原逻辑是「detail 非空就走 HTML」，但部分源如 dyttzy 的 HTML 详情页已被
                //   反爬墙拦截，反而 JSON 接口完好——故这里调换优先级。）
                val fromJson = fetchJsonDetail(id, resource)
                if (fromJson != null && fromJson.episodes.isNotEmpty()) {
                    return@withContext fromJson
                }

                if (!resource.detail.isNullOrBlank()) {
                    val sp = fetchSpecialSourceDetail(id, resource)
                    if (sp != null && sp.episodes.isNotEmpty()) {
                        return@withContext sp
                    }
                    Log.w(TAG, "getDetailBySourceId: JSON 与 HTML 均无可用剧集 key=$source id=$id")
                }
                fromJson // 可能为 null 或 episodes 为空（交由调用方决定是否使用）
            } catch (e: Exception) {
                Log.e(TAG, "getDetailBySourceId 失败: ${e.message}", e)
                null
            }
        }

    /**
     * 标准 JSON 详情接口（?ac=videolist&ids=）解析为单条 SearchResult。无果返回 null。
     */
    private fun fetchJsonDetail(id: String, resource: SearchResource): SearchResult? {
        val effectiveApi = resolveEffectiveApi(resource)
        val detailUrl = buildSafeUrl(effectiveApi, "ac=videolist&ids=$id")
        val body = httpGet(detailUrl, "application/json") ?: return null

        val list = try {
            json.parseToJsonElement(body).jsonObject["list"]?.jsonArray
        } catch (e: Exception) {
            Log.w(TAG, "fetchJsonDetail: 响应非 JSON url=$detailUrl 前 120 字符=${body.take(120)}")
            return null
        }
        if (list.isNullOrEmpty()) return null

        val item = list[0].jsonObject
        // 复用搜索项解析；强制 id 为请求值，避免下游详情返回的 vod_id 与请求不一致
        val base = parseSearchResultItem(item, resource)?.copy(id = id) ?: return null

        // 播放源为空时，从 vod_content 兜底抓取 m3u8（迁移自 mobile）
        if (base.episodes.isEmpty()) {
            val content = item["vod_content"]?.jsonPrimitive?.contentOrNull
            if (!content.isNullOrBlank()) {
                val m3u8 = Regex("""https?://[^\s<>"]+\.m3u8""")
                    .findAll(content).map { it.value }.toList()
                if (m3u8.isNotEmpty()) {
                    return base.copy(
                        episodes = m3u8,
                        episodesTitles = m3u8.indices.map { (it + 1).toString() },
                    )
                }
            }
        }
        return base
    }

    /**
     * 特殊源详情（detail 非空）：抓取 HTML 详情页并正则解析 m3u8/标题/封面等。
     * 迁移自 mobile SearchService._handleSpecialSourceDetail。
     */
    private fun fetchSpecialSourceDetail(id: String, resource: SearchResource): SearchResult? {
        val detailUrl = "${resource.detail}/index.php/vod/detail/id/$id.html"
        val html = httpGet(detailUrl, "text/html") ?: return null

        // ffzy 源使用更严格的正则，其余源/未命中时退回通用 m3u8 正则
        var matches: List<String> = if (resource.key == "ffzy") {
            Regex("""\$(https?://[^"'\s]+?/\d{8}/\d+_[a-f0-9]+/index\.m3u8)""")
                .findAll(html).map { it.value }.toList()
        } else emptyList()

        if (matches.isEmpty()) {
            matches = Regex("""\$(https?://[^"'\s]+?\.m3u8)""")
                .findAll(html).map { it.value }.toList()
        }

        // 去重并清理链接前缀（去掉开头的 $ 与可能的括号后缀）
        val episodes = matches.toSet().toList().map { link ->
            val l = link.substring(1)
            val paren = l.indexOf('(')
            if (paren > 0) l.substring(0, paren) else l
        }
        if (episodes.isEmpty()) return null

        val titles = episodes.indices.map { (it + 1).toString() }
        val title = Regex("""<h1[^>]*>([^<]+)</h1>""").find(html)?.groupValues?.get(1)?.trim() ?: ""
        val desc = Regex("""<div[^>]*class=["']sketch["'][^>]*>([\s\S]*?)</div>""")
            .find(html)?.groupValues?.get(1)?.let { cleanHtmlTags(it) } ?: ""
        val cover = Regex("""https?://[^"'\s]+?\.jpg""").find(html)?.value?.trim() ?: ""
        val year = Regex(""">(\d{4})<""").find(html)?.groupValues?.get(1) ?: "unknown"

        return SearchResult(
            id = id,
            title = title.replace(Regex("\\s+"), " ").trim(),
            poster = cover,
            episodes = episodes,
            episodesTitles = titles,
            source = resource.key,
            sourceName = resource.name,
            classType = "",
            year = year,
            desc = desc,
            typeName = "",
            doubanId = null,
        )
    }

    /**
     * 简单 GET（信任所有证书），失败/非 2xx 返回 null。详情拉取用，与搜索分页解耦。
     */
    private fun httpGet(url: String, accept: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", UA)
                .header("Accept", accept)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .build()
            okClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "httpGet 非 2xx: ${resp.code} url=$url")
                    return null
                }
                resp.body?.string()
            }
        } catch (e: Exception) {
            Log.e(TAG, "httpGet 失败: $url ${e.message}")
            null
        }
    }
}
