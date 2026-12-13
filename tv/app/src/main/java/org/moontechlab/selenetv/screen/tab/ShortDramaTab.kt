package org.moontechlab.selenetv.screen.tab

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import org.moontechlab.selenetv.model.SearchResult
import org.moontechlab.selenetv.model.ShortDrama
import org.moontechlab.selenetv.model.VideoInfo
import org.moontechlab.selenetv.model.toVideoInfo
import org.moontechlab.selenetv.service.SearchService
import org.moontechlab.selenetv.service.ShortDramaService
import org.moontechlab.selenetv.ui.FilterOption
import org.moontechlab.selenetv.ui.FilterSelector
import org.moontechlab.selenetv.ui.Surface
import org.moontechlab.selenetv.ui.VideoCardSource
import org.moontechlab.selenetv.ui.grid.GRID_CARD_WIDTH
import org.moontechlab.selenetv.ui.grid.GRID_COLUMNS
import org.moontechlab.selenetv.ui.grid.GridFilterRow
import org.moontechlab.selenetv.ui.grid.MediaGridScaffold

// 100% 对标手机端 short_drama_screen.dart 首行主分类 (真人剧、漫剧、AI剧)
private val GENRE_FILTER_OPTIONS = listOf(
    FilterOption("all", "全部"),
    FilterOption("short_play", "真人剧"),
    FilterOption("comic_series", "漫剧"),
    FilterOption("ai_series", "AI剧"),
)

// 100% 对标手机端 short_drama_screen.dart 次行排行榜单 (总热播榜、真人剧榜、漫剧榜、AI剧榜)
private val RANK_FILTER_OPTIONS = listOf(
    FilterOption("all", "全部"),
    FilterOption("rank_hot", "总热播榜"),
    FilterOption("rank_real", "真人剧榜"),
    FilterOption("rank_comic", "漫剧榜"),
    FilterOption("rank_ai", "AI剧榜"),
)

private const val HORIZONTAL_PADDING_DP = 58

/**
 * TV 端短剧专区页面 (100% 照搬手机端红果短剧双行分类与官方榜单联动体系)
 */
@Composable
fun ShortDramaTab(
    focusRequester: FocusRequester = remember { FocusRequester() },
    scrollState: ScrollState = rememberScrollState(),
    onVideoSelected: (VideoInfo) -> Unit = {},
) {
    val coroutineScope = rememberCoroutineScope()
    val configuration = LocalConfiguration.current
    val screenWidthDp = configuration.screenWidthDp.toFloat()

    // 计算网格布局间隙 (6 列适配电视横屏)
    val totalCardWidth = GRID_CARD_WIDTH * GRID_COLUMNS
    val totalPadding = HORIZONTAL_PADDING_DP * 2
    val availableForGaps = screenWidthDp - totalCardWidth - totalPadding
    val cardGap = (availableForGaps / (GRID_COLUMNS - 1)).coerceAtLeast(8f).dp
    val horizontalPadding = HORIZONTAL_PADDING_DP.dp

    // 首行主分类 & 次行榜单状态
    var selectedGenreKey by remember { mutableStateOf("all") }
    var selectedRankKey by remember { mutableStateOf("all") }

    var dramaList by remember { mutableStateOf<List<ShortDrama>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var currentPage by remember { mutableIntStateOf(1) }

    val genreFocusRequester = focusRequester
    val searchBtnFocusRequester = remember { FocusRequester() }
    val rankFocusRequester = remember { FocusRequester() }
    val contentFocusRequester = remember { FocusRequester() }
    var showShortDramaSearch by remember { mutableStateOf(false) }

    fun loadData(isInitial: Boolean = false) {
        coroutineScope.launch {
            if (isInitial) {
                currentPage = 1
                isLoading = true
                errorMessage = null
            }
            try {
                val result = ShortDramaService.getUnifiedList(
                    genreKey = selectedGenreKey,
                    rankKey = selectedRankKey,
                    page = currentPage,
                    size = 24
                )
                dramaList = if (isInitial) result else (dramaList + result).distinctBy { it.id }
                errorMessage = null
                currentPage++
            } catch (e: Exception) {
                if (isInitial) errorMessage = e.message ?: "加载失败"
            } finally {
                isLoading = false
            }
        }
    }

    LaunchedEffect(selectedGenreKey, selectedRankKey) {
        loadData(isInitial = true)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        MediaGridScaffold(
            items = dramaList,
            isLoading = isLoading,
            errorMessage = errorMessage,
            scrollState = scrollState,
            horizontalPadding = horizontalPadding,
            cardGap = cardGap,
            contentFocusRequester = contentFocusRequester,
            resetKey = "${selectedGenreKey}_${selectedRankKey}",
            itemToVideoInfo = { it.toVideoInfo() },
            itemToSource = { VideoCardSource.SHORTDRAMA },
            onItemClick = { drama -> onVideoSelected(drama.toVideoInfo()) },
            onRetry = { loadData(isInitial = true) },
            onLoadMore = { loadData(isInitial = false) },
            onContentNavigateUp = { rankFocusRequester.requestFocus() },
            filterSection = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // 首行主分类 (全部 / 真人剧 / 漫剧 / AI剧) + 右侧独立「搜短剧」按钮
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            GridFilterRow(label = "分类") {
                                FilterSelector(
                                    options = GENRE_FILTER_OPTIONS,
                                    selectedKey = selectedGenreKey,
                                    onSelect = { genre ->
                                        if (selectedGenreKey != genre || selectedRankKey == "all") {
                                            selectedGenreKey = genre
                                            when (genre) {
                                                "all" -> {
                                                    if (selectedRankKey != "rank_hot" && selectedRankKey != "all") {
                                                        selectedRankKey = "all"
                                                    }
                                                }
                                                "short_play" -> selectedRankKey = "rank_real"
                                                "comic_series" -> selectedRankKey = "rank_comic"
                                                "ai_series" -> selectedRankKey = "rank_ai"
                                            }
                                        }
                                    },
                                    focusRequester = genreFocusRequester,
                                    modifier = Modifier.onPreviewKeyEvent { keyEvent ->
                                        if (keyEvent.type == KeyEventType.KeyDown && keyEvent.key == Key.DirectionDown) {
                                            rankFocusRequester.requestFocus()
                                            true
                                        } else false
                                    }
                                )
                            }
                        }

                        var searchBtnFocused by remember { mutableStateOf(false) }
                        Surface(
                            onClick = { showShortDramaSearch = true },
                            modifier = Modifier
                                .padding(end = 12.dp)
                                .focusRequester(searchBtnFocusRequester)
                                .onFocusChanged { searchBtnFocused = it.isFocused }
                                .onPreviewKeyEvent { keyEvent ->
                                    if (keyEvent.type == KeyEventType.KeyDown && keyEvent.key == Key.DirectionDown) {
                                        rankFocusRequester.requestFocus()
                                        true
                                    } else false
                                },
                            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(18.dp)),
                            colors = ClickableSurfaceDefaults.colors(
                                containerColor = Color(0xFF22C55E).copy(alpha = 0.16f),
                                focusedContainerColor = Color(0xFF22C55E),
                                contentColor = Color(0xFF22C55E),
                                focusedContentColor = Color.White,
                            ),
                            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = "搜短剧",
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "搜短剧",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    // 次行排行榜单 (全部 / 总热播榜 / 真人剧榜 / 漫剧榜 / AI剧榜)
                    GridFilterRow(label = "排行") {
                        FilterSelector(
                            options = RANK_FILTER_OPTIONS,
                            selectedKey = selectedRankKey,
                            onSelect = { rank ->
                                if (selectedRankKey != rank) {
                                    selectedRankKey = rank
                                    // 联动首行主分类 (100% 对标手机端 short_drama_screen.dart _onRankChanged)
                                    when (rank) {
                                        "rank_hot" -> selectedGenreKey = "all"
                                        "rank_real" -> selectedGenreKey = "short_play"
                                        "rank_comic" -> selectedGenreKey = "comic_series"
                                        "rank_ai" -> selectedGenreKey = "ai_series"
                                        "all" -> {
                                            // 次行选中「全部」表示退出榜单，查看首行当前选中的分类全库，保持 selectedGenreKey 不变
                                        }
                                    }
                                }
                            },
                            focusRequester = rankFocusRequester,
                            modifier = Modifier.onPreviewKeyEvent { keyEvent ->
                                if (keyEvent.type == KeyEventType.KeyDown) {
                                    when (keyEvent.key) {
                                        Key.DirectionUp -> {
                                            genreFocusRequester.requestFocus()
                                            true
                                        }
                                        Key.DirectionDown -> {
                                            contentFocusRequester.requestFocus()
                                            true
                                        }
                                        else -> false
                                    }
                                } else false
                            }
                        )
                    }
                }
            }
        )

        if (showShortDramaSearch) {
            ShortDramaSearchDialog(
                onDismiss = {
                    showShortDramaSearch = false
                    searchBtnFocusRequester.requestFocus()
                },
                onSelect = { item ->
                    showShortDramaSearch = false
                    onVideoSelected(
                        VideoInfo(
                            id = item.id,
                            source = "hongguo",
                            title = item.title,
                            sourceName = "精品短剧",
                            year = item.year.ifBlank { "2026" },
                            cover = item.poster,
                            index = 0,
                            totalEpisodes = item.episodes.size.coerceAtLeast(1),
                            playTime = 0,
                            totalTime = 0,
                            saveTime = System.currentTimeMillis(),
                            searchTitle = item.title
                        )
                    )
                }
            )
        }
    }
}

/**
 * TV 短剧专区独立搜索弹窗（只检索精品短剧源，与常规影视完全隔离）
 */
@Composable
private fun ShortDramaSearchDialog(
    onDismiss: () -> Unit,
    onSelect: (SearchResult) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var isSearching by remember { mutableStateOf(false) }
    var hasSearched by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<SearchResult>>(emptyList()) }

    val inputFocusRequester = remember { FocusRequester() }
    val searchFocusRequester = remember { FocusRequester() }

    fun executeSearch() {
        val q = query.trim()
        if (q.isEmpty() || isSearching) return
        scope.launch {
            isSearching = true
            hasSearched = true
            errorMsg = null
            try {
                results = SearchService.searchShortDramaOnly(q)
            } catch (e: Exception) {
                errorMsg = e.message ?: "搜索失败"
                results = emptyList()
            } finally {
                isSearching = false
            }
        }
    }

    LaunchedEffect(Unit) {
        inputFocusRequester.requestFocus()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.72f)),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .width(680.dp)
                    .heightIn(max = 520.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF18181B))
                    .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(16.dp))
                    .padding(20.dp)
            ) {
                Text(
                    text = "搜索精品短剧（独立专库）",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    var inputFocused by remember { mutableStateOf(false) }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White.copy(alpha = if (inputFocused) 0.14f else 0.08f))
                            .border(
                                width = 1.dp,
                                color = if (inputFocused) Color(0xFF22C55E) else Color.White.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(10.dp)
                            )
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(inputFocusRequester)
                                .onFocusChanged { inputFocused = it.isFocused }
                                .onPreviewKeyEvent { ev ->
                                    if (ev.type == KeyEventType.KeyDown &&
                                        (ev.key == Key.Enter || ev.key == Key.NumPadEnter)
                                    ) {
                                        executeSearch()
                                        true
                                    } else false
                                },
                            textStyle = TextStyle(color = Color.White, fontSize = 15.sp),
                            cursorBrush = SolidColor(Color(0xFF22C55E)),
                            singleLine = true,
                            decorationBox = { inner ->
                                if (query.isEmpty()) {
                                    Text(
                                        text = "输入短剧名称关键词...",
                                        color = Color.White.copy(alpha = 0.45f),
                                        fontSize = 15.sp
                                    )
                                }
                                inner()
                            }
                        )
                    }

                    Surface(
                        onClick = { executeSearch() },
                        modifier = Modifier
                            .height(44.dp)
                            .focusRequester(searchFocusRequester),
                        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
                        colors = ClickableSurfaceDefaults.colors(
                            containerColor = Color(0xFF22C55E).copy(alpha = 0.85f),
                            focusedContainerColor = Color(0xFF22C55E),
                            contentColor = Color.White,
                            focusedContentColor = Color.White,
                        ),
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (isSearching) "搜索中..." else "搜索",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                ) {
                    when {
                        isSearching -> {
                            Box(
                                modifier = Modifier.fillMaxWidth().height(160.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("正在检索精品短剧库...", color = Color.White.copy(alpha = 0.7f))
                            }
                        }
                        errorMsg != null -> {
                            Box(
                                modifier = Modifier.fillMaxWidth().height(160.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(errorMsg!!, color = Color(0xFFF87171))
                            }
                        }
                        hasSearched && results.isEmpty() -> {
                            Box(
                                modifier = Modifier.fillMaxWidth().height(160.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("未找到匹配的精品短剧", color = Color.White.copy(alpha = 0.55f))
                            }
                        }
                        !hasSearched -> {
                            Box(
                                modifier = Modifier.fillMaxWidth().height(120.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("仅检索独立的「精品短剧」官方片源", color = Color.White.copy(alpha = 0.45f))
                            }
                        }
                        else -> {
                            LazyColumn(
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                items(results, key = { it.id }) { item ->
                                    Surface(
                                        onClick = { onSelect(item) },
                                        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
                                        colors = ClickableSurfaceDefaults.colors(
                                            containerColor = Color.White.copy(alpha = 0.05f),
                                            focusedContainerColor = Color(0xFF22C55E).copy(alpha = 0.24f),
                                            contentColor = Color.White,
                                            focusedContentColor = Color.White,
                                        ),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            AsyncImage(
                                                model = item.poster,
                                                contentDescription = item.title,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier
                                                    .width(48.dp)
                                                    .height(64.dp)
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .background(Color.White.copy(alpha = 0.08f))
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = item.title,
                                                    fontSize = 15.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Spacer(modifier = Modifier.height(4.dp))
                                                Text(
                                                    text = "共 ${item.episodes.size} 集 · 精品短剧官方原画",
                                                    fontSize = 12.sp,
                                                    color = Color(0xFF22C55E)
                                                )
                                                if (!item.desc.isNullOrBlank()) {
                                                    Spacer(modifier = Modifier.height(2.dp))
                                                    Text(
                                                        text = item.desc,
                                                        fontSize = 12.sp,
                                                        color = Color.White.copy(alpha = 0.6f),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                            Icon(
                                                imageVector = Icons.Default.PlayArrow,
                                                contentDescription = null,
                                                tint = Color(0xFF22C55E),
                                                modifier = Modifier
                                                    .size(28.dp)
                                                    .clip(CircleShape)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
