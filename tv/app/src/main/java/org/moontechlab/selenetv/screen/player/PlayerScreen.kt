package org.moontechlab.selenetv.screen.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.tv.material3.ClickableSurfaceDefaults
import org.moontechlab.selenetv.ui.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import org.moontechlab.selenetv.screen.detail.sourceKey
import org.moontechlab.selenetv.ui.tvHiddenControlsShield
import org.moontechlab.selenetv.ui.tvPointerInput
import org.moontechlab.selenetv.ui.tvTouchTap

private const val SEEK_STEP_MS = 10_000L
private const val AUTO_HIDE_MS = 5_000L
// 二次返回退出的确认窗口：首按弹 toast，窗口内再按才退出
private const val BACK_EXIT_WINDOW_MS = 2_000L

/**
 * 全屏播放页（UI 外壳），布局参照 Apple TV 播放器：
 * 全幅画面 + 底部极简控制（大标题、纯白细进度条、左侧已播时间、右侧「结束时刻 · 剩余」）。
 *
 * 选集 / 换源 / 详情统一收进「进度条按下键唤出」的上拉标签面板（默认详情，详情含「下一集」快捷入口）。
 * 面板上滑时把进度条整体上顶；焦点向上回到进度条时面板自动收起。
 *
 * 舞台为可插拔的播放器后端（[VideoPlayer]），position/duration/播放态由 [PlayerController] 驱动；
 * 控制层 / 面板 / 焦点模型保持不变。
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun PlayerScreen(launch: PlayerLaunch, onExit: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    // 播放页现处于独立 Dialog 窗口（DetailScreen 用 Dialog 隔离焦点域，见 a54b86b），其按键不经
    // MainActivity.dispatchKeyEvent，故 5021ed4 的 Activity 级 BACK 自管对这里失效。BackHandler 绑定的是
    // Dialog 自身的 onBackPressedDispatcher，下方 root 直接拦截 BACK 手动驱动它（见 onPreviewKeyEvent 注释）。
    val backDispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val isShortDrama = launch.selectedSource?.source == "hongguo" ||
        launch.selectedSource?.source == "shortdrama" ||
        launch.selectedSource?.sourceName?.contains("精品短剧") == true ||
        launch.selectedSource?.typeName == "短剧" ||
        launch.sources.any { it.source == "hongguo" || it.source == "shortdrama" || it.sourceName.contains("精品短剧") || it.typeName == "短剧" } ||
        launch.selectedSourceKey.startsWith("hongguo") ||
        launch.selectedSourceKey.startsWith("shortdrama")
    var currentDecodeModeState by remember { mutableStateOf(org.moontechlab.selenetv.service.AppDataService.getDecodeModeSync()) }
    var forceMpvSoftForOddStream by remember { mutableStateOf(false) }
    val useMpvSoftEngine = (currentDecodeModeState == org.moontechlab.selenetv.service.AppDataService.DecodeMode.SOFTWARE || forceMpvSoftForOddStream) &&
        isMpvAvailable()
    // 软解或奇数分辨率流真实重建为 libmpv 纯 FFmpeg CPU 软解内核（彻底绕开 MediaCodec + Gralloc Surface stride 花屏）
    val controller: VideoPlayer = remember(useMpvSoftEngine, currentDecodeModeState) {
        PlayerFactory.create(context, preferMpv = useMpvSoftEngine, isShortDrama = isShortDrama)
    }
    var pendingPreResolvedStream by remember { mutableStateOf<Triple<Int, Long, org.moontechlab.selenetv.hongguo.StreamInfo>?>(null) }
    var pendingReloadAfterEngineSwitch by remember { mutableStateOf<Pair<Int, Long>?>(null) }
    var initialLoadDispatched by remember { mutableStateOf(false) }
    val reporter = remember { PlayProgressReporter() }

    // 播放页处于独立 Dialog 窗口（见 DetailScreen 用 Dialog 隔离焦点域）。Compose Dialog 在
    // usePlatformDefaultWidth=false 下只把窗口宽度设为 MATCH_PARENT，高度仍按内容测量——真机上该高度会
    // 短于屏幕（窗口顶对齐），底部留出一条空隙，透出下层详情页内容（模拟器恰好把窗口测满，故难复现）。
    // 这里把 Dialog 窗口高度强制为 MATCH_PARENT，让其铺满整屏、消除底部空隙，从根上杜绝漏出。
    val dialogView = LocalView.current
    DisposableEffect(dialogView) {
        (dialogView.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.setLayout(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
        )
        onDispose {}
    }

    var controlsVisible by remember { mutableStateOf(true) }
    var currentEpisode by remember { mutableIntStateOf(launch.episodeIndex) }
    var currentSourceKey by remember { mutableStateOf(launch.selectedSourceKey) }
    var panelOpen by remember { mutableStateOf(false) }
    var panelTab by remember { mutableStateOf(PanelTab.Detail) }
    // 选集/换源 内容区按「上」回标签栏的中转标志。选集网格 = LazyHorizontalGrid、换源 = LazyRow，
    // Lazy 容器会困住其子项的焦点：子项内 requestFocus / moveFocus / focusProperties(up,exit) 一律失败
    // （向外的 requestFocus 恒返回 false），唯独 clearFocus 能解困、但会让焦点回落到进度条而收起面板。
    // 故：清焦解困 → 期间抑制进度条的「收起面板」→ 再从网格外把焦点确定交回标签栏（与面板首次打开同理）。
    var routeContentUpToTab by remember { mutableStateOf(false) }
    var interactionTick by remember { mutableIntStateOf(0) }
    var flashTick by remember { mutableIntStateOf(0) }
    var flashVisible by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf(launch.sources) }
    var speedTesting by remember { mutableStateOf(false) }
    var speedResults by remember { mutableStateOf<Map<String, org.moontechlab.selenetv.model.SourceSpeed>>(emptyMap()) }
    var speedTestJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // 播放倍速 + 唤出弹窗状态。speed 变化 → 推到 controller（ExoPlayer/MPV 各自原生 API）。
    var playbackSpeed by remember { androidx.compose.runtime.mutableFloatStateOf(1f) }
    var speedPopupOpen by remember { mutableStateOf(false) }
    // v2.7.98: 短剧清晰度选择。红果 video_tab 一次解析就带回 360P~1080P 五档直链,
    //   切档只是换 URL+Key 重新 load, 不需要再走 23 字段签名请求。
    //   preferredQualityPx 记住用户选过的档位, 换集时作为 resolve 的 maxQuality 上限。
    var qualityPopupOpen by remember { mutableStateOf(false) }
    var qualityOptions by remember { mutableStateOf<List<QualityOption>>(emptyList()) }
    var currentQualityLabel by remember { mutableStateOf("") }
    // v2.8.6: 当前 qualityOptions 属于哪一集。线路报错会触发同集静默重试，
    //   而重试那次取流拿到单档时，菜单会被覆盖成只剩一个清晰度（用户侧就是
    //   「点线路2报错之后清晰度也没了」）。带上集号才能区分「同集重试」和「换集」。
    var qualityOptionsEpisode by remember { mutableStateOf(-1) }
    var preferredQualityPx by remember { mutableIntStateOf(1080) }
    val qualityPillFocus = remember { FocusRequester() }
    LaunchedEffect(controller, playbackSpeed) { controller.speed = playbackSpeed }

    var resizeMode by remember { mutableStateOf(VideoResizeMode.FIT) }
    var aspectPopupOpen by remember { mutableStateOf(false) }
    LaunchedEffect(controller, resizeMode) { controller.resizeMode = resizeMode }

    // 播放状态全部来自播放器后端（VideoPlayer）
    val isPlaying = controller.isPlaying
    val positionMs = controller.positionMs
    val durationMs = if (controller.durationMs > 0) {
        controller.durationMs
    } else {
        if (isShortDrama) {
            if (launch.durationMs > 0 && launch.durationMs <= 10 * 60 * 1000L) launch.durationMs else 120_000L
        } else {
            launch.durationMs
        }
    }
    val currentSource = launch.sources.firstOrNull { sourceKey(it) == currentSourceKey } ?: launch.selectedSource
    val episodes = currentSource?.episodes ?: emptyList()
    val episodesTitles = currentSource?.episodesTitles
    val epCount = episodes.size.coerceAtLeast(1)
    val hasNext = currentEpisode < epCount - 1

    var segments by remember { mutableStateOf<List<org.moontechlab.selenetv.model.SkipSegment>>(emptyList()) }
    val activeSegment = remember(segments, positionMs, durationMs) {
        org.moontechlab.selenetv.service.IntroSkipService.pickActiveSegment(segments, positionMs, durationMs)
    }

    // 弹幕（Phase 2：多源聚合，形态 C）。开关由设置项 danmakuEnabled 控制。
    // 进页/切集只并发跑 search 得命中源（danmakuMatches），弹幕正文按选中源（selectedDanmakuKey）按需拉取，
    // 已拉取的按 key 存内存（danmakuCommentsByKey，每集重建），切源零延迟。
    // 弹幕默认模式（off/manual/auto，设置页配）：决定是否 probe/选源/显示弹幕键。播放期间不变。
    val danmakuMode = remember { org.moontechlab.selenetv.service.AppDataService.getDanmakuModeSync() }
    val danmakuActive = danmakuMode != "off"           // 模式非 off：跑 probe、显示弹幕键
    // 弹幕显示区域（off/third/half/full，播放页弹窗里可改）；off=暂时关闭。区域决定弹幕层占屏高度。
    var danmakuArea by remember { mutableStateOf(org.moontechlab.selenetv.service.AppDataService.getDanmakuAreaSync()) }
    // 上次非 off 区域：弹幕「开关」一键开启时恢复到此（记忆用户偏好）。
    var danmakuLastArea by remember { mutableStateOf(org.moontechlab.selenetv.service.AppDataService.getDanmakuLastAreaSync()) }
    val danmakuEnabled = danmakuActive && danmakuArea != "off"   // 真正上屏：模式开 且 区域非 off
    var danmakuMatches by remember {
        mutableStateOf<List<org.moontechlab.selenetv.service.DanmakuService.SourceMatch>>(emptyList())
    }
    var selectedDanmakuKey by remember { mutableStateOf<String?>(null) }
    // 每集重建：key → 该源已拉取的弹幕列表
    val danmakuCommentsByKey = remember(currentEpisode) {
        androidx.compose.runtime.mutableStateMapOf<String, List<org.moontechlab.selenetv.model.DanmakuComment>>()
    }
    // 每集重建：源 key → 该源当前生效剧集 mediaId（默认最匹配；用户可在二级菜单改用其它候选）
    val danmakuActiveMediaByKey = remember(currentEpisode) {
        androidx.compose.runtime.mutableStateMapOf<String, String>()
    }
    // 每集重建：分片滑动加载状态——源 key → 已加载块下标集合 / 去重键集合（跟随播放进度连续加载相邻块）
    val danmakuLoadedChunks = remember(currentEpisode) { mutableMapOf<String, MutableSet<Int>>() }
    val danmakuSeen = remember(currentEpisode) { mutableMapOf<String, HashSet<Long>>() }
    // 每集重建：一键统计填充——"源key|mediaId" → 该段抓到的条数（仅统计，不影响渲染源）
    val danmakuCandidateCounts = remember(currentEpisode) {
        androidx.compose.runtime.mutableStateMapOf<String, Int>()
    }
    val danmakuComments = danmakuCommentsByKey[selectedDanmakuKey] ?: emptyList()
    // 弹幕渲染设置（不透明度/速度/字号/密度/防重叠）；弹窗内调，实时应用 + 持久化。
    var danmakuSettings by remember {
        mutableStateOf(org.moontechlab.selenetv.service.AppDataService.getDanmakuRenderSettingsSync())
    }
    // 打开弹窗前是否在播放——关闭弹窗时据此恢复播放。
    var danmakuWasPlaying by remember { mutableStateOf(false) }
    // 弹幕统一菜单（区域 + 源）开合状态。
    var danmakuMenuOpen by remember { mutableStateOf(false) }
    // 弹窗切匹配的硬清屏信号：自增一次 → DanmakuOverlay 清空在屏弹幕（仅切匹配清，切集/关弹窗不清）。
    var danmakuClearTick by remember { mutableIntStateOf(0) }

    fun wake() { controlsVisible = true; interactionTick++ }

    // 统一保存入口：仅在本源成功起播过（hasStarted）时才落记录——死链/未起播不存。
    fun saveProgress(force: Boolean) {
        if (!controller.hasStarted) return
        val src = launch.sources.firstOrNull { sourceKey(it) == currentSourceKey } ?: launch.selectedSource
        val dur = if (controller.durationMs > 0) controller.durationMs else launch.durationMs
        src?.let {
            reporter.save(
                it,
                launch.title,
                currentEpisode,
                controller.positionMs,
                dur,
                force = force,
                // 历史回查用采集站自己的标题：记录里的 title 是 hero（豆瓣）标题，
                //   拿它去搜采集站会因别名差异 0 命中（详见 PlayProgress.buildRecord 注释）。
                searchTitle = it.title,
            )
        }
    }

    fun togglePlay() {
        // 即将从「播放」切到「暂停」时强制保存一次（spec：暂停为保存时机）
        if (controller.isPlaying) saveProgress(force = true)
        controller.togglePlay(); flashTick++; wake()
    }
    fun openPanel() { controlsVisible = true; panelTab = if (controller.error != null) PanelTab.Diagnostic else PanelTab.Detail; panelOpen = true }
    fun openDiagnostic() { controlsVisible = true; panelTab = PanelTab.Diagnostic; panelOpen = true }

    // 优选测速:并发测速 → 实时按分重排面板 sources → 每源出分;完成「只重排不切源」(不动 currentSourceKey)。
    val startSpeedTest: () -> Unit = handler@{
        if (speedTesting) return@handler
        val testable = sources.filter { org.moontechlab.selenetv.service.SpeedTestService.testUrl(it) != null }
        if (testable.isEmpty()) return@handler
        val seed = testable.associate {
            sourceKey(it) to org.moontechlab.selenetv.model.SourceSpeed(org.moontechlab.selenetv.model.SpeedTestState.TESTING)
        }
        speedResults = seed
        speedTesting = true
        speedTestJob = scope.launch {
            val jobScope = this
            val acc = java.util.concurrent.ConcurrentHashMap(seed)
            try {
                org.moontechlab.selenetv.service.SpeedTestService.testAll(testable) { key, result ->
                    acc[key] = result
                    jobScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                        val snap = HashMap(acc)
                        val maxSpeed = org.moontechlab.selenetv.service.SpeedTestService.maxSpeed(snap.values)
                        sources = sources.sortedByDescending {
                            org.moontechlab.selenetv.service.SpeedTestService.rank(snap[sourceKey(it)], maxSpeed)
                        }
                        speedResults = snap
                    }
                }
                val maxSpeed = org.moontechlab.selenetv.service.SpeedTestService.maxSpeed(acc.values)
                sources = sources.sortedByDescending {
                    org.moontechlab.selenetv.service.SpeedTestService.rank(acc[sourceKey(it)], maxSpeed)
                }
                speedResults = HashMap(acc)
                speedTesting = false
            } catch (e: kotlinx.coroutines.CancellationException) {
                speedResults = HashMap(acc.filterValues { it.state != org.moontechlab.selenetv.model.SpeedTestState.TESTING })
                speedTesting = false
                throw e
            }
        }
    }
    val stopSpeedTest: () -> Unit = { speedTestJob?.cancel() }

    // 该 source+id 的播放记录（用于逐集续看：记录的 index 与目标集吻合时恢复其位置）
    var sourceRecord by remember { mutableStateOf<org.moontechlab.selenetv.model.PlayRecord?>(null) }
    LaunchedEffect(currentSourceKey) {
        val src = launch.sources.firstOrNull { sourceKey(it) == currentSourceKey } ?: launch.selectedSource
        sourceRecord = if (src != null) {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    org.moontechlab.selenetv.data.Repositories.userData().getPlayRecords()["${src.source}+${src.id}"]
                }
            } catch (_: Exception) { null }
        } else null
    }

    // 目标集的续看起点（毫秒）：记录 index 命中该集才用，否则 0
    fun resumeForEpisode(index: Int): Long {
        val rec = sourceRecord ?: return 0L
        return if (rec.index - 1 == index) rec.playTime * 1000 else 0L
    }

    // v2.7.98: 「播完弹出下一季/推荐海报」整套状态与预拉取已删除（用户要求去掉该浮层）。
    var playEpisodeJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var dramaAutoRetryCount by remember { mutableIntStateOf(0) }

    // v2.9.36 播放失败自动换源：记录本会话失败过的源 key，自动切换时跳过，防止两个坏源来回死循环。
    // 会话级：进播放页重建，离开页面丢弃。手动测速（面板「优选测速」）重排 sources 后，
    // 自动换源顺序即为速度序——「最快的源优先」由测速排序供给，这里只消费顺序。
    val failedSourceKeys = remember { mutableStateListOf<String>() }

    // 载入指定集；startMs 为续播位置（切集默认 0，进入时用 launch.startPositionMs）
    fun playEpisode(index: Int, startMs: Long) {
        playEpisodeJob?.cancel()
        controller.pause()
        controller.clearError()

        val src = launch.sources.firstOrNull { sourceKey(it) == currentSourceKey } ?: launch.selectedSource
        val isShort = src?.source == "hongguo" || src?.source == "shortdrama" || src?.sourceName?.contains("精品短剧") == true || src?.typeName == "短剧" || isShortDrama
        val raw = src?.episodes?.getOrNull(index) ?: run {
            if (!isShort) return
            (index + 1).toString()
        }
        // 起播位置保护：短剧 > 10 分钟或临近片尾（剩余不足 3 秒）均安全归零从头播放，杜绝越界黑屏或开播秒跳下一集
        val rawSafeStartMs = if (isShort && startMs > 10 * 60 * 1000L) 0L else startMs
        val knownDur = if (controller.durationMs > 0L) controller.durationMs else launch.durationMs
        val safeStartMs = if (rawSafeStartMs > 0L && knownDur > 5000L && rawSafeStartMs >= knownDur - 3000L) 0L else rawSafeStartMs
        playEpisodeJob = scope.launch {
            if (isShort || src?.source == "hongguo" || src?.source == "shortdrama" || src?.sourceName?.contains("精品短剧") == true || src?.typeName == "短剧") {
                // 机顶盒待机断 WiFi 唤醒保护：若检测到当前 WiFi 正在重连中，轻量等待网络就绪后再请求，严禁断网期盲目刷接口
                val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                var waitedNetwork = false
                for (w in 0 until 16) {
                    val activeNet = cm?.activeNetworkInfo
                    if (activeNet != null && activeNet.isConnected) break
                    waitedNetwork = true
                    kotlinx.coroutines.delay(500)
                }
                if (waitedNetwork) {
                    org.moontechlab.selenetv.hongguo.HongguoStreamResolver.evictConnections()
                    org.moontechlab.selenetv.service.MediaHttp.evictConnections()
                }

                // 短剧专属直解：精准调用单集专属直链解析通道 (支持 1080P/720P/480P 超清直出 + CENC 硬件解密)
                val seriesId = src?.id ?: ""
                var resolvedUrl = ""
                var decryptionKey = ""
                var vid = ""
                org.moontechlab.selenetv.hongguo.HongguoDiagnostic.setContext(launch.title, index + 1, vid)

                // 分集 vid 解析（带网络抖动自愈重试）
                for (vAttempt in 0..1) {
                    try {
                        vid = if (raw.length > 10 && raw.matches(Regex("[0-9]+"))) {
                            raw
                        } else {
                            val vids = withContext(Dispatchers.IO) {
                                org.moontechlab.selenetv.hongguo.HongguoStreamResolver.fetchEpisodeVids(seriesId)
                            }
                            vids.getOrNull(index) ?: ""
                        }
                        if (vid.isNotEmpty()) {
                            org.moontechlab.selenetv.hongguo.HongguoDiagnostic.setContext(launch.title, index + 1, vid)
                            break
                        }
                        // v2.7.100: 序号越界说明手里的分集列表是残的（上游搜索接口只给前 3 集预览 vid）。
                        //   清掉缓存再拉一次全量，否则第 4 集起永远取不到 vid —— 表现为「只能播前三集」。
                        if (vAttempt == 0) {
                            android.util.Log.w("PlayerScreen", "短剧第 ${index + 1} 集 vid 缺失（列表仅 N 条），清分集缓存重拉")
                            withContext(Dispatchers.IO) {
                                org.moontechlab.selenetv.hongguo.HongguoStreamResolver.invalidateEpisodeVids(seriesId)
                            }
                        }
                    } catch (e: Exception) {
                        android.util.Log.w("PlayerScreen", "获取短剧 vid 异常 (attempt $vAttempt): ${e.message}")
                        if (vAttempt == 0) kotlinx.coroutines.delay(300)
                    }
                }

                // 100% 对齐 1736608552/hongguo-tv 与手机端生产架构：优先通过本地 HTTP 回环服务输出纯明文 MP4 流
                if (vid.isNotEmpty()) {
                    // v2.7.98: 上限取用户上次选的档位（默认 1080），换集也沿用同一清晰度
                    val maxQ = preferredQualityPx
                    val repoInstance = org.moontechlab.selenetv.hongguo.ContentRepository()
                    val preResolved = pendingPreResolvedStream?.takeIf { it.first == index }
                    var streamInfo: org.moontechlab.selenetv.hongguo.StreamInfo? = preResolved?.third
                    // 本集可选档位：一次 resolve 就带回全部直链，切档无需再签名
                    var resolvedQualities: List<QualityOption> = if (preResolved != null) qualityOptions else emptyList()
                    if (preResolved != null) {
                        pendingPreResolvedStream = null
                    } else {
                        // 换集时才清空上一集残留的档位，避免胶囊显示错档；
                        // 同一集的静默重试要保留旧档位（见下方 merge），
                        // 否则一次线路抖动 + 单档重试就把 720/540/480/360 全吃掉。
                        if (qualityOptionsEpisode != index) {
                            qualityOptions = emptyList()
                        }
                        currentQualityLabel = ""
                        for (rAttempt in 0..1) {
                            try {
                                val pair = withContext(Dispatchers.IO) {
                                    val resolved = org.moontechlab.selenetv.hongguo.HongguoStreamResolver.resolve(vid, maxQuality = maxQ, seriesId = seriesId)
                                    val streamUrl = resolved["url"] as? String ?: ""
                                    val keyHex = resolved["decryptionKey"] as? String ?: ""
                                    val keyBytes = if (keyHex.length == 32) {
                                        keyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                                    } else null
                                    val quality = resolved["quality"] as? String ?: "${maxQ}P"
                                    val needsSoft = resolved["needsSoftwareDecode"] as? Boolean ?: false
                                    val options = qualityOptionsFromResolved(resolved)
                                    val info = if (streamUrl.isNotBlank()) {
                                        org.moontechlab.selenetv.hongguo.StreamInfo(streamUrl, keyBytes, quality, needsSoft)
                                    } else {
                                        repoInstance.stream(vid, maxQuality = maxQ)
                                    }
                                    info to options
                                }
                                streamInfo = pair.first
                                resolvedQualities = if (pair.second.isNotEmpty()) {
                                    pair.second
                                } else {
                                    // 走 ContentRepository 兜底时没有 multiMap，就只给当前这一档
                                    listOf(
                                        QualityOption(
                                            label = pair.first.quality,
                                            url = pair.first.url,
                                            keyBytes = pair.first.key,
                                            needsSoft = pair.first.needsSoftwareDecode,
                                            qualityPx = pair.first.quality.removeSuffix("P").toIntOrNull() ?: 0,
                                        )
                                    )
                                }
                                break
                            } catch (e: Exception) {
                                android.util.Log.w("PlayerScreen", "短剧取流异常 (attempt $rAttempt): ${e.message}")
                                if (rAttempt == 0) {
                                    org.moontechlab.selenetv.hongguo.HongguoStreamResolver.evictConnections()
                                    kotlinx.coroutines.delay(400)
                                }
                            }
                        }
                    }

                    if (streamInfo != null) {
                        // 记录本集可选档位与当前档位，控制条「清晰度」胶囊读这两个值。
                        // 同集重试时把旧档位并回来：新一档先到先得，旧档位只在缺档时补位，
                        // 这样「线路2 报错 → 自动重试 → 上游只回 1 档」不会把 720/540/480/360 全吃掉。
                        qualityOptions = if (qualityOptionsEpisode == index) {
                            mergeQualityOptions(qualityOptions, resolvedQualities)
                        } else {
                            resolvedQualities
                        }
                        qualityOptionsEpisode = index
                        currentQualityLabel = streamInfo.quality
                        // 命中奇数非8对齐分辨率流（如 1924x1080）且当前仍在 ExoPlayer 硬解引擎上：
                        // 携带已解析的 streamInfo 零重复取流切换至 libmpv 纯软解引擎，彻底根除花屏！
                        if (streamInfo.needsSoftwareDecode && !useMpvSoftEngine && isMpvAvailable()) {
                            android.util.Log.w("PlayerScreen", "短剧第 ${index + 1} 集命中奇数分辨率流，免重复取流自动切换 libmpv 软解引擎")
                            pendingPreResolvedStream = Triple(index, safeStartMs, streamInfo)
                            forceMpvSoftForOddStream = true
                            return@launch
                        }
                        val keyHex = streamInfo.key?.joinToString("") { "%02x".format(it.toInt() and 0xff) } ?: ""
                        val dramaHeaders = mapOf(
                            "User-Agent" to org.moontechlab.selenetv.hongguo.VendorConstants.VIDEO_UA,
                            "Referer" to "https://novel.snssdk.com/"
                        )

                        // 优先策略 1 (100% 对齐标杆仓库与手机端): 本地 HTTP 回环解密代理流 (输出纯明文标准 MP4，彻底根除海信电视自定义 DataSource 卡 00:00 黑屏死锁)
                        try {
                            val localPlayUrl = withContext(Dispatchers.IO) {
                                org.moontechlab.selenetv.hongguo.HongguoLocalServer.instance.getPlayUrl(streamInfo, repoInstance.http, eagerWarm = true)
                            }
                            if (localPlayUrl.startsWith("http://127.0.0.1")) {
                                dramaAutoRetryCount = 0
                                controller.load(localPlayUrl, safeStartMs, decryptionKey = "", headers = emptyMap())
                                return@launch
                            }
                        } catch (eLocal: Exception) {
                            android.util.Log.w("PlayerScreen", "本地回环代理流异常，降级至内存 Range 硬解: ${eLocal.message}")
                        }

                        // 降级策略 2: 纯内存 Range 分段硬解直喂 ExoPlayer (带 4.5s 首帧渲染看门狗保护)
                        try {
                            val remote = withContext(Dispatchers.IO) {
                                org.moontechlab.selenetv.hongguo.RemoteVideo(repoInstance.http, streamInfo).prepare()
                            }
                            dramaAutoRetryCount = 0
                            controller.loadRemoteVideo(remote, safeStartMs, playWhenReady = true)
                            return@launch
                        } catch (e: Exception) {
                            android.util.Log.w("PlayerScreen", "RemoteVideo 内存硬解受阻，降级至原生管道: ${e.message}")
                        }

                        // 降级策略 3: ExoPlayer 原生流直接播放 (搭载 16 字节正片解密密钥与鉴权头)
                        dramaAutoRetryCount = 0
                        controller.load(streamInfo.url, safeStartMs, decryptionKey = keyHex, headers = dramaHeaders)
                        return@launch
                    }
                }

                if (resolvedUrl.isNotEmpty() && (resolvedUrl.startsWith("http://") || resolvedUrl.startsWith("https://"))) {
                    dramaAutoRetryCount = 0
                    val dramaHeaders = mapOf(
                        "User-Agent" to org.moontechlab.selenetv.hongguo.VendorConstants.VIDEO_UA,
                        "Referer" to "https://novel.snssdk.com/"
                    )
                    controller.load(resolvedUrl, safeStartMs, decryptionKey = decryptionKey, headers = dramaHeaders)
                    return@launch
                } else {
                    android.util.Log.w("PlayerScreen", "短剧第 ${index + 1} 集解析未获取到有效直链，启动平滑自愈...")
                    withContext(Dispatchers.Main) {
                        org.moontechlab.selenetv.ui.MoonToast.show("短剧视频流连接中，请稍候...")
                    }
                    // 延迟后自动自愈重试一次当前集
                    kotlinx.coroutines.delay(1000)
                    if (dramaAutoRetryCount < 3) {
                        dramaAutoRetryCount++
                        playEpisode(index, safeStartMs)
                    }
                    return@launch
                }
            }

            // v2.7.98: 非短剧源没有多档流，清掉短剧残留的清晰度状态
            qualityOptions = emptyList()
            currentQualityLabel = ""
            qualityOptionsEpisode = -1

            // v2.7.81: 网页播放页 → 真实流地址 解析
            //   采集站分集地址里有大量「网页播放页」（/play/xxx、/share/xxx），
            //   返回 text/html。ExoPlayer 直接加载会报
            //   ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED(3003) →「此源播放失败」。
            //   手机端由 M3U8Service._resolveSharePage 兜住，TV 端此前缺这一层。
            val resolvedStream = org.moontechlab.selenetv.service.StreamUrlResolver.resolve(raw)
            org.moontechlab.selenetv.hongguo.HongguoDiagnostic.log(
                "INFO", "player", "RESOLVE_STREAM",
                "解析途径=${resolvedStream.via} url=${resolvedStream.url.take(90)}..."
            )

            val proxy = org.moontechlab.selenetv.service.AppDataService.getM3u8ProxyUrl()
            val playUrl = if (proxy.isNotBlank()) {
                PlayProgress.buildPlayUrl(resolvedStream.url, proxy)
            } else {
                org.moontechlab.selenetv.proxy.FastStreamProxy.getProxyUrl(resolvedStream.url)
            }
            controller.load(playUrl, safeStartMs)
        }
    }

    /**
     * v2.7.98: 短剧清晰度热切换。
     *
     * 档位地址来自本集 resolve 时缓存的 multiMap（[qualityOptions]），所以：
     *   - 不走网络重新签名，秒切；
     *   - 保持当前播放位置，不回到 0；
     *   - 加密档位仍走本地回环代理（getPlayUrl），非加密档位直接喂直链；
     *   - 选中档位写进 preferredQualityPx，下一集 resolve 时按这个上限取档。
     * 非短剧源没有多档（源站只给一条流），控制条不会显示这个胶囊。
     */
    fun switchQuality(label: String) {
        qualityPopupOpen = false
        val opt = qualityOptions.firstOrNull { it.label == label } ?: return
        if (label == currentQualityLabel) return
        val resumeMs = controller.positionMs.coerceAtLeast(0L)
        if (opt.qualityPx > 0) preferredQualityPx = opt.qualityPx

        // v2.8.21: 修 v2.7.98 遗留 —— 切档路径漏了引擎判定。
        //   起播路径（playEpisode 里 needsSoftwareDecode 那段）遇到奇数非 8 对齐分辨率会切 libmpv
        //   纯软解防花屏；但热切档原来只是把 needsSoft 塞进 StreamInfo 就喂给当前 controller，
        //   等于这条保护在切档时完全不生效。一旦从 720P 切到 1.3M/1924x1080 这类档位，硬解直接花屏。
        //   做法与「解码模式按钮」「onNeedMpvSoftwareFallback」保持一致：置引擎标记 + 记录续播位置，
        //   重组后由 LaunchedEffect(controller) 消费 pendingReloadAfterEngineSwitch 重载；
        //   playEpisode 按 preferredQualityPx 重新取档，所以位置与档位都能续上。
        if (opt.needsSoft && !useMpvSoftEngine && isMpvAvailable()) {
            pendingReloadAfterEngineSwitch = currentEpisode to resumeMs
            forceMpvSoftForOddStream = true
            currentQualityLabel = opt.label
            org.moontechlab.selenetv.ui.MoonToast.show("${opt.label} 需纯软解，已切换 libmpv 防花屏")
            return
        }

        // 反向对称处理：从奇数分辨率档切回普通档时，若软解只是「为奇数流临时开的」
        //   （用户自己没在解码按钮里选软解），顺手退回硬解，别让整部片长期跑在软解上。
        if (!opt.needsSoft && forceMpvSoftForOddStream &&
            currentDecodeModeState != org.moontechlab.selenetv.service.AppDataService.DecodeMode.SOFTWARE
        ) {
            pendingReloadAfterEngineSwitch = currentEpisode to resumeMs
            forceMpvSoftForOddStream = false
            currentQualityLabel = opt.label
            org.moontechlab.selenetv.ui.MoonToast.show("已切回硬解")
            return
        }

        scope.launch {
            try {
                val streamInfo = org.moontechlab.selenetv.hongguo.StreamInfo(
                    url = opt.url,
                    key = opt.keyBytes,
                    quality = opt.label,
                    needsSoftwareDecode = opt.needsSoft,
                )
                val repoInstance = org.moontechlab.selenetv.hongguo.ContentRepository()
                val localPlayUrl = withContext(Dispatchers.IO) {
                    org.moontechlab.selenetv.hongguo.HongguoLocalServer.instance
                        .getPlayUrl(streamInfo, repoInstance.http, eagerWarm = true)
                }
                if (localPlayUrl.startsWith("http://127.0.0.1")) {
                    controller.load(localPlayUrl, resumeMs, decryptionKey = "", headers = emptyMap())
                } else {
                    val keyHex = opt.keyBytes?.joinToString("") { "%02x".format(it.toInt() and 0xff) } ?: ""
                    controller.load(
                        opt.url,
                        resumeMs,
                        decryptionKey = keyHex,
                        headers = mapOf(
                            "User-Agent" to org.moontechlab.selenetv.hongguo.VendorConstants.VIDEO_UA,
                            "Referer" to "https://novel.snssdk.com/",
                        ),
                    )
                }
                currentQualityLabel = opt.label
                org.moontechlab.selenetv.ui.MoonToast.show("已切换到 ${opt.label}")
            } catch (e: Exception) {
                android.util.Log.w("PlayerScreen", "切换清晰度失败: ${e.message}")
                org.moontechlab.selenetv.ui.MoonToast.show("切换清晰度失败，请重试")
            }
        }
    }

    fun goNext() {
        if (hasNext) {
            saveProgress(force = true)
            reporter.resetThrottle()
            currentEpisode++
            panelOpen = false
            controller.pause()
            controller.clearError()
            playEpisode(currentEpisode, 0)
            wake()
        }
    }

    // 最后一集或电影播放完成
    // v2.7.98: 播完不再弹「下一季 / 推荐」海报浮层（用户要求去掉）。
    //   有下一集就照旧连播，最后一集则停在片尾。
    fun onPlayCompleted() {
        if (hasNext) {
            goNext()
        }
    }

    val scrubberFocus = remember { FocusRequester() }
    val panelTabFocus = remember { FocusRequester() }
    val speedPillFocus = remember { FocusRequester() }
    val aspectPillFocus = remember { FocusRequester() }
    val decodePillFocus = remember { FocusRequester() }
    val danmakuPillFocus = remember { FocusRequester() }   // 弹幕开关段（主）
    val danmakuGearFocus = remember { FocusRequester() }   // 弹幕齿轮段（进设置）
    val skipFocus = remember { FocusRequester() }
    var skipFocused by remember { mutableStateOf(false) }
    // 焦点是否落在按钮行（弹幕/比例/倍速 等 pill）：为真时抑制 OSD 自动隐藏，避免操作途中控制条消失。
    var controlsRowHasFocus by remember { mutableStateOf(false) }

    // 首帧载入起播集 & 引擎切换（ExoPlayer <-> libmpv 软解）后无缝续播当前集
    LaunchedEffect(controller) {
        val pre = pendingPreResolvedStream
        val pendingReload = pendingReloadAfterEngineSwitch
        if (pre != null) {
            playEpisode(pre.first, pre.second)
        } else if (pendingReload != null) {
            pendingReloadAfterEngineSwitch = null
            playEpisode(pendingReload.first, pendingReload.second)
        } else if (!initialLoadDispatched) {
            initialLoadDispatched = true
            playEpisode(currentEpisode, launch.startPositionMs.coerceAtLeast(0))
        }
    }

    // 周期把播放器后端位置同步到 State
    LaunchedEffect(controller) {
        while (true) {
            controller.syncProgress()
            kotlinx.coroutines.delay(500)
        }
    }
    // 每集拉取跳过段（best-effort，失败空列表）
    LaunchedEffect(currentEpisode, currentSourceKey, launch.tmdbRef) {
        val ref = launch.tmdbRef
        segments = if (ref == null) emptyList()
        else runCatching {
            org.moontechlab.selenetv.service.IntroSkipService.fetchSegments(
                ref,
                currentEpisode + 1,
                org.moontechlab.selenetv.service.DoubanCacheService.getInstance(context),
            )
        }.getOrDefault(emptyList())
    }
    // 加载某源「当前播放进度附近」尚未加载的分块（当前块 + 下一块），增量并入累积列表（去重）。
    suspend fun loadNearChunks(key: String) {
        val m = danmakuMatches.firstOrNull { it.key == key } ?: return
        val mediaId = danmakuActiveMediaByKey[key] ?: m.activeMediaId
        val cur = org.moontechlab.selenetv.service.DanmakuService.chunkOf((controller.positionMs / 1000).toInt())
        val loaded = danmakuLoadedChunks.getOrPut(key) { mutableSetOf() }
        val seen = danmakuSeen.getOrPut(key) { HashSet() }
        for (c in intArrayOf(cur, cur + 1)) {
            if (c < 0 || !loaded.add(c)) continue   // add 返回 false = 已加载，跳过
            val win = runCatching {
                org.moontechlab.selenetv.service.DanmakuService.fetchChunk(context, key, mediaId, currentEpisode + 1, c)
            }.getOrDefault(emptyList())
            if (win.isEmpty()) continue
            val acc = (danmakuCommentsByKey[key] ?: emptyList()).toMutableList()
            for (cm in win) if (seen.add(cm.timeMs * 31 + cm.content.hashCode().toLong())) acc.add(cm)
            danmakuCommentsByKey[key] = acc
        }
    }
    // 统计各源各候选「当前块」条数（源间并发、源内串行），填充 danmakuCandidateCounts。仅统计，不改选中源/生效剧集。
    suspend fun countAllSources() {
        val ep = currentEpisode + 1
        val chunk = org.moontechlab.selenetv.service.DanmakuService.chunkOf((controller.positionMs / 1000).toInt())
        coroutineScope {
            danmakuMatches.map { m ->
                async {   // 源间并发
                    for (cand in m.candidates) {   // 源内串行
                        val n = runCatching {
                            org.moontechlab.selenetv.service.DanmakuService.fetchChunk(context, m.key, cand.mediaId, ep, chunk)
                        }.getOrDefault(emptyList()).size
                        danmakuCandidateCounts["${m.key}|${cand.mediaId}"] = n
                    }
                }
            }.awaitAll()
        }
    }
    // 每集：并发跑 search 得命中源（轻量），自动模式按弹幕量选源（统计各源后取最多）；
    // 分片源弹幕**跟随播放进度连续加载附近分块**（不再一次性拉全集）。不依赖 currentSourceKey——弹幕认的是剧名。
    LaunchedEffect(currentEpisode, danmakuActive) {
        if (!danmakuActive) {   // 模式 off：完全不请求，不留任何状态
            danmakuMatches = emptyList()
            selectedDanmakuKey = null
            danmakuCommentsByKey.clear(); danmakuActiveMediaByKey.clear()
            danmakuLoadedChunks.clear(); danmakuSeen.clear()
            return@LaunchedEffect
        }
        val baseMatches = runCatching {
            org.moontechlab.selenetv.service.DanmakuService.probe(context, launch.title)
        }.getOrDefault(emptyList())

        // 短剧专属直通：直接绑定当前播放的红果短剧官方 ID 与剧名，置顶首选
        val dramaSrc = launch.sources.firstOrNull { it.source == "hongguo" || it.source == "shortdrama" } ?: launch.selectedSource
        val matches = if (isShortDrama && dramaSrc != null && dramaSrc.id.isNotEmpty()) {
            val cleanDramaId = dramaSrc.id.trim().removePrefix("hongguo:").trim()
            val shortDramaMatch = org.moontechlab.selenetv.service.DanmakuService.SourceMatch(
                key = "hongguo",
                display = "红果短剧",
                candidates = listOf(org.moontechlab.selenetv.service.DanmakuService.Candidate(cleanDramaId, launch.title, 10000)),
                activeMediaId = cleanDramaId
            )
            listOf(shortDramaMatch) + baseMatches.filterNot { it.key == "hongguo" }
        } else {
            baseMatches
        }

        danmakuMatches = matches
        matches.forEach { danmakuActiveMediaByKey[it.key] = it.activeMediaId }
        if (matches.isEmpty()) {
            selectedDanmakuKey = null
        } else if (danmakuMode != "auto") {
            // 手动模式：probe 完不自动选源（与爱奇艺、腾讯等所有源一致，需用户手动选择弹幕源才开始播放）；
            // 若用户在播放页已手动选过源，在新一集仍命中则保持选中并续上新集分块。
            val prev = selectedDanmakuKey
            if (prev != null && matches.any { it.key == prev }) {
                selectedDanmakuKey = prev
                loadNearChunks(prev)
            } else {
                selectedDanmakuKey = null
            }
        } else {
            // 自动：先统计各源各候选「当前块」条数，再选**弹幕最多**的源+剧集（全 0 则回落标题匹配分最高的首源）。
            countAllSources()
            val best = matches
                .flatMap { m -> m.candidates.map { c -> Triple(m.key, c.mediaId, danmakuCandidateCounts["${m.key}|${c.mediaId}"] ?: 0) } }
                .maxByOrNull { it.third }
            if (best != null && best.third > 0) {
                danmakuActiveMediaByKey[best.first] = best.second
                selectedDanmakuKey = best.first
                loadNearChunks(best.first)
            } else {
                selectedDanmakuKey = matches.first().key
            }
        }
        // 持续加载：跟随播放进度，定时补齐当前选中源进度附近的分块（手动模式下选中前为空，不拉）。
        while (isActive) {
            kotlinx.coroutines.delay(4000)
            selectedDanmakuKey?.let { loadNearChunks(it) }
        }
    }
    // 切换弹幕源：清屏（切匹配必清）→ 选中并立即加载该源进度附近分块（持续加载循环随后接管）。
    fun selectDanmakuSource(key: String) {
        danmakuClearTick++
        selectedDanmakuKey = key
        scope.launch { loadNearChunks(key) }
    }
    // 二级菜单换剧集：改该源生效候选 → 清该源已加载/累积 → 清屏（切匹配必清）→ 选中并立即加载附近分块。
    fun selectDanmakuCandidate(key: String, mediaId: String) {
        danmakuActiveMediaByKey[key] = mediaId
        danmakuLoadedChunks.remove(key); danmakuSeen.remove(key); danmakuCommentsByKey.remove(key)
        danmakuClearTick++
        selectedDanmakuKey = key
        scope.launch { loadNearChunks(key) }
    }
    // 10s 定时保存
    LaunchedEffect(currentEpisode, currentSourceKey) {
        while (true) {
            kotlinx.coroutines.delay(10_000)
            saveProgress(force = false)
        }
    }

    // 自动切集防抖与去重锁，彻底根除偶发不切集与重入死锁
    var autoSwitchedEpisode by remember { mutableIntStateOf(-1) }
    var lastEpisodeSwitchTimeMs by remember { mutableLongStateOf(0L) }

    fun triggerAutoNext() {
        val now = System.currentTimeMillis()
        if (now - lastEpisodeSwitchTimeMs < 2500L) return
        if (autoSwitchedEpisode == currentEpisode) return
        autoSwitchedEpisode = currentEpisode
        lastEpisodeSwitchTimeMs = now
        if (hasNext) goNext() else onPlayCompleted()
    }

    // 播放自然结束 → 自动下一集 + ExoPlayer 运行期检测到奇数分辨率时即时切 libmpv 软解
    DisposableEffect(controller, currentEpisode, currentSourceKey, hasNext) {
        controller.onEnded = {
            triggerAutoNext()
        }
        val exoCtl = controller as? PlayerController
        exoCtl?.onNeedMpvSoftwareFallback = {
            if (!useMpvSoftEngine && isMpvAvailable()) {
                val resumeAt = controller.positionMs.coerceAtLeast(0L)
                pendingReloadAfterEngineSwitch = currentEpisode to resumeAt
                forceMpvSoftForOddStream = true
                org.moontechlab.selenetv.ui.MoonToast.show("检测到特殊分辨率片源，已自动切换纯软解防花屏")
            }
        }
        onDispose {
            controller.onEnded = {}
            exoCtl?.onNeedMpvSoftwareFallback = null
        }
    }

    // 双轨进度守卫：仅在播放器真实起播(hasStarted)且获取到真实片长(controller.durationMs > 3s)时才允许末尾 350ms 触发切集，
    // 彻底杜绝开播瞬间因 fallback 假片长或残留进度误触连播跳第 2 集
    LaunchedEffect(controller, currentEpisode, currentSourceKey, isPlaying) {
        while (true) {
            kotlinx.coroutines.delay(200)
            val realDur = controller.durationMs
            val realPos = controller.positionMs
            if (controller.hasStarted && controller.isPlaying && realDur > 3000L && realPos > 1500L) {
                val remainMs = realDur - realPos
                val endThresholdMs = if (isShortDrama) 350L else 400L
                if (remainMs in 0..endThresholdMs) {
                    triggerAutoNext()
                }
            }
        }
    }

    // 每次切换集数时，重置短剧报错自愈重试计数器
    LaunchedEffect(currentEpisode) {
        dramaAutoRetryCount = 0
    }

    // 播放出错：短剧原地自愈重试（v2.7.94 契约，不动），普通源自动换源
    LaunchedEffect(controller, controller.error) {
        val err = controller.error
        if (err != null) {
            val src = launch.sources.firstOrNull { sourceKey(it) == currentSourceKey } ?: launch.selectedSource
            val isShort = src?.source == "hongguo" || src?.source == "shortdrama" || src?.sourceName?.contains("精品短剧") == true || src?.typeName == "短剧" || isShortDrama
            if (isShort && dramaAutoRetryCount < 3) {
                dramaAutoRetryCount++
                android.util.Log.w("PlayerScreen", "短剧播放遇到偶发错误 [$err]，启动第 $dramaAutoRetryCount 次静默自愈重试...")
                controller.clearError()
                kotlinx.coroutines.delay(500L * dramaAutoRetryCount)
                playEpisode(currentEpisode, 0)
                return@LaunchedEffect
            }
            if (isShort) {
                // 短剧自愈次数用尽：维持原有弹面板行为
                controlsVisible = true
                panelTab = PanelTab.Sources
                panelOpen = true
                return@LaunchedEffect
            }
            // v2.9.36 普通源自动换源（用户要求「第一个源没资源就第二个第三个直到找到」）：
            // 记下失败源，按 sources 顺序找下一个没失败过的源自动切（手动优选测速后
            // 即为速度序，未测速时为订阅序）；优先选还能看到当前这一集的源，
            // 全部源都试过仍失败才弹换源面板交给用户手动选。短剧不进此分支。
            failedSourceKeys.add(currentSourceKey)
            val candidates = sources.filter { s ->
                val k = sourceKey(s)
                s.episodes.isNotEmpty() && k != currentSourceKey && !failedSourceKeys.contains(k)
            }
            val next = candidates.firstOrNull { currentEpisode <= it.episodes.lastIndex } ?: candidates.firstOrNull()
            if (next != null) {
                android.util.Log.w("PlayerScreen", "普通源播放失败 [$err]，自动换源 → ${next.sourceName}（已失败 ${failedSourceKeys.size} 个）")
                val oldSrc = launch.sources.firstOrNull { sourceKey(it) == currentSourceKey } ?: launch.selectedSource
                // 与 onPickSource 一致：切源删除旧源记录，避免同一内容残留多条续看
                oldSrc?.let { old ->
                    scope.launch {
                        try {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                org.moontechlab.selenetv.data.Repositories.userData().deletePlayRecord(old.source, old.id)
                            }
                        } catch (_: Exception) {}
                    }
                }
                controller.clearError()
                val newEpisode = currentEpisode.coerceIn(0, next.episodes.lastIndex)
                val carriedMs = controller.positionMs
                val startMs = if (newEpisode == currentEpisode) carriedMs else 0L
                currentSourceKey = sourceKey(next)
                currentEpisode = newEpisode
                org.moontechlab.selenetv.ui.MoonToast.show("此源播放失败，已自动切换到「${next.sourceName}」")
                playEpisode(newEpisode, startMs)
                return@LaunchedEffect
            }
            // 没有可自动切换的源 → 原行为：弹换源面板
            controlsVisible = true
            panelTab = PanelTab.Sources
            panelOpen = true
        }
    }

    // App 退到后台：强制保存 + 暂停播放；恢复前台(如电视睡眠唤醒)：清理僵尸连接 + 短剧断点智能自愈
    val lifecycleOwner = LocalLifecycleOwner.current
    var wasPausedByLifecycle by remember { mutableStateOf(false) }
    DisposableEffect(controller, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    wasPausedByLifecycle = controller.isPlaying || controller.isBuffering
                    saveProgress(force = true)
                    controller.pause()
                }
                Lifecycle.Event.ON_RESUME -> {
                    // 1. 重置短剧报错重试计数，使电视睡眠唤醒后拥有全新的自愈机会
                    dramaAutoRetryCount = 0
                    // 2. 清空休眠期间被底层网络中断的僵尸 Socket 连接
                    org.moontechlab.selenetv.hongguo.HongguoStreamResolver.evictConnections()
                    org.moontechlab.selenetv.service.MediaHttp.evictConnections()

                    val src = launch.sources.firstOrNull { sourceKey(it) == currentSourceKey } ?: launch.selectedSource
                    val isShort = src?.source == "hongguo" || src?.source == "shortdrama" || src?.sourceName?.contains("精品短剧") == true || src?.typeName == "短剧" || isShortDrama
                    if (isShort) {
                        // 短剧专属休眠唤醒自愈：若处于报错状态或在播放中被系统休眠打断，自动重新解析最新防盗链直链并从断点秒开续播
                        if (controller.error != null || wasPausedByLifecycle) {
                            android.util.Log.i("PlayerScreen", "电视睡眠唤醒，触发短剧断点自愈重载: 第 ${currentEpisode + 1} 集, 断点: ${positionMs}ms")
                            controller.clearError()
                            playEpisode(currentEpisode, positionMs)
                        } else {
                            controller.resumeOrPrepare()
                        }
                    } else {
                        controller.resumeOrPrepare()
                    }
                    wasPausedByLifecycle = false
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 退出 / 离开或引擎重建切换时释放旧播放器实例
    DisposableEffect(controller) {
        onDispose { controller.release() }
    }

    // 播放/缓冲期间保持屏幕常亮，防止机器进入休眠/屏保；暂停或离开播放页后恢复系统息屏超时
    val keepScreenOnView = LocalView.current
    val keepScreenOn = controller.isPlaying || controller.isBuffering
    DisposableEffect(keepScreenOn) {
        keepScreenOnView.keepScreenOn = keepScreenOn
        onDispose { keepScreenOnView.keepScreenOn = false }
    }

    // OSD 自动隐藏：播放中、面板未开、倍速弹窗未开、静止满 4s 即隐去
    // 隐藏时把焦点收回进度条——避免焦点遗留在 pill 等隐藏元素上，下次按键时唤起路径不可预测
    LaunchedEffect(controlsVisible, isPlaying, panelOpen, speedPopupOpen, aspectPopupOpen, danmakuMenuOpen, qualityPopupOpen, controlsRowHasFocus, interactionTick) {
        // 焦点在按钮行（pill）时不自动隐藏——用户正在操作，控制条应常驻。
        if (controlsVisible && isPlaying && !panelOpen && !speedPopupOpen && !aspectPopupOpen && !danmakuMenuOpen && !qualityPopupOpen && !controlsRowHasFocus) {
            kotlinx.coroutines.delay(AUTO_HIDE_MS)
            controlsVisible = false
            try { (if (activeSegment != null) skipFocus else scrubberFocus).requestFocus() } catch (_: Exception) {}
        }
    }

    // 控制条隐藏期间：段内→焦点借给跳过键，段外→还给进度条（重试以越过清焦延迟）
    LaunchedEffect(activeSegment != null, controlsVisible) {
        if (!controlsVisible) {
            val target = if (activeSegment != null) skipFocus else scrubberFocus
            repeat(5) {
                try { target.requestFocus() } catch (_: Exception) {}
                kotlinx.coroutines.delay(40)
            }
        } else if (activeSegment == null && skipFocused) {
            // 控制条可见时段刚结束：焦点仍滞留在已移出的跳过键上 → 显式还给进度条
            try { scrubberFocus.requestFocus() } catch (_: Exception) {}
        }
    }

    // 播放/暂停中央闪现
    LaunchedEffect(flashTick) {
        if (flashTick == 0) return@LaunchedEffect
        flashVisible = true
        kotlinx.coroutines.delay(650)
        flashVisible = false
    }

    // 挂载时把焦点落到进度条（覆盖层淡入期间需重试若干次；落定后用户接管，不再抢焦）
    LaunchedEffect(Unit) {
        repeat(8) {
            kotlinx.coroutines.delay(70)
            try { scrubberFocus.requestFocus() } catch (_: Exception) {}
        }
    }

    // 面板每次收起（BACK / 选集 / 换源 等任意路径）后，确定性把焦点交回进度条。
    // 防止「面板焦点项被移除→焦点孤立→下层详情内容抢焦」导致焦点穿透到覆盖层下方。
    LaunchedEffect(panelOpen) {
        if (panelOpen) return@LaunchedEffect
        repeat(6) {
            try { scrubberFocus.requestFocus() } catch (_: Exception) {}
            kotlinx.coroutines.delay(40)
        }
    }

    // 选集/换源 内容区按「上」：清焦已让焦点离开 Lazy 容器（落到进度条），此时进度条「收面板」被抑制；
    // 从容器外把焦点交回标签栏（重试以越过 clearFocus 的延迟清焦），落定后解除抑制。
    LaunchedEffect(routeContentUpToTab) {
        if (!routeContentUpToTab) return@LaunchedEffect
        var landed = false
        repeat(5) {
            kotlinx.coroutines.delay(16)
            if (!landed && runCatching { panelTabFocus.requestFocus() }.getOrDefault(false)) landed = true
        }
        routeContentUpToTab = false
    }

    // BACK 优先级（互斥）：① 面板开 → 收面板；② 控制条可见 → 仅隐藏控制条；
    // ③ 控制条已隐藏 → 二次确认退出（首按弹自绘提示，窗口内再按才退出）。
    var backExitArmed by remember { mutableStateOf(false) }
    LaunchedEffect(backExitArmed) {
        if (backExitArmed) {
            kotlinx.coroutines.delay(BACK_EXIT_WINDOW_MS)
            backExitArmed = false
        }
    }
    // 倍速/比例/弹幕弹窗自有 dismissOnBackPress（独立 Popup window），这里全线让位
    BackHandler(enabled = panelOpen && !speedPopupOpen && !aspectPopupOpen && !danmakuMenuOpen && !qualityPopupOpen) { panelOpen = false }
    BackHandler(enabled = !panelOpen && controlsVisible && !speedPopupOpen && !aspectPopupOpen && !danmakuMenuOpen && !qualityPopupOpen) { controlsVisible = false }
    BackHandler(enabled = !panelOpen && !controlsVisible && !speedPopupOpen && !aspectPopupOpen && !danmakuMenuOpen && !qualityPopupOpen) {
        if (backExitArmed) {
            saveProgress(force = true)
            onExit()
        } else {
            backExitArmed = true
        }
    }

    // 面板开合 / 控制条淡入淡出 / 压暗：全部改用手动 Animatable，并在 scaleFactor=1 的 MotionDurationScale 下驱动。
    // 原因：本页处于独立 Dialog 窗口（DetailScreen 用 Dialog 隔离焦点域，见 a54b86b），真机上该 Dialog 窗口会把
    // Compose 动画时长整体拉伸（同款 animateContentSize/tween 在 Activity 窗口的直播页正常、在本页极慢，暂停亦然），
    // 而默认动画走的是窗口自带的 MotionDurationScale。强制套用 scaleFactor=1 即可绕开拉伸，让开合恢复 280ms。
    val fixedMotionScale = remember {
        object : androidx.compose.ui.MotionDurationScale { override val scaleFactor: Float get() = 1f }
    }
    val panelReveal = remember { androidx.compose.animation.core.Animatable(0f) } // 0=收起 1=展开，替代 animateContentSize
    val dimAnim = remember { androidx.compose.animation.core.Animatable(0f) }
    val ctrlAlphaAnim = remember { androidx.compose.animation.core.Animatable(1f) }
    LaunchedEffect(panelOpen) {
        kotlinx.coroutines.withContext(fixedMotionScale) {
            kotlinx.coroutines.coroutineScope {
                launch { panelReveal.animateTo(if (panelOpen) 1f else 0f, tween(280)) }
                launch { dimAnim.animateTo(if (panelOpen) 0.5f else 0f, tween(280)) }
            }
        }
    }
    LaunchedEffect(controlsVisible) {
        kotlinx.coroutines.withContext(fixedMotionScale) {
            ctrlAlphaAnim.animateTo(if (controlsVisible) 1f else 0f, tween(if (controlsVisible) 220 else 280))
        }
    }
    // 跳过按钮的显隐淡入淡出：与控制条同理走 fixedMotionScale 手动 Animatable（Dialog 窗口会拉伸默认动画时长）。
    // 退场期间 activeSegment 已置空，故把上次的文案/段末位置记下来，撑住渲染直到 alpha 归零再消失。
    val skipAlphaAnim = remember { androidx.compose.animation.core.Animatable(0f) }
    var lastSkipLabel by remember { mutableStateOf("") }
    var lastSkipEndMs by remember { mutableStateOf(0L) }
    LaunchedEffect(activeSegment) {
        val s = activeSegment
        if (s != null) {
            lastSkipLabel = when (s.type) {
                org.moontechlab.selenetv.model.SkipType.INTRO -> "跳过片头"
                org.moontechlab.selenetv.model.SkipType.RECAP -> "跳过回顾"
                org.moontechlab.selenetv.model.SkipType.OUTRO -> "跳过片尾"
            }
            lastSkipEndMs = s.endMs
        }
    }
    LaunchedEffect(activeSegment != null) {
        kotlinx.coroutines.withContext(fixedMotionScale) {
            skipAlphaAnim.animateTo(if (activeSegment != null) 1f else 0f, tween(if (activeSegment != null) 220 else 200))
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            // 返回键自管（修复真机播放页 Dialog 返回失效，复刻 5021ed4 的 Activity 级方案）：
            // 真机上播放页 Compose 子树会吞掉 BACK 的 ACTION_DOWN，致 Dialog 窗口未 startTracking、
            // 抬起不触发 onBackPressed → 三个 BackHandler 全收不到（模拟器分发不同，复现不了）。
            // 故在此直接拦截：吞掉 DOWN，UP 时手动调 Dialog 的 onBackPressedDispatcher，仍由下方分层
            // BackHandler（收面板/隐控制条/二次确认退出）调度——绕开对 startTracking 的依赖。
            .onPreviewKeyEvent { e ->
                if (e.key != Key.Back) return@onPreviewKeyEvent false
                if (e.type == KeyEventType.KeyUp && !e.nativeKeyEvent.isCanceled) {
                    backDispatcher?.onBackPressed()
                }
                true
            }
            .focusGroup()
            // 焦点陷阱：禁止任何方向把焦点带出播放页覆盖层、穿透到下层详情内容
            .focusProperties { exit = { FocusRequester.Cancel } }
            // 车机触摸（v2.8.0）：手指点画面 ≈ 遥控器 OK 的语义——
            // 面板展开先收面板、控制条隐藏先唤出、控制条可见则播放/暂停。
            // 这个 pointerInput 只收 MotionEvent；按键永远不进这里，遥控器通路一行未改。
            .tvPointerInput(Unit) {
                detectTapGestures { offset ->
                    when {
                        // 面板展开：只有点在面板以外的画面区才收面板——
                        // 否则连点详情里的海报/简介文字都会误关面板。
                        panelOpen ->
                            if (offset.y < size.height - PanelHeight.toPx()) panelOpen = false
                        !controlsVisible -> wake()
                        else -> togglePlay()
                    }
                }
            },
    ) {

        androidx.compose.runtime.key(controller) {
            controller.VideoSurface(Modifier.fillMaxSize())
        }

        // 弹幕层：叠在画面之上、压暗/控制条之下。区域决定占屏高度（上对齐）：1/3 / 半屏 / 全屏。
        // 只要弹幕开启就常驻挂载（不再按 comments 是否为空卸载/重建）——避免每集开头空窗、切换间隙频繁
        // datasetKey 恒定不重建：切集（下一集）位置归零走引擎软跳转(seekTo 重定基)——已发射弹幕飞完、新集续上，不清屏；
        // 切匹配经 clearSignal 显式硬清屏；关弹窗经预览缓冲原样恢复。三类清/不清的归属都在引擎层处理。
        if (danmakuEnabled) {
            DanmakuOverlay(
                comments = danmakuComments,
                positionMs = positionMs,
                isPlaying = isPlaying,
                buffering = controller.isBuffering,
                speed = playbackSpeed,
                visible = danmakuEnabled,
                settings = danmakuSettings,
                previewMode = danmakuMenuOpen,
                datasetKey = Unit,
                // 显示区域改由引擎在内部按比例限制弹幕高度带；view 始终全屏，切区域不再 resize → 不闪动。
                areaFraction = danmakuAreaFraction(danmakuArea),
                clearSignal = danmakuClearTick,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .fillMaxHeight(),
            )
        }

        // 面板打开时压暗画面（手动 Animatable，scale=1，见上方说明）
        // ★ v2.9.23：压暗值必须由 panelOpen 兜底，不能只看 Animatable 的当前值。
        //   Animatable.animateTo 在协程被取消（快速开关面板 / 播放页在 Dialog 里被重组 /
        //   窗口暂停导致 withFrameNanos 停摆）时，会停在中间值不归位；这一层是全屏
        //   Color.Black.copy(alpha=dim)，一旦卡在 0.5，画面会**永久**暗一半 ——
        //   用户报的「播放画面偏黑、N1 盒子也一样」就是这个形态：UI 元素也跟着暗，
        //   因为它是画在 SurfaceView 之上的一层 Compose 遮罩，不是视频本身。
        //   锁上 panelOpen 之后，面板一关 alpha 立即归零，动画只负责过场。
        val dim = if (panelOpen) dimAnim.value else 0f
        if (dim > 0f) Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = dim)))

        PlayPauseFlash(visible = flashVisible, isPlaying = isPlaying)

        // 仅「载入新内容」（首播/切集/切源，hasStarted=false）时盖全屏月牙；
        // 拖进度/同片重缓冲（hasStarted=true）不遮挡画面，让用户看着原画面 seek。
        if (controller.isBuffering && !controller.hasStarted) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    // 比详情页全屏加载更轻的径向压暗：播放画面在后，短暂缓冲不喧宾夺主
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.25f),
                                Color.Black.copy(alpha = 0.50f),
                            ),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    org.moontechlab.selenetv.ui.MoonSpinner(size = 104.dp)
                    Text(
                        text = "正在缓冲",
                        color = Color.White.copy(alpha = 0.45f),
                        fontSize = 12.sp,
                        letterSpacing = 6.sp,
                    )
                }
            }
        } else if (controller.isBuffering) {
            // 拖进度 / 同片重缓冲（已起播）：仅居中一个轻量小月牙，不压暗、不遮挡画面，
            // 让用户看着原画面 seek，同时有「正在加载」的明确反馈。
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                org.moontechlab.selenetv.ui.MoonSpinner(size = 52.dp)
            }
        }
        if (controller.error != null && !controller.isPlaying) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xCC000000))
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Text(
                    text = if (isShortDrama) "短剧播放异常 · 按菜单键呼出面板查看【日记】" else "此源播放失败，请尝试换源",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.W600,
                )
            }
        }

        // ── 底部：控制条 + 上拉面板。面板出现时整列变高、底部对齐 → 把控制条上顶。 ──
        // ctrlAlpha：手动 Animatable，scale=1（见上方说明）。整列不再用 animateContentSize，
        // 改由面板容器高度按 panelReveal 逐帧伸缩，底部对齐使控制条随之上顶——同样走 scale=1 的驱动。
        // v2.9.23：同 dim 的处理 —— 控制条 alpha 也由 controlsVisible 兜底，
        //   避免动画被取消后停在半透明，让「已隐藏」的控制条继续占画面。
        val ctrlAlpha = if (controlsVisible) ctrlAlphaAnim.value else 0f
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth(),
        ) {
            // 控制条 + 跳过按钮叠放层：跳过按钮浮在控制条之上（不再作为独立行把控制条整体顶高到半屏），
            // 因而它不随控制条的 ctrlAlpha 淡出、常驻可见；垂直位置见下方浮层，随控制条显隐平滑迁移。
            Box(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { alpha = ctrlAlpha }
                    // 控制条淡出后仍留在组合里（alpha=0 依旧吃指针），手指落在这一带会点到
                    // 「看不见的胶囊」。隐藏期间把这一层的指针事件全部拦成一次「唤起控制条」；
                    // 按键不进 pointerInput，遥控器在隐藏态的行为（任意键只唤起）完全不变。
                    .tvHiddenControlsShield(hidden = !controlsVisible) { wake() }
                    .background(
                        // 底边收到 0xCC，与面板顶端同值 → 衔接无硬边（面板背景 0xCC→0xF2 续接加深）
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.5f to Color(0x99000000),
                            1f to Color(0xCC000000),
                        ),
                    )
                    // 折叠态底距更小，让控制条整体下沉、指示文案更贴近底部。
                    // 底距随 panelReveal 连续插值（开 2dp → 收 10dp），避免在动画端点处突跳。
                    .padding(start = 56.dp, end = 56.dp, top = 80.dp, bottom = 2.dp + 8.dp * (1f - panelReveal.value)),
            ) {
                Column {
                    // Alignment.Bottom：中文标题几乎无下伸部，字框底边 ≈ 基线。
                    // pill 底边对齐字框底边 → 视觉上贴在中文字符的下缘，且 pill 整体下沉。
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        modifier = Modifier.onFocusChanged { controlsRowHasFocus = it.hasFocus },
                    ) {
                        Text(
                            text = launch.title + (if (epCount > 1) "  ·  第 ${currentEpisode + 1} 集" else ""),
                            color = Color.White,
                            fontSize = 30.sp,
                            fontWeight = FontWeight.W700,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        // 弹幕胶囊（仅在模式非 off 时显示）：源 + 区域 + 外观都在弹窗里。
                        if (danmakuActive) {
                            val danmakuPillLabel = when {
                                danmakuArea == "off" -> "弹幕 · 关"   // 暂时关闭
                                selectedDanmakuKey != null ->
                                    "弹幕 · " + org.moontechlab.selenetv.service.danmaku.DanmakuSources.displayOf(selectedDanmakuKey!!)
                                else -> "弹幕"   // 尚无选中源（手动/探测中/无源）
                            }
                            Box {
                                DanmakuPillDuo(
                                    label = danmakuPillLabel,
                                    enabled = danmakuArea != "off",
                                    // 开关段 OK：即时开/关弹幕，不暂停不弹窗。关→记住当前区域后置 off；开→恢复上次区域。
                                    onToggle = {
                                        if (danmakuArea == "off") {
                                            val restore = danmakuLastArea.takeIf { it != "off" } ?: "full"
                                            danmakuArea = restore
                                            scope.launch { org.moontechlab.selenetv.service.AppDataService.setDanmakuArea(restore) }
                                        } else {
                                            danmakuLastArea = danmakuArea
                                            val prev = danmakuArea
                                            danmakuArea = "off"
                                            scope.launch {
                                                org.moontechlab.selenetv.service.AppDataService.setDanmakuLastArea(prev)
                                                org.moontechlab.selenetv.service.AppDataService.setDanmakuArea("off")
                                            }
                                        }
                                        wake()
                                    },
                                    // 齿轮段 OK：打开设置弹窗 = 暂停播放（定格做预览底）；关闭时若原本在播放则恢复（见 onDismiss）。
                                    onOpenSettings = {
                                        speedPopupOpen = false; aspectPopupOpen = false
                                        danmakuWasPlaying = controller.isPlaying
                                        if (controller.isPlaying) controller.pause()
                                        danmakuMenuOpen = true; wake()
                                    },
                                    toggleFocus = danmakuPillFocus,
                                    gearFocus = danmakuGearFocus,
                                    scrubberFocus = scrubberFocus,
                                    rightTarget = aspectPillFocus,
                                    upTarget = if (activeSegment != null) skipFocus else null,
                                )
                                DanmakuSettingsDialog(
                                    open = danmakuMenuOpen,
                                    areaKey = danmakuArea,
                                    matches = danmakuMatches,
                                    selectedSourceKey = selectedDanmakuKey,
                                    counts = danmakuMatches.associate { it.key to danmakuCommentsByKey[it.key]?.size },
                                    activeMediaByKey = danmakuActiveMediaByKey,
                                    candidateCounts = danmakuCandidateCounts,
                                    settings = danmakuSettings,
                                    onFetchAllCounts = { scope.launch { countAllSources() } },
                                    // 选项均在弹窗内即时生效、不关窗（弹窗是配置中心，BACK 才关）。
                                    onSelectArea = {
                                        danmakuArea = it
                                        scope.launch {
                                            org.moontechlab.selenetv.service.AppDataService.setDanmakuArea(it)
                                            // 选到具体区域时同步记忆，供「开关」一键恢复。
                                            if (it != "off") {
                                                danmakuLastArea = it
                                                org.moontechlab.selenetv.service.AppDataService.setDanmakuLastArea(it)
                                            }
                                        }
                                    },
                                    onSelectCandidate = { key, mediaId -> selectDanmakuCandidate(key, mediaId) },
                                    onChangeSettings = { s ->
                                        danmakuSettings = s
                                        scope.launch { org.moontechlab.selenetv.service.AppDataService.setDanmakuRenderSettings(s) }
                                    },
                                    // 关闭弹窗：若打开前在播放则恢复播放。
                                    onDismiss = {
                                        danmakuMenuOpen = false
                                        if (danmakuWasPlaying && !controller.isPlaying) controller.togglePlay()
                                        wake()
                                    },
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Box {
                            AspectRatioPill(
                                currentMode = resizeMode,
                                onClick = { speedPopupOpen = false; danmakuMenuOpen = false; aspectPopupOpen = true; wake() },
                                focusRequester = aspectPillFocus,
                                scrubberFocus = scrubberFocus,
                                // v2.7.99: 胶囊只在「≥2 个真实档位」时挂载，焦点目标必须同条件，
                                // 否则画面比例「右」会落向一个没挂载的 FocusRequester（焦点死路）。
                                rightTarget = if (qualityOptions.size > 1) qualityPillFocus else speedPillFocus,
                                leftTarget = if (danmakuActive) danmakuGearFocus else null,
                                upTarget = if (activeSegment != null) skipFocus else null,
                            )
                            AspectRatioPopup(
                                open = aspectPopupOpen,
                                currentMode = resizeMode,
                                onSelect = {
                                    resizeMode = it
                                    aspectPopupOpen = false
                                    wake()
                                },
                                onDismiss = { aspectPopupOpen = false },
                            )
                        }
                        // v2.7.98: 清晰度胶囊 —— 只有短剧这类多档源才出现（源站单流的普通源没有档位可选）
                        // v2.7.99: 收紧为「>1」，与手机端一致。单档源（含红果 bytevc2/VVC 档被上游
                        //   过滤后只剩 1080P 的剧）不再显示一个只有一项、点了也没反应的弹层。
                        if (qualityOptions.size > 1) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Box {
                                QualityPill(
                                    currentLabel = currentQualityLabel,
                                    onClick = {
                                        speedPopupOpen = false
                                        aspectPopupOpen = false
                                        danmakuMenuOpen = false
                                        qualityPopupOpen = true
                                        wake()
                                    },
                                    focusRequester = qualityPillFocus,
                                    scrubberFocus = scrubberFocus,
                                    leftTarget = aspectPillFocus,
                                    rightTarget = speedPillFocus,
                                    upTarget = if (activeSegment != null) skipFocus else null,
                                )
                                QualityPopup(
                                    open = qualityPopupOpen,
                                    options = qualityOptions,
                                    currentLabel = currentQualityLabel,
                                    onSelect = { switchQuality(it) },
                                    onDismiss = { qualityPopupOpen = false },
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Box {
                            SpeedPill(
                                currentSpeed = playbackSpeed,
                                onClick = { aspectPopupOpen = false; danmakuMenuOpen = false; speedPopupOpen = true; wake() },
                                focusRequester = speedPillFocus,
                                scrubberFocus = scrubberFocus,
                                upTarget = if (activeSegment != null) skipFocus else null,
                                leftTarget = if (qualityOptions.size > 1) qualityPillFocus else aspectPillFocus,
                                rightTarget = decodePillFocus,
                            )
                            // SpeedPopup 内部用 MutableTransitionState 跟踪进出态，
                            // 退场动画期间自行续命挂载——不再用外层 if 直接拆装
                            SpeedPopup(
                                open = speedPopupOpen,
                                currentSpeed = playbackSpeed,
                                onSelect = {
                                    playbackSpeed = it
                                    speedPopupOpen = false
                                    wake()
                                },
                                onDismiss = { speedPopupOpen = false },
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Box {
                            DecodeModePill(
                                currentMode = currentDecodeModeState,
                                onClick = {
                                    val next = if (currentDecodeModeState == org.moontechlab.selenetv.service.AppDataService.DecodeMode.HARDWARE) {
                                        org.moontechlab.selenetv.service.AppDataService.DecodeMode.SOFTWARE
                                    } else {
                                        org.moontechlab.selenetv.service.AppDataService.DecodeMode.HARDWARE
                                    }
                                    val resumePos = controller.positionMs.coerceAtLeast(0L)
                                    pendingReloadAfterEngineSwitch = currentEpisode to resumePos
                                    if (next == org.moontechlab.selenetv.service.AppDataService.DecodeMode.HARDWARE) {
                                        forceMpvSoftForOddStream = false
                                    }
                                    scope.launch {
                                        org.moontechlab.selenetv.service.AppDataService.saveDecodeMode(next.displayName)
                                        withContext(Dispatchers.Main) {
                                            org.moontechlab.selenetv.ui.MoonToast.show(
                                                if (next == org.moontechlab.selenetv.service.AppDataService.DecodeMode.SOFTWARE) {
                                                    "已切换为纯FFmpeg软解(libmpv)，重新加载中"
                                                } else {
                                                    "已切换为${next.displayName}，重新加载中"
                                                }
                                            )
                                            currentDecodeModeState = next
                                        }
                                    }
                                    wake()
                                },
                                focusRequester = decodePillFocus,
                                scrubberFocus = scrubberFocus,
                                leftTarget = speedPillFocus,
                                upTarget = if (activeSegment != null) skipFocus else null,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(20.dp))
                    PlayerScrubber(
                        positionMs = positionMs,
                        durationMs = durationMs,
                        controlsVisible = controlsVisible,
                        onSeek = { controller.seekTo(it); wake() },
                        onToggle = { togglePlay() },
                        onWake = { wake() },
                        onOpenPanel = { openPanel() },
                        // 内容区「上」回标签栏的中转期间，进度条可能短暂获焦——此时不收面板，
                        // 且抑制进度条自身的「绽放」高亮，避免焦点在交回标签栏前肉眼可见地闪过进度条。
                        onFocused = { if (!routeContentUpToTab) panelOpen = false },
                        suppressActive = routeContentUpToTab,
                        focusRequester = scrubberFocus,
                        upTarget = speedPillFocus,   // 进度条「上」默认落到倍速按钮
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = formatTime(positionMs),
                            color = Color.White.copy(alpha = 0.95f),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.W600,
                            modifier = Modifier.weight(1f),
                        )
                        val remaining = (durationMs - positionMs).coerceAtLeast(0)
                        Text(text = "结束 ${endClock(remaining)}", color = Color.White.copy(alpha = 0.5f), fontSize = 13.sp, fontWeight = FontWeight.W500)
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(text = "-${formatTime(remaining)}", color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp, fontWeight = FontWeight.W600)
                    }
                    // 下拉提示：高度随面板收起进度反向伸缩（reveal 1→0 时 0→满高 22dp），与收起动画严格同步、
                    // 自顶向下裁剪揭示，不在动画末尾突然撑高控制条造成跳变。控制条整体已套 ctrlAlpha 淡入淡出。
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(22.dp * (1f - panelReveal.value))
                            .clipToBounds()
                            // 车机触摸：这条「详情 · 选集 · 换源」提示本身就是面板入口，手指可直接点。
                            .tvTouchTap { openPanel() },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = null,
                                tint = Color.White.copy(alpha = 0.35f),
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(text = "详情 · 选集 · 换源", color = Color.White.copy(alpha = 0.35f), fontSize = 11.sp)
                        }
                    }
                }
            }
                // 跳过按钮浮层：垂直位置在「进度条高度（无控制条）↔ 略高于倍速按钮（有控制条）」间插值。
                // 用与控制条淡入淡出同源的 ctrlAlpha 驱动 → 迁移的时长/曲线与控制条出现/消失完全一致。
                // 面板展开时控制条内部整体下沉（底距 10→2、下拉提示 22→0，合计 30dp），故再按 panelReveal
                // 同步下移，使按钮在面板开合时仍贴齐进度条/倍速按钮。两个端点常量按 1080p 设计稿可微调。
                // 显隐走 skipAlphaAnim（fixedMotionScale 手动 Animatable）淡入淡出；退场期间用记住的文案/段末撑住渲染。
                if (activeSegment != null || skipAlphaAnim.value > 0.001f) {
                    val skipBottom =
                        androidx.compose.ui.unit.lerp(54.dp, 156.dp, ctrlAlpha) - 30.dp * panelReveal.value
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .graphicsLayer { alpha = skipAlphaAnim.value }
                            .padding(end = 56.dp, bottom = skipBottom),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        IntroSkipButton(
                            label = lastSkipLabel,
                            focusRequester = skipFocus,
                            speedPillFocus = speedPillFocus,
                            controlsVisible = controlsVisible,
                            onFocusChanged = { skipFocused = it },
                            onSkip = {
                                // 片头/回顾/片尾一律 seek 到本段末——片尾不在此跳下一集，
                                // 是否续集交回「本集自然播完 onEnded→goNext」既有逻辑。
                                controller.seekTo(minOf(lastSkipEndMs, durationMs))
                                wake()
                                try { scrubberFocus.requestFocus() } catch (_: Exception) {}
                            },
                            onWakeControls = {
                                wake()
                                try { scrubberFocus.requestFocus() } catch (_: Exception) {}
                            },
                        )
                    }
                }
            }

            // 收起动画期间仍需保留面板以便高度从满高平滑收到 0；故 panelOpen 或 reveal 未归零时都渲染。
            // 容器高度 = 满高 × reveal 并裁剪，顶部对齐 → 自顶向下揭示，与原 animateContentSize 的裁剪方向一致。
            if (panelOpen || panelReveal.value > 0.001f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(PanelHeight * panelReveal.value)
                        .clipToBounds(),
                ) {
                PlayerPanel(
                    title = launch.title,
                    heroInfo = launch.heroInfo,
                    epCount = epCount,
                    episodes = episodes,
                    episodesTitles = episodesTitles,
                    currentEpisode = currentEpisode,
                    sources = sources,
                    currentSourceKey = currentSourceKey,
                    hasNext = hasNext,
                    tab = panelTab,
                    onTabChange = { panelTab = it },
                    onNextEpisode = { goNext() },
                    onPickEpisode = { idx ->
                        saveProgress(force = true)
                        reporter.resetThrottle()
                        currentEpisode = idx
                        panelOpen = false
                        playEpisode(idx, resumeForEpisode(idx))
                        wake()
                    },
                    onPickSource = { key ->
                        if (key != currentSourceKey) {
                            val oldSrc = launch.sources.firstOrNull { sourceKey(it) == currentSourceKey } ?: launch.selectedSource
                            // 与 mobile 一致：切源删除旧源记录，避免同一内容残留多条续看（进度带到新源继续）
                            oldSrc?.let { old ->
                                scope.launch {
                                    try {
                                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            org.moontechlab.selenetv.data.Repositories.userData().deletePlayRecord(old.source, old.id)
                                        }
                                    } catch (_: Exception) {}
                                }
                            }
                            reporter.resetThrottle()
                            val carriedMs = controller.positionMs
                            val newSrc = launch.sources.firstOrNull { sourceKey(it) == key }
                            // 带进度续播：新源集数足够则保持集号与位置，否则回落到第 1 集 0 秒
                            val newEpisode = currentEpisode.coerceIn(0, (newSrc?.episodes?.lastIndex ?: 0).coerceAtLeast(0))
                            val startMs = if (newEpisode == currentEpisode) carriedMs else 0L
                            currentSourceKey = key
                            currentEpisode = newEpisode
                            playEpisode(newEpisode, startMs)
                        }
                        panelOpen = false; wake()
                    },
                    scrubberFocus = scrubberFocus,
                    activeTabFocus = panelTabFocus,
                    onContentExitUp = {
                        // 顺序要紧：先抬起抑制标志，再清焦。clearFocus 会同步把焦点丢给进度条并触发其
                        // onFocused，若此时标志未置位，进度条会立刻收起面板。置位在前 → onFocused 读到 true → 不收。
                        routeContentUpToTab = true
                        focusManager.clearFocus(force = true)
                    },
                    speedResults = speedResults,
                    speedTesting = speedTesting,
                    onSpeedTest = startSpeedTest,
                    onStopSpeedTest = stopSpeedTest,
                )
                }
            }
        }



        // 车机触摸兜底：右上角「选集 / 退出」（只在触摸态渲染，且不参与焦点链）。
        PlayerTouchBar(
            visible = controlsVisible,
            primaryLabel = "选集",
            onPrimary = { openPanel() },
            onExit = onExit,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 22.dp, end = 56.dp),
        )

        // 二次返回退出提示（自绘，不用系统 Toast）
        BackExitHint(
            visible = backExitArmed,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 130.dp),
        )
    }
}

// ───────────────────────────── 二次返回退出提示 ─────────────────────────────

/** 播放页通用的「再按一次返回退出」自绘提示（替代系统 Toast，风格与播放器一致）。 */
@Composable
internal fun BackExitHint(visible: Boolean, modifier: Modifier = Modifier) {
    val alpha by animateFloatAsState(if (visible) 1f else 0f, tween(180), label = "back_exit_hint")
    if (alpha <= 0f) return
    Box(modifier = modifier.graphicsLayer { this.alpha = alpha }) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(Color(0xE6000000))
                .padding(horizontal = 22.dp, vertical = 12.dp),
        ) {
            Text(text = "再按一次返回键退出", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.W600)
        }
    }
}

// ───────────────────────────── 舞台占位 ─────────────────────────────

// ───────────────────────────── 中央播放/暂停闪现 ─────────────────────────────

@Composable
private fun PlayPauseFlash(visible: Boolean, isPlaying: Boolean) {
    val alpha by animateFloatAsState(if (visible) 1f else 0f, tween(if (visible) 120 else 420), label = "flash_a")
    val scale by animateFloatAsState(if (visible) 1f else 0.7f, tween(if (visible) 160 else 420), label = "flash_s")
    if (alpha <= 0f) return
    Box(modifier = Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha }, contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .size(96.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.45f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Default.PlayArrow else Icons.Default.Pause,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(44.dp),
            )
        }
    }
}

// ───────────────────────────── 进度条（纯白） ─────────────────────────────

/**
 * Apple TV 风纯白进度条：细圆角轨道，已播放为白色，聚焦时播放头绽放并浮现时间气泡。
 * 左右键拖动，OK 播放/暂停，「下」唤出标签面板，「上」无目标（保持）。
 */
@Composable
private fun PlayerScrubber(
    positionMs: Long,
    durationMs: Long,
    controlsVisible: Boolean,
    onSeek: (Long) -> Unit,
    onToggle: () -> Unit,
    onWake: () -> Unit,
    onOpenPanel: () -> Unit,
    onFocused: () -> Unit,
    focusRequester: FocusRequester,
    upTarget: FocusRequester = FocusRequester.Cancel,
    modifier: Modifier = Modifier,
    suppressActive: Boolean = false,
) {
    var focused by remember { mutableStateOf(false) }
    // suppressActive：内容区按「上」回标签栏的中转期间进度条会短暂获焦，此时不绽放高亮（见 onFocused 注释）。
    val active = focused && controlsVisible && !suppressActive
    val fraction = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val trackH by animateDpAsState(if (active) 6.dp else 4.dp, tween(160), label = "track_h")
    val knob by animateDpAsState(if (active) 18.dp else 0.dp, spring(dampingRatio = 0.55f, stiffness = 420f), label = "knob")
    val glow by animateFloatAsState(if (active) 1f else 0f, tween(180), label = "glow")

    // 触摸拖动读的是「最新值」：pointerInput 只创建一次，若直接捕获参数，切集/切源后
    // 时长与回调仍是首帧那份，会跳到错误的进度。
    val latestDurationMs by rememberUpdatedState(durationMs)
    val latestControlsVisible by rememberUpdatedState(controlsVisible)
    val latestOnSeek by rememberUpdatedState(onSeek)
    val latestOnWake by rememberUpdatedState(onWake)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(28.dp)
            // 车机触摸（v2.8.0）：点进度条任意位置直接跳，按住左右拖动连续 seek。
            // 遥控器左右键仍走下面那段 onKeyEvent，两条通路互不可见。
            .tvPointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // 吞掉按下：否则父级「点画面=播放/暂停」会跟着触发，seek 完又被打断播放。
                    down.consume()
                    // 控制条隐藏时进度条虽不可见却仍占位：这一下只当「唤起控制条」，
                    // 与遥控器在隐藏态「任意键只唤起」的语义一致。
                    if (!latestControlsVisible) {
                        latestOnWake()
                        return@awaitEachGesture
                    }
                    val width = size.width.toFloat()
                    if (width <= 0f) return@awaitEachGesture
                    var lastX = down.position.x
                    latestOnSeek((latestDurationMs * (lastX / width).coerceIn(0f, 1f)).toLong())
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        // 阈值 4px：手指微抖不重复 seek（mpv/Exo 每次 seek 都要重定位关键帧）
                        if (kotlin.math.abs(change.position.x - lastX) >= 4f) {
                            lastX = change.position.x
                            latestOnSeek((latestDurationMs * (lastX / width).coerceIn(0f, 1f)).toLong())
                        }
                        change.consume()
                    }
                }
            }
            .focusRequester(focusRequester)
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocused() }
            .focusProperties { up = upTarget }
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                // 返回键一律交给 BackHandler 处理：不在此唤醒控制条，否则会与「隐藏/退出」逻辑打架
                if (e.key == Key.Back) return@onKeyEvent false
                if (!controlsVisible) {
                    // 与 Netflix 一致：无控制条时任意键（含 OK）只唤起控制条，不直接暂停，
                    // 避免 OK 被「暂停」占用，为片头按钮预聚焦后的「OK=跳过」让路
                    onWake()
                    return@onKeyEvent true
                }
                when (e.key) {
                    Key.DirectionLeft -> { onSeek((positionMs - SEEK_STEP_MS).coerceAtLeast(0)); true }
                    Key.DirectionRight -> { onSeek((positionMs + SEEK_STEP_MS).coerceAtMost(durationMs)); true }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> { onToggle(); true }
                    Key.DirectionDown -> { onOpenPanel(); true }
                    else -> false
                }
            }
            .focusable(),
    ) {
        val w = maxWidth
        Box(modifier = Modifier.fillMaxWidth().height(trackH).align(Alignment.Center).clip(CircleShape).background(Color.White.copy(alpha = 0.25f)))
        Box(modifier = Modifier.width(w * fraction).height(trackH).align(Alignment.CenterStart).clip(CircleShape).background(Color.White))
        if (glow > 0f) {
            Box(modifier = Modifier.align(Alignment.CenterStart).offset(x = w * fraction - 14.dp).size(28.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.25f * glow)))
        }
        if (knob > 0.dp) {
            Box(modifier = Modifier.align(Alignment.CenterStart).offset(x = w * fraction - knob / 2).size(knob).clip(CircleShape).background(Color.White))
        }
        if (active) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .offset(x = w * fraction - 30.dp, y = (-26).dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(Color.White),
            ) {
                Text(text = formatTime(positionMs), color = Color(0xFF0A0A0A), fontSize = 12.sp, fontWeight = FontWeight.W700, modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp))
            }
        }
    }
}

// ───────────────────────────── 工具 ─────────────────────────────

private fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

/** 由剩余时长推算播完的钟点时刻（如「结束 21:45」）。 */
private fun endClock(remainingMs: Long): String {
    val end = System.currentTimeMillis() + remainingMs
    return java.text.SimpleDateFormat("H:mm", java.util.Locale.getDefault()).format(java.util.Date(end))
}
