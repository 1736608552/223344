// SPDX-License-Identifier: GPL-3.0-only
package org.moontechlab.selenetv.proxy

import android.net.Uri
import android.util.Log
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.regex.Matcher
import java.util.regex.Pattern
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 咕噜咕噜 (GuluGuluTV) 同款流媒体极速本地环回加速代理 (集成中插随机广告无缝智能切除引擎)
 * 
 * 核心特性：
 * 1. 腾讯/咕噜咕噜同款极速多路 TCP 并发预抓取：后台并发预拉取后续 3~4 个切片入纯内存 LRU 切片池，把宽带拉满，彻底消灭转圈；
 * 2. 咕噜咕噜同款中插随机广告无缝智能切除：基于断点区间时间测谎与广告特征指纹，在内存中精准剪除中插广告，正片无缝贴合；
 * 3. 完美支持 Master Playlist 多级变体清晰度自动识别与递归代理；
 * 4. 完美兼容 AES-128 解密 (#EXT-X-KEY) 与 fMP4 (#EXT-X-MAP) 绝对路径解析；
 * 5. 内置 Fail-Safe 302 自动容灾降级：若本地代理拉取超时，秒级 302 重定向至源站，永不黑屏；
 * 6. 纯内存环形切片池 (LRU Cache)，绝不写电视慢速 eMMC 闪存；
 * 7. 全局忽略不规范 SSL 证书与防盗链 Origin Referer 自动伪装，通行全网主流影视采集源。
 */
object FastStreamProxy {
    private const val TAG = "FastStreamProxy"
    const val PROXY_PORT = 28258

    private val URI_PATTERN = Pattern.compile("URI=\"([^\"]+)\"")
    private val mPlaylistSegments = ConcurrentHashMap<String, List<String>>()

    private const val DEFAULT_CACHE_BYTES = 32 * 1024 * 1024      // 标准包（v7 / arm64 通用）：32MB
    private const val CONSTRAINED_CACHE_BYTES = 8 * 1024 * 1024   // 海信包：8MB

    /**
     * 纯内存环形切片池。
     *
     * 32MB 是通用机型的甜点区（预取 3~4 片 + 回退复用）。
     * 海信/VIDAA 这类堆上限低、LMK 激进的机型，还要同时容纳 libmpv + libav*(约 21MB)
     * 与 ExoPlayer 的堆内外缓冲，常驻 32MB 会把 OOM 概率抬高 —— 表现是 LMK 直接杀进程，
     * 用户看到「播着播着闪退」且没有 FATAL。
     *
     * ★ v2.9.13: 档位只由渠道包决定（[org.moontechlab.selenetv.BuildConfig.SMALL_CACHE_POOL]），
     *   **不再**按运行时设备特征判断 —— 否则某台 32 位机器命中 isConstrainedMemoryDevice，
     *   就会把所有 armv7a 用户的缓存一起砍到 8MB，影响普通机型的回看/重试命中率。
     *   标准包 32MB，海信包 8MB。
     */
    @Volatile private var mCachePool = SegmentCachePool(DEFAULT_CACHE_BYTES)

    /** 单片入池上限：海信包 6MB，标准包 12MB（1080p 的 10s 切片通常 1~3MB）。 */
    @Volatile private var mMaxSegmentBytes = 12 * 1024 * 1024

    /**
     * ★ v2.9.13 预取前视片数跟随池档位。
     *
     * 预取与播放器共用同一个切片池，而池是 LRU：海信包池 8MB、单片上限 6MB，
     * 若仍按 6 片预取（1080p 每片 1.5~3MB，合计 9~18MB），预取会把播放器"下一片"
     * 顶出去 —— 于是播放器请求又变成 miss，再走源站拉一遍。净效果不是更快，
     * 而是同一片被下两次：浪费流量、抬高源站限速概率，池子却一直是满的。
     * 所以海信包只预取 2 片（约 3~6MB，正好装满），起播首片也只预取 1 片；
     * 标准包池 32MB，维持 4+6。
     */
    @Volatile private var mPreloadAhead = 6
    @Volatile private var mPreloadFirst = 4

    // 咕噜咕噜四大黑科技：6 路多并发 TCP 爆破线程池
    private val mPreloadExecutor: ExecutorService = Executors.newFixedThreadPool(6) { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "FastStreamProxy-Preload").apply { isDaemon = true }
    }

    // v2.9.0 P0: 播放请求与预取必须分池。
    //   原实现两者共用一个 6 线程池：accept 后 handleClient 占 1 个，每次
    //   triggerPreload(…, 6) 再占 6 个 —— 预取一满，播放器自己的分片请求
    //   就在队列里等它的预取完成。表现是「起播几秒很顺，然后周期性卡一下」。
    //   现在客户端请求走独立 8 线程池，预取池维持 6，互不饿死。
    private val mClientExecutor: ExecutorService = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "FastStreamProxy-Client").apply { isDaemon = true }
    }

    // 解密自咕噜咕噜官方核心库的白名单 UA 伪装库（华为、夸克、小米主流安卓内核，突破采集站 QoS 恶意限速）
    private val WHITELIST_USER_AGENTS = arrayOf(
        "Mozilla/5.0 (Linux; Android 14; 22081212C Build/UP1A.231005.007); AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.260 Mobile Safari/537.36 Quark/7.4.3.700",
        "Mozilla/5.0 (Linux; Android 12; JY-960 Build/SP1.210811.001) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/88.0.4324.93 HuaweiBrowser/12.0.1.302 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 13; 23049RAD8C Build/TKQ1.221114.001) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.6099.230 Mobile Safari/537.36",
        "Mozilla/5.0 (Linux; Android 12; HarmonyOS; NOH-AN00) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/99.0.4844.88 Mobile Safari/537.36"
    )
    private val mUaRandom = SecureRandom()

    private fun getRandomWhitelistUa(): String {
        return WHITELIST_USER_AGENTS[mUaRandom.nextInt(WHITELIST_USER_AGENTS.size)]
    }

    private var mServerSocket: ServerSocket? = null
    @Volatile
    private var mIsRunning = false

    init {
        // 全局忽略不规范的 SSL 证书，解决安卓电视因根证书过期导致的播放失败
        try {
            val trustAllCerts = arrayOf<TrustManager>(object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                override fun checkClientTrusted(certs: Array<X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(certs: Array<X509Certificate>?, authType: String?) {}
            })
            val sc = SSLContext.getInstance("TLS")
            sc.init(null, trustAllCerts, SecureRandom())
            HttpsURLConnection.setDefaultSSLSocketFactory(sc.socketFactory)
            HttpsURLConnection.setDefaultHostnameVerifier { _, _ -> true }
        } catch (_: Throwable) {}

        System.setProperty("http.keepAlive", "true")
        System.setProperty("http.maxConnections", "16")
    }

    @Synchronized
    fun start(context: android.content.Context? = null) {
        // 切片池档位由「渠道包」决定，不再按运行时设备特征判断：
        //   标准包（standard，含 armv7a / arm64 普通电视、盒子）→ 32MB 池 / 12MB 单片 / 预取 4+6
        //   海信包（hisense，applicationId 带 .hisense）      → 8MB 池 / 6MB 单片 / 预取 1+2
        // 这样低内存策略只作用于这条特殊渠道，不会因为某台 32 位机器命中
        // isConstrainedMemoryDevice 就把所有 v7 用户的缓存一起砍掉。
        // （v2.9.19 停编 lite 渠道，v2.9.20 起连资产名一并删除，
        //   所以线上只存在标准包与海信包两种池参数。）
        //
        // 日志里打 packageName 而不是固定的 "hisense"/"standard"：一旦将来再出现
        // 第三个收紧档渠道，按布尔值写死渠道名会把两个包打成一模一样的日志，
        // 现场排查时会误判成装错包。包名是唯一不会说谎的判据。
        if (context != null) {
            val constrained = org.moontechlab.selenetv.BuildConfig.SMALL_CACHE_POOL
            val target = if (constrained) CONSTRAINED_CACHE_BYTES else DEFAULT_CACHE_BYTES
            if (mCachePool.maxBytes != target) {
                mCachePool = SegmentCachePool(target)
            }
            mMaxSegmentBytes = if (constrained) 6 * 1024 * 1024 else 12 * 1024 * 1024
            // 池变小后预取必须同步收窄，否则预取自己把池刷穿（详见字段注释）
            mPreloadAhead = if (constrained) 2 else 6
            mPreloadFirst = if (constrained) 1 else 4
            Log.i(
                TAG,
                "cache pool=${target / 1048576}MB, maxSegment=${mMaxSegmentBytes / 1048576}MB, " +
                    "preload=${mPreloadFirst}+${mPreloadAhead}, " +
                    "pkg=${context.packageName}, " +
                    "abi=${android.os.Build.SUPPORTED_ABIS.joinToString(",")}"
            )
        }
        if (mIsRunning) return
        mIsRunning = true
        Thread({
            try {
                mServerSocket = ServerSocket(PROXY_PORT, 64, InetAddress.getByName("127.0.0.1"))
                Log.i(TAG, "FastStreamProxy server started on 127.0.0.1:$PROXY_PORT")
                while (mIsRunning && mServerSocket?.isClosed == false) {
                    val client = mServerSocket?.accept() ?: break
                    client.tcpNoDelay = true
                    // v2.9.0 P0: 播放请求走独立池，不跟预取抢线程
                    mClientExecutor.execute { handleClient(client) }
                }
            } catch (e: Throwable) {
                if (mIsRunning) {
                    Log.w(TAG, "FastStreamProxy listener stopped: ${e.message}")
                }
            }
        }, "FastStreamProxy-Listener").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun stop() {
        mIsRunning = false
        try {
            mServerSocket?.close()
        } catch (_: Throwable) {}
        mServerSocket = null
        mCachePool.clear()
        mPlaylistSegments.clear()
    }

    fun getProxyUrl(rawUrl: String?): String {
        if (rawUrl.isNullOrEmpty()) return rawUrl.orEmpty()
        if (rawUrl.startsWith("http://127.0.0.1:$PROXY_PORT")) return rawUrl

        // 仅对 http/https 的流媒体自动启用极速环回代理
        if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
            val lower = rawUrl.lowercase()
            if (lower.contains(".m3u8") || lower.contains("/hls/") || lower.contains("live=1")) {
                return try {
                    start() // 确保服务在活跃状态
                    "http://127.0.0.1:$PROXY_PORT/playlist.m3u8?url=" + URLEncoder.encode(rawUrl, "UTF-8")
                } catch (_: Throwable) {
                    rawUrl
                }
            }
        }
        return rawUrl
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { s ->
                val isStream = s.getInputStream()
                val osStream = s.getOutputStream()
                val reader = BufferedReader(InputStreamReader(isStream, StandardCharsets.UTF_8))
                val line = reader.readLine() ?: return
                if (!line.startsWith("GET ")) return

                val parts = line.split(" ")
                if (parts.size < 2) return
                val path = parts[1]
                val uri = Uri.parse("http://127.0.0.1:$PROXY_PORT$path")

                when {
                    path.startsWith("/playlist.m3u8") -> handleM3u8Request(uri, osStream)
                    path.startsWith("/segment") -> handleSegmentRequest(uri, osStream)
                    else -> osStream.write("HTTP/1.1 404 Not Found\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                }
            }
        } catch (_: Throwable) {}
    }

    private fun handleM3u8Request(uri: Uri, os: OutputStream) {
        val targetUrlRaw = uri.getQueryParameter("url") ?: return
        var targetUrl = targetUrlRaw
        try {
            targetUrl = URLDecoder.decode(targetUrl, "UTF-8")
            var m3u8Bytes = fetchBytes(targetUrl, 5000)
            if (m3u8Bytes == null || m3u8Bytes.isEmpty()) {
                sendRedirect(os, targetUrl)
                return
            }

            // v2.9.0: 短剧 / 红果 / 番茄 / 带签名参数的源直接 302 交还播放器。
            //   红果走字节自家 CDN（实测 2-8 MB/s），单连接就能跑 4K，
            //   多连接叠加没有增量；单集 60-120 秒、4-8 片，用户常看 30 秒就
            //   滑走，预取 6 片里一半注定被丢弃。而 x-expires / x-signature
            //   这类签名一旦被改写或补 header 就可能 403。
            //   判定口径与手机端 shortform_policy.dart 完全一致。
            if (ShortFormPolicy.judge(targetUrl).direct) {
                Log.i(TAG, "短剧豁免，直连源站: ${targetUrl.take(90)}")
                sendRedirect(os, targetUrl)
                return
            }

            var body = String(m3u8Bytes, StandardCharsets.UTF_8)

            // v2.7.83: 「所有源默认最高分辨率播放」
            //   master playlist 多档时，原来是把所有 variant 都代理回去、交给
            //   ExoPlayer 自己 ABR 选档 —— 起播必先选低码率、弱网继续降档，
            //   用户看到的就是「有 1080P 却一直很糊」。
            //   改成直接跟随最高档 variant，只把那一档的 media playlist 返回给
            //   播放器：低档选项根本不存在，无从降档。最多跟两层，任何一步失败
            //   都退回旧行为（多档全代理），不会更差。
            var hops = 0
            while (HlsBestVariant.isMaster(body) && hops < 2) {
                val best = HlsBestVariant.best(body, targetUrl) ?: break
                if (best == targetUrl) break
                val variantBytes = fetchBytes(best, 5000)
                if (variantBytes == null || variantBytes.isEmpty()) {
                    Log.w(TAG, "最高档变体拉取失败，回落多档代理: ${best.take(90)}")
                    break
                }
                targetUrl = best
                body = String(variantBytes, StandardCharsets.UTF_8)
                hops++
                Log.i(TAG, "master→最高档变体[$hops]: ${best.take(110)}")
            }

            val rawLines = body.split("\n")
            val isMasterPlaylist = HlsBestVariant.isMaster(body)

            // 执行智能去广告清洗
            val cleanedLines = if (!isMasterPlaylist) {
                removeRandomAdSegments(rawLines)
            } else {
                rawLines.map { it.trim() }.filter { it.isNotEmpty() }
            }

            val rewritten = StringBuilder()
            val segmentUrls = mutableListOf<String>()

            for (rawLine in cleanedLines) {
                var l = rawLine
                if (l.startsWith("#")) {
                    // 处理 #EXT-X-KEY 与 #EXT-X-MAP 绝对路径转换
                    if (l.contains("URI=\"")) {
                        try {
                            val matcher = URI_PATTERN.matcher(l)
                            val sb = StringBuffer()
                            while (matcher.find()) {
                                val relUri = matcher.group(1)
                                if (relUri != null) {
                                    val absUri = resolveUrl(targetUrl, relUri)
                                    matcher.appendReplacement(sb, Matcher.quoteReplacement("URI=\"$absUri\""))
                                }
                            }
                            matcher.appendTail(sb)
                            l = sb.toString()
                        } catch (_: Throwable) {}
                    }
                    rewritten.append(l).append("\n")
                } else {
                    val absUrl = resolveUrl(targetUrl, l)
                    if (isMasterPlaylist || absUrl.lowercase().contains(".m3u8")) {
                        // 子清晰度 M3U8，继续代理为 playlist.m3u8
                        val proxySubUrl = "http://127.0.0.1:$PROXY_PORT/playlist.m3u8?url=" +
                                URLEncoder.encode(absUrl, "UTF-8")
                        rewritten.append(proxySubUrl).append("\n")
                    } else {
                        // 普通正片分片：重写为本地 /segment，开启多路 TCP 并发预抓取与内存缓冲加速
                        val segIdx = segmentUrls.size
                        segmentUrls.add(absUrl)
                        val proxySegUrl = "http://127.0.0.1:$PROXY_PORT/segment?url=" +
                                URLEncoder.encode(absUrl, "UTF-8") +
                                "&idx=" + segIdx +
                                "&group=" + URLEncoder.encode(targetUrl, "UTF-8")
                        rewritten.append(proxySegUrl).append("\n")
                    }
                }
            }

            if (segmentUrls.isNotEmpty()) {
                mPlaylistSegments[targetUrl] = segmentUrls
                // 收到 m3u8 后立即启动首片主动预拉取，实现秒开起播（受限机型只拉 1 片）
                triggerPreload(targetUrl, 0, mPreloadFirst)
            }

            val outBytes = rewritten.toString().toByteArray(StandardCharsets.UTF_8)
            val header = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/vnd.apple.mpegurl\r\n" +
                    "Content-Length: " + outBytes.size + "\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: close\r\n\r\n"
            os.write(header.toByteArray(StandardCharsets.UTF_8))
            os.write(outBytes)
            os.flush()
        } catch (_: Throwable) {
            try {
                sendRedirect(os, targetUrl)
            } catch (_: Throwable) {}
        }
    }

    /**
     * 咕噜咕噜同款中插随机广告无缝剔除算法核心
     */
    private fun removeRandomAdSegments(lines: List<String>): List<String> {
        val blocks = mutableListOf<MutableList<String>>()
        var currentBlock = mutableListOf<String>()

        for (line in lines) {
            val l = line.trim()
            if (l.isEmpty()) continue
            if (l == "#EXT-X-DISCONTINUITY") {
                if (currentBlock.isNotEmpty()) {
                    blocks.add(currentBlock)
                    currentBlock = mutableListOf()
                }
                blocks.add(mutableListOf("#EXT-X-DISCONTINUITY"))
            } else {
                currentBlock.add(l)
            }
        }
        if (currentBlock.isNotEmpty()) {
            blocks.add(currentBlock)
        }

        var totalSegments = 0
        for (b in blocks) {
            for (l in b) {
                if (!l.startsWith("#")) totalSegments++
            }
        }
        if (totalSegments < 15) {
            return blocks.flatten()
        }

        val cleanedLines = mutableListOf<String>()
        var i = 0
        while (i < blocks.size) {
            val b = blocks[i]
            if (b.size == 1 && b[0] == "#EXT-X-DISCONTINUITY") {
                if (i + 2 < blocks.size && blocks[i + 2].size == 1 && blocks[i + 2][0] == "#EXT-X-DISCONTINUITY") {
                    val midBlock = blocks[i + 1]
                    var duration = 0.0f
                    var segCount = 0
                    var hasAdKeyword = false

                    for (ml in midBlock) {
                        if (ml.startsWith("#EXTINF:")) {
                            try {
                                val dStr = ml.substring(8).split(",")[0].trim()
                                duration += dStr.toFloat()
                                segCount++
                            } catch (_: Throwable) {}
                        } else if (!ml.startsWith("#")) {
                            val lowerUrl = ml.lowercase()
                            if (lowerUrl.contains("/ad/") || lowerUrl.contains("/adv/") || lowerUrl.contains("ad_") ||
                                lowerUrl.contains("guanggao") || lowerUrl.contains("casino") || lowerUrl.contains("bet")) {
                                hasAdKeyword = true
                            }
                        }
                    }

                    if ((duration in 1.0f..28.0f && segCount <= 6) || (hasAdKeyword && duration <= 35.0f)) {
                        Log.i(TAG, "已成功识别并无缝切除中插广告！广告时长: ${duration}s, 切片数: $segCount")
                        i += 3
                        continue
                    }
                }
                cleanedLines.addAll(b)
                i++
            } else {
                cleanedLines.addAll(b)
                i++
            }
        }
        return cleanedLines
    }

    private fun handleSegmentRequest(uri: Uri, os: OutputStream) {
        val segmentUrlRaw = uri.getQueryParameter("url") ?: return
        val idxStr = uri.getQueryParameter("idx")
        val group = uri.getQueryParameter("group")
        var segmentUrl = segmentUrlRaw

        try {
            segmentUrl = URLDecoder.decode(segmentUrl, "UTF-8")
            val cachedData = mCachePool.get(segmentUrl)

            if (cachedData != null) {
                // 内存命中：0ms 极速输出！
                sendSegmentResponse(os, cachedData, segmentUrl)
            } else {
                // 咕噜咕噜管道穿透黑科技：流式边下边推直通 (Streaming Pipe)
                // 首 32KB/64KB 数据到达即刻推入播放器硬件解码器，消灭整片死等等待；同时收集入 32MB 内存池
                val streamedOk = streamAndCacheSegment(os, segmentUrl)
                if (!streamedOk) {
                    // 容灾机制：若本地流式拉取异常或超时，秒级 302 重定向至源站真实 CDN，永不黑屏！
                    sendRedirect(os, segmentUrl)
                    return
                }
            }

            // 咕噜咕噜黑科技：触发后续切片并发预拉取（受限机型只前视 2 片）
            if (idxStr != null && group != null) {
                val currentIdx = idxStr.toIntOrNull() ?: 0
                val groupUrl = URLDecoder.decode(group, "UTF-8")
                triggerPreload(groupUrl, currentIdx + 1, mPreloadAhead)
            }
        } catch (_: Throwable) {
            try {
                sendRedirect(os, segmentUrl)
            } catch (_: Throwable) {}
        }
    }

    /**
     * 咕噜咕噜管道穿透黑科技：边下边推直通 (Streaming Pipe)
     * 首 32KB/64KB 数据到达即刻推入 ExoPlayer 硬件解码器，彻底消灭首片等待时延；
     * 同时流式写入内存环形池 (mCachePool)，供后续回退/复用 0ms 秒开。
     */
    private fun streamAndCacheSegment(os: OutputStream, segmentUrl: String): Boolean {
        var redirects = 0
        var curUrl = segmentUrl

        while (redirects < 5) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL(curUrl)
                conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = 3500
                conn.readTimeout = 8000
                conn.instanceFollowRedirects = false

                // 注入解密自咕噜咕噜官方库的白名单 UA 伪装，突破防盗链与 QoS 恶意限速
                conn.setRequestProperty("User-Agent", getRandomWhitelistUa())
                conn.setRequestProperty("Referer", "${url.protocol}://${url.host}/")
                conn.setRequestProperty("Accept", "*/*")
                conn.setRequestProperty("Connection", "keep-alive")

                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == 307 || code == 308) {
                    val loc = conn.getHeaderField("Location")
                    if (!loc.isNullOrEmpty()) {
                        curUrl = resolveUrl(curUrl, loc)
                        redirects++
                        conn.disconnect()
                        continue
                    }
                }

                if (code in 200..399) {
                    // ★ v2.9.22 闪退根因修复：URLConnection#getContentLengthLong() 是 API 24 才加入的方法。
                    //   本包 minSdk=23，小米电视 4（MiTV4-ANSM0 / xmen，32 位 / SDK 23）、海信 VIDAA 老机型
                    //   都落在 23 上。ART 解析 `invokevirtual java/net/URLConnection.getContentLengthLong()J`
                    //   时解析类里查不到该方法，直接抛 NoSuchMethodError。
                    //   NoSuchMethodError 的继承链是 LinkageError -> Error，不是 Exception，
                    //   本文件里十几处 catch(Exception) 全部抓不住，异常会一路冒到线程顶层，
                    //   CrashRecorder 记一笔后进程被打死 —— 表现就是「播三方源、代理刚开始拉切片时闪退」。
                    //   v2.8.26 引入，v2.8.26 ~ v2.9.21 的 TV 包在 API 23 设备上都会中。
                    //   改用 API 1 的 getHeaderField 手工解析，与 getContentLengthLong 语义一致（未知返回 -1）。
                    val contentLength = conn.getHeaderField("Content-Length")
                        ?.trim()?.toLongOrNull() ?: -1L
                    val remoteContentType = conn.contentType
                    val contentType = if (!remoteContentType.isNullOrEmpty() && !remoteContentType.contains("text/html")) {
                        remoteContentType
                    } else if (curUrl.lowercase().contains(".mp4") || curUrl.lowercase().contains(".m4s")) {
                        "video/mp4"
                    } else {
                        "video/MP2T"
                    }

                    // 1. 立即向客户端写入 HTTP 200 响应头并 flush，ExoPlayer 管道立即激活！
                    val headerBuilder = StringBuilder()
                    headerBuilder.append("HTTP/1.1 200 OK\r\n")
                    headerBuilder.append("Content-Type: ").append(contentType).append("\r\n")
                    if (contentLength > 0) {
                        headerBuilder.append("Content-Length: ").append(contentLength).append("\r\n")
                    }
                    headerBuilder.append("Access-Control-Allow-Origin: *\r\n")
                    headerBuilder.append("Connection: close\r\n\r\n")

                    os.write(headerBuilder.toString().toByteArray(StandardCharsets.UTF_8))
                    os.flush()

                    // 2. 边下边推：32KB 管道缓冲区，首包到达即出画面，同时收集进缓存池
                    val inStream = conn.inputStream
                    val bos = ByteArrayOutputStream(if (contentLength in 1..8_000_000) contentLength.toInt() else 65536)
                    val buffer = ByteArray(32768) // 32KB 极速吞吐缓冲区
                    var bytesRead: Int
                    var totalRead = 0L
                    // ★ v2.9.13: 超过单片入池上限时 bos 里只剩前半段 —— 绝不能入池。
                    //   原来只判断「下载是否完成」(totalRead >= contentLength)，于是一个
                    //   7MB 的切片会以 6MB 的截断体进池（受限机型），之后任何一次命中
                    //   （回拖重看 / 播放器重试 / 预取去重）都会拿到短一截的片段，
                    //   且 Content-Length 跟着变小，demuxer 在半帧处 EOF → 解码错误 →
                    //   重试 → 又命中同一份截断数据 → 永久卡在这一片，只能杀进程重来。
                    var cacheTruncated = false

                    inStream.use { input ->
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            os.write(buffer, 0, bytesRead)
                            os.flush() // 立即推送给播放器内核
                            if (totalRead + bytesRead <= mMaxSegmentBytes) { // 单片入池上限（受限机型 6MB）
                                bos.write(buffer, 0, bytesRead)
                            } else {
                                cacheTruncated = true
                                // 已经超限，攒着的这 6MB 也不会入池，尽早还给 GC
                                if (bos.size() > 0) bos.reset()
                            }
                            totalRead += bytesRead
                        }
                    }

                    // 3. 完整下载后推入内存切片池（截断的一律不入池，宁可走源站）
                    val fullBytes = if (cacheTruncated) null else bos.toByteArray()
                    if (fullBytes != null && fullBytes.isNotEmpty() &&
                        (contentLength <= 0 || totalRead >= contentLength)
                    ) {
                        mCachePool.put(segmentUrl, fullBytes)
                    }
                    return true
                }
                return false
            } catch (t: Throwable) {
                // ★ v2.9.22: 这里必须抓 Throwable。代理是「永不黑屏」的兜底层，
                //   任何 LinkageError（NoSuchMethodError / NoClassDefFoundError）、
                //   OOM 都不该把播放进程带走 —— 抓不住就 return false，由上层降级 302 直连。
                if (t !is Exception) {
                    Log.w(TAG, "segment 非异常级错误，降级 302 直连: ${t.javaClass.simpleName} ${t.message}")
                }
                return false
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {}
            }
        }
        return false
    }

    private fun sendSegmentResponse(os: OutputStream, data: ByteArray, url: String) {
        val contentType = if (url.lowercase().contains(".mp4") || url.lowercase().contains(".m4s")) {
            "video/mp4"
        } else {
            "video/MP2T"
        }
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${data.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
        os.write(header.toByteArray(StandardCharsets.UTF_8))
        os.write(data)
        os.flush()
    }

    private fun sendRedirect(os: OutputStream, targetUrl: String) {
        val header = "HTTP/1.1 302 Found\r\n" +
                "Location: $targetUrl\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
        os.write(header.toByteArray(StandardCharsets.UTF_8))
        os.flush()
    }

    private fun triggerPreload(playlistUrl: String, startIdx: Int, count: Int) {
        val list = mPlaylistSegments[playlistUrl] ?: return
        if (list.isEmpty()) return

        val end = minOf(startIdx + count, list.size)
        for (i in startIdx until end) {
            val segUrl = list[i]
            if (mCachePool.contains(segUrl)) continue

            mPreloadExecutor.execute {
                if (mCachePool.contains(segUrl)) return@execute
                try {
                    val data = fetchBytes(segUrl, 5000)
                    if (data != null && data.isNotEmpty()) {
                        mCachePool.put(segUrl, data)
                    }
                } catch (_: Throwable) {}
            }
        }
    }

    private fun resolveUrl(baseUrl: String, relativeUrl: String): String {
        return try {
            URL(URL(baseUrl), relativeUrl).toString()
        } catch (_: Throwable) {
            if (relativeUrl.startsWith("http://") || relativeUrl.startsWith("https://")) {
                relativeUrl
            } else if (relativeUrl.startsWith("/")) {
                val u = Uri.parse(baseUrl)
                u.scheme + "://" + u.authority + relativeUrl
            } else {
                val lastSlash = baseUrl.lastIndexOf('/')
                if (lastSlash != -1) {
                    baseUrl.substring(0, lastSlash + 1) + relativeUrl
                } else {
                    "$baseUrl/$relativeUrl"
                }
            }
        }
    }

    private fun fetchBytes(urlString: String, timeout: Int): ByteArray? {
        var redirects = 0
        var curUrl = urlString

        while (redirects < 5) {
            try {
                val url = URL(curUrl)
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = timeout
                conn.readTimeout = timeout * 2
                conn.instanceFollowRedirects = false

                // 统一注入白名单 UA 伪装库
                conn.setRequestProperty("User-Agent", getRandomWhitelistUa())
                conn.setRequestProperty("Referer", "${url.protocol}://${url.host}/")
                conn.setRequestProperty("Connection", "keep-alive")

                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_MOVED_PERM || code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == 307 || code == 308) {
                    val loc = conn.getHeaderField("Location")
                    if (!loc.isNullOrEmpty()) {
                        curUrl = resolveUrl(curUrl, loc)
                        redirects++
                        conn.disconnect()
                        continue
                    }
                }

                if (code in 200..399) {
                    conn.inputStream.use { inStream ->
                        ByteArrayOutputStream().use { bos ->
                            val buf = ByteArray(16384)
                            var r: Int
                            while (inStream.read(buf).also { r = it } != -1) {
                                bos.write(buf, 0, r)
                            }
                            return bos.toByteArray()
                        }
                    }
                }
                return null
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    private class SegmentCachePool(private val mMaxSizeBytes: Int) {
        /** 当前池容量（字节），供 start() 判断是否需要按设备档位重建。 */
        val maxBytes: Int get() = mMaxSizeBytes

        private var mCurrentSizeBytes = 0
        private val mMap = LinkedHashMap<String, ByteArray>(32, 0.75f, true)

        @Synchronized
        fun contains(key: String): Boolean = mMap.containsKey(key)

        @Synchronized
        fun get(key: String): ByteArray? = mMap[key]

        @Synchronized
        fun put(key: String, data: ByteArray?) {
            if (data == null || data.size > mMaxSizeBytes) return
            if (mMap.containsKey(key)) {
                val old = mMap.remove(key)
                if (old != null) mCurrentSizeBytes -= old.size
            }
            while (mCurrentSizeBytes + data.size > mMaxSizeBytes && mMap.isNotEmpty()) {
                val oldest = mMap.entries.iterator().next()
                mCurrentSizeBytes -= oldest.value.size
                mMap.remove(oldest.key)
            }
            mMap[key] = data
            mCurrentSizeBytes += data.size
        }

        @Synchronized
        fun clear() {
            mMap.clear()
            mCurrentSizeBytes = 0
        }
    }
}
