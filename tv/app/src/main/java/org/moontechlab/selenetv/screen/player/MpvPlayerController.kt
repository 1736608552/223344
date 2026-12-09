package org.moontechlab.selenetv.screen.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import dev.jdtech.mpv.MPVLib
import org.moontechlab.selenetv.service.AppDataService
import org.moontechlab.selenetv.service.MediaHttp

/**
 * 基于 libmpv 的 VideoPlayer 实现。仅在 API>=26 由 PlayerFactory 构造。
 * 状态通过 MPVLib 属性观察回调（工作线程）切回主线程更新。
 *
 * 注：libmpv 1.0.0（dev.jdtech.mpv）为实例式 API——`MPVLib.create(ctx)` 返回实例，
 * 其余 init/destroy/attachSurface/command/setOptionString/observeProperty/addObserver 等均为实例方法；
 * 格式/事件常量在嵌套对象 `MPVLib.MpvFormat` / `MPVLib.MpvEvent` 中。
 */
class MpvPlayerController(
    context: Context,
    userAgent: String?,
    decodeMode: AppDataService.DecodeMode,
) : VideoPlayer, MPVLib.EventObserver {

    // 原写法是 `MPVLib.create(context)!!` —— 32 位机型（armeabi-v7a）上 dlopen
    // libmpv.so 失败时（地址空间碎片 / so 缺失），`create` 返回 null，`!!` 只会
    // 抛一句没有上下文的 NPE，日志里根本看不出是 ABI 问题。
    // 这里改成带 ABI/SDK 的明确异常：PlayerFactory 捕获后回退 ExoPlayer 并落盘。
    //
    // v2.9.18 补充：32 位库的硬下限是 **API 24**（libmpv.so 依赖 bionic fseeko64，
    // bionic 直到 Android 7.0 才导出）。旧机型不会再走到这里 —— PlayerFactory 已按
    // isMpvAvailable() 提前判掉，这里只是兜住 64 位上极端的 dlopen 失败。
    private val mpv: MPVLib = requireNotNull(MPVLib.create(context)) {
        "libmpv 初始化失败（MPVLib.create 返回 null）: ABI=" +
            android.os.Build.SUPPORTED_ABIS.joinToString(",") +
            ", sdk=${android.os.Build.VERSION.SDK_INT}" +
            ", 最低要求=" + (if (isProcess64Bit()) MPV_MIN_SDK_64 else MPV_MIN_SDK_32)
    }

    private val main = Handler(Looper.getMainLooper())
    private var pendingUrl: String? = null
    private var pendingStartMs: Long = 0
    private var pendingPlayWhenReady: Boolean = true
    private var pendingDecryptionKey: String? = null
    private var pendingHeaders: Map<String, String>? = null
    private var surfaceAttached = false
    @Volatile private var released = false

    // 切频道/切集用 loadfile ... replace 会让「旧文件」先收到一个 END_FILE(stop)。
    // EventObserver 只给 event(id)、拿不到结束原因，无法区分「旧文件被替换」与「新文件加载失败」。
    // 故记录：当前是否有文件在播(fileActive)，以及 replace 时应忽略的旧文件停止事件数(pendingStopEndFiles)。
    // 这些变量只在主线程读写（doLoad 与 event 的 main.post 回调都在主线程）。
    private var fileActive = false
    private var pendingStopEndFiles = 0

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
            if (!released) mpv.setPropertyString("speed", value.toString())
        }

    override var resizeMode: VideoResizeMode = VideoResizeMode.FIT
        set(value) {
            field = value
            if (released) return
            when (value) {
                VideoResizeMode.FIT -> {
                    mpv.setPropertyString("keepaspect", "yes")
                    mpv.setPropertyString("panscan", "0")
                }
                VideoResizeMode.ZOOM -> {
                    mpv.setPropertyString("keepaspect", "yes")
                    mpv.setPropertyString("panscan", "1.0")
                }
                VideoResizeMode.FILL -> {
                    mpv.setPropertyString("keepaspect", "no")
                    mpv.setPropertyString("panscan", "0")
                }
            }
        }

    private val currentDecodeMode = decodeMode
    @Volatile private var softDecForcedForCurrentLoad = false

    init {
        mpv.setOptionString("vo", "gpu")
        mpv.setOptionString("gpu-context", "android")
        mpv.setOptionString("force-window", "yes")
        mpv.setOptionString("tls-verify", "no")
        mpv.setOptionString("ytdl", "no")
        when (decodeMode) {
            AppDataService.DecodeMode.HARDWARE -> {
                // 优先直通（零拷贝）MediaCodec，失败再退回拷，最后软解。
                // API < 26 时不支持 AImageReader，安全使用 mediacodec-copy 避免奔溃。
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    mpv.setOptionString("hwdec", "mediacodec,mediacodec-copy")
                } else {
                    mpv.setOptionString("hwdec", "mediacodec-copy")
                }
                mpv.setOptionString("hwdec-codecs", "h264,hevc,vp9,av1")
            }
            AppDataService.DecodeMode.SOFTWARE -> mpv.setOptionString("hwdec", "no")
        }
        userAgent?.let { mpv.setOptionString("user-agent", MediaHttp.resolveLiveUa(it)) }

        val mpvCache = org.moontechlab.selenetv.util.DeviceMemoryManager.getMpvCacheConfig(context)
        mpv.setOptionString("cache", "yes")
        mpv.setOptionString("demuxer-readahead-secs", mpvCache.readaheadSecs)
        mpv.setOptionString("demuxer-max-bytes", mpvCache.maxBytes)
        mpv.setOptionString("demuxer-max-back-bytes", mpvCache.maxBackBytes)
        // FFmpeg(libavformat) 层 HTTP 透明重连
        mpv.setOptionString(
            "stream-lavf-o",
            "reconnect=1,reconnect_streamed=1,reconnect_on_network_error=1,reconnect_delay_max=2",
        )
        // 电视端声学优化：立体声下混人声增强
        mpv.setOptionString("audio-channels", "stereo")
        mpv.setOptionString("audio-pitch-correction", "yes")

        // v2.7.83: 「所有源默认最高分辨率播放」
        //   mpv 的 HLS 选档默认按测量带宽自动决定（--hls-bitrate=auto 的隐式行为），
        //   弱网/起播阶段会先选低档。这里固定 max，配合 FastStreamProxy 已经把
        //   master 换写成最高档 variant，双保险确保永远播最清晰那一路。
        runCatching { mpv.setOptionString("hls-bitrate", "max") }

        mpv.init()
        mpv.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("demuxer-cache-time", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        mpv.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        mpv.observeProperty("width", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        mpv.observeProperty("height", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        mpv.addObserver(this)
    }

    override fun load(url: String, startMs: Long, playWhenReady: Boolean) {
        load(url, startMs, playWhenReady, null, null)
    }

    override fun loadRemoteVideo(remote: Any, startMs: Long, playWhenReady: Boolean) {
        if (remote is org.moontechlab.selenetv.hongguo.RemoteVideo) {
            val localUrl = org.moontechlab.selenetv.hongguo.HongguoLocalServer.instance.getPlayUrl(
                remote.info,
                MediaHttp.httpClient,
                eagerWarm = true
            )
            load(localUrl, startMs, playWhenReady, null, null)
        }
    }

    override fun load(
        url: String,
        startMs: Long,
        playWhenReady: Boolean,
        decryptionKey: String?,
        headers: Map<String, String>?,
    ) {
        error = null
        hasStarted = false
        positionMs = 0; durationMs = 0; bufferedMs = 0
        isBuffering = true
        if (!surfaceAttached) {
            pendingUrl = url
            pendingStartMs = startMs
            pendingPlayWhenReady = playWhenReady
            pendingDecryptionKey = decryptionKey
            pendingHeaders = headers
            return
        }
        doLoad(url, startMs, playWhenReady, decryptionKey, headers)
    }

    private fun doLoad(
        url: String,
        startMs: Long,
        playWhenReady: Boolean,
        decryptionKey: String? = null,
        headers: Map<String, String>? = null,
    ) {
        if (fileActive) pendingStopEndFiles++
        fileActive = true

        softDecForcedForCurrentLoad = false
        val rawKey = decryptionKey?.trim() ?: ""
        val cleanKey = if (rawKey.matches(Regex("^[0-9a-fA-F]{32}$"))) rawKey.lowercase() else ""
        val isShortDramaStream = cleanKey.isNotEmpty() || url.contains("127.0.0.1") || url.contains("/hongguo/")
        val activeDecodeMode = org.moontechlab.selenetv.service.AppDataService.getDecodeModeSync()
        val forceSoft = currentDecodeMode == AppDataService.DecodeMode.SOFTWARE ||
            activeDecodeMode == AppDataService.DecodeMode.SOFTWARE ||
            url.contains("softdec=1")

        if (isShortDramaStream) {
            val lavfOptions = if (cleanKey.isNotEmpty() && !url.contains("127.0.0.1")) "decryption_key=$cleanKey" else ""
            try {
                mpv.setPropertyString("demuxer-lavf-o", lavfOptions)
                mpv.setPropertyString("network-timeout", "10")
                mpv.setPropertyString("demuxer-lavf-analyzeduration", "1000000")
                mpv.setPropertyString("demuxer-lavf-probesize", "1048576")
                mpv.setPropertyString("force-seekable", "yes")
                mpv.setPropertyString("hr-seek", "default")
                if (forceSoft) {
                    softDecForcedForCurrentLoad = true
                    mpv.setPropertyString("hwdec", "no")
                    val cpuCores = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                    mpv.setPropertyString("vd-lavc-threads", cpuCores.toString())
                    mpv.setPropertyString("vd-lavc-fast", "yes")
                    mpv.setPropertyString("vd-lavc-skiploopfilter", "nonkey")
                } else {
                    mpv.setPropertyString("hwdec", "auto-safe")
                    mpv.setPropertyString("hwdec-codecs", "all")
                }
                mpv.setPropertyString("framedrop", "no")
                mpv.setPropertyString("video-sync", "audio")
                mpv.setPropertyString("scale", "bilinear")
                mpv.setPropertyString("audio-pitch-correction", "no")
                mpv.setPropertyString("autosync", "0")
            } catch (e: Exception) {
                android.util.Log.w("MpvPlayerController", "短剧属性注入异常: ${e.message}")
            }
        } else {
            try {
                mpv.setPropertyString("demuxer-lavf-o", "")
                if (forceSoft) {
                    softDecForcedForCurrentLoad = true
                    mpv.setPropertyString("hwdec", "no")
                    val cpuCores = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                    mpv.setPropertyString("vd-lavc-threads", cpuCores.toString())
                    mpv.setPropertyString("vd-lavc-fast", "yes")
                    mpv.setPropertyString("vd-lavc-skiploopfilter", "nonkey")
                } else {
                    mpv.setPropertyString("hwdec", "auto-safe")
                    mpv.setPropertyString("hwdec-codecs", "h264,hevc,vp9,av1")
                }
            } catch (_: Exception) {}
        }

        if (!headers.isNullOrEmpty()) {
            headers["User-Agent"]?.let { try { mpv.setPropertyString("user-agent", it) } catch (_: Exception) {} }
            headers["user-agent"]?.let { try { mpv.setPropertyString("user-agent", it) } catch (_: Exception) {} }
            headers["Referer"]?.let { try { mpv.setPropertyString("referrer", it) } catch (_: Exception) {} }
            headers["referer"]?.let { try { mpv.setPropertyString("referrer", it) } catch (_: Exception) {} }
            val commaHeaders = headers.entries.joinToString(",") { "${it.key}: ${it.value}" }
            try {
                mpv.setPropertyString("http-header-fields", commaHeaders)
            } catch (_: Exception) {}
        }

        val startSec = (startMs / 1000.0).coerceAtLeast(0.0)
        if (startSec > 0) {
            try { mpv.setPropertyString("start", startSec.toString()) } catch (_: Exception) {}
        } else {
            try { mpv.setPropertyString("start", "none") } catch (_: Exception) {}
        }
        mpv.command(arrayOf("loadfile", url, "replace"))
        mpv.setPropertyString("pause", if (playWhenReady) "no" else "yes")
    }

    override fun seekTo(ms: Long) {
        mpv.command(arrayOf("seek", (ms / 1000.0).coerceAtLeast(0.0).toString(), "absolute"))
    }

    override fun togglePlay() {
        mpv.setPropertyString("pause", if (isPlaying) "yes" else "no")
    }

    override fun pause() { mpv.setPropertyString("pause", "yes") }

    // mpv 直播流通常不可 seek，解暂停后自然回到边缘；此处 no-op 即可。
    override fun seekToLiveEdge() {}

    override fun syncProgress() { /* MPV 走属性回调推送，无需主动拉取 */ }

    override fun clearError() {
        main.post {
            if (!released) error = null
        }
    }

    override fun release() {
        if (released) return
        released = true
        mpv.removeObserver(this)
        // mpv.destroy()（尤其硬解 MediaCodec teardown）在主线程会阻塞 ~150ms，正好落在返回直播 tab
        // 的焦点还原窗口内（还原协程也跑在主线程），把它挤占/饿死 → 焦点还原偶发失败或抖动。
        // 放到后台线程释放：此时已 removeObserver、surface 也已在 surfaceDestroyed 里 detach，
        // 不会再有其它 MPVLib 调用与之并发。
        val player = mpv
        Thread({
            try { player.command(arrayOf("stop")); player.destroy() } catch (_: Throwable) {}
        }, "mpv-release").start()
    }

    // ---- MPVLib.EventObserver（工作线程回调，切主线程更新 Compose 状态）----
    override fun eventProperty(property: String) {}
    override fun eventProperty(property: String, value: Long) {
        if ((property == "width" || property == "height") && value > 0L && value != 540L && value % 8L != 0L && !softDecForcedForCurrentLoad && !released) {
            softDecForcedForCurrentLoad = true
            try {
                mpv.setPropertyString("hwdec", "no")
                val cpuCores = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                mpv.setPropertyString("vd-lavc-threads", cpuCores.toString())
                mpv.setPropertyString("vd-lavc-fast", "yes")
                mpv.setPropertyString("vd-lavc-skiploopfilter", "nonkey")
                android.util.Log.w("MpvPlayerController", "检测到非8对齐奇数分辨率($property=$value)，已即时切纯FFmpeg软解防花屏")
            } catch (_: Throwable) {}
        }
    }
    override fun eventProperty(property: String, value: Boolean) {
        main.post {
            if (released) return@post
            when (property) {
                "pause" -> isPlaying = !value
                "paused-for-cache" -> isBuffering = value
                "eof-reached" -> if (value && hasStarted) onEnded()
            }
        }
    }
    override fun eventProperty(property: String, value: Double) {
        main.post {
            if (released) return@post
            when (property) {
                "time-pos" -> {
                    positionMs = (value * 1000).toLong().coerceAtLeast(0)
                    // 首帧到达：起播完成，关掉初始加载月牙（之后的重缓冲交回 paused-for-cache）。
                    if (!hasStarted && value > 0) { hasStarted = true; isBuffering = false }
                }
                "duration" -> durationMs = (value * 1000).toLong().coerceAtLeast(0)
                "demuxer-cache-time" -> bufferedMs = (value * 1000).toLong().coerceAtLeast(0)
            }
        }
    }
    override fun eventProperty(property: String, value: String) {}
    override fun event(eventId: Int) {
        if (eventId == MPVLib.MpvEvent.MPV_EVENT_END_FILE) main.post {
            if (released) return@post
            // 旧文件因 replace 停止：吞掉，不算失败（切频道/切集的正常现象）。
            if (pendingStopEndFiles > 0) { pendingStopEndFiles--; return@post }
            fileActive = false
            // 走到这里是「新文件」自己结束：未起播过即视为加载失败（死链/无法解码）。
            if (!hasStarted) error = "mpv: playback failed"
        }
    }

    @Composable
    override fun VideoSurface(modifier: Modifier) {
        AndroidView(
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            if (released) return
                            try {
                                mpv.attachSurface(holder.surface)
                                mpv.setPropertyString("vo", "gpu")
                            } catch (_: Throwable) {}
                            surfaceAttached = true
                            pendingUrl?.let {
                                doLoad(it, pendingStartMs, pendingPlayWhenReady, pendingDecryptionKey, pendingHeaders)
                                pendingUrl = null
                                pendingDecryptionKey = null
                                pendingHeaders = null
                            }
                        }
                        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {
                            if (released) return
                            try { mpv.setPropertyString("android-surface-size", "${w}x$ht") } catch (_: Throwable) {}
                        }
                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            if (released) return
                            surfaceAttached = false
                            try { mpv.detachSurface() } catch (_: Throwable) {}
                        }
                    })
                }
            },
            modifier = modifier,
        )
    }
}
