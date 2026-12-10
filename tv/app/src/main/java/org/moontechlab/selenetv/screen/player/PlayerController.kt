package org.moontechlab.selenetv.screen.player

import android.content.Context
import android.net.Uri
import androidx.annotation.MainThread
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.moontechlab.selenetv.hongguo.HongguoDiagnostic
import org.moontechlab.selenetv.hongguo.HongguoRemoteVideo
import org.moontechlab.selenetv.hongguo.HongguoVideoDataSource
import org.moontechlab.selenetv.hongguo.MediaCrypto
import org.moontechlab.selenetv.hongguo.RemoteVideo
import org.moontechlab.selenetv.hongguo.VideoDataSource
import org.moontechlab.selenetv.service.AppDataService
import org.moontechlab.selenetv.service.MediaHttp
import java.util.concurrent.Executors

/**
 * 封装 ExoPlayer，实现 VideoPlayer。位置/时长用毫秒。位置由调用方周期 [syncProgress] 拉取。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerController(
    private val context: Context,
    dataSourceFactory: androidx.media3.datasource.DataSource.Factory = MediaHttp.dataSourceFactory,
    decodeMode: AppDataService.DecodeMode = AppDataService.DecodeMode.HARDWARE,
) : VideoPlayer {

    private val forceSoftwareDecode = java.util.concurrent.atomic.AtomicBoolean(decodeMode == AppDataService.DecodeMode.SOFTWARE)

    /**
     * v2.9.26：强制视频输出为「有限量化范围」（16–235）。
     *
     * 现象：系统菜单 / 设置页 / 封面图全部正常，**只有播放画面整体偏黑**，换片换盒子都一样。
     * 原因：三方源普遍不写 colr box / VIDEO-RANGE，解码器 configure 时拿不到 KEY_COLOR_RANGE，
     *   按晶晨平台默认的「全范围 0–255」输出；电视 VPP 却按「有限范围 16–235」解读，
     *   0–16 的暗部被当越界值裁掉 → 黑位丢失、暗部糊死。
     * 修法：RangeForcedVideoRenderer 在 getMediaFormat 里显式写死 LIMITED。
     * HDR 片源不受影响（见渲染器内 isHdr 判断）。
     */
    private val forceLimitedRange = java.util.concurrent.atomic.AtomicBoolean(true)

    /**
     * v2.9.27：32 位进程改用 TextureView 合成图层（64 位仍走 SurfaceView 硬件直通）。
     *
     * 现场事实：同一个包、同一部片、同一台电视 —— **32 位进程画面黑，64 位进程正常**。
     * 这条对比把范围一下子锁死了：
     *   - 与片源无关（同一部片）
     *   - 与电视的 HDMI / 图像模式无关（同一台电视、同一个接口）
     *   - 与色彩标记是否写进 MediaFormat 无关（v2.9.26 两条路都写了 KEY_COLOR_RANGE=LIMITED）
     * 只剩一个变量：**视频帧进显示控制器的通道**。
     *
     * 两条通道的差别：
     *   SurfaceView（硬件直通）→ 解码器输出的 YUV 帧经 gralloc 直接进晶晨 VPP，
     *     范围由 VPP 按自己的口径解读。32 位固件（Android 6/7，T962/S905）的 VPP 对
     *     「未标注 / 标注不认」的 buffer 一律按全范围 0-255 送出去 → 16 以下黑位被砍 → 画面发黑。
     *   TextureView（GPU 合成）→ 同一帧由 Mali 走 YUV→RGB 采样，产出的 RGBA 层进入
     *     SurfaceFlinger 的普通合成队列，与系统 UI 完全同一条链路。
     *
     * 判据就是用户给的那句话：**UI 正常、只有视频黑** → 把视频也搬到 UI 那条链路上。
     * 64 位进程走 SurfaceView 本来就正常（64 位固件的 VPP 认 range 标注），不动它，
     * 避免平白丢掉零拷贝和 HDR 元数据。
     */
    private val useTextureSurface = java.util.concurrent.atomic.AtomicBoolean(!isProcess64Bit())

    /**
     * v2.7.83: 「所有源默认最高分辨率播放」
     *
     * ExoPlayer 默认是自适应 ABR（DefaultTrackSelector 默认参数）：起播先选低码率，
     * 网络抖一下就降档，用户看到的就是「源明明有 1080P/4K，画面一直是糊的」。
     *
     * 这里把选档策略改成「强制最高支持码率 + 不做多档自适应」：
     *   - setForceHighestSupportedBitrate(true)：直接选最高码率档，不走起播降档；
     *   - setMaxVideoSize(4096, 2304)：上限放到 4K，避免默认 1080P 上限把 4K 源砍掉；
     *   - setAllowVideoNonSeamlessAdaptiveness(false)：关掉「切换要重新初始化解码器」
     *     的那类跨档切换，减少无谓的档位来回跳；
     *   - setAllowVideoMixedMimeTypeAdaptiveness(false)：H.264/HEVC 混合档位不再互相切换。
     *
     * 注：ABR 层之外还有一层保险 —— FastStreamProxy 会把 master playlist 直接
     * 换写成最高档 variant（见 HlsBestVariant），低档选项根本不会送到播放器。
     * 两层是串联关系：代理层管 HLS 多档，这里管非 HLS 的渐进式/单流选轨。
     */
    private val trackSelector =
        androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context).apply {
            setParameters(
                buildUponParameters()
                    .setForceHighestSupportedBitrate(true)
                    .setMaxVideoSize(4096, 2304)
                    .setMaxVideoBitrate(Int.MAX_VALUE)
                    .setAllowVideoMixedMimeTypeAdaptiveness(false)
                    .setAllowVideoNonSeamlessAdaptiveness(false)
                    .build()
            )
        }

    var onNeedMpvSoftwareFallback: (() -> Unit)? = null
    private var triggeredMpvFallbackForCurrentLoad: Boolean = false

    private val dynamicSelector = androidx.media3.exoplayer.mediacodec.MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
        if (forceSoftwareDecode.get()) {
            SoftwareFirstSelector.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
        } else {
            androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT.getDecoderInfos(
                mimeType, requiresSecureDecoder, requiresTunnelingDecoder
            )
        }
    }

    private val exo: ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
        .setTrackSelector(trackSelector)
        .setLoadControl(org.moontechlab.selenetv.util.DeviceMemoryManager.createExoLoadControl(context))
        .setRenderersFactory(object : DefaultRenderersFactory(context) {
            init {
                setEnableDecoderFallback(true)
                setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            }
            override fun buildVideoRenderers(
                ctx: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: android.os.Handler,
                eventListener: androidx.media3.exoplayer.video.VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: ArrayList<androidx.media3.exoplayer.Renderer>,
            ) {
                // v2.9.26：不再走 super 的默认视频 renderer，换成带量化范围强制能力的子类。
                //   只替换视频这一路；音频/字幕 renderer 由 buildRenderers 的其他分支自己填，
                //   本方法只负责 video，out 进来时是空表。
                //   选择器仍用 dynamicSelector —— 软件解码优先的分支必须保留（见 forceSoftwareDecode）。
                //   maxDroppedFramesToNotify 传 0：与 ExoPlayer 默认一致，不额外刷掉帧日志。
                out.add(
                    RangeForcedVideoRenderer(
                        ctx,
                        dynamicSelector,
                        allowedVideoJoiningTimeMs,
                        enableDecoderFallback,
                        eventHandler,
                        eventListener,
                        0,
                    ) { forceLimitedRange.get() }
                )
            }
        })
        .build().apply {
            videoScalingMode = androidx.media3.common.C.VIDEO_SCALING_MODE_SCALE_TO_FIT
            setAudioAttributes(
                androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                    .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
        }

    override var positionMs by mutableLongStateOf(0L); private set
    override var durationMs by mutableLongStateOf(0L); private set
    override var bufferedMs by mutableLongStateOf(0L); private set
    override var isPlaying by mutableStateOf(false); private set
    override var isBuffering by mutableStateOf(false); private set
    override var error by mutableStateOf<String?>(null); private set
    override var hasStarted by mutableStateOf(false); private set
    override var onEnded: () -> Unit = {}
    override var speed: Float = 1f
        set(value) {
            field = value
            exo.setPlaybackSpeed(value)
        }

    private var playerView: PlayerView? = null

    override var resizeMode: VideoResizeMode = VideoResizeMode.FIT
        set(value) {
            field = value
            playerView?.resizeMode = exoResizeMode(value)
        }

    private fun exoResizeMode(mode: VideoResizeMode): Int = when (mode) {
        VideoResizeMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        VideoResizeMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        VideoResizeMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    }

    private var lastUrl: String = ""
    private var lastStartMs: Long = 0L
    private var lastHeaders: Map<String, String>? = null
    private var lastKeyBytes: ByteArray? = null
    private var hasFallbackToRaw: Boolean = false
    private var hasRenderedFirstFrameThisLoad: Boolean = false

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun resolveFallbackPlayUrl(): Pair<String, Map<String, String>?> {
        val kb = lastKeyBytes
        if (kb != null && kb.size == 16 && !lastUrl.contains("127.0.0.1")) {
            val localUrl = runCatching {
                org.moontechlab.selenetv.hongguo.HongguoLocalServer.instance.getPlayUrl(
                    org.moontechlab.selenetv.hongguo.StreamInfo(lastUrl, kb, "1080P"),
                    MediaHttp.httpClient,
                    eagerWarm = true
                )
            }.getOrDefault("")
            if (localUrl.startsWith("http://127.0.0.1")) {
                return localUrl to null
            }
        }
        return lastUrl to lastHeaders
    }

    private val bufferingWatchdogRunnable = Runnable {
        if (!hasRenderedFirstFrameThisLoad && positionMs <= 100L && currentRemoteVideo != null && !hasFallbackToRaw && lastUrl.isNotEmpty()) {
            val (fbUrl, fbHeaders) = resolveFallbackPlayUrl()
            android.util.Log.w("PlayerController", "短剧检测到硬件解码器首帧未渲染或卡在00:00，原地自愈降级到本地回环解密流: $fbUrl")
            hasFallbackToRaw = true
            releaseCurrentRemoteVideo()
            loadDirect(fbUrl, lastStartMs, playWhenReady = true, fbHeaders)
        }
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying = playing
            if (playing) {
                // 画面正常起播时，立即彻底清除瞬时错误状态，防止假报错悬浮
                error = null
            }
        }
        override fun onRenderedFirstFrame() {
            // 首帧渲染上屏，彻底清空任何历史报错状态并解除首帧死锁看门狗
            hasRenderedFirstFrameThisLoad = true
            mainHandler.removeCallbacks(bufferingWatchdogRunnable)
            error = null
            HongguoDiagnostic.log("INFO", "player", "FIRST_FRAME", "首帧画面渲染成功 (起播正常)")
            // 解码器 configure 完成后，MediaFormat 的 KEY_COLOR_RANGE 会被合并进 videoFormat；
            //   此时再读一次，拿到的才是最终色彩标记（input 那次可能只有容器声明的部分）。
            ColorProbe.emit(exo.videoFormat, "first_frame")
            HongguoDiagnostic.updateReport(
                stage = "player",
                code = "PLAYING",
                summary = "播放正常 (首帧已成功上屏渲染)"
            )
        }
        override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
            val w = videoSize.width
            val h = videoSize.height
            val isOdd = (w > 0 && w != 540 && w % 8 != 0) || (h > 0 && h != 540 && h % 8 != 0)
            if (isOdd && !triggeredMpvFallbackForCurrentLoad) {
                triggeredMpvFallbackForCurrentLoad = true
                android.util.Log.w("PlayerController", "ExoPlayer 检测到非8对齐奇数分辨率(${w}x${h})，触发切换 libmpv 纯FFmpeg软解防花屏")
                HongguoDiagnostic.log("WARN", "player", "ODD_RES_MPV_SOFTDEC", "检测到异常分辨率 ${w}x${h}，自动切 libmpv 软解")
                onNeedMpvSoftwareFallback?.invoke()
            }
        }
        override fun onPlaybackStateChanged(state: Int) {
            isBuffering = state == Player.STATE_BUFFERING
            val stateName = when (state) {
                Player.STATE_IDLE -> "IDLE"
                Player.STATE_BUFFERING -> "BUFFERING"
                Player.STATE_READY -> "READY"
                Player.STATE_ENDED -> "ENDED"
                else -> "UNKNOWN($state)"
            }
            HongguoDiagnostic.log("INFO", "player", "STATE_CHANGED", "播放器状态变更: $stateName")
            if (state == Player.STATE_BUFFERING && !hasRenderedFirstFrameThisLoad && currentRemoteVideo != null && !hasFallbackToRaw) {
                mainHandler.removeCallbacks(bufferingWatchdogRunnable)
                mainHandler.postDelayed(bufferingWatchdogRunnable, 4500L)
            }
            if (state == Player.STATE_READY) {
                error = null
                hasStarted = true
                val d = exo.duration
                if (d > 0) durationMs = d
            }
            if (state == Player.STATE_ENDED) {
                mainHandler.removeCallbacks(bufferingWatchdogRunnable)
                val curPos = exo.currentPosition
                if (!hasStarted || !hasRenderedFirstFrameThisLoad || curPos <= 1500L) {
                    android.util.Log.w("PlayerController", "拦截首帧未就绪/刚起播时的误报 STATE_ENDED (hasStarted=$hasStarted, firstFrame=$hasRenderedFirstFrameThisLoad, pos=$curPos)")
                } else {
                    onEnded()
                }
            }
        }
        override fun onPlayerError(e: PlaybackException) {
            mainHandler.removeCallbacks(bufferingWatchdogRunnable)
            val errSummary = "ExoPlayer 异常: ${e.errorCodeName}(${e.errorCode}) ${e.message}"
            android.util.Log.e("PlayerController", errSummary)
            HongguoDiagnostic.log("ERROR", "player", "EXOPLAYER_ERROR", errSummary, mapOf("code" to e.errorCode, "name" to e.errorCodeName))
            HongguoDiagnostic.updateReport(
                stage = "player",
                code = "EXOPLAYER_ERROR",
                summary = errSummary,
                lastError = e.message
            )
            // 核心自愈机制：若在 CENC 解密管道加载中抛出异常（如缺少 saio/saiz 索引或 moov 不在开头），
            // 立即原地无缝回退到携带完整 headers (User-Agent + Referer) 的原生网络流播放，绝不黑屏挂死！
            if (currentRemoteVideo != null && !hasFallbackToRaw && lastUrl.isNotEmpty()) {
                val (fbUrl, fbHeaders) = resolveFallbackPlayUrl()
                android.util.Log.w("PlayerController", "短剧纯内存解密源播放受阻，原地自愈无缝降级到本地回环解密流: $fbUrl")
                HongguoDiagnostic.log("WARN", "player", "FALLBACK_LOCAL_STREAM", "播放受阻，降级至本地回环代理流: $fbUrl")
                hasFallbackToRaw = true
                releaseCurrentRemoteVideo()
                error = null
                loadDirect(fbUrl, lastStartMs, playWhenReady = true, fbHeaders)
                return
            }
            error = e.errorCodeName
        }
    }

    private var currentRemoteVideo: AutoCloseable? = null
    private val networkCleanupExecutor = Executors.newSingleThreadExecutor()

    private fun releaseCurrentRemoteVideo() {
        mainHandler.removeCallbacks(bufferingWatchdogRunnable)
        val remote = currentRemoteVideo
        currentRemoteVideo = null
        if (remote != null) {
            networkCleanupExecutor.execute {
                runCatching { remote.close() }
            }
        }
    }

    init {
        exo.addListener(listener)
        // v2.9.25：色彩标记探针。Media3 与 Amlogic 的 OMX 组件都不会输出 colorInfo，
        //   偏黑要判「范围错配 vs 设备侧」只能自己打一行，见 ColorProbe 注释。
        exo.addAnalyticsListener(ColorProbe.analyticsListener())
    }

    @MainThread
    override fun loadRemoteVideo(remote: Any, startMs: Long, playWhenReady: Boolean) {
        releaseCurrentRemoteVideo()
        HongguoDiagnostic.log("INFO", "player", "LOAD_REMOTE", "加载内存解密流: startMs=$startMs")
        error = null
        hasStarted = false
        hasRenderedFirstFrameThisLoad = false
        triggeredMpvFallbackForCurrentLoad = false
        positionMs = startMs.coerceAtLeast(0L)
        durationMs = 0L
        bufferedMs = 0L
        lastStartMs = startMs
        hasFallbackToRaw = false

        if (remote is RemoteVideo) {
            currentRemoteVideo = remote
            lastUrl = remote.info.url
            lastKeyBytes = remote.info.key
            val mediaSource = ProgressiveMediaSource.Factory { VideoDataSource(remote) }
                .createMediaSource(
                    MediaItem.Builder()
                        .setMediaId(remote.info.url)
                        .setUri(Uri.parse("hongguotv://episode/${remote.info.url.hashCode()}"))
                        .setMimeType(MimeTypes.VIDEO_MP4)
                        .build()
                )
            exo.setMediaSource(mediaSource)
            exo.prepare()
            if (startMs > 0) exo.seekTo(startMs)
            exo.playWhenReady = playWhenReady
            mainHandler.removeCallbacks(bufferingWatchdogRunnable)
            mainHandler.postDelayed(bufferingWatchdogRunnable, 4500L)
            syncProgress()
            android.util.Log.i("PlayerController", "短剧原版纯内存解密硬解引擎启动成功 (MediaCodec 硬解): ${remote.info.quality}")
        }
    }

    @MainThread
    fun loadDirect(
        url: String,
        startMs: Long,
        playWhenReady: Boolean,
        headers: Map<String, String>? = null,
    ) {
        releaseCurrentRemoteVideo()
        HongguoDiagnostic.log("INFO", "player", "LOAD_DIRECT", "加载直接播放流: url=${url.take(80)}... startMs=$startMs")
        error = null
        hasStarted = false
        hasRenderedFirstFrameThisLoad = false
        triggeredMpvFallbackForCurrentLoad = false
        positionMs = startMs.coerceAtLeast(0L)
        durationMs = 0L
        bufferedMs = 0L
        lastUrl = url
        lastStartMs = startMs
        lastHeaders = headers

        val mediaItem = MediaItem.fromUri(url)
        if (headers.isNullOrEmpty()) {
            exo.setMediaItem(mediaItem)
        } else {
            // 使用 ProgressiveMediaSource 原生渐进式媒体源工厂，确保 MP4 硬件直连并带上防盗链 Headers
            val okHttpFactory = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(MediaHttp.httpClient).apply {
                setDefaultRequestProperties(headers)
            }
            val mediaSource = ProgressiveMediaSource.Factory(okHttpFactory).createMediaSource(mediaItem)
            exo.setMediaSource(mediaSource)
        }
        exo.prepare()
        if (startMs > 0) exo.seekTo(startMs)
        exo.playWhenReady = playWhenReady
        syncProgress()
    }

    @MainThread
    override fun load(url: String, startMs: Long, playWhenReady: Boolean) {
        loadDirect(url, startMs, playWhenReady, null)
    }

    @MainThread
    override fun load(
        url: String,
        startMs: Long,
        playWhenReady: Boolean,
        decryptionKey: String?,
        headers: Map<String, String>?,
    ) {
        lastUrl = url
        lastStartMs = startMs
        lastHeaders = headers
        hasFallbackToRaw = false

        val rawKey = decryptionKey?.trim().orEmpty()
        if (rawKey.isNotEmpty()) {
            val keyBytes = MediaCrypto.resolveKeyBytes(rawKey)
            if (keyBytes != null && keyBytes.size == 16) {
                lastKeyBytes = keyBytes
                releaseCurrentRemoteVideo()
                error = null
                hasStarted = false
                hasRenderedFirstFrameThisLoad = false
                triggeredMpvFallbackForCurrentLoad = false
                try {
                    val remote = HongguoRemoteVideo(MediaHttp.httpClient, url, keyBytes, headers)
                    currentRemoteVideo = remote
                    val mediaSource = ProgressiveMediaSource.Factory(HongguoVideoDataSource.Factory(remote))
                        .createMediaSource(
                            MediaItem.Builder()
                                .setMediaId(url)
                                .setUri(Uri.parse(url))
                                .setMimeType(MimeTypes.VIDEO_MP4)
                                .build()
                        )
                    exo.setMediaSource(mediaSource)
                    exo.prepare()
                    if (startMs > 0) exo.seekTo(startMs)
                    exo.playWhenReady = playWhenReady
                    syncProgress()
                    android.util.Log.i("PlayerController", "短剧原生硬件解码引擎启动成功 (MediaCodec 硬解): $url")
                    return
                } catch (e: Throwable) {
                    android.util.Log.e("PlayerController", "短剧原生硬解媒体源初始化失败，回退原生网络流播放", e)
                }
            } else {
                android.util.Log.w("PlayerController", "短剧解密 Key 校验未通过: $rawKey")
            }
        }

        // 无解密 Key 或解密管线回退：直接使用带 Headers 的原生网络流秒开播放
        loadDirect(url, startMs, playWhenReady, headers)
    }

    @MainThread
    override fun seekTo(ms: Long) { exo.seekTo(ms.coerceAtLeast(0)); syncProgress() }

    @MainThread
    override fun togglePlay() {
        if (exo.playbackState == Player.STATE_IDLE) {
            exo.prepare()
        }
        exo.playWhenReady = !exo.playWhenReady
    }

    @MainThread
    override fun pause() { exo.playWhenReady = false }

    @MainThread
    override fun resumeOrPrepare() {
        if (exo.playbackState == Player.STATE_IDLE) {
            exo.prepare()
        }
    }

    @MainThread
    override fun seekToLiveEdge() { exo.seekToDefaultPosition() }

    @MainThread
    override fun syncProgress() {
        positionMs = exo.currentPosition.coerceAtLeast(0)
        bufferedMs = exo.bufferedPosition.coerceAtLeast(0)
        val d = exo.duration
        if (d > 0) durationMs = d
    }

    @MainThread
    override fun clearError() {
        error = null
    }

    @MainThread
    override fun release() {
        releaseCurrentRemoteVideo()
        networkCleanupExecutor.shutdown()
        exo.removeListener(listener)
        exo.stop()
        exo.clearMediaItems()
        exo.release()
    }

    @Composable
    override fun VideoSurface(modifier: Modifier) {
        // v2.9.27：按进程位数选视频表面。
        //   32 位 → texture_view：GPU 合成，与系统 UI 同链路，规避 32 位固件 VPP 的范围误判；
        //   64 位 → surface_view：硬件直通零拷贝，保留 HDR 元数据与 VPU 直出。
        // 两个 layout 除 surface_type 外完全一致（controller=false / resize_mode=fit）。
        AndroidView(
            factory = { ctx ->
                val textureMode = useTextureSurface.get()
                val layoutRes = if (textureMode) {
                    org.moontechlab.selenetv.R.layout.player_view_texture
                } else {
                    org.moontechlab.selenetv.R.layout.player_view_surface
                }
                android.util.Log.i(
                    "VideoSurface",
                    "视频表面 = ${if (textureMode) "texture_view" else "surface_view"}" +
                        "（${if (isProcess64Bit()) "64" else "32"} 位进程, sdk=${android.os.Build.VERSION.SDK_INT}," +
                        " ABI=${android.os.Build.SUPPORTED_ABIS.joinToString(",")})",
                )
                (android.view.LayoutInflater.from(ctx)
                    .inflate(layoutRes, null) as PlayerView)
                    .apply {
                        useController = false
                        player = exo
                        setBackgroundColor(android.graphics.Color.TRANSPARENT)
                        resizeMode = exoResizeMode(this@PlayerController.resizeMode)
                    }
                    .also { playerView = it }
            },
            onRelease = {
                playerView?.player = null
                playerView = null
            },
            modifier = modifier,
        )
    }
}
