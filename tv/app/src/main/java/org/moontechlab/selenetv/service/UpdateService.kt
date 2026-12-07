package org.moontechlab.selenetv.service

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.serialization.json.Json
import okhttp3.Request
import org.moontechlab.selenetv.model.GithubRelease
import org.moontechlab.selenetv.model.UpdateInfo
import java.io.File
import java.net.URI
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 应用更新服务。阻塞方法，必须在 Dispatchers.IO 调用；失败抛 ApiException。
 * 复用 MediaHttp.httpClient（trust-all），与项目网络约定一致。
 */
object UpdateService {
    private const val TAG = "UpdateService"
    private const val LATEST_URL =
        "https://api.github.com/repos/1736608552/LunaTV-Release/releases/latest"

    /** 发布仓库网页地址：资产 URL 的唯一事实来源。 */
    private const val RELEASE_WEB = "https://github.com/1736608552/LunaTV-Release"

    /** `/releases/latest` 只在 Release 真实存在时 302 —— 用它探测「已发布版本」。 */
    private const val LATEST_RELEASE_PAGE = "$RELEASE_WEB/releases/latest"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val GITHUB_CDN_PREFIXES = listOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://ghproxy.cn/",
        "https://hk.gh-proxy.com/",
        "https://ghproxy.net/",
        "https://mirror.ghproxy.com/"
    )

    private val CDN_PUBSPEC_MIRRORS = listOf(
        "https://fastly.jsdelivr.net/gh/1736608552/223344@main/pubspec.yaml",
        "https://cdn.jsdelivr.net/gh/1736608552/223344@main/pubspec.yaml",
        "https://testingcf.jsdelivr.net/gh/1736608552/223344@main/pubspec.yaml",
        "https://gcore.jsdelivr.net/gh/1736608552/223344@main/pubspec.yaml",
        "https://gh-proxy.com/https://raw.githubusercontent.com/1736608552/223344/main/pubspec.yaml",
        "https://ghfast.top/https://raw.githubusercontent.com/1736608552/223344/main/pubspec.yaml",
        "https://ghproxy.cn/https://raw.githubusercontent.com/1736608552/223344/main/pubspec.yaml"
    )

    private val CDN_CHANGELOG_MIRRORS = listOf(
        "https://fastly.jsdelivr.net/gh/1736608552/223344@main/.github/changelogs.json",
        "https://cdn.jsdelivr.net/gh/1736608552/223344@main/.github/changelogs.json",
        "https://testingcf.jsdelivr.net/gh/1736608552/223344@main/.github/changelogs.json",
        "https://gcore.jsdelivr.net/gh/1736608552/223344@main/.github/changelogs.json"
    )

    /** Ping 测速专用短超时客户端（3 秒连接/读取超时）。 */
    private val pingClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    /** 下载专用客户端：APK 较大，放宽 readTimeout 防止慢速/卡顿网络中途超时。 */
    private val downloadClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .readTimeout(5, TimeUnit.MINUTES)
            .build()
    }

    /**
     * 「已发布 tag」探测客户端：**必须禁用重定向**。
     * GitHub 的 `/releases/latest` 以 302 把真实 tag 放在 `Location` 里，跟随跳转就拿不到了。
     * 超时压到 4s：电视端首屏要秒出结果，探不通就换下一条线。
     */
    private val noRedirectProbeClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    /** 轻量探测客户端（跟随重定向），用于校验某个 tag 的资产是否真的可下载。 */
    private val probeClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /** 并发 Ping 测速候选 URL，返回按真实 RTT 延迟从低到高排序的列表。 */
    fun rankUrlsByPing(urls: List<String>, rejectHtml: Boolean = false): List<String> {
        if (urls.size <= 1) return urls
        val executor = Executors.newFixedThreadPool(minOf(urls.size, 6))
        try {
            val futures = urls.map { url ->
                executor.submit(Callable {
                    val startNs = System.nanoTime()
                    try {
                        val headReq = Request.Builder()
                            .url(url)
                            .head()
                            .header("User-Agent", "LunaTV-Ping/1.0")
                            .build()
                        var code: Int
                        var contentType: String
                        pingClient.newCall(headReq).execute().use { resp ->
                            code = resp.code
                            contentType = (resp.header("Content-Type") ?: "").lowercase()
                        }
                        if (code == 405 || code == 403) {
                            val rangeReq = Request.Builder()
                                .url(url)
                                .header("User-Agent", "LunaTV-Ping/1.0")
                                .header("Range", "bytes=0-0")
                                .build()
                            pingClient.newCall(rangeReq).execute().use { resp ->
                                code = resp.code
                                contentType = (resp.header("Content-Type") ?: "").lowercase()
                            }
                        }
                        val ms = (System.nanoTime() - startNs) / 1_000_000L
                        val okCode = code in 200..399
                        val validType = !rejectHtml || !contentType.contains("text/html")
                        if (okCode && validType) url to ms else url to Long.MAX_VALUE
                    } catch (_: Exception) {
                        url to Long.MAX_VALUE
                    }
                })
            }
            val ranked = futures.map { it.get() }.sortedBy { it.second }
            val best = ranked.firstOrNull()
            if (best != null && best.second < Long.MAX_VALUE) {
                val host = runCatching { URI(best.first).host }.getOrNull() ?: best.first
                Log.i(TAG, "Ping 测速最快 CDN: $host (${best.second}ms)")
            }
            return ranked.map { it.first }
        } finally {
            executor.shutdownNow()
        }
    }

    /** 判断当前设备是否为海信电视/设备 */
    fun isHisenseDevice(): Boolean {
        val manufacturer = Build.MANUFACTURER ?: ""
        val brand = Build.BRAND ?: ""
        val model = Build.MODEL ?: ""
        return manufacturer.contains("hisense", ignoreCase = true) ||
               brand.contains("hisense", ignoreCase = true) ||
               model.contains("hisense", ignoreCase = true)
    }

    /** 构造 GitHub API URL（支持 Worker 加速与直连） */
    fun buildGithubApiUrl(originalUrl: String): String {
        val mode = AppDataService.getGithubDataSourceSync()
        val worker = AppDataService.getWorkerProxyUrlSync()
        if (mode == AppDataService.GithubDataSource.WORKER && worker.isNotEmpty() && originalUrl.startsWith("https://api.github.com")) {
            return originalUrl.replaceFirst("https://api.github.com", "$worker/github")
        }
        return originalUrl
    }

    /** 构造 GitHub Release 资产下载 URL（支持自动测速优选 / 手动 CDN 线路 / Worker 加速 / 直连） */
    fun buildGithubAssetUrl(originalUrl: String): String {
        if (originalUrl.isEmpty()) return originalUrl
        if (GITHUB_CDN_PREFIXES.any { prefix ->
                val host = runCatching { URI(prefix).host }.getOrNull()
                host != null && originalUrl.contains(host)
            }
        ) {
            return originalUrl
        }
        val raw = if (originalUrl.contains("github.com/")) {
            "https://github.com/" + originalUrl.substringAfter("github.com/")
        } else {
            originalUrl
        }
        val mode = AppDataService.getGithubDataSourceSync()
        val worker = AppDataService.getWorkerProxyUrlSync()
        if (mode == AppDataService.GithubDataSource.WORKER && worker.isNotEmpty()) {
            val m = Regex("^https://github\\.com/([^/]+)/([^/]+)/releases/download/([^/]+)/([^?#]+)$").find(raw)
            if (m != null) {
                val (owner, repo, tag, asset) = m.destructured
                return "$worker/github/asset/$owner/$repo/$tag/$asset"
            }
        }
        if (mode == AppDataService.GithubDataSource.DIRECT) {
            return raw
        }
        val prefix = mode.cdnPrefix ?: GITHUB_CDN_PREFIXES.first()
        return "$prefix$raw"
    }

    /** 当前 versionName（与 SettingsTab.VersionColophon 一致，不依赖 BuildConfig）。 */
    fun currentVersionName(context: Context): String =
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: ""

    /**
     * 检查更新。返回 UpdateInfo，或 null（无更新 / CI 构建中无资产 / 无匹配架构）。
     * 网络或解析失败抛 ApiException。
     */
    fun checkForUpdate(context: Context): UpdateInfo? {
        // 车机包只挑 LunaTV-Car-*，TV 包只挑 LunaTV-TV-*（跨渠道包名不同，装了也更新不到自己）
        val isCar = org.moontechlab.selenetv.BuildConfig.CAR_TOUCH
        val release = fetchLatestRelease(isCar)
        val current = currentVersionName(context)
        val abis = Build.SUPPORTED_ABIS?.toList() ?: emptyList()
        val isHisense = isHisenseDevice()
        Log.i(TAG, "检查更新：当前=$current 通道已解析 tag=${release.tagName} 资产数=${release.assets.size} isCar=$isCar isHisense=$isHisense abis=$abis")
        val info = UpdateLogic.buildUpdateInfo(release, current, abis, isHisense, isCar)
        if (info == null) {
            Log.i(TAG, "判定为已是最新或无可装资产：current=$current latest=${release.tagName}")
            return null
        }
        // 最后一道闸：地址必须真能下。HEAD 不通过就这轮不提示 —— 宁可晚一轮，
        // 也不能让用户点进「进度条不动 / 下载失败」。
        if (!urlExists(info.apkUrl)) {
            Log.w(TAG, "资产 HEAD 校验未通过，本轮不提示更新：${info.apkUrl}")
            return null
        }
        val acceleratedUrl = buildGithubAssetUrl(info.apkUrl)
        Log.i(TAG, "命中更新：${info.version} (${info.abi}) 资产=${info.apkSize}B url=$acceleratedUrl")
        return info.copy(apkUrl = acceleratedUrl)
    }

    /**
     * 取「最新 Release」。两条通道，谁先给出**真实已发布**的 tag 用谁：
     *
     * - GitHub API `/releases/latest`：最准（带 size / 真实资产列表），国内电视常被墙。
     * - CDN 镜像：可达性好，但**不能用 pubspec 的版本号当 tag**（详见 [fetchFromCdnMirrors]）。
     *
     * 顺序按用户选的通道走：CDN 模式先 CDN（省一次 API 超时），直连/Worker 模式先 API。
     */
    private fun fetchLatestRelease(isCar: Boolean): GithubRelease {
        val mode = AppDataService.getGithubDataSourceSync()
        // 探测顺序：用户手选线路 → 直连 → 其余公开线路（去重，保持顺序）
        val probePrefixes = buildList {
            mode.cdnPrefix?.let { add(it) }
            add("")
            GITHUB_CDN_PREFIXES.forEach { if (it != mode.cdnPrefix) add(it) }
        }.distinct()

        if (mode.isCdnMode) {
            fetchFromCdnMirrors(isCar, mode, probePrefixes)?.let { return it }
            fetchFromGithubApi()?.let { return it }
        } else {
            fetchFromGithubApi()?.let { return it }
            fetchFromCdnMirrors(isCar, mode, probePrefixes)?.let { return it }
        }
        throw ApiException("检查更新失败：网络连接超时或无法访问更新服务器")
    }

    private fun fetchFromGithubApi(): GithubRelease? {
        val targetUrl = buildGithubApiUrl(LATEST_URL)
        val request = Request.Builder()
            .url(targetUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "LunaTV")
            .build()
        try {
            MediaHttp.httpClient.newCall(request).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string() ?: ""
                    if (body.isNotEmpty()) {
                        return json.decodeFromString<GithubRelease>(body)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "GitHub API 检查更新失败: ${e.message}")
        }
        return null
    }

    /**
     * CDN 通道。
     *
     * **历史上这里是个坑**：拿 `pubspec.yaml@main` 的 `version:` 当「最新版本」，直接拼
     * `releases/download/v$version/...`。但 pubspec 只代表**代码版本** —— tag 推上去后 CI 还要
     * 构建 6~10 分钟才产出 Release，窗口期内拼出来的资产地址全部 404；更糟的是这条分支一旦
     * 「读到 pubspec」就短路返回，永远不会回退到真实的 GitHub API。用户侧表现就是
     * 「TV 提示有新版本 / 点更新一直失败 / 装不上」。
     *
     * 现在改成：**先探「已发布 tag」（`/releases/latest` 的 302 Location）**；探测不到才拿
     * pubspec 当候选，且必须通过资产存在性校验。版本号仲裁收敛在 [UpdateLogic.pickVersionTag]，
     * 可被单元测试覆盖。
     */
    private fun fetchFromCdnMirrors(
        isCar: Boolean,
        mode: AppDataService.GithubDataSource,
        probePrefixes: List<String>,
    ): GithubRelease? {
        val publishedTag = probePublishedTag(probePrefixes)
        val pubspecVersion = readPubspecVersion(mode)

        var chosenTag = UpdateLogic.pickVersionTag(publishedTag, pubspecVersion)
        if (chosenTag != null && publishedTag == null && !assetExists(chosenTag, isCar)) {
            // 没有事实来源时的候选必须在下载链路上真的存在，否则宁可不提示更新。
            Log.w(TAG, "pubspec 候选 $chosenTag 的资产不存在（Release 未发布），放弃候选")
            chosenTag = null
        }
        if (chosenTag == null) {
            Log.w(TAG, "CDN 通道没有可用的已发布 tag（probe 与 pubspec 均未命中）")
            return null
        }
        if (publishedTag != null && pubspecVersion != null &&
            UpdateLogic.compareVersions(pubspecVersion, publishedTag) != 0
        ) {
            Log.i(TAG, "pubspec=$pubspecVersion 与已发布 $publishedTag 不同步，以已发布为准")
        }

        val notes = readChangelog(chosenTag, mode)
        return buildSimulatedRelease(
            latestTag = chosenTag,
            bodyText = notes.ifEmpty { "发现全新版本 $chosenTag 发布！" },
            isCar = isCar,
        )
    }

    /**
     * 探测 GitHub 上**真实存在**的最新 Release tag。
     *
     * 走 `/releases/latest`：只有 Release 已发布才会 302（Location 里带 tag 页）；
     * 个别加速线不返回 302 而是 200 直接回 tag 页 HTML，此时从正文里挖。
     */
    private fun probePublishedTag(prefixes: List<String>): String? {
        for (prefix in prefixes) {
            val url = if (prefix.isEmpty()) LATEST_RELEASE_PAGE else prefix + LATEST_RELEASE_PAGE
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "LunaTV")
                    .header("Accept", "text/html,application/xhtml+xml")
                    .get()
                    .build()
                noRedirectProbeClient.newCall(req).execute().use { resp ->
                    UpdateLogic.extractTagFromUrl(resp.header("Location"))?.let {
                        Log.i(TAG, "已发布 tag=$it（${prefix.ifEmpty { "直连" }} 302）")
                        return it
                    }
                    if (resp.isSuccessful) {
                        val body = resp.peekBody(256L * 1024).string()
                        UpdateLogic.extractTagFromHtml(body)?.let {
                            Log.i(TAG, "已发布 tag=$it（${prefix.ifEmpty { "直连" }} 页面）")
                            return it
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "探测 ${prefix.ifEmpty { "直连" }} 失败: ${e.message}")
            }
        }
        return null
    }

    /**
     * 资产是否真的可下载（HEAD，200/206 才算）。
     *
     * 这是整条更新链路的**最后一道闸**：无论版本号从哪条通道来（302 探测 / pubspec / API），
     * 只要这个地址 HEAD 不通过就绝不交给用户 —— 宁可这轮不提示更新，也不能让他点进「下载失败」。
     * 只测两条线（用户手选线路或默认线路 + 直连），避免为了校验把首屏拖慢。
     */
    private fun urlExists(url: String): Boolean {
        if (url.isEmpty()) return false
        val preferred = AppDataService.getGithubDataSourceSync().cdnPrefix ?: GITHUB_CDN_PREFIXES.first()
        val candidates = listOf("$preferred$url", url).distinct()
        for (u in candidates) {
            try {
                val req = Request.Builder().url(u).head().header("User-Agent", "LunaTV").build()
                probeClient.newCall(req).execute().use { resp ->
                    if (resp.code == 200 || resp.code == 206) return true
                    if (resp.code == 405 || resp.code == 403) {
                        val rangeReq = Request.Builder()
                            .url(u)
                            .header("User-Agent", "LunaTV")
                            .header("Range", "bytes=0-0")
                            .build()
                        probeClient.newCall(rangeReq).execute().use { r2 ->
                            if (r2.code == 200 || r2.code == 206) return true
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return false
    }

    /** 某 tag 下当前渠道的 arm64 包是否存在（pubspec 降级候选的准入条件）。 */
    private fun assetExists(tag: String, isCar: Boolean): Boolean {
        val family = if (isCar) "LunaTV-Car" else "LunaTV-TV"
        return urlExists("$RELEASE_WEB/releases/download/$tag/$family-arm64-v8a.apk")
    }

    /** 读 `pubspec.yaml@main` 的版本号（= 代码版本，**不等于**已发布版本）。 */
    private fun readPubspecVersion(mode: AppDataService.GithubDataSource): String? {
        val ranked = rankUrlsByPing(CDN_PUBSPEC_MIRRORS)
        val preferred = mode.cdnPrefix?.let {
            "${it}https://raw.githubusercontent.com/1736608552/223344/main/pubspec.yaml"
        }
        val candidates = if (preferred != null) listOf(preferred) + ranked.filter { it != preferred } else ranked
        for (cdnUrl in candidates) {
            try {
                val req = Request.Builder().url(cdnUrl).header("User-Agent", "LunaTV").build()
                MediaHttp.httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string() ?: ""
                        for (line in body.lines()) {
                            val trimmed = line.trim()
                            if (trimmed.startsWith("version:")) {
                                val ver = trimmed.substringAfter("version:").trim()
                                    .substringBefore("+").trim()
                                    .removePrefix("v").removePrefix("V")
                                if (ver.isNotEmpty()) return ver
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    /** 从 changelogs.json 取对应 tag 的更新日志（取不到返回空串，由调用方给兜底文案）。 */
    private fun readChangelog(tag: String, mode: AppDataService.GithubDataSource): String {
        val key = tag.removePrefix("v").removePrefix("V")
        val ranked = rankUrlsByPing(CDN_CHANGELOG_MIRRORS)
        val preferred = mode.cdnPrefix?.let {
            "${it}https://raw.githubusercontent.com/1736608552/223344/main/.github/changelogs.json"
        }
        val candidates = if (preferred != null) listOf(preferred) + ranked.filter { it != preferred } else ranked
        for (cdnUrl in candidates) {
            try {
                val req = Request.Builder().url(cdnUrl).header("User-Agent", "LunaTV").build()
                MediaHttp.httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string() ?: ""
                        if (body.startsWith("{")) {
                            val map = org.json.JSONObject(body)
                            val text = map.optString("v$key", "").ifEmpty { map.optString(key, "") }
                            if (text.isNotEmpty()) return text
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return ""
    }

    private fun buildSimulatedRelease(
        latestTag: String,
        bodyText: String,
        isCar: Boolean
    ): GithubRelease {
        val cleanTag = latestTag.removePrefix("v").removePrefix("V")
        val releaseRepo = "https://github.com/1736608552/LunaTV-Release"
        val family = if (isCar) "LunaTV-Car" else "LunaTV-TV"
        val abiNames = if (isCar) {
            listOf("arm64-v8a", "armeabi-v7a")
        } else {
            listOf("arm64-v8a", "armeabi-v7a", "hisense")
        }
        val simulatedAssets = buildList {
            abiNames.forEach { tag ->
                add(
                    org.moontechlab.selenetv.model.GithubAsset(
                        name = "$family-$tag.apk",
                        browserDownloadUrl = "$releaseRepo/releases/download/$latestTag/$family-$tag.apk"
                    )
                )
            }
            abiNames.forEach { tag ->
                add(
                    org.moontechlab.selenetv.model.GithubAsset(
                        name = "$family-$cleanTag-$tag.apk",
                        browserDownloadUrl = "$releaseRepo/releases/download/$latestTag/$family-$cleanTag-$tag.apk"
                    )
                )
            }
        }
        return GithubRelease(
            tagName = latestTag,
            name = latestTag,
            body = bodyText,
            assets = simulatedAssets
        )
    }

    /**
     * 下载 APK 到 cacheDir/update/。下载前清空该目录。
     * 默认全走国内极速 CDN 加速，支持多 CDN 自动轮询容灾。
     */
    fun downloadApk(context: Context, info: UpdateInfo, onProgress: (Float) -> Unit): File {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val prefix = if (org.moontechlab.selenetv.BuildConfig.CAR_TOUCH) "LunaTV-Car" else "LunaTV-TV"
        val outFile = File(dir, "$prefix-${info.version}-${info.abi}.apk")

        val rawUrl = if (info.apkUrl.contains("github.com/")) {
            "https://github.com/" + info.apkUrl.substringAfter("github.com/")
        } else {
            info.apkUrl
        }

        val candidates = if (rawUrl.startsWith("https://github.com/")) {
            val allCandidates = GITHUB_CDN_PREFIXES.map { "$it$rawUrl" } + rawUrl
            val ranked = rankUrlsByPing(allCandidates, rejectHtml = true)
            val mode = AppDataService.getGithubDataSourceSync()
            when {
                mode == AppDataService.GithubDataSource.DIRECT ->
                    listOf(rawUrl) + ranked.filter { it != rawUrl }
                mode.cdnPrefix != null -> {
                    val preferredUrl = "${mode.cdnPrefix}$rawUrl"
                    Log.i(TAG, "使用设置中手动指定的CDN线路: ${mode.cdnPrefix}")
                    listOf(preferredUrl) + ranked.filter { it != preferredUrl }
                }
                else -> ranked
            }
        } else {
            listOf(info.apkUrl)
        }

        var lastErr: Exception? = null
        for (currentUrl in candidates) {
            try {
                if (outFile.exists()) outFile.delete()
                val request = Request.Builder().url(currentUrl).header("User-Agent", "LunaTV").build()
                downloadClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) throw ApiException("下载失败 (${resp.code})", resp.code)
                    val body = resp.body ?: throw ApiException("下载失败：空响应")
                    val total = body.contentLength()
                    body.byteStream().use { input ->
                        outFile.outputStream().use { output ->
                            val buf = ByteArray(8 * 1024)
                            var downloaded = 0L
                            var read = input.read(buf)
                            while (read != -1) {
                                output.write(buf, 0, read)
                                downloaded += read
                                onProgress(if (total > 0) downloaded.toFloat() / total else -1f)
                                read = input.read(buf)
                            }
                        }
                    }
                }
                if (outFile.exists() && outFile.length() > 1024 * 1024) {
                    return outFile
                }
            } catch (e: Exception) {
                lastErr = e
                Log.w(TAG, "通过 CDN $currentUrl 下载失败，尝试下一个候选源: ${e.message}")
            }
        }

        outFile.delete()
        throw ApiException("下载更新包失败：${lastErr?.message ?: "所有下载节点均超时"}")
    }
}
