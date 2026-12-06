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
        val info = UpdateLogic.buildUpdateInfo(release, current, abis, isHisense, isCar) ?: return null
        val acceleratedUrl = buildGithubAssetUrl(info.apkUrl)
        return info.copy(apkUrl = acceleratedUrl)
    }

    private fun fetchLatestRelease(isCar: Boolean): GithubRelease {
        val mode = AppDataService.getGithubDataSourceSync()
        if (mode.isCdnMode) {
            fetchFromCdnMirrors(isCar, mode)?.let { return it }
            fetchFromGithubApi()?.let { return it }
        } else {
            fetchFromGithubApi()?.let { return it }
            fetchFromCdnMirrors(isCar, mode)?.let { return it }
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

    private fun fetchFromCdnMirrors(
        isCar: Boolean,
        mode: AppDataService.GithubDataSource
    ): GithubRelease? {
        val rankedPubspec = rankUrlsByPing(CDN_PUBSPEC_MIRRORS)
        val preferredPubspec = mode.cdnPrefix?.let {
            "${it}https://raw.githubusercontent.com/1736608552/223344/main/pubspec.yaml"
        }
        val pubspecCandidates = if (preferredPubspec != null) {
            listOf(preferredPubspec) + rankedPubspec.filter { it != preferredPubspec }
        } else {
            rankedPubspec
        }

        // 优先通过 pubspec.yaml 读取真实最新版本号（每次发版必更新）
        var latestVersion = ""
        for (cdnUrl in pubspecCandidates) {
            try {
                val req = Request.Builder().url(cdnUrl).header("User-Agent", "LunaTV").build()
                MediaHttp.httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string() ?: ""
                        if (body.contains("version:")) {
                            for (line in body.lines()) {
                                val trimmed = line.trim()
                                if (trimmed.startsWith("version:")) {
                                    val rawVer = trimmed.substringAfter("version:").trim()
                                    val ver = rawVer.substringBefore("+").trim().removePrefix("v").removePrefix("V")
                                    if (ver.isNotEmpty()) {
                                        latestVersion = ver
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
                if (latestVersion.isNotEmpty()) break
            } catch (_: Exception) {}
        }

        val rankedChangelogs = rankUrlsByPing(CDN_CHANGELOG_MIRRORS)
        if (latestVersion.isNotEmpty()) {
            val latestTag = "v$latestVersion"
            var notes = ""
            for (cdnUrl in rankedChangelogs) {
                try {
                    val req = Request.Builder().url(cdnUrl).header("User-Agent", "LunaTV").build()
                    MediaHttp.httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body?.string() ?: ""
                            if (body.startsWith("{")) {
                                val map = org.json.JSONObject(body)
                                notes = map.optString(latestTag, "").ifEmpty {
                                    map.optString(latestVersion, "")
                                }
                            }
                        }
                    }
                    if (notes.isNotEmpty()) break
                } catch (_: Exception) {}
            }
            return buildSimulatedRelease(
                latestTag = latestTag,
                bodyText = notes.ifEmpty { "发现全新版本 $latestTag 发布！" },
                isCar = isCar
            )
        }

        // 兜底：若 pubspec.yaml 全部不可达，回退到 changelogs.json
        for (cdnUrl in rankedChangelogs) {
            try {
                val req = Request.Builder().url(cdnUrl).header("User-Agent", "LunaTV").build()
                MediaHttp.httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string() ?: ""
                        if (body.startsWith("{")) {
                            val map = org.json.JSONObject(body)
                            val keys = map.keys()
                            if (keys.hasNext()) {
                                val latestTag = keys.next()
                                val bodyText = map.optString(latestTag, "全新版本 $latestTag 发布！")
                                return buildSimulatedRelease(latestTag, bodyText, isCar)
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        return null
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
