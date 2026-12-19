// SPDX-License-Identifier: GPL-3.0-only
package org.moontechlab.selenetv.hongguo

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.moontechlab.selenetv.service.DohDns
import java.io.IOException
import java.util.concurrent.TimeUnit

object HongguoStreamResolver {
    val client = OkHttpClient.Builder()
        .dns(DohDns.fallbackDns)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * 清理网络连接池 (在电视睡眠唤醒或网络波动重连时调用，彻底拔除已失效的僵尸 TCP Socket)
     */
    /**
     * App 内一键换发全新合法设备号。
     *
     * v2.7.98: 原实现顺手会拉上游清单「热更」协议参数与 V5 密钥，这条通道依赖
     *   GitHub（jsdelivr / ghproxy），国内电视基本连不上，等于每次点击白等一轮
     *   网络超时；而且真拉到新版参数时会把老 APK 的签名逻辑改到不兼容。现在
     *   参数只随 APK 版本走，这里只做「连接池驱逐 + 换发全新设备身份」。
     */
    fun resetDeviceSession(): Map<String, String> {
        evictConnections()
        val fresh = PlaybackDeviceSession.shared.resetAll(client)
        val devId = fresh.values["device_id"] ?: ""
        val iid = fresh.values["iid"] ?: ""
        val kernelVer = "${VendorConstants.mobileV5VersionName} (${VendorConstants.mobileV5VersionCode})"
        HongguoDiagnostic.log(
            "INFO", "context", "RESET_DEVICE_SESSION",
            "已换发全新设备身份: did=$devId"
        )
        HongguoDiagnostic.updateReport(
            stage = "device_session",
            code = "RESET_OK",
            summary = "已换发全新设备 did=$devId"
        )
        return mapOf(
            "deviceId" to devId,
            "installId" to iid,
            "cookie" to fresh.cookie,
            "kernelVersion" to kernelVer,
        )
    }

    fun evictConnections() {
        try {
            client.connectionPool.evictAll()
        } catch (_: Throwable) {}
        try {
            ContentRepository.defaultHttp.connectionPool.evictAll()
        } catch (_: Throwable) {}
    }

    private val signer = Signer()
    private val episodeVidsCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    private val seriesIntroCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * 上游声明的总集数（来自 `episode_cnt`）。
     *
     * 存在的理由：红果**搜索建议接口**（`incent_resource/suggestion`）返回的 `vid_list`
     * 只带**前 3 集预览**，而同一响应里的 `episode_cnt` 是真实总集数（实测 95 / 135）。
     * 如果把这 3 条当成「全剧分集」缓存下来，第 4 集起就永远取不到 vid
     * —— 用户侧表现就是「只能播前三集」。所以缓存必须带上总集数做完整性校验。
     */
    private val episodeExpectCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * 该剧的分集缓存是否已通过完整性校验。
     * 只有「走完整解析通道拿到的全量列表」或「预热时明确知道总集数且长度够」才置 true。
     * 未通过校验的缓存只当候选，取用时仍要复核 —— 否则一条 3 集的预览就能把整部剧锁死。
     */
    private val episodeVidsVerified = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * 写入分集缓存并记录总集数，**谁长用谁**（避免「3 集预览」把已拿到的全量列表挤掉）。
     *
     * @param verified 这份列表是否已确认是全集；false 表示只是候选，取用时还要再校验
     */
    private fun storeEpisodeVids(
        cleanId: String,
        vids: List<String>,
        expectedCount: Int,
        verified: Boolean = true,
    ): List<String> {
        if (vids.isEmpty()) return episodeVidsCache[cleanId] ?: vids
        if (expectedCount > 0) episodeExpectCache[cleanId] = expectedCount
        val existing = episodeVidsCache[cleanId]
        if (existing != null && existing.size > vids.size) {
            // 新列表更短：保留旧列表，验证标记也只允许「升级」不允许被降级
            if (verified) episodeVidsVerified[cleanId] = true
            return existing
        }
        episodeVidsCache[cleanId] = vids
        episodeVidsVerified[cleanId] = verified
        return vids
    }

    /**
     * 外部预热/缓存短剧 VID 列表 (如搜索结果携带时提前写入，实现秒开)
     *
     * @param expectedCount 上游 `episode_cnt`。搜索结果里通常只有前几集 vid，必须把总集数一起记下来，
     *                      否则 `fetchEpisodeVids` 无从判断这份缓存是不是残缺的。
     */
    fun cacheEpisodeVids(seriesId: String, vids: List<String>, expectedCount: Int = 0) {
        val cleanId = seriesId.trim().removePrefix("hongguo:").trim()
        if (cleanId.isEmpty() || vids.isEmpty()) return
        // 只有「知道总集数且条数够」才认定为已验证；否则只当候选缓存
        val complete = expectedCount > 0 && vids.size >= expectedCount
        storeEpisodeVids(cleanId, vids, expectedCount, verified = complete)
    }

    /**
     * 丢弃某剧的分集缓存，强制下次重新拉全量。
     * 播放侧发现「本集序号超出列表长度」时调用（分集列表可能来自上游预览）。
     */
    fun invalidateEpisodeVids(seriesId: String) {
        val cleanId = seriesId.trim().removePrefix("hongguo:").trim()
        if (cleanId.isEmpty()) return
        episodeVidsCache.remove(cleanId)
        episodeExpectCache.remove(cleanId)
        episodeVidsVerified.remove(cleanId)
        HongguoDiagnostic.log("INFO", "stream_resolver", "VID_CACHE_CLEARED", "已清空分集缓存 (seriesId=$cleanId)")
    }

    /**
     * 外部预热/缓存短剧简介
     */
    fun cacheSeriesIntro(seriesId: String, intro: String) {
        val cleanId = seriesId.trim().removePrefix("hongguo:").trim()
        if (cleanId.isNotEmpty() && intro.isNotEmpty()) {
            seriesIntroCache[cleanId] = intro
        }
    }

    /**
     * 获取已缓存的短剧简介 (在 fetchEpisodeVids 解析 Web SSR 时自动提取并缓存)
     */
    fun getCachedSeriesIntro(seriesId: String): String {
        val cleanId = seriesId.trim().removePrefix("hongguo:").trim()
        return seriesIntroCache[cleanId] ?: ""
    }

    // 对齐 aston314/hongguo-tv 2026-11-07 工业级三大 Provider 与同剧成功路径记忆架构
    const val PROVIDER_MOBILE_V5 = "mobile_v5"
    const val PROVIDER_SINGLE_REGISTERED = "single_registered"
    const val PROVIDER_VIDEO_TAB = "video_tab"
    const val PROVIDER_MULTI_VIDEO_MODEL = "multi_video_model"
    const val PROVIDER_SINGLE_VIDEO_MODEL = "video_model"

    private data class SourceMemoryEntry(val provider: String, val timestamp: Long)
    private val seriesSourceMemory = java.util.concurrent.ConcurrentHashMap<String, SourceMemoryEntry>()
    private val resolveLock = java.util.concurrent.locks.ReentrantLock(true)

    fun recordSourceSuccess(seriesId: String, provider: String) {
        val clean = seriesId.trim().removePrefix("hongguo:").trim()
        if (clean.isNotEmpty()) {
            seriesSourceMemory[clean] = SourceMemoryEntry(provider, System.currentTimeMillis())
        }
    }

    private fun getPreferredProvider(seriesId: String): String? {
        val clean = seriesId.trim().removePrefix("hongguo:").trim()
        if (clean.isEmpty()) return null
        val entry = seriesSourceMemory[clean] ?: return null
        return if (System.currentTimeMillis() - entry.timestamp <= 30 * 60 * 1000L) {
            entry.provider
        } else {
            seriesSourceMemory.remove(clean)
            null
        }
    }

    /**
     * 获取短剧剧情简介 (若缓存未命中则自动请求解析)
     */
    fun fetchSeriesIntro(seriesId: String): String {
        val cleanId = seriesId.trim().removePrefix("hongguo:").trim()
        val cached = seriesIntroCache[cleanId]
        if (!cached.isNullOrEmpty()) return cached
        try {
            fetchEpisodeVids(cleanId)
        } catch (ignored: Exception) {}
        return seriesIntroCache[cleanId] ?: ""
    }

    /**
     * 深度括号匹配解析 Web 页面中的 _ROUTER_DATA JSON (对齐 hongguoTV 工业级实践，比单纯正则更抗复杂嵌套)
     */
    private fun extractRouter(html: String): JSONObject? {
        val marker = html.indexOf("_ROUTER_DATA")
        if (marker < 0) return null
        val first = html.indexOf('{', marker)
        if (first < 0) return null
        var depth = 0
        var quoted = false
        var escaped = false
        for (i in first until html.length) {
            val ch = html[i]
            if (quoted) {
                if (escaped) escaped = false else if (ch == '\\') escaped = true else if (ch == '"') quoted = false
                continue
            }
            when (ch) {
                '"' -> quoted = true
                '{', '[' -> depth++
                '}', ']' -> {
                    depth--
                    if (depth == 0) {
                        return try { JSONObject(html.substring(first, i + 1)) } catch (ignored: Exception) { null }
                    }
                }
            }
        }
        return null
    }

    /**
     * 短剧全集分集 VID 列表拉取 (Web 官网 SSR 详情页优先保证全量 80~100+ 集 + 官方 App 签名兜底)
     */
    fun fetchEpisodeVids(seriesId: String): List<String> {
        val cleanId = seriesId.trim().removePrefix("hongguo:").trim()
        if (!cleanId.matches(Regex("[0-9]{1,32}"))) {
            throw IllegalArgumentException("Invalid seriesId: $seriesId")
        }

        val expectedCount = episodeExpectCache[cleanId] ?: 0
        episodeVidsCache[cleanId]?.let { cached ->
            // 缓存命中也要过完整性校验：上游搜索接口的 vid_list 只给前 3 集预览。
            // 已通过校验的缓存直接信；未校验的缓存必须长度对得上总集数才用。
            val verified = episodeVidsVerified[cleanId] == true
            if (verified || (expectedCount > 0 && cached.size >= expectedCount)) return cached
            HongguoDiagnostic.log(
                "WARN", "stream_resolver", "VID_CACHE_SHORT",
                "缓存分集不可信 ${cached.size}/${if (expectedCount > 0) expectedCount else -1}，丢弃后重拉全量 (seriesId=$cleanId)"
            )
            episodeVidsCache.remove(cleanId)
            episodeVidsVerified.remove(cleanId)
        }

        var lastErr: Exception? = null

        // 通道 0（v2.7.96，对齐手机端 v2.7.94）：官方 App 接口优先。
        // video_detail 是官方接口，站点改版不影响它；HTML 抓取降为兜底。
        // 带 episode_cnt 完整性校验：集数不够就当失败，交给 HTML 通道补全（否则用户看不到后几集）。
        fetchEpisodeVidsFromApp(cleanId)?.let { (vids, expect) ->
            if (vids.isNotEmpty() && (expect <= 0 || vids.size >= expect)) {
                HongguoDiagnostic.log(
                    "INFO", "stream_resolver", "VIDEO_DETAIL_OK",
                    "video_detail 取到全剧分集: ${vids.size}/$expect (seriesId=$cleanId)"
                )
                storeEpisodeVids(cleanId, vids, expect)
                return episodeVidsCache[cleanId] ?: vids
            }
            lastErr = IOException("video_detail 集数不完整 ${vids.size}/$expect，回落官网 SSR")
        }

        // 通道 1 (兜底，官网 SSR 详情页):
        // 从官网 SSR 详情页 _ROUTER_DATA 提取全剧完整 vid_list (可一次性获取全部 80~100+ 集)
        try {
            val webUrl = "https://hongguoduanju.com/detail?series_id=$cleanId"
            val webReq = Request.Builder()
                .url(webUrl)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .build()
            val webResp = client.newCall(webReq).execute()
            if (webResp.isSuccessful) {
                val html = webResp.body?.string() ?: ""
                val vids = mutableListOf<String>()

                // 策略 A: 基于 _ROUTER_DATA 深度提取 (括号栈解析优先，正则兜底)
                val root = extractRouter(html) ?: run {
                    val regex = Regex("""_ROUTER_DATA\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL)
                    val match = regex.find(html)
                    match?.let { try { JSONObject(it.groupValues[1]) } catch (ignored: Exception) { null } }
                }

                if (root != null) {
                    try {
                        val loaderData = root.optJSONObject("loaderData")
                        if (loaderData != null) {
                            val keys = loaderData.keys()
                            while (keys.hasNext()) {
                                val key = keys.next()
                                val page = loaderData.optJSONObject(key) ?: continue
                                val sd = page.optJSONObject("seriesDetail")
                                    ?: page.optJSONObject("video_data")
                                    ?: page.optJSONObject("detail")

                                // 提取剧情简介 (series_intro / intro / video_desc)
                                val intro = (sd?.optString("series_intro") ?: "")
                                    .ifEmpty { sd?.optString("intro") ?: "" }
                                    .ifEmpty { sd?.optString("video_desc") ?: "" }
                                    .ifEmpty { sd?.optString("abstract_text") ?: "" }
                                    .trim()
                                if (intro.isNotEmpty() && !seriesIntroCache.containsKey(cleanId)) {
                                    seriesIntroCache[cleanId] = intro
                                }

                                val vList = sd?.optJSONArray("vid_list") ?: page.optJSONArray("vid_list") ?: page.optJSONArray("video_list")
                                if (vList != null && vList.length() > 0) {
                                    for (i in 0 until vList.length()) {
                                        val v = vList.optString(i).trim()
                                        if (v.matches(Regex("[0-9]{1,32}"))) {
                                            vids.add(v)
                                        }
                                    }
                                    if (vids.isNotEmpty()) break
                                }
                            }
                        }
                    } catch (ignored: Exception) {}
                }

                // 策略 B: 正则快速扫描 vid_list 数组与 series_intro 兜底
                if (vids.isEmpty()) {
                    val rawListMatch = Regex("\"vid_list\"\\s*:\\s*\\[(.*?)\\]").find(html)
                    if (rawListMatch != null) {
                        val inner = rawListMatch.groupValues[1]
                        val matches = Regex("\"([0-9]{1,32})\"").findAll(inner)
                        for (m in matches) {
                            val v = m.groupValues[1].trim()
                            if (v.isNotEmpty()) vids.add(v)
                        }
                    }
                }
                if (!seriesIntroCache.containsKey(cleanId)) {
                    val rawIntroMatch = Regex("\"series_intro\"\\s*:\\s*\"(.*?)(?<!\\\\)\"").find(html)
                        ?: Regex("\"video_desc\"\\s*:\\s*\"(.*?)(?<!\\\\)\"").find(html)
                    if (rawIntroMatch != null) {
                        val rawIntro = rawIntroMatch.groupValues[1]
                        val unescaped = rawIntro.replace("\\\"", "\"").replace("\\n", "\n").replace("\\\\", "\\").trim()
                        if (unescaped.isNotEmpty()) {
                            seriesIntroCache[cleanId] = unescaped
                        }
                    }
                }

                val distinctVids = vids.distinct()
                if (distinctVids.isNotEmpty()) {
                    storeEpisodeVids(cleanId, distinctVids, expectedCount)
                    return distinctVids
                }
            }
        } catch (e: Exception) {
            lastErr = e
        }

        // 通道 2（最终兜底）：通道 0 失败时，再给官方接口一次机会（设备刚换号 / 网络抖动）
        fetchEpisodeVidsFromApp(cleanId)?.let { (vids, expect) ->
            // 同样走「谁长用谁」：这一次可能只拿到预览集，不能把已经拿到的全量列表覆盖掉。
            // 集数对不上时标为「未验证」，下次取用会重新校验并重拉。
            val complete = expect > 0 && vids.size >= expect
            return storeEpisodeVids(cleanId, vids, expect, verified = complete)
        }

        throw lastErr ?: IOException("Failed to fetch episode vids for $cleanId")
    }

    /**
     * video_detail/v1 的 V5 签名 query 顺序（对齐官方 AppEpisodeList / 手机端 v2.8.24）。
     *
     * 20 个业务字段 + `_rticket`。顺序错一个服务端就按自己那套验签失败，
     * 表现是 `200 + 空 body`，不报错，所以必须严格照抄。
     */
    private val videoDetailKeys = listOf(
        "aid", "app_name", "version_code", "version_name", "update_version_code",
        "manifest_version_code", "os", "ssmix", "channel", "device_platform",
        "device_type", "device_brand", "os_version", "os_api", "ac", "language",
        "host_abi", "iid", "cdid", "device_id", "_rticket"
    )

    private fun gzipBytes(raw: ByteArray): ByteArray =
        java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(raw) }
        }.toByteArray()

    /**
     * 2026-12-05（TV/车机对齐手机端 v2.8.24）：红果 7.4.5.32 起 video_detail 只认 V5 信封
     * （`x-khronos` / `x-helios` / `x-medusa`，`f21=369`）+ gzip body + `biz_param`。
     *
     * 旧 `signer.sign()` 走的是 6.7.5 的 `f21=312` 旧信封，服务端会回 200 空包或只回前 3 集
     * 试看，表现为「分集列表不完整 3/84」。
     */
    private fun signVideoDetail(
        cleanId: String,
        profile: PlaybackDeviceSession.Profile
    ): Pair<Signer.Request, ByteArray> {
        val payload = JSONObject()
            .put("series_id", cleanId)
            .put(
                "biz_param",
                JSONObject()
                    .put("caller_scene", "single_col")
                    .put("detail_page_version", 0)
                    .put("from_video_id", "")
                    .put("need_all_video_definition", false)
                    .put("need_mp4_align", false)
                    .put("source", 4)
                    .put("video_id_type", 1)
            )
            .toString()
            .toByteArray(Charsets.UTF_8)
        val body = gzipBytes(payload)
        val values = linkedMapOf(
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to VendorConstants.mobileV5VersionCode,
            "version_name" to VendorConstants.mobileV5VersionName,
            "update_version_code" to VendorConstants.mobileV5VersionCode,
            "manifest_version_code" to VendorConstants.mobileV5VersionCode,
            "os" to "android",
            "ssmix" to "a",
            "channel" to (profile.values["channel"] ?: VendorConstants.mobileV5Channel),
            "device_platform" to "android",
            "device_type" to (profile.values["device_type"] ?: VendorConstants.mobileV5DeviceType),
            "device_brand" to (profile.values["device_brand"] ?: "Redmi"),
            "os_version" to (profile.values["os_version"] ?: VendorConstants.mobileV5OsVersion),
            "os_api" to (profile.values["os_api"] ?: "34"),
            "ac" to "wifi",
            "language" to "zh",
            "host_abi" to "arm64-v8a",
            "iid" to (profile.values["iid"] ?: profile.values["install_id"] ?: ""),
            "cdid" to (profile.values["cdid"] ?: VendorConstants.cdid),
            "device_id" to (profile.values["device_id"] ?: "")
        )
        val signed = signer.signPlaybackV5Keys(
            "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/video_detail/v1/",
            values,
            body,
            videoDetailKeys,
            realDevice = true
        )
        return signed to body
    }

    private fun buildVideoDetailRequest(signed: Signer.Request, body: ByteArray): Request {
        val req = Request.Builder()
            .url(signed.url)
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        for ((k, v) in signed.headers) {
            req.header(k, v)
        }
        req.header("User-Agent", VendorConstants.mobileV5Ua)
        req.header("Accept", "application/json")
        req.header("Content-Type", "application/json; charset=utf-8")
        req.header("Content-Encoding", "gzip")
        return req.build()
    }

    /**
     * 官方 App 原生接口取整剧分集列表：`POST /novel/player/video_detail/v1/` + **单数** `series_id`。
     *
     * 与手机端 v2.7.94 对齐。入参是 `{"series_id":"<19位字符串>"}` —— 注意**不是 `series_ids`**，
     * 那个字段根本不存在（打 `multi_video_detail` 会固定回 `100001 series_ids invalid`）。
     *
     * 返回 `(vids, episodeCnt)`；`episodeCnt <= 0` 表示响应没给总集数，调用方只校验非空。
     */
    private fun fetchEpisodeVidsFromApp(cleanId: String): Pair<List<String>, Int>? {
        for (attempt in 0..1) {
            try {
                val devProfile = PlaybackDeviceSession.shared.profile(client)
                val (signed, body) = signVideoDetail(cleanId, devProfile)
                val resp = client.newCall(buildVideoDetailRequest(signed, body)).execute()
                val bodyStr = resp.body?.string() ?: throw IOException("Empty response from video_detail")
                if (!resp.isSuccessful || bodyStr.isBlank()) {
                    HongguoDiagnostic.log(
                        "WARN", "stream_resolver", "VIDEO_DETAIL_EMPTY",
                        "video_detail 空响应 HTTP=${resp.code} len=${bodyStr.length} (attempt=$attempt): $cleanId"
                    )
                    throw IOException("video_detail HTTP ${resp.code} len=${bodyStr.length}")
                }
                val json = JSONObject(bodyStr)
                if (json.optInt("Code", json.optInt("code", 0)) != 0) {
                    throw IOException("video_detail API error: " + json.optString("message"))
                }

                val videoData = json.optJSONObject("data")?.optJSONObject("video_data")
                    ?: throw IOException("No video_data in video_detail response")

                // 顺手补剧情简介
                if (!seriesIntroCache.containsKey(cleanId)) {
                    val appIntro = (videoData.optString("series_intro"))
                        .ifEmpty { videoData.optString("video_desc") }
                        .ifEmpty { videoData.optString("intro") }
                        .ifEmpty { videoData.optString("abstract_text") }
                        .trim()
                    if (appIntro.isNotEmpty()) {
                        seriesIntroCache[cleanId] = appIntro
                    }
                }

                val videoList = videoData.optJSONArray("video_list")
                    ?: throw IOException("No video_list in video_detail response")

                val pairs = mutableListOf<Pair<Int, String>>()
                for (i in 0 until videoList.length()) {
                    val item = videoList.optJSONObject(i) ?: continue
                    val vid = item.optString("vid").ifEmpty { item.optString("video_id") }
                    val index = item.optInt("vid_index", i + 1)
                    if (vid.matches(Regex("[0-9]{1,32}"))) {
                        pairs.add(Pair(index, vid))
                    }
                }

                pairs.sortBy { it.first }
                val vids = pairs.map { it.second }.distinct()
                if (vids.isNotEmpty()) {
                    return Pair(vids, videoData.optInt("episode_cnt", 0))
                }
            } catch (e: Exception) {
                if (attempt == 0) {
                    try { Thread.sleep(200) } catch (ignored: InterruptedException) {}
                }
            }
        }
        return null
    }

    /**
     * 官方 App 弹幕列表拉取与解构 (支持 30秒滑动窗口及单集弹幕解析)
     * 请求 POST /novel/commentapi/comment/list/{vid}/v1/
     */
    fun fetchDanmaku(seriesId: String, vid: String, startMs: Long = 0L, durationMs: Long = 180000L): Map<String, Any?> {
        val cleanSeriesId = seriesId.trim().removePrefix("hongguo:").trim()
        val cleanVid = vid.trim().removePrefix("hongguo:").trim()
        if (!cleanVid.matches(Regex("[0-9]{1,32}"))) {
            throw IllegalArgumentException("Invalid vid: $vid")
        }

        val actualSeriesId = if (cleanSeriesId.matches(Regex("[0-9]{1,32}"))) cleanSeriesId else ""
        val safeStart = if (startMs < 0) 0L else startMs
        val safeDuration = if (durationMs <= safeStart) safeStart + 180000L else durationMs

        val allItems = mutableListOf<Map<String, Any>>()
        val seenIds = mutableSetOf<String>()
        var totalCount = 0L

        // 官方弹幕按 30000ms (30秒) 为一个滑动窗口分页返回。
        // 若起播 (startMs == 0) 或需要全集弹幕，循环拉取整集所有窗口 (最多 6 个窗口 = 180秒) 彻底根治 30 秒后断档缺陷
        val windowStep = 30000L
        var curWindowStart = safeStart
        val maxWindowLimit = if (safeStart == 0L) (safeDuration.coerceAtMost(240000L)) else (safeStart + windowStep)

        while (curWindowStart < maxWindowLimit) {
            val payloadMap = JSONObject().apply {
                put("comment_source", 601)
                put("server_channel", 1000)
                put("group_id", cleanVid)
                put("group_type", 30)
                put("comment_type", 20)
                put("sort", 1)
                put("count", 90)
                put("cursor", "")
                put("aid", 8662)
                put("compliance_status", 0)
                put("business_param", JSONObject().apply {
                    if (actualSeriesId.isNotEmpty()) {
                        put("book_id", actualSeriesId)
                    }
                    put("start_offset_time", curWindowStart)
                    put("playlet_item_duration", safeDuration)
                    put("need_danmaku_guide_type", org.json.JSONArray(listOf(1, 3, 4, 2)))
                })
            }
            val payload = payloadMap.toString().toByteArray(Charsets.UTF_8)
            var windowSuccess = false

            for (attempt in 0..1) {
                try {
                    val signed = signer.sign(
                        "https://api5-normal-sinfonlineb.fqnovel.com/novel/commentapi/comment/list/$cleanVid/v1/",
                        VendorConstants.device,
                        payload
                    )

                    val req = Request.Builder()
                        .url(signed.url)
                        .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))

                    for (entry in signed.headers) {
                        req.header(entry.key, entry.value)
                    }
                    req.header("Comment-Source", "601")
                    req.header("Server-Channel", "1000")

                    val resp = client.newCall(req.build()).execute()
                    val bodyStr = resp.body?.string() ?: throw IOException("Empty response from comment/list")
                    val json = JSONObject(bodyStr)
                    val code = json.optInt("code", json.optJSONObject("BaseResp")?.optInt("StatusCode", 0) ?: 0)
                    if (code != 0) {
                        throw IOException("Danmaku API error code $code: " + json.optString("message"))
                    }

                    val data = json.optJSONObject("data") ?: JSONObject()
                    val dataList = data.optJSONArray("data_list") ?: org.json.JSONArray()

                    val cursorStr = data.optJSONObject("common_list_info")?.optString("cursor", "") ?: ""
                    if (cursorStr.isNotEmpty() && cursorStr.startsWith("{")) {
                        try {
                            val cursorJson = JSONObject(cursorStr)
                            val cnt = cursorJson.optLong("danmaku_count", 0L)
                            if (cnt > totalCount) totalCount = cnt
                        } catch (ignored: Exception) {}
                    }

                    for (i in 0 until dataList.length()) {
                        val row = dataList.optJSONObject(i) ?: continue
                        val comment = row.optJSONObject("comment") ?: continue
                        val common = comment.optJSONObject("common") ?: continue
                        val groupId = common.optString("group_id")
                        val status = common.optString("status", common.optInt("status", 1).toString())
                        if (groupId.isNotEmpty() && groupId != cleanVid) continue
                        if (status != "1") continue

                        val expand = comment.optJSONObject("expand")
                        val offsetTime = expand?.optLong("offset_time", -1L) ?: -1L
                        if (offsetTime < 0) continue

                        val textObj = common.optJSONObject("content")
                        var text = textObj?.optString("text") ?: ""
                        text = text.replace(Regex("[\\p{Cntrl}\\u2028\\u2029]"), " ").trim()
                        val id = comment.optString("comment_id")

                        if (id.isEmpty() || text.isEmpty() || seenIds.contains(id)) continue
                        if (text.length > 200) {
                            text = text.substring(0, 200) + "…"
                        }
                        seenIds.add(id)

                        allItems.add(mapOf(
                            "id" to id,
                            "text" to text,
                            "timeMs" to offsetTime
                        ))
                    }
                    windowSuccess = true
                    break
                } catch (e: Exception) {
                    try { Thread.sleep(150) } catch (ignored: InterruptedException) {}
                }
            }

            if (!windowSuccess && curWindowStart > safeStart) {
                // 后续窗口若偶发异常，平滑退出并保留已拉取到的前序窗口弹幕
                break
            }
            curWindowStart += windowStep
        }

        allItems.sortBy { (it["timeMs"] as? Long) ?: 0L }

        return mapOf(
            "episodeId" to cleanVid,
            "items" to allItems,
            "startMs" to safeStart,
            "nextMs" to curWindowStart,
            "total" to (if (totalCount > 0) totalCount else allItems.size.toLong())
        )
    }

    private data class VideoCandidate(
        val qNum: Int,
        val mainUrl: String,
        val spadeA: String,
        val vwidth: Int = 0,
        val vheight: Int = 0,
        // v2.8.0：同一档位上的多条 CDN 备用直链（backup_url_list / backup_url_1..N）
        val backups: List<String> = emptyList(),
    )

    /**
     * v2.8.0 多 CDN 线路：把一条档位记录里的备用直链全部收集出来。
     *
     * 红果的 `video_list[档位]` 除了 `main_url` 还会带 `backup_url_list`（数组）与
     * `backup_url_1/2/3`、`backup_url`（单个）。这些就是同一部片、同一档位的不同 CDN 节点，
     * 主链抖动/跨网慢时换一条即可，无需重新签名取流。
     */
    private fun backupUrlsOf(item: JSONObject): List<String> {
        val out = mutableListOf<String>()
        (item.opt("backup_url_list") as? org.json.JSONArray)?.let { arr ->
            for (i in 0 until arr.length()) {
                val u = arr.optString(i)
                if (u.isNotBlank()) out.add(u)
            }
        }
        for (k in listOf("backup_url_1", "backup_url_2", "backup_url_3", "backup_url")) {
            val u = item.optString(k)
            if (u.isNotBlank()) out.add(u)
        }
        return out.distinct()
    }

    /** 线路标签：能从主机名认出运营商就写运营商，认不出就按序号「线路N」。 */
    private fun cdnLineTag(url: String, index: Int): String {
        val host = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("").lowercase()
        if (host.isEmpty()) return "线路$index"
        val isp = when {
            host.contains("chinamobile") || host.contains("cmnet") || host.contains("10086") -> "移动"
            host.contains("chinatelecom") || host.contains("telecom") || host.contains("189.cn") -> "电信"
            host.contains("chinaunicom") || host.contains("unicom") || host.contains("10010") -> "联通"
            else -> ""
        }
        return isp.ifEmpty { "线路$index" }
    }

    /** 备用直链与主链同一套加密：先 seed 解密，再试 base64 明文。 */
    private fun normalizePlaybackUrl(raw: String, seed: ByteArray): String {
        if (raw.isEmpty()) return ""
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        if (seed.isNotEmpty()) {
            try {
                val decrypted = MediaCrypto.decryptUrl(raw, seed)
                if (decrypted.startsWith("http")) return decrypted
            } catch (_: Exception) {}
        }
        return try {
            val b64 = String(decode64(raw), Charsets.UTF_8)
            if (b64.startsWith("http://") || b64.startsWith("https://")) b64 else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun isOddDimension(w: Int, h: Int): Boolean =
        (w > 0 && w != 540 && w % 8 != 0) || (h > 0 && h != 540 && h % 8 != 0)

    /**
     * Provider 00 (100% 对齐 aston314/hongguo-tv v0.2.173 minireel_mobile_v5.go & mobile-playback-v5.js):
     * 移动端 v5 (7.4.3.32 / PGT-AN10 / v04.10.03-ml-android) Gzip 压缩请求体 + F13 branch 12 X-Medusa/X-Helios 签名，
     * 彻底解决旧版 7.3.5.32 接口被服务端静默返回 HTTP 200 空包 (len=0) 的问题。
     */
    private fun executeMobileV5VideoModel(vid: String, initialProfile: PlaybackDeviceSession.Profile): JSONObject? {
        var currentProfile = initialProfile
        val ep = VendorConstants.mobileV5Endpoint
        val devLevel = VendorConstants.mobileV5DeviceLevel
        val rawPayload = """{"biz_param":{"detail_page_version":0,"device_level":$devLevel,"disable_digg_stat":false,"disable_video_relate_book":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024},"mixed_video_id_map":{"1004":["$vid"]},"dr_scene":"player"}""".toByteArray(Charsets.UTF_8)
        val gzipPayload = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(rawPayload) }
        }.toByteArray()

        for (attempt in 0..1) {
            val deviceId = currentProfile.values["device_id"] ?: ""
            val installId = currentProfile.values["iid"] ?: currentProfile.values["install_id"] ?: ""
            val cdid = currentProfile.values["cdid"] ?: VendorConstants.cdid
            if (deviceId.isBlank() || installId.isBlank() || deviceId == "0" || installId == "0") break

            val v5Params = linkedMapOf(
                "aid" to "8662",
                "app_name" to "novelread",
                "version_code" to VendorConstants.mobileV5VersionCode,
                "version_name" to VendorConstants.mobileV5VersionName,
                "update_version_code" to VendorConstants.mobileV5VersionCode,
                "manifest_version_code" to VendorConstants.mobileV5VersionCode,
                "os" to "android",
                "ssmix" to "a",
                "channel" to VendorConstants.mobileV5Channel,
                "device_platform" to "android",
                "device_type" to VendorConstants.mobileV5DeviceType,
                "device_brand" to "Redmi",
                "os_version" to VendorConstants.mobileV5OsVersion,
                "os_api" to "36",
                "ac" to "wifi",
                "language" to "zh",
                "host_abi" to "arm64-v8a",
                "iid" to installId,
                "cdid" to cdid,
                "device_id" to deviceId,
            )

            var sawEmpty200 = false
            for (endpoint in listOf(ep, VendorConstants.ALTERNATE_V5_ENDPOINT).distinct()) {
                try {
                    val signed = signer.signPlaybackV5Keys(endpoint, v5Params, gzipPayload, videoDetailKeys, realDevice = true)
                    val reqBuilder = Request.Builder()
                        .url(signed.url)
                        .post(gzipPayload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    for ((k, v) in signed.headers) {
                        reqBuilder.header(k, v)
                    }
                    reqBuilder.header("User-Agent", VendorConstants.mobileV5Ua)
                    reqBuilder.header("Accept", "application/json; charset=utf-8,application/x-protobuf")
                    reqBuilder.header("Content-Type", "application/json; charset=utf-8")
                    reqBuilder.header("Content-Encoding", "gzip")
                    reqBuilder.header("x-xs-from-web", "0")
                    reqBuilder.header("Accept-Language", "zh-CN,zh;q=0.9")

                    val resp = client.newCall(reqBuilder.build()).execute()
                    val statusCode = resp.code
                    val body = resp.body?.string().orEmpty()
                    HongguoDiagnostic.log(
                        if (statusCode == 200 && body.isNotBlank()) "INFO" else "WARN",
                        "stream_resolver",
                        "MOBILE_V5_RESP",
                        "mobile_v5 响应: ep=${endpoint.substringAfter("://").substringBefore("/")} code=$statusCode len=${body.length} preview=${body.take(80)}"
                    )
                    if (resp.isSuccessful && body.isNotBlank()) {
                        val root = JSONObject(body)
                        val code = root.optInt("Code", root.optInt("code", -1))
                        if (code == 0) {
                            val data = root.optJSONObject("data")
                            val entries = data?.optJSONObject("1004") ?: data
                            val entry = entries?.optJSONObject(vid)
                            val vm = entry?.opt("video_model")
                            val model = when (vm) {
                                is JSONObject -> vm
                                is String -> {
                                    val trimmed = vm.trim()
                                    if (trimmed.startsWith("{")) {
                                        runCatching { JSONObject(trimmed) }.getOrNull()
                                    } else {
                                        runCatching { JSONObject(String(decode64(trimmed), Charsets.UTF_8)) }.getOrNull()
                                    }
                                }
                                else -> null
                            }
                            if (model != null) return model
                        }
                    }
                    if (statusCode == 200 && body.isBlank()) {
                        sawEmpty200 = true
                    }
                } catch (e: Exception) {
                    android.util.Log.w("HongguoStreamResolver", "mobile_v5 异常: ${e.message}")
                }
            }
            if (sawEmpty200) {
                val recovered = recoverVideoTabV5(vid, currentProfile)
                if (recovered != null) return recovered
            }
            if (attempt == 0 && sawEmpty200) {
                val rotated = PlaybackDeviceSession.shared.rotate(client, failedDeviceId = deviceId)
                if (rotated.values["device_id"] != deviceId) {
                    currentProfile = rotated
                    continue
                }
            }
            break
        }
        return null
    }

    /**
     * 对齐 aston314/hongguo-tv v0.2.182 recoverVideoTab:
     * 当 V5 双主机均返回 200 空包时，使用同一已注册身份 + 7.4.3.32 参数 + V5 签名请求 video_tab 恢复。
     */
    private fun recoverVideoTabV5(vid: String, profile: PlaybackDeviceSession.Profile): JSONObject? {
        val deviceId = profile.values["device_id"] ?: return null
        val installId = profile.values["iid"] ?: profile.values["install_id"] ?: return null
        val cdid = profile.values["cdid"] ?: VendorConstants.cdid
        if (deviceId.isBlank() || installId.isBlank() || deviceId == "0" || installId == "0") return null

        val tabParams = linkedMapOf(
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to VendorConstants.mobileV5VersionCode,
            "version_name" to VendorConstants.mobileV5VersionName,
            "manifest_version_code" to VendorConstants.mobileV5VersionCode,
            "channel" to VendorConstants.mobileV5Channel,
            "device_platform" to "android",
            "device_type" to VendorConstants.mobileV5DeviceType,
            "os_version" to VendorConstants.mobileV5OsVersion,
            "update_version_code" to VendorConstants.mobileV5VersionCode,
            "iid" to installId,
            "cdid" to cdid,
            "device_id" to deviceId,
            "video_id" to vid,
            "video_id_type" to "0",
            "device_level" to "1",
            "need_all_video_definition" to "1",
            "need_mp4_align" to "0",
            "use_os_player" to "0",
            "video_platform" to "1024",
            "source" to "0",
            "from_video_id" to "",
        )
        return try {
            val tabUrl = "https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/video_tab/video_model/v1/"
            val signed = signer.signPlaybackV5VideoTab(tabUrl, tabParams)
            val reqBuilder = Request.Builder().url(signed.url).get()
            for ((k, v) in signed.headers) {
                if (!k.equals("X-SS-STUB", ignoreCase = true)) {
                    reqBuilder.header(k, v)
                }
            }
            reqBuilder.header("User-Agent", VendorConstants.MOBILE_V5_RECOVERY_UA)
            reqBuilder.header("Accept", "application/json; charset=utf-8")
            reqBuilder.header("Accept-Language", "zh-CN,zh;q=0.9")

            val resp = client.newCall(reqBuilder.build()).execute()
            val statusCode = resp.code
            val body = resp.body?.string().orEmpty()
            HongguoDiagnostic.log(
                if (statusCode == 200 && body.isNotBlank()) "INFO" else "WARN",
                "stream_resolver",
                "MOBILE_V5_TAB_RECOVER",
                "mobile_v5 video_tab 恢复响应: code=$statusCode len=${body.length} preview=${body.take(80)}"
            )
            if (resp.isSuccessful && body.isNotBlank()) {
                val root = JSONObject(body)
                val code = root.optInt("Code", root.optInt("code", -1))
                if (code == 0) {
                    val model = videoModelFromTabRoot(root, vid)
                    if (model != null) attachTabExpireAt(root, model)
                    model
                } else {
                    null
                }
            } else {
                null
            }
        } catch (e: Exception) {
            android.util.Log.w("HongguoStreamResolver", "recoverVideoTabV5 异常: ${e.message}")
            null
        }
    }


    /**
     * Provider 0 (100% 对齐 1736608552/hongguo-tv single-registered-profile.js & minireel_single_registered.go):
     * 使用已注册设备凭据 + 3ccc X-Argus + X-Ladon + X-Gorgon 签名直连 /novel/player/video_model/v1/，
     * 一次请求稳定返回 360p/480p/540p/720p/1080p 全档位正片流与 CENC 密钥！
     */
    private fun executeSingleRegisteredVideoModel(vid: String, initialProfile: PlaybackDeviceSession.Profile): JSONObject? {
        var currentProfile = initialProfile
        val ep = "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/video_model/v1/"
        val payload = """{"video_id":"$vid","content_type":1,"biz_param":{"need_all_video_definition":true,"video_platform":3}}""".toByteArray(Charsets.UTF_8)

        for (attempt in 0..1) {
            val deviceId = currentProfile.values["device_id"] ?: ""
            val installId = currentProfile.values["iid"] ?: currentProfile.values["install_id"] ?: ""
            if (deviceId.isBlank() || installId.isBlank() || deviceId == "0" || installId == "0") break

            val queryParams = linkedMapOf(
                "aid" to "8662",
                "app_name" to "novelread",
                "version_code" to "73532",
                "version_name" to "7.3.5.32",
                "manifest_version_code" to "73532",
                "update_version_code" to "73532",
                "channel" to "update_64",
                "device_platform" to "android",
                "os" to "android",
                "ssmix" to "a",
                "device_type" to "23049RAD8C",
                "device_brand" to "Redmi",
                "language" to "zh",
                "os_api" to "34",
                "os_version" to "14",
                "resolution" to "1080*2400",
                "dpi" to "440",
                "ac" to "wifi",
                "device_id" to deviceId,
                "iid" to installId,
            )
            try {
                val signed = signer.signSingleRegistered(ep, queryParams, payload)
                val reqBuilder = Request.Builder()
                    .url(signed.url)
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                for ((k, v) in signed.headers) {
                    reqBuilder.header(k, v)
                }
                val cookie = if (currentProfile.cookie.isNotBlank()) {
                    currentProfile.cookie
                } else {
                    "install_id=$installId; ttreq=1; store-region=cn; store-region-src=did"
                }
                reqBuilder.header("Cookie", cookie)
                val resp = client.newCall(reqBuilder.build()).execute()
                val statusCode = resp.code
                val body = resp.body?.string().orEmpty()
                HongguoDiagnostic.log(
                    if (statusCode == 200 && body.isNotBlank()) "INFO" else "WARN",
                    "stream_resolver",
                    "SINGLE_REG_RESP",
                    "single_registered 响应: code=$statusCode len=${body.length} preview=${body.take(80)}"
                )
                if (resp.isSuccessful && body.isNotBlank()) {
                    val root = JSONObject(body)
                    val code = root.optInt("Code", root.optInt("code", -1))
                    if (code == 0) {
                        val d = root.optJSONObject("data")
                        val vm = d?.opt("video_model") ?: root.opt("video_model")
                        val model = when (vm) {
                            is JSONObject -> vm
                            is String -> {
                                val trimmed = vm.trim()
                                if (trimmed.startsWith("{")) {
                                    runCatching { JSONObject(trimmed) }.getOrNull()
                                } else {
                                    runCatching { JSONObject(String(decode64(trimmed), Charsets.UTF_8)) }.getOrNull()
                                }
                            }
                            else -> if (d != null && (d.has("video_list") || d.has("fallback_api"))) d else null
                        }
                        if (model != null) return model
                    }
                }
                // 对齐 minireel_single_registered.go 第 101-106 行：
                // 仅当收到确认的 HTTP 200 空响应（单设备免费配额耗尽）时，原地极速换发新设备重试一次（0.3s 完成）
                if (attempt == 0 && statusCode == 200 && body.isBlank()) {
                    val rotated = PlaybackDeviceSession.shared.rotate(client, failedDeviceId = deviceId)
                    if (rotated.values["device_id"] != deviceId) {
                        currentProfile = rotated
                        continue
                    }
                }
                break
            } catch (e: Exception) {
                android.util.Log.w("HongguoStreamResolver", "single_registered 异常: ${e.message}")
                break
            }
        }
        return null
    }

    /**
     * Provider 1（官方免风控最高优先级）：`video_tab` GET —— **单集唯一能拿 5 档（含 1080P）的通道**。
     *
     * 与手机端 v2.7.95 对齐。TV 端此前这条通道**一次都没成功过**，因为三个错叠在一起：
     * 1. **路径错**：打的是 `video_tab/multi_video_model/v1/`，服务端固定回 `200 + 空 body`
     *    （POST / GET 两种形态都试过）；能出数据的是 `video_tab/video_model/v1/`。
     * 2. **没签名**：这条 GET 必须带 v5 信封（**23 字段序**，见 `Signer.signPlaybackV5VideoTab`），
     *    裸 GET 只会拿到空包；而 14 字段的 POST 序打这条同样回空包。
     * 3. **解析错**：真实响应是 `data.video_model` **直挂**的 JSON 字符串，`data.expire_time` 与它同层；
     *    旧代码按 `data.video_model_data[vid].video_model` 取，永远 null。
     */
    private fun executeVideoTab(vid: String, profile: PlaybackDeviceSession.Profile): JSONObject? {
        val deviceId = profile.values["device_id"] ?: ""
        val installId = profile.values["iid"] ?: profile.values["install_id"] ?: ""
        if (deviceId.isBlank() || installId.isBlank() || deviceId == "0" || installId == "0") return null

        // 顺序即签名顺序：13 个设备字段 + 9 个业务字段，_rticket 由签名器追加在最后。
        val queryParams = linkedMapOf(
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to VendorConstants.mobileV5VersionCode,
            "version_name" to VendorConstants.mobileV5VersionName,
            "manifest_version_code" to VendorConstants.mobileV5VersionCode,
            "channel" to VendorConstants.mobileV5Channel,
            "device_platform" to "android",
            "device_type" to VendorConstants.mobileV5DeviceType,
            "os_version" to VendorConstants.mobileV5OsVersion,
            "update_version_code" to VendorConstants.mobileV5VersionCode,
            "iid" to installId,
            "cdid" to (profile.values["cdid"] ?: VendorConstants.cdid),
            "device_id" to deviceId,
            "video_id" to vid,
            "video_id_type" to "0",
            // v2.8.6: 原来写死 "1"（等于把本机当最低端机上报），上游据此只下发 1 档。
            //   手机端同一条通道用的是 3，实测能拿到 360~1080P 五档；这里对齐成 3。
            "device_level" to VendorConstants.mobileV5DeviceLevel.toString(),
            "need_all_video_definition" to "1",
            "need_mp4_align" to "0",
            "use_os_player" to "0",
            "video_platform" to "1024",
            "source" to "0",
            "from_video_id" to ""
        )

        val signed = signer.signPlaybackV5VideoTab(
            "https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/video_tab/video_model/v1/",
            queryParams
        )

        val reqBuilder = Request.Builder()
            .url(signed.url)
            .get()
            .header("User-Agent", VendorConstants.MOBILE_V5_RECOVERY_UA)
            .header("Accept", "application/json; charset=utf-8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
        // video_tab 是无 body 的 GET：签名器算出的 X-SS-STUB 是空 body 的 MD5，必须丢掉。
        for ((k, v) in signed.headers) {
            if (k.equals("X-SS-STUB", ignoreCase = true)) continue
            reqBuilder.header(k, v)
        }

        try {
            val resp = client.newCall(reqBuilder.build()).execute()
            val statusCode = resp.code
            val body = resp.body?.string().orEmpty()
            HongguoDiagnostic.log(
                if (statusCode == 200 && body.isNotBlank()) "INFO" else "WARN",
                "stream_resolver",
                "VIDEO_TAB_RESP",
                "video_tab 响应: code=$statusCode len=${body.length} preview=${body.take(80)}"
            )
            if (!resp.isSuccessful || body.isBlank()) return null
            val root = JSONObject(body)
            val code = root.optInt("Code", root.optInt("code", 0))
            if (code != 0) return null

            val model = videoModelFromTabRoot(root, vid) ?: return null
            attachTabExpireAt(root, model)
            return model
        } catch (e: Exception) {
            android.util.Log.w("HongguoStreamResolver", "video_tab 请求异常: ${e.message}")
            return null
        }
    }

    /**
     * 从 video_tab 响应里取 `video_model`。
     *
     * 实测响应形态（2026-11-26，官方 7.4.5.32 参数）：
     * ```
     * {"code":0,"message":"SUCCESS","data":{
     *    "video_model":"{\"status\":10,...,\"video_list\":[...5 档...]}",
     *    "authorization":"...","video_width":1080,"video_height":1920,"expire_time":1795706390}}
     * ```
     * `data.video_model` 直接是**字符串**，既不在 `data[vid]` 也不在 `data["1004"][vid]`。
     * map 形态（`video_model_data` / `1004` / `data` 下按 vid 取）保留作兼容。
     */
    private fun videoModelFromTabRoot(root: JSONObject, vid: String): JSONObject? {
        val data = root.optJSONObject("data") ?: return null
        asVideoModelJson(data.opt("video_model"))?.let { return it }
        val containers = listOfNotNull(data.optJSONObject("video_model_data"), data.optJSONObject("1004"), data)
        for (c in containers) {
            val row = c.optJSONObject(vid) ?: continue
            asVideoModelJson(row.opt("video_model"))?.let { return it }
        }
        return null
    }

    private fun asVideoModelJson(v: Any?): JSONObject? = when (v) {
        is JSONObject -> v
        is String -> {
            val t = v.trim()
            if (t.startsWith("{")) {
                runCatching { JSONObject(t) }.getOrNull()
            } else {
                runCatching { JSONObject(String(decode64(t), Charsets.UTF_8)) }.getOrNull()
            }
        }
        else -> null
    }

    /** video_tab 把过期时间放在 `data.expire_time`（`video_model` 里没有），透传给上层做 TTL 判断。 */
    private fun attachTabExpireAt(root: JSONObject, model: JSONObject) {
        val exp = root.optJSONObject("data")?.optLong("expire_time", 0L) ?: 0L
        if (exp > 0) {
            runCatching { model.put("__expire_at", exp) }
        }
    }

    /**
     * Provider 2 (双域名高可用轮询 POST 接口):
     * 请求 multi_video_model 端点，全套企业级六签名头加持
     */
    private fun executeMultiVideoModel(vid: String, profile: PlaybackDeviceSession.Profile): JSONObject? {
        val payload = """{"biz_param":{"detail_page_version":0,"device_level":3,"disable_digg_stat":false,"need_all_video_definition":true,"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,"video_platform":1024},"dr_scene":"preload","mixed_video_id_map":{"1004":["$vid"]}}""".toByteArray()
        val candidateEndpoints = listOf(
            "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/multi_video_model/v1/",
            "https://api5-normal-hl.fqnovel.com/novel/player/multi_video_model/v1/"
        )

        for (ep in candidateEndpoints) {
            try {
                val signed = try {
                    signer.signPlayback(ep, profile.values, payload)
                } catch (_: Exception) {
                    signer.signStandard(ep, profile.values, payload)
                }
                val reqBuilder = Request.Builder()
                    .url(signed.url)
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))

                for ((k, v) in signed.headers) {
                    if (!k.equals("x-medusa", ignoreCase = true)) {
                        reqBuilder.header(k, v)
                    }
                }
                val installId = profile.values["iid"] ?: profile.values["install_id"] ?: ""
                val cookie = if (profile.cookie.isNotBlank()) {
                    profile.cookie
                } else {
                    "install_id=$installId; ttreq=1; store-region=cn; store-region-src=did"
                }
                reqBuilder.header("Cookie", cookie)

                val resp = client.newCall(reqBuilder.build()).execute()
                val statusCode = resp.code
                val body = resp.body?.string().orEmpty()
                HongguoDiagnostic.log(
                    if (statusCode == 200 && body.isNotBlank()) "INFO" else "WARN",
                    "stream_resolver",
                    "MULTI_RESP",
                    "multi_video_model 响应: ep=${ep.substringAfter("https://").substringBefore("/")} code=$statusCode len=${body.length} preview=${body.take(80)}"
                )
                if (resp.isSuccessful && body.isNotBlank()) {
                    val root = JSONObject(body)
                    val code = root.optInt("Code", root.optInt("code", 0))
                    if (code == 0) {
                        val map = root.optJSONObject("data") ?: continue
                        val entry = map.optJSONObject(vid)
                            ?: map.keys().asSequence().mapNotNull { map.optJSONObject(it) }.firstOrNull()
                            ?: continue
                        val vm = entry.opt("video_model")
                        val model = when (vm) {
                            is JSONObject -> vm
                            is String -> try { JSONObject(vm) } catch (_: Exception) { null }
                            else -> null
                        }
                        if (model != null) return model
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("HongguoStreamResolver", "multi_video_model $ep 异常: ${e.message}")
            }
        }
        return null
    }

    /**
     * Provider 3 (单集独立协议 video_model 终极兜底，对齐 aston314/hongguo-tv minireel_single_model.go):
     * 专属 Xiaomi 73932 配置与单集专用载荷，提供最纯粹的 1080P/720P 原画流解析
     */
    private fun executeSingleVideoModel(vid: String, profile: PlaybackDeviceSession.Profile): JSONObject? {
        val payload = """{"video_id":"$vid","biz_param":{"video_id_type":0,"need_all_video_definition":true,"video_platform":3}}""".toByteArray()
        val cdid = profile.values["cdid"] ?: VendorConstants.cdid
        val deviceId = profile.values["device_id"] ?: ""
        val installId = profile.values["iid"] ?: profile.values["install_id"] ?: ""
        val openudid = profile.values["openudid"] ?: ""

        val singleParams = linkedMapOf(
            "iid" to installId,
            "device_id" to deviceId,
            "ac" to "wifi",
            "channel" to "update_64",
            "aid" to "8662",
            "app_name" to "novelread",
            "cdid" to cdid,
            "version_code" to "73532",
            "version_name" to "7.3.5.32",
            "device_platform" to "android",
            "os" to "android",
            "ssmix" to "a",
            "device_type" to "23049RAD8C",
            "device_brand" to "Redmi",
            "language" to "zh",
            "os_api" to "34",
            "os_version" to "14",
            "manifest_version_code" to "73532",
            "resolution" to "1080*2400",
            "dpi" to "440",
            "update_version_code" to "73532",
            "host_abi" to "arm64-v8a",
            "dragon_device_type" to "phone",
            "pv_player" to "73532",
            "compliance_status" to "0",
            "need_personal_recommend" to "1",
            "player_so_load" to "1",
            "is_android_pad_screen" to "0",
            "openudid" to openudid
        )

        val ep = "https://api5-normal-sinfonlinea.fqnovel.com/novel/player/video_model/v1/"
        try {
            val signed = signer.signPlayback(ep, singleParams, payload)
            val stamp = System.currentTimeMillis()
            val nonce = (Math.random() * 10000000).toLong()

            val reqBuilder = Request.Builder()
                .url(signed.url)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))

            for ((k, v) in signed.headers) {
                if (!k.equals("x-medusa", ignoreCase = true)) {
                    reqBuilder.header(k, v)
                }
            }
            reqBuilder.header("User-Agent", VendorConstants.VIDEO_UA)
            reqBuilder.header("Content-Type", "application/json; charset=UTF-8")
            reqBuilder.header("Accept", "application/json; charset=utf-8,application/x-protobuf")
            reqBuilder.header("Passport-Sdk-Version", "50561")
            reqBuilder.header("X-Vc-Bdturing-Sdk-Version", "3.7.2.cn")
            reqBuilder.header("X-Tt-Request-Tag", "t=0;n=0")
            reqBuilder.header("X-SS-DP", "8662")
            reqBuilder.header("Lc", "101")
            reqBuilder.header("X-Reading-Request", "$stamp-$nonce")
            val cookie = if (profile.cookie.isNotBlank()) {
                profile.cookie
            } else {
                "install_id=$installId; ttreq=1; store-region=cn; store-region-src=did"
            }
            reqBuilder.header("Cookie", cookie)

            val resp = client.newCall(reqBuilder.build()).execute()
            val statusCode = resp.code
            val body = resp.body?.string().orEmpty()
            HongguoDiagnostic.log(
                if (statusCode == 200 && body.isNotBlank()) "INFO" else "WARN",
                "stream_resolver",
                "SINGLE_MODEL_RESP",
                "video_model 响应: code=$statusCode len=${body.length} preview=${body.take(80)}"
            )
            if (resp.isSuccessful && body.isNotBlank()) {
                    val root = JSONObject(body)
                    val code = root.optInt("Code", root.optInt("code", 0))
                    if (code == 0) {
                        val d = root.optJSONObject("data")
                        val vm = d?.opt("video_model") ?: root.opt("video_model")
                        val model = when (vm) {
                            is JSONObject -> vm
                            is String -> try { JSONObject(vm) } catch (_: Exception) { null }
                            else -> null
                        }
                        if (model != null) return model
                    }
                }
        } catch (e: Exception) {
            android.util.Log.w("HongguoStreamResolver", "video_model 单集接口异常: ${e.message}")
        }
        return null
    }

    /**
     * 统一视频流解密与提取引擎 (兼容三种不同 Provider 的 video_model 结构)
     */
    private fun extractPlaybackOptions(model: JSONObject, vid: String, maxQuality: Int): Map<String, Any?>? {
        var seed = byteArrayOf()
        val seedStr = model.optString("key_seed")
        if (seedStr.isNotEmpty()) {
            seed = try { decode64(seedStr) } catch (_: Exception) { byteArrayOf() }
        }

        val candidateList = mutableListOf<VideoCandidate>()
        // v2.8.6 诊断用：上游到底给了几条、被哪一步丢掉了几条。
        // 「只剩一个清晰度」时，这三个数字能立刻区分「上游只下发 1 档」和「解析把它们合并/过滤掉了」。
        var rawEntries = 0
        var skippedCodec = 0
        var skippedEmptyUrl = 0
        val rawVideoList = model.opt("video_list")
        if (rawVideoList is org.json.JSONArray) {
            for (i in 0 until rawVideoList.length()) {
                val item = rawVideoList.optJSONObject(i) ?: continue
                rawEntries++
                val meta = item.optJSONObject("video_meta") ?: JSONObject()
                val codec = meta.optString("codec_type", item.optString("codec_type")).lowercase()
                if (codec == "bytevc2" || codec == "bvc2") { skippedCodec++; continue }

                val mainUrl = item.optString("main_url").ifEmpty {
                    item.optString("backup_url_1").ifEmpty { item.optString("backup_url") }
                }
                if (mainUrl.isEmpty()) { skippedEmptyUrl++; continue }

                // 注意 Array 形态这里原来只从 video_meta 取 definition，item 层级的同名字段漏了，
                // 部分档位因此退化成 vheight 甚至默认 720，多档会被合并成同一个 key。补上 item 层级。
                val defStr = meta.optString("definition").ifEmpty {
                    item.optString("definition").ifEmpty {
                        meta.optString("quality_desc").ifEmpty {
                            item.optString("quality_desc").ifEmpty {
                                meta.optString("vheight").ifEmpty {
                                    meta.optString("height").ifEmpty { item.optString("height") }
                                }
                            }
                        }
                    }
                }
                var qNum = Regex("(\\d+)").find(defStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                if (qNum == 0) {
                    val vh = meta.optInt("vheight", 0)
                    val vw = meta.optInt("vwidth", 0)
                    qNum = if (vw > 0 && (vh == 0 || vw < vh)) vw else vh
                }
                if (qNum == 0) qNum = 720

                val vw = meta.optInt("vwidth", meta.optInt("width", item.optInt("vwidth", item.optInt("width", 0))))
                val vh = meta.optInt("vheight", meta.optInt("height", item.optInt("vheight", item.optInt("height", 0))))
                val encInfo = item.optJSONObject("encrypt_info")
                val spadeA = encInfo?.optString("spade_a")?.ifEmpty { item.optString("spade_a") } ?: item.optString("spade_a")
                candidateList.add(VideoCandidate(qNum, mainUrl, spadeA, vw, vh, backupUrlsOf(item)))
            }
        } else if (rawVideoList is JSONObject) {
            val keys = rawVideoList.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val item = rawVideoList.optJSONObject(k) ?: continue
                rawEntries++
                val meta = item.optJSONObject("video_meta") ?: JSONObject()
                val codec = meta.optString("codec_type", item.optString("codec_type")).lowercase()
                if (codec == "bytevc2" || codec == "bvc2") { skippedCodec++; continue }

                val mainUrl = item.optString("main_url").ifEmpty {
                    item.optString("backup_url_1").ifEmpty { item.optString("backup_url") }
                }
                if (mainUrl.isEmpty()) { skippedEmptyUrl++; continue }

                val defStr = meta.optString("definition").ifEmpty {
                    item.optString("definition").ifEmpty {
                        meta.optString("quality_desc").ifEmpty {
                            item.optString("quality_desc").ifEmpty {
                                item.optString("quality").ifEmpty { k }
                            }
                        }
                    }
                }
                var qNum = Regex("(\\d+)").find(defStr)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                if (qNum == 0) {
                    val vh = meta.optInt("vheight", item.optInt("vheight", 0))
                    val vw = meta.optInt("vwidth", item.optInt("vwidth", 0))
                    qNum = if (vw > 0 && (vh == 0 || vw < vh)) vw else vh
                }
                if (qNum == 0) qNum = 720

                val vw = meta.optInt("vwidth", meta.optInt("width", item.optInt("vwidth", item.optInt("width", 0))))
                val vh = meta.optInt("vheight", meta.optInt("height", item.optInt("vheight", item.optInt("height", 0))))
                val encInfo = item.optJSONObject("encrypt_info")
                val spadeA = encInfo?.optString("spade_a")?.ifEmpty { item.optString("spade_a") } ?: item.optString("spade_a")
                candidateList.add(VideoCandidate(qNum, mainUrl, spadeA, vw, vh, backupUrlsOf(item)))
            }
        }

        // fallback_api 平滑降级 (对齐 minireel_codec_fallback.go: 仅当内联列表为空或全为 bytevc2 时请求 fallback_api，健康内联直链零额外请求秒开)
        if (candidateList.isEmpty()) {
            val rawFallback = model.opt("fallback_api")
            val fallback = when (rawFallback) {
                is JSONObject -> rawFallback.optString("fallback_api")
                is org.json.JSONArray -> rawFallback.optString(0)
                else -> runCatching { JSONObject(rawFallback.toString()).optString("fallback_api") }.getOrDefault(rawFallback?.toString() ?: "")
            }
            if (fallback.startsWith("https://") || fallback.startsWith("http://")) {
                try {
                    val fbReq = Request.Builder()
                        .url(fallback)
                        .header("User-Agent", VendorConstants.VIDEO_UA)
                        .build()
                    val fbResp = client.newCall(fbReq).execute()
                    val fbBody = fbResp.body?.string().orEmpty()
                    if (fbBody.isNotEmpty()) {
                        val info = JSONObject(fbBody).optJSONObject("video_info")?.optJSONObject("data")
                        val fbList = info?.optJSONObject("video_list")
                        if (fbList != null) {
                            val seedFb = info.optString("key_seed")
                            if (seedFb.isNotEmpty()) {
                                seed = try { decode64(seedFb) } catch (_: Exception) { seed }
                            }
                            val fKeys = fbList.keys()
                            while (fKeys.hasNext()) {
                                val k = fKeys.next()
                                val item = fbList.optJSONObject(k) ?: continue
                                val mainUrl = item.optString("main_url")
                                val codec = item.optString("codec_type").lowercase()
                                if (mainUrl.isEmpty() || codec == "bytevc2" || codec == "bvc2") continue

                                val qDesc = item.optString("definition").ifEmpty {
                                    item.optString("quality_desc")
                                }.ifEmpty {
                                    item.optString("height").ifEmpty {
                                        item.optString("vheight").ifEmpty {
                                            item.optString("quality").ifEmpty { k }
                                        }
                                    }
                                }
                                val qNum = Regex("(\\d+)").find(qDesc)?.groupValues?.get(1)?.toIntOrNull() ?: 720
                                val vw = item.optInt("vwidth", item.optInt("width", 0))
                                val vh = item.optInt("vheight", item.optInt("height", 0))
                                val spadeA = item.optString("spade_a")
                                candidateList.add(VideoCandidate(qNum, mainUrl, spadeA, vw, vh, backupUrlsOf(item)))
                            }
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.w("HongguoStreamResolver", "fallback_api 请求异常: ${e.message}")
                }

                // 多编码智能协商 (Codec Fallback): 若默认资源全为 ByteVC2，自动协商请求 H.265/H.264 全档位正片原画
                if (candidateList.isEmpty()) {
                    for (codec in listOf("codec_type=1", "codec_type=0&force_codec=h264", "codec_type=3")) {
                        try {
                            val parts = fallback.split("?", limit = 2)
                            val candFb = if (parts.size < 2) "$fallback?$codec" else parts[0] + "?" + (parts[1].split("&").filter { !it.startsWith("codec_type=") && !it.startsWith("force_codec=") } + codec).joinToString("&")
                            val cReq = Request.Builder().url(candFb).header("User-Agent", VendorConstants.VIDEO_UA).build()
                            val cResp = client.newCall(cReq).execute()
                            val cBody = cResp.body?.string().orEmpty()
                            if (cBody.isNotEmpty()) {
                                val cInfo = JSONObject(cBody).optJSONObject("video_info")?.optJSONObject("data")
                                val cList = cInfo?.optJSONObject("video_list")
                                if (cList != null) {
                                    val seedFb = cInfo.optString("key_seed")
                                    if (seedFb.isNotEmpty()) {
                                        seed = try { decode64(seedFb) } catch (_: Exception) { seed }
                                    }
                                    val fKeys = cList.keys()
                                    while (fKeys.hasNext()) {
                                        val k = fKeys.next()
                                        val item = cList.optJSONObject(k) ?: continue
                                        val mainUrl = item.optString("main_url")
                                        val codecType = item.optString("codec_type").lowercase()
                                        if (mainUrl.isEmpty() || codecType == "bytevc2" || codecType == "bvc2") continue
                                        val qDesc = item.optString("definition").ifEmpty {
                                    item.optString("quality_desc")
                                }.ifEmpty {
                                            item.optString("height").ifEmpty {
                                                item.optString("vheight").ifEmpty {
                                                    item.optString("quality").ifEmpty { k }
                                                }
                                            }
                                        }
                                        val qNum = Regex("(\\d+)").find(qDesc)?.groupValues?.get(1)?.toIntOrNull() ?: 720
                                        val vw = item.optInt("vwidth", item.optInt("width", 0))
                                        val vh = item.optInt("vheight", item.optInt("height", 0))
                                        val spadeA = item.optString("spade_a")
                                        candidateList.add(VideoCandidate(qNum, mainUrl, spadeA, vw, vh, backupUrlsOf(item)))
                                    }
                                    if (candidateList.isNotEmpty()) break
                                }
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
        }

        if (candidateList.isEmpty()) {
            HongguoDiagnostic.log(
                "WARN", "stream_resolver", "VIDEO_LIST_EMPTY",
                "上游 video_list 无可播档位: 原始 $rawEntries 条, 跳过 bytevc2 $skippedCodec 条, 无直链 $skippedEmptyUrl 条"
            )
            return null
        }

        // v2.8.6：两档解析出同一个 qNum 时，若 video_meta 里的真实高度不同，说明 definition 缺失
        // 导致退化成默认值 —— 用真实高度纠正，避免 5 档被压成 1 档（用户侧就是「只有一个清晰度」）。
        val normalized = mutableListOf<VideoCandidate>()
        val takenHeights = mutableMapOf<Int, Int>()
        for (c in candidateList.sortedByDescending { it.qNum }) {
            var q = c.qNum
            val realH = if (c.vwidth > 0 && (c.vheight == 0 || c.vwidth < c.vheight)) c.vwidth else c.vheight
            val prevH = takenHeights[q]
            if (prevH != null && realH > 0 && prevH != realH) {
                q = realH
            }
            takenHeights.getOrPut(q) { realH }
            normalized.add(if (q == c.qNum) c else c.copy(qNum = q))
        }
        candidateList.clear()
        candidateList.addAll(normalized)
        candidateList.sortByDescending { it.qNum }

        // v2.8.6: 同 qNum（真实高度也相同）的多条候选只保留第一条。
        //   以前是全留着、靠 `multiMap[qLabel] = rawUrl` 后写覆盖先写 —— 最终直链来自后一条，
        //   但「线路N」备份链是前一条候选的，spade_a 与直链不配套，切过去必花屏。
        val deduped = mutableListOf<VideoCandidate>()
        for (c in candidateList) {
            if (deduped.any { it.qNum == c.qNum }) continue
            deduped.add(c)
        }
        if (deduped.size != candidateList.size) {
            candidateList.clear()
            candidateList.addAll(deduped)
        }

        HongguoDiagnostic.log(
            "INFO", "stream_resolver", "VIDEO_LIST_PARSED",
            "档位解析: 原始 $rawEntries 条 → 可用 ${candidateList.size} 档 " +
                "[" + candidateList.joinToString(", ") { "${it.qNum}P(${it.vwidth}x${it.vheight})" } + "]" +
                ", 跳过 bytevc2 $skippedCodec 条, 无直链 $skippedEmptyUrl 条"
        )

        val multiMap = mutableMapOf<String, String>()
        val keysMap = mutableMapOf<String, String>()
        val softDecMap = mutableMapOf<String, Boolean>()
        val qualityList = mutableListOf<Int>()

        for (cand in candidateList) {
            val qNum = cand.qNum
            var rawUrl = cand.mainUrl
            if (rawUrl.isNotEmpty()) {
                if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) {
                    if (seed.isNotEmpty()) {
                        try {
                            val decrypted = MediaCrypto.decryptUrl(rawUrl, seed)
                            if (decrypted.startsWith("http")) {
                                rawUrl = decrypted
                            }
                        } catch (_: Exception) {}
                    }
                    if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) {
                        try {
                            val b64Str = String(decode64(rawUrl), Charsets.UTF_8)
                            if (b64Str.startsWith("http://") || b64Str.startsWith("https://")) {
                                rawUrl = b64Str
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
            if (rawUrl.startsWith("http")) {
                val qLabel = "${qNum}P"
                multiMap[qLabel] = rawUrl
                if (!qualityList.contains(qNum)) qualityList.add(qNum)
                softDecMap[qLabel] = isOddDimension(cand.vwidth, cand.vheight)

                // 按清晰度严格隔离密钥：明文流清除 keysMap 对应项，杜绝跨清晰度串用 AES Key 导致整段解码花屏
                val spadeA = cand.spadeA
                if (spadeA.isNotEmpty()) {
                    val derived = MediaCrypto.deriveKeyHex(spadeA)
                    if (derived.isNotEmpty()) {
                        keysMap[qLabel] = derived
                    } else {
                        keysMap.remove(qLabel)
                    }
                } else {
                    keysMap.remove(qLabel)
                }

                // v2.8.0 多 CDN 线路：同一档位的备用直链各自成为一条可选「线路」，在清晰度弹层里
                // 直接切（只换 URL，不重新签名、不丢播放进度）。认得出运营商就标 移动/电信/联通。
                var lineNo = 1
                for (rawBackup in cand.backups) {
                    val backupUrl = normalizePlaybackUrl(rawBackup, seed)
                    if (!backupUrl.startsWith("http") || backupUrl == rawUrl) continue
                    lineNo++
                    val lineLabel = "$qLabel·${cdnLineTag(backupUrl, lineNo)}"
                    if (multiMap.containsKey(lineLabel)) continue
                    multiMap[lineLabel] = backupUrl
                    softDecMap[lineLabel] = softDecMap[qLabel] == true
                    keysMap[qLabel]?.let { keysMap[lineLabel] = it }
                }
            }
        }

        if (multiMap.isNotEmpty()) {
            val targetQuality = qualityList.firstOrNull { it <= maxQuality } ?: qualityList.first()
            val targetLabel = "${targetQuality}P"
            val primaryUrl = multiMap[targetLabel] ?: multiMap.values.first()
            val primaryKey = keysMap[targetLabel] ?: ""
            val needsSoft = softDecMap[targetLabel] == true
            multiMap["自动"] = primaryUrl
            softDecMap["自动"] = needsSoft

            return mapOf(
                "url" to primaryUrl,
                "decryptionKey" to primaryKey,
                "keys" to keysMap,
                "quality" to targetLabel,
                "actualQuality" to targetQuality,
                "qualities" to qualityList,
                "multiMap" to multiMap,
                "needsSoftwareDecode" to needsSoft,
                "softDecMap" to softDecMap,
                // video_tab 的 data.expire_time 由 attachTabExpireAt() 注入；直链 6 小时过期。
                // TV 每次起播都重新 resolve，这个值主要用于诊断与「播放中途断流」的判定。
                "expireAt" to model.optLong("__expire_at", 0L)
            )
        }
        return null
    }

    /**
     * v2.8.6：把多个通道解析出的档位并成一份。
     *
     * 只在「所有通道都只给了 1 档」时兜底调用 —— 正常情况下首个给出多档的通道会立即返回，
     * 根本走不到这里，起播速度不受影响。
     *
     * 合并规则：档位标签（`1080P` / `720P·移动`）先到先得，排在前面的通道优先级更高
     * （video_tab 在序列最前，它给的直链最稳）；每档保留自己通道的 CENC 密钥，
     * 不同通道的 spade_a 不会串用；同名档位来自多个通道时只留第一条。
     */
    private fun mergeResolvedQualities(
        results: List<Map<String, Any?>>,
        maxQuality: Int,
    ): Map<String, Any?>? {
        if (results.isEmpty()) return null
        val multiMap = LinkedHashMap<String, String>()
        val keysMap = LinkedHashMap<String, String>()
        val softMap = LinkedHashMap<String, Boolean>()
        val qualitySet = sortedSetOf<Int>()
        var expireAt = 0L

        for (r in results) {
            val mm = r["multiMap"] as? Map<*, *> ?: continue
            val km = r["keys"] as? Map<*, *>
            val sm = r["softDecMap"] as? Map<*, *>
            for ((rawKey, rawValue) in mm) {
                val label = rawKey?.toString().orEmpty()
                val url = rawValue?.toString().orEmpty()
                if (label.isEmpty() || label == "自动") continue
                if (!url.startsWith("http")) continue
                if (multiMap.containsKey(label)) continue
                multiMap[label] = url
                (km?.get(label) as? String)?.takeIf { it.isNotEmpty() }?.let { keysMap[label] = it }
                if (sm?.get(label)?.toString()?.toBoolean() == true) softMap[label] = true
            }
            (r["qualities"] as? List<*>)?.forEach { q ->
                val n = (q as? Number)?.toInt() ?: 0
                if (n > 0) qualitySet.add(n)
            }
            val exp = (r["expireAt"] as? Number)?.toLong() ?: 0L
            if (exp > 0 && (expireAt == 0L || exp < expireAt)) expireAt = exp
        }

        if (multiMap.isEmpty() || qualitySet.isEmpty()) return null

        val desc = qualitySet.sortedDescending()
        val target = desc.firstOrNull { it <= maxQuality } ?: desc.first()
        val targetLabel = "${target}P"
        val primaryUrl = multiMap[targetLabel] ?: multiMap.values.first()
        val primaryKey = keysMap[targetLabel] ?: ""
        val needsSoft = softMap[targetLabel] == true

        // 返回结构与 extractPlaybackOptions 保持一致（「自动」别名照旧补上）
        multiMap["自动"] = primaryUrl
        softMap["自动"] = needsSoft

        return mapOf(
            "url" to primaryUrl,
            "decryptionKey" to primaryKey,
            "keys" to keysMap,
            "quality" to targetLabel,
            "actualQuality" to target,
            "qualities" to desc,
            "multiMap" to multiMap,
            "needsSoftwareDecode" to needsSoft,
            "softDecMap" to softMap,
            "expireAt" to expireAt,
        )
    }

    /**
     * 单集视频流模型与 CENC 解密 Key 解析（v2.7.96 起与手机端 v2.7.95 对齐）
     * 1. 记忆首选：仅当记忆通道是 video_tab 时提前（避免旧记忆把 720P 通道顶到前面）
     * 2. **video_tab GET（v5 23 字段签名）优先** —— 唯一给 5 档 360~1080P 的通道
     * 3. video_model 单集六签名（只有 720P，作为快速兜底）
     * 4. mobile_v5（gzip v5 信封）
     * 5. single_registered（换号重试）
     * multi_video_model 已移出序列：POST/player、POST/v1、GET(video_tab) 三形态稳定 200+空包。
     */
    fun resolve(vid: String, maxQuality: Int = 1080, seriesId: String = ""): Map<String, Any?> {
        resolveLock.lock()
        try {
            return doResolve(vid, maxQuality, seriesId)
        } finally {
            resolveLock.unlock()
        }
    }

    private fun doResolve(vid: String, maxQuality: Int = 1080, seriesId: String = ""): Map<String, Any?> {
        val cleanVid = vid.trim()
        if (!cleanVid.matches(Regex("[0-9]{1,32}"))) {
            // 2026-12-05: `incent_resource/suggestion` 现在下发 `v1_xxx` 这类混淆 token，
            // 直接抛 "Invalid vid" 会把真实原因（需先走 video_detail 换数字 vid）盖掉。
            HongguoDiagnostic.log(
                "ERROR", "stream_resolver", "VID_NON_NUMERIC",
                "vid 非纯数字，需先经 video_detail 换成数字 vid: vid=$vid seriesId=$seriesId"
            )
            throw IllegalArgumentException(
                "VID_NON_NUMERIC: 该 vid 是混淆 token（$vid），不能直接取流；" +
                    "需先用 video_detail 换数字 vid（seriesId=$seriesId）"
            )
        }

        // v2.7.96（TV 对齐手机端 v2.7.95）：video_tab 提到第一位 —— 它是唯一给 5 档（含 1080P）的通道。
        // multi_video_model 移出序列（POST/player、POST/v1、GET(video_tab) 三形态稳定 200+空包，
        // 与手机端 2026-11-26 结论一致），函数保留留档，勿再加入。
        val allProviders = listOf(
            PROVIDER_MOBILE_V5,
            PROVIDER_VIDEO_TAB,
            PROVIDER_SINGLE_VIDEO_MODEL,
            PROVIDER_SINGLE_REGISTERED,
        )
        // 记忆通道只允许把 video_tab 提前：「上次 mobile_v5 成功过」不代表这次该走 720P。
        // 若让旧记忆把 720P 通道顶到前面，1080P 永远拿不到（这是 TV 端画质只有一档的第二层原因）。
        val preferred = getPreferredProvider(seriesId)?.takeIf { it == PROVIDER_VIDEO_TAB }
        val providers = if (preferred != null && allProviders.contains(preferred)) {
            listOf(preferred) + allProviders.filter { it != preferred }
        } else {
            allProviders
        }

        var identity = PlaybackDeviceSession.shared.profile(client)
        val resolveStart = System.currentTimeMillis()
        HongguoDiagnostic.log(
            "INFO", "stream_resolver", "RESOLVE_START",
            "开始取流解析: vid=$cleanVid, maxQuality=${maxQuality}P, seriesId=$seriesId, did=${identity.values["device_id"]}"
        )

        fun tryExecuteProvider(p: String, prof: PlaybackDeviceSession.Profile): Map<String, Any?>? {
            val pStart = System.currentTimeMillis()
            HongguoDiagnostic.log("INFO", "stream_resolver", "TRY_PROVIDER", "尝试通道: $p (did=${prof.values["device_id"]})")
            val model = when (p) {
                PROVIDER_MOBILE_V5 -> executeMobileV5VideoModel(cleanVid, prof)
                PROVIDER_SINGLE_REGISTERED -> executeSingleRegisteredVideoModel(cleanVid, prof)
                PROVIDER_VIDEO_TAB -> executeVideoTab(cleanVid, prof)
                PROVIDER_MULTI_VIDEO_MODEL -> executeMultiVideoModel(cleanVid, prof)
                PROVIDER_SINGLE_VIDEO_MODEL -> executeSingleVideoModel(cleanVid, prof)
                else -> null
            }
            val elapsed = System.currentTimeMillis() - pStart
            if (model == null) {
                HongguoDiagnostic.log("WARN", "stream_resolver", "PROVIDER_FAIL", "通道 $p 未返回有效模型 (耗时 ${elapsed}ms)")
                return null
            }
            val opts = extractPlaybackOptions(model, cleanVid, maxQuality)
            if (opts != null) {
                val q = opts["quality"] as? String ?: "${maxQuality}P"
                val kLen = (opts["decryptionKey"] as? String)?.length ?: 0
                HongguoDiagnostic.log(
                    "INFO", "stream_resolver", "PROVIDER_OK",
                    "通道 $p 解析成功: 画质=$q, keyLen=$kLen (耗时 ${elapsed}ms)"
                )
            } else {
                HongguoDiagnostic.log("WARN", "stream_resolver", "EXTRACT_FAIL", "通道 $p 提取播放参数失败 (耗时 ${elapsed}ms)")
            }
            return opts
        }

        // 按智能优先级序列依次尝试四大通道（single_registered 内置空响应极速换号）
        //
        // v2.8.0 短剧「第 4 集起没有清晰度选择」修复：
        // 原来「首个成功通道立即返回」，而不同通道对同一个 vid 给的档位数并不一样 ——
        // video_tab 会给 5 档（360~1080P），单集 video_model 只给 1 档。第 4 集起（不在搜索预览的
        // 3 条 vid 里）如果 video_tab 先失败、单集通道先成功，就会拿着「只有 1 档」的结果直接返回，
        // 控制条的清晰度胶囊因为 size>1 不成立而整个不出现。
        // 现在：一旦某个通道只给出 1 档，就继续往后试剩余通道，取「档位最多」的那一份；
        // 若首个成功通道已经是多档（绝大多数情况），立即返回 —— 起播速度与原来完全一致。
        var bestResult: Map<String, Any?>? = null
        var bestProvider = ""
        var bestQualityCount = 0
        // v2.8.6：把每个成功通道的结果都留着。若最终谁都没给出多档，就把它们的档位并起来，
        // 而不是只认「第一个成功的通道」—— 上游对不同通道下发的档位数量本来就不一样
        // （video_tab 可能只给 1080P，mobile_v5 却带 720/540/480），合并后用户才有得选。
        val collected = mutableListOf<Map<String, Any?>>()
        for (provider in providers) {
            // 每次尝试读取最新会话身份（若在前序通道中已触发换号则自动同步）
            identity = PlaybackDeviceSession.shared.profile(client)
            val result = tryExecuteProvider(provider, identity) ?: continue
            collected.add(result)
            val qualityCount = (result["qualities"] as? List<*>)?.size ?: 0
            if (qualityCount > bestQualityCount) {
                bestResult = result
                bestProvider = provider
                bestQualityCount = qualityCount
            }
            if (qualityCount > 1) break
        }
        if (bestQualityCount <= 1 && collected.size > 1) {
            val merged = mergeResolvedQualities(collected, maxQuality)
            if (merged != null) {
                val mergedCount = (merged["qualities"] as? List<*>)?.size ?: 0
                HongguoDiagnostic.log(
                    "INFO", "stream_resolver", "QUALITY_MERGED",
                    "单通道档位不足，合并 ${collected.size} 个通道的档位: $bestQualityCount → $mergedCount 档"
                )
                if (mergedCount > bestQualityCount) {
                    bestResult = merged
                    bestProvider = "merged($bestProvider)"
                    bestQualityCount = mergedCount
                }
            }
        }
        val winner = bestResult
        if (winner != null) {
            recordSourceSuccess(seriesId, bestProvider)
            val totalElapsed = System.currentTimeMillis() - resolveStart
            android.util.Log.i("HongguoStreamResolver", "取流成功 [通道: $bestProvider, 画质: ${winner["quality"]}, 档位数: $bestQualityCount, seriesId: $seriesId]")
            HongguoDiagnostic.log("INFO", "stream_resolver", "RESOLVE_OK", "取流成功 [通道: $bestProvider, 画质: ${winner["quality"]}, 档位数: $bestQualityCount, 总耗时: ${totalElapsed}ms]")
            HongguoDiagnostic.updateReport(
                stage = "stream_resolver",
                code = "RESOLVE_OK",
                elapsedMs = totalElapsed,
                summary = "取流成功: 通道 $bestProvider · ${winner["quality"]} · $bestQualityCount 档"
            )
            return winner
        }

        // 若记忆通道失效，清除旧通道记忆并尝试受冷却锁保护的单次设备刷新重试首选通道
        if (preferred != null) {
            seriesSourceMemory.remove(seriesId.trim().removePrefix("hongguo:").trim())
        }
        val oldDevId = identity.values["device_id"] ?: ""
        val rotated = PlaybackDeviceSession.shared.rotate(client, failedDeviceId = oldDevId)
        if (rotated.values["device_id"] != oldDevId) {
            for (provider in allProviders) {
                val result = tryExecuteProvider(provider, rotated)
                if (result != null) {
                    recordSourceSuccess(seriesId, provider)
                    val totalElapsed = System.currentTimeMillis() - resolveStart
                    android.util.Log.i("HongguoStreamResolver", "刷新设备后取流成功 [通道: $provider, 画质: ${result["quality"]}]")
                    HongguoDiagnostic.log("INFO", "stream_resolver", "RESOLVE_ROTATE_OK", "刷新设备后取流成功 [通道: $provider, 画质: ${result["quality"]}, 总耗时: ${totalElapsed}ms]")
                    HongguoDiagnostic.updateReport(
                        stage = "stream_resolver",
                        code = "RESOLVE_OK",
                        elapsedMs = totalElapsed,
                        summary = "刷新设备后取流成功: 通道 $provider · ${result["quality"]}"
                    )
                    return result
                }
            }
        }

        val totalElapsed = System.currentTimeMillis() - resolveStart
        val failSummary = "取流失败: 四大通道均未能获取视频流 (vid=$cleanVid, did=${identity.values["device_id"]})"
        HongguoDiagnostic.log("ERROR", "stream_resolver", "RESOLVE_EMPTY", failSummary, mapOf("totalElapsed" to "${totalElapsed}ms"))
        HongguoDiagnostic.updateReport(
            stage = "stream_resolver",
            code = "RESOLVE_EMPTY",
            elapsedMs = totalElapsed,
            summary = failSummary,
            lastError = "All providers returned empty response"
        )
        throw IOException(failSummary)
    }
}
