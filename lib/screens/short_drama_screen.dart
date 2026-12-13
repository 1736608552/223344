import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:provider/provider.dart';
import 'package:luna_tv/models/short_drama.dart';
import 'package:luna_tv/models/video_info.dart';
import 'package:luna_tv/models/search_result.dart';
import 'package:luna_tv/screens/player_screen.dart';
import 'package:luna_tv/services/duanju_core_bridge.dart';
import 'package:luna_tv/services/diary_service.dart';
// v2.5.3: 列表/分类/图片走 ShortDramaDirectService (直连 3 源, 不依赖
//   serverUrl). 播放解析走播放页的红果直连通道.
// v2.7.98: 短剧站内搜索弹窗已删除 (统一进全局搜索), 顺手清掉随之失效的
//   cached_network_image / luna_cache_manager / short_drama_service 导入
//   和重复的 theme_service 导入.
import 'package:cached_network_image/cached_network_image.dart';
import 'package:luna_tv/services/user_data_service.dart';
import 'package:luna_tv/services/luna_cache_manager.dart';
import 'package:luna_tv/services/short_drama_direct_service.dart';
import 'package:luna_tv/services/theme_service.dart';
import 'package:luna_tv/widgets/short_drama_card.dart';
import 'package:luna_tv/widgets/pulsing_dots_indicator.dart';
import 'package:luna_tv/widgets/favorites_grid.dart';
import 'package:luna_tv/services/page_cache_service.dart';
import 'package:luna_tv/widgets/capsule_tab_switcher.dart';
import 'package:luna_tv/utils/font_utils.dart';
import 'package:luna_tv/utils/device_utils.dart';

/// 短剧页面
class ShortDramaScreen extends StatefulWidget {
  const ShortDramaScreen({super.key});

  @override
  State<ShortDramaScreen> createState() => _ShortDramaScreenState();
}

class _ShortDramaScreenState extends State<ShortDramaScreen> {
  final ScrollController _scrollController = ScrollController();

  // 首行：主分类（全部、真人剧、漫剧、AI剧）
  static const List<String> _categoryTabs = ['全部', '真人剧', '漫剧', 'AI剧'];
  String _selectedCategoryTab = '全部';

  // 次行：排行（对标红果鉴官方四大榜单，与主分类双向联动）
  static const List<String> _rankTabs = ['全部', '总热播榜', '真人剧榜', '漫剧榜', 'AI剧榜'];
  String _selectedRankTab = '全部';

  // 题材分类列表（来自 API 的分类列表，用于映射及向后兼容）
  List<String> _typeTabs = const [];

  // 类型 -> 分类 typeId 的映射. 「全部」tab 不进 map, 走 _fetchDramaList 兜底逻辑.
  final Map<String, int> _typeToCategoryId = {};
  // 「全部」tab 的 key (selectedCategoryTab 用这个字符串表示「全部」)
  static const String _kAllTabKey = '全部';

  // 列表数据
  final List<ShortDrama> _dramaList = [];
  int _page = 1;
  bool _isLoading = false;
  bool _isLoadingMore = false;
  bool _hasMore = true;
  String? _errorMessage;
  // v2.5.6: 「全部」tab 用的 page 状态 (跟子分类 tab 的 _page 共享).
  // 已展示的剧名集合, 翻页去重用.
  final Set<String> _shownNames = {};
  // v2.5.14: 切 tab 竞态保护 — generation 计数. 每次 _fetchDramaList /
  //   _loadMoreDramaList 启动前 +1, await 完成时若 generation 已不匹配
  //   (说明用户又切了 tab / 触发新的拉取), 就丢弃这次结果, 不 setState
  //   写入 _dramaList. 否则旧 tab 的请求会后到, 把新 tab 的列表覆盖
  //   掉 (用户反馈: 「在全部然后点到ai漫剧, 概率会显示全部分类内容」).
  int _fetchGeneration = 0;

  @override
  void initState() {
    super.initState();
    _loadCategories();
    _scrollController.addListener(_handleScroll);
  }

  @override
  void dispose() {
    _scrollController.removeListener(_handleScroll);
    _scrollController.dispose();
    super.dispose();
  }

  /// v2.5.5: 加载分类列表 — 走 ShortDramaDirectService (写死分类, 0 延迟).
  /// v2.5.5 起: 分类 tab 最前面插入「全部」tab, 点击走 3 源聚合 getRecommend.
  ///
  /// v2.5.15: 修复 `_loadCategories` 完成时强制 setState `_selectedTypeTab = '全部'`
  ///   会覆盖用户已切到「其他」tab 的选择 — 时序:
  ///     1. App 启动 → initState → `_loadCategories` 启动 (getCategories 异步, ~1-2s)
  ///     2. 用户**在 await 期间** 切到「ai 漫剧」→ `_onTypeTabChanged` → setState
  ///        `_selectedTypeTab = 'ai 漫剧'`, 调 `_fetchDramaList` (gen=1, typeId=52)
  ///     3. `_loadCategories` 完成 → setState `_selectedTypeTab = '全部'` (**覆盖了
  ///        用户选择**) → 调 `_fetchDramaList` (gen=2, typeId=null, 拉全部)
  ///     4. gen=1 (ai 漫剧) 完成 → myGen(1) != 2 → 丢弃
  ///     5. gen=2 (全部) 完成 → setState `_dramaList = 全部内容`
  ///     6. UI 高亮「全部」(被 step 3 改回), 内容「全部」
  ///   用户体验: 「我切到 ai 漫剧, 怎么变回全部 + 全部内容?」 — 表现为切 tab
  ///   后内容变成「全部分类」 (用户原话: 「切换到其他的分类会变成全部分类的内容」).
  ///   修法: `_loadCategories` 完成时只在 `_selectedTypeTab` 仍为空 (未初始化) 才
  ///   设回「全部」, 用户已选的 tab 不动. 同时只在 `_dramaList` 为空时调
  ///   `_fetchDramaList` (避免重复拉, 因为 _onTypeTabChanged 已拉过).
  Future<void> _loadCategories() async {
    final categories = await ShortDramaDirectService.getCategories();
    if (!mounted) return;

    // 过滤掉 "短剧" (被「全部」tab 替代, 「全部」走 3 源聚合)
    final typeTabs = <String>[_kAllTabKey]; // 「全部」永远排第一
    final typeToId = <String, int>{};
    for (final c in categories) {
      final name = c.typeName.trim();
      if (name.isEmpty) continue;
      if (name == '短剧') continue; // 主类被「全部」替代
      if (name == '全部') continue; // 不会出现在 getCategories 返回里, 兜底
      if (typeTabs.contains(name)) continue;
      typeTabs.add(name);
      typeToId[name] = c.typeId;
    }

    setState(() {
      _typeTabs = typeTabs;
      _typeToCategoryId
        ..clear()
        ..addAll(typeToId);
      // 只在未初始化时设回「全部」
      if (_selectedCategoryTab.isEmpty) {
        _selectedCategoryTab = _kAllTabKey;
      }
    });

    // v2.5.15: 只在 _dramaList 为空 (初次进入) 且没在 loading 时才自动拉.
    //   避免覆盖 _onTypeTabChanged 已发起的请求.
    if (_dramaList.isEmpty && !_isLoading) {
      _fetchDramaList(isRefresh: true);
    }
  }

  /// 处理滚动事件，上拉加载更多
  void _handleScroll() {
    if (!mounted) return;

    if (_scrollController.hasClients) {
      final position = _scrollController.position;

      if (position.maxScrollExtent <= 0) {
        if (_hasMore && !_isLoading && !_isLoadingMore && _dramaList.isNotEmpty) {
          _loadMoreDramaList();
        }
        return;
      }

      const double threshold = 100.0;
      if (position.pixels >= position.maxScrollExtent - threshold) {
        _loadMoreDramaList();
      }
    }
  }

  /// v2.5.6: 根据当前筛选拉取数据 — 走 ShortDramaDirectService.
  /// - 选中「全部」tab (selectedTypeTab == _kAllTabKey) → 3 源全聚合
  ///   + 去重 (getRecommendResponse, size=60 一次性, 但可翻页拉更多)
  /// - 选中具体子类 (typeId=64-69/62/63/52) → 该源按 type_id 拉 + 分页
  ///
  /// v2.5.14: 切 tab race condition 修复. 老逻辑: setState 改
  ///   _selectedTypeTab 后启动 await, 但若旧 tab 的请求后到, 会把
  ///   新 tab 的列表覆盖掉. 修法: 启动时 _fetchGeneration++, 记下
  ///   自己的 gen, await 完成后比对 — 不匹配就丢弃结果, 不 setState.
  Future<void> _fetchDramaList({bool isRefresh = false}) async {
    if (!mounted) return;

    // v2.5.14: 占一个 gen, 老请求会落在旧 gen 上被丢弃
    final myGen = ++_fetchGeneration;

    setState(() {
      _isLoading = true;
      if (isRefresh) {
        _dramaList.clear();
        _page = 1;
        _hasMore = true;
        _shownNames.clear(); // v2.5.6: 切 tab / 刷新时清空去重 set
      }
      _errorMessage = null;
    });

    final selectedTypeId = _currentSelectedTypeId();
    ShortDramaListResponse result;
    if (_selectedRankTab != '全部') {
      // 榜单/排行模式：加载红果官方四大榜单
      result = await ShortDramaDirectService.getRankingList(
        boardName: _selectedRankTab,
        page: _page,
      );
    } else if (selectedTypeId == null) {
      // 首行「全部」且次行「全部」: 3 源聚合推荐
      result = await ShortDramaDirectService.getRecommendResponse(
        page: 1,
        size: 60,
        excludeNames: isRefresh ? null : _shownNames,
      );
    } else {
      // 具体题材全库 (如真人剧全库、漫剧全库、AI剧全库)
      result = await ShortDramaDirectService.getListByTypeId(
        typeId: selectedTypeId,
        categoryName: _selectedCategoryTab,
        page: _page,
        size: 20,
      );
    }

    if (!mounted) return;
    // v2.5.14: 切 tab / 新的 _loadMore 启动后, 本次结果已过期, 丢弃
    if (myGen != _fetchGeneration) return;

    setState(() {
      _dramaList.addAll(result.list);
      // v2.5.6: 把新拉的剧名加入 _shownNames (下次翻页排除)
      for (final d in result.list) {
        if (d.name.isNotEmpty) _shownNames.add(d.name);
      }
      _hasMore = result.hasMore;
      _isLoading = false;
    });
  }

  /// 加载更多
  Future<void> _loadMoreDramaList() async {
    if (!mounted) return;
    if (_isLoading || _isLoadingMore || !_hasMore) return;

    // v2.5.14: 翻页也占 gen, 防止切 tab 时旧 page increment 撞上
    final myGen = ++_fetchGeneration;

    setState(() {
      _isLoadingMore = true;
    });

    _page++;

    final selectedTypeId = _currentSelectedTypeId();
    ShortDramaListResponse result;
    if (_selectedRankTab != '全部') {
      // 排行模式翻页
      result = await ShortDramaDirectService.getRankingList(
        boardName: _selectedRankTab,
        page: _page,
      );
    } else if (selectedTypeId == null) {
      // 「全部」tab 翻页: 拉下一页推荐
      result = await ShortDramaDirectService.getRecommendResponse(
        page: _page,
        size: 60,
        excludeNames: _shownNames,
      );
    } else {
      result = await ShortDramaDirectService.getListByTypeId(
        typeId: selectedTypeId,
        categoryName: _selectedCategoryTab,
        page: _page,
        size: 20,
      );
    }

    if (!mounted) return;
    // v2.5.14: 切 tab 后, 本次 page increment 已过期, 丢弃
    if (myGen != _fetchGeneration) {
      // 还原 _page, 不影响新 tab 的起始页 (新 tab 会自己 _page=1)
      _page--;
      return;
    }
    setState(() {
      _dramaList.addAll(result.list);
      for (final d in result.list) {
        if (d.name.isNotEmpty) _shownNames.add(d.name);
      }
      _hasMore = result.hasMore;
      _isLoadingMore = false;
    });
  }

  /// 当前选中主分类的 typeId. 返回 null 表示「全部」(走聚合).
  int? _currentSelectedTypeId() {
    if (_selectedCategoryTab == _kAllTabKey) return null;
    if (_selectedCategoryTab == '真人剧') return 1;
    if (_selectedCategoryTab == '漫剧') return 2;
    if (_selectedCategoryTab == 'AI剧' || _selectedCategoryTab == 'AI 剧') return 3;
    final id = _typeToCategoryId[_selectedCategoryTab];
    if (id == null || id <= 0) return null;
    return id;
  }

  /// 下拉刷新
  Future<void> _refreshDramaList() async {
    await _fetchDramaList(isRefresh: true);
  }

  /// 切换主分类（首行）并联动次行排行
  void _onCategoryChanged(String category) {
    if (_selectedCategoryTab == category && _selectedRankTab != '全部') return;
    setState(() {
      _selectedCategoryTab = category;
      _shownNames.clear();
      _page = 1;

      // 联动次行排行
      if (category == '全部') {
        if (_selectedRankTab != '总热播榜' && _selectedRankTab != '全部') {
          _selectedRankTab = '全部';
        }
      } else if (category == '真人剧') {
        _selectedRankTab = '真人剧榜';
      } else if (category == '漫剧') {
        _selectedRankTab = '漫剧榜';
      } else if (category == 'AI剧') {
        _selectedRankTab = 'AI剧榜';
      }
    });
    _fetchDramaList(isRefresh: true);
  }

  /// 切换排行（次行）并联动首行主分类
  void _onRankChanged(String rank) {
    if (_selectedRankTab == rank) return;
    setState(() {
      _selectedRankTab = rank;
      _shownNames.clear();
      _page = 1;

      // 联动首行主分类
      if (rank == '总热播榜') {
        _selectedCategoryTab = '全部';
      } else if (rank == '真人剧榜') {
        _selectedCategoryTab = '真人剧';
      } else if (rank == '漫剧榜') {
        _selectedCategoryTab = '漫剧';
      } else if (rank == 'AI剧榜') {
        _selectedCategoryTab = 'AI剧';
      } else if (rank == '全部') {
        // 次行选中「全部」表示退出榜单，查看首行当前选中的分类全库
      }
    });
    _fetchDramaList(isRefresh: true);
  }

  /// 点击短剧卡片 - 采用红果短剧 (官方原画) 观看源直出播放
  void _onDramaTap(ShortDrama drama) {
    final realId = drama.dramaId.isNotEmpty ? drama.dramaId : drama.id.toString();
    final cover = drama.backdrop.isNotEmpty ? drama.backdrop : drama.cover;
    final totalEps = drama.episodeCount > 0 ? drama.episodeCount : 80;
    final eps = List.generate(totalEps, (i) => (i + 1).toString());
    final epTitles = List.generate(totalEps, (i) => '第${i + 1}集');

    // 提前后台静默预拉取整剧 vid_list 与第 1 集播放计划，实现点击即秒开起播
    unawaited(DuanjuCoreBridge.instance.fetchEpisodeVidList(realId));
    unawaited(DuanjuCoreBridge.instance.prefetchEpisode(realId, 1));

    final initialDetail = SearchResult(
      id: realId,
      title: drama.name,
      poster: cover,
      episodes: eps,
      episodesTitles: epTitles,
      source: 'hongguo',
      sourceName: '精品短剧',
      year: '2026',
      desc: drama.description,
      typeName: drama.author,
    );

    final videoInfo = VideoInfo(
      id: realId,
      source: 'hongguo',
      title: drama.name,
      sourceName: '精品短剧',
      year: '2026',
      cover: cover,
      index: 0,
      totalEpisodes: totalEps,
      playTime: 0,
      totalTime: 0,
      saveTime: 0,
      searchTitle: drama.name,
    );
    Navigator.push(
      context,
      MaterialPageRoute(
        builder: (context) => PlayerScreen(
          videoInfo: videoInfo,
          preferredSource: 'hongguo',
          initialDetail: initialDetail,
        ),
      ),
    );
  }

  /// 显示短剧菜单 (长按) — 跟随主题亮色/暗色, 已收藏显示取消收藏
  void _showDramaMenu(ShortDrama drama) {
    HapticFeedback.mediumImpact();
    final themeService = Provider.of<ThemeService>(context, listen: false);
    final isDark = themeService.isDarkMode;
    final isFavorited = PageCacheService().isFavoritedSync('shortdrama', drama.id.toString());
    showModalBottomSheet(
      context: context,
      backgroundColor: Colors.transparent,
      builder: (ctx) => Container(
        decoration: BoxDecoration(
          color: isDark ? const Color(0xFF2C2C2C) : Colors.white,
          borderRadius: const BorderRadius.vertical(top: Radius.circular(20)),
        ),
        child: SafeArea(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Container(
                margin: const EdgeInsets.only(top: 12),
                width: 36,
                height: 4,
                decoration: BoxDecoration(
                  color: isDark ? Colors.grey[600] : Colors.grey[400],
                  borderRadius: BorderRadius.circular(2),
                ),
              ),
              Padding(
                padding: const EdgeInsets.all(20),
                child: Text(
                  drama.name,
                  style: TextStyle(
                    color: isDark ? Colors.white : Colors.black87,
                    fontSize: 16,
                    fontWeight: FontWeight.w600,
                  ),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
              ),
              Divider(
                color: isDark ? const Color(0xFF3A3A3A) : Colors.grey[200],
                height: 1,
              ),
              ListTile(
                leading: const Icon(Icons.play_arrow, color: Color(0xFF22C55E)),
                title: Text('播放', style: TextStyle(color: isDark ? Colors.white : Colors.black87)),
                onTap: () {
                  Navigator.pop(ctx);
                  _onDramaTap(drama);
                },
              ),
              ListTile(
                leading: Icon(
                  isFavorited ? Icons.favorite : Icons.favorite_border,
                  color: const Color(0xFFE74C3C),
                ),
                title: Text(
                  isFavorited ? '取消收藏' : '收藏',
                  style: TextStyle(color: isDark ? Colors.white : Colors.black87),
                ),
                onTap: () async {
                  Navigator.pop(ctx);
                  await _toggleFavorite(drama);
                },
              ),
              ListTile(
                leading: Icon(Icons.info_outline, color: isDark ? Colors.white70 : Colors.grey[600]),
                title: Text('查看详情', style: TextStyle(color: isDark ? Colors.white : Colors.black87)),
                onTap: () {
                  Navigator.pop(ctx);
                  _onDramaTap(drama);
                },
              ),
              const SizedBox(height: 8),
            ],
          ),
        ),
      ),
    );
  }

  /// 切换收藏
  Future<void> _toggleFavorite(ShortDrama drama) async {
    final videoInfo = VideoInfo(
      id: drama.id.toString(),
      source: 'shortdrama',
      title: drama.name,
      sourceName: '',
      year: '',
      cover: drama.cover,
      index: 0,
      totalEpisodes: drama.episodeCount,
      playTime: 0,
      totalTime: 0,
      saveTime: 0,
      searchTitle: drama.name,
    );
    try {
      final result = await PageCacheService().toggleFavorite(
        'shortdrama',
        drama.id.toString(),
        videoInfo.toJson(),
        context,
      );
      if (result.success) {
        await FavoritesGrid.refreshFavorites();
        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            const SnackBar(
              content: Text('已加入收藏'),
              duration: Duration(seconds: 1),
            ),
          );
        }
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('收藏失败: $e')),
        );
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    return Consumer<ThemeService>(
      builder: (context, themeService, child) {
        return RefreshIndicator(
          onRefresh: _refreshDramaList,
          color: const Color(0xFF22C55E),
          child: CustomScrollView(
            controller: _scrollController,
            slivers: [
              // 顶部标题
              SliverToBoxAdapter(
                child: _buildHeader(),
              ),
              // 筛选区（与电视剧页风格一致：白底圆角容器，双行标签）
              SliverToBoxAdapter(
                child: _buildFilterSection(themeService),
              ),
              const SliverToBoxAdapter(child: SizedBox(height: 12)),
              // 内容区域
              if (_isLoading && _dramaList.isEmpty)
                const SliverFillRemaining(
                  hasScrollBody: false,
                  child: Center(
                    child: PulsingDotsIndicator(),
                  ),
                )
              else if (_errorMessage != null && _dramaList.isEmpty)
                SliverFillRemaining(
                  hasScrollBody: false,
                  child: _buildErrorState(themeService),
                )
              else if (_dramaList.isEmpty && !_isLoading)
                SliverFillRemaining(
                  hasScrollBody: false,
                  child: _buildEmptyState(themeService),
                )
              else
                _buildDramaGrid(themeService),
              // 底部加载更多指示器
              if (_dramaList.isNotEmpty) ...[
                SliverToBoxAdapter(
                  child: _buildBottomIndicator(themeService),
                ),
              ],
            ],
          ),
        );
      },
    );
  }

  /// 构建顶部标题（独立短剧搜索入口，不混入常规影视搜索）
  Widget _buildHeader() {
    final isDark = Theme.of(context).brightness == Brightness.dark;
    return Padding(
      padding: const EdgeInsets.fromLTRB(20, 20, 16, 8),
      child: Row(
        mainAxisAlignment: MainAxisAlignment.spaceBetween,
        crossAxisAlignment: CrossAxisAlignment.center,
        children: [
          Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              GestureDetector(
                onLongPress: _showGlobalDiagnosticSheet,
                child: Text(
                  '短剧',
                  style: FontUtils.poppins(
                    context,
                    fontSize: 28,
                    fontWeight: FontWeight.w600,
                    color: Theme.of(context).textTheme.titleLarge?.color,
                  ),
                ),
              ),
              const SizedBox(height: 4),
              SizedBox(
                height: 20, // 固定高度确保一致性
                child: Text(
                  '精彩短剧，一刷到底',
                  style: FontUtils.poppins(
                    context,
                    fontSize: 14,
                    color: Theme.of(context).textTheme.bodySmall?.color,
                  ),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
              ),
            ],
          ),
          InkWell(
            onTap: _showShortDramaSearchSheet,
            borderRadius: BorderRadius.circular(20),
            child: Container(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
              decoration: BoxDecoration(
                color: isDark
                    ? Colors.white.withOpacity(0.1)
                    : Colors.black.withOpacity(0.06),
                borderRadius: BorderRadius.circular(20),
                border: Border.all(
                  color: isDark
                      ? Colors.white.withOpacity(0.14)
                      : Colors.black.withOpacity(0.08),
                ),
              ),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  const Icon(
                    Icons.search_rounded,
                    size: 16,
                    color: Color(0xFF22C55E),
                  ),
                  const SizedBox(width: 5),
                  Text(
                    '搜短剧',
                    style: FontUtils.poppins(
                      context,
                      fontSize: 13,
                      fontWeight: FontWeight.w500,
                      color: Theme.of(context).textTheme.bodyMedium?.color,
                    ),
                  ),
                ],
              ),
            ),
          ),
        ],
      ),
    );
  }

  /// 打开专属精品短剧搜索弹窗（独立于常规搜索与电视剧/电影/动漫/综艺）
  void _showShortDramaSearchSheet() {
    showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      backgroundColor: Colors.transparent,
      builder: (ctx) => _ShortDramaSearchSheet(
        onDramaTap: _onDramaTap,
      ),
    );
  }

  /// 打开全局播放诊断与日记底栏面板 (支持一键复制，用户排查神器)
  Future<void> _showGlobalDiagnosticSheet() async {
    final nativeReport = await DuanjuCoreBridge.instance.getDiagnosticReport();
    final nativeLogs = await DuanjuCoreBridge.instance.getDiagnosticLogs();
    final currentDev = await DuanjuCoreBridge.instance.getCurrentDeviceIdentity();
    final localEntries = DiaryService.getAll()
        .where((e) => e.contains('短剧') || e.contains('Duanju') || e.contains('Player'))
        .toList();

    if (!mounted) return;

    await showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      backgroundColor: const Color(0xFF111827),
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(20)),
      ),
      builder: (ctx) {
        String activeDid = currentDev['deviceId'] ?? '';
        final combinedReport = StringBuffer();
        combinedReport.writeln(nativeReport);
        combinedReport.writeln('\n=== 本地 Flutter 最近短剧日记 ===');
        if (localEntries.isEmpty) {
          combinedReport.writeln('(暂无 Flutter 短剧日记)');
        } else {
          for (final e in localEntries.reversed.take(40)) {
            combinedReport.writeln(e);
          }
        }
        if (nativeLogs.isNotEmpty) {
          combinedReport.writeln('\n=== Android 原生底层全量日志 ===');
          combinedReport.writeln(nativeLogs);
        }
        final reportText = combinedReport.toString();

        return SafeArea(
          child: Container(
            height: MediaQuery.of(context).size.height * 0.78,
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Center(
                  child: Container(
                    width: 40,
                    height: 4,
                    margin: const EdgeInsets.only(bottom: 12),
                    decoration: BoxDecoration(
                      color: Colors.white24,
                      borderRadius: BorderRadius.circular(2),
                    ),
                  ),
                ),
                Row(
                  mainAxisAlignment: MainAxisAlignment.spaceBetween,
                  children: [
                    const Row(
                      children: [
                        Icon(Icons.terminal_rounded, color: Color(0xFF38BDF8), size: 20),
                        SizedBox(width: 8),
                        Text(
                          '短剧全局诊断与自愈',
                          style: TextStyle(
                            color: Colors.white,
                            fontSize: 16,
                            fontWeight: FontWeight.bold,
                          ),
                        ),
                      ],
                    ),
                    IconButton(
                      icon: const Icon(Icons.close, color: Colors.white70),
                      onPressed: () => Navigator.pop(ctx),
                    ),
                  ],
                ),
                const SizedBox(height: 8),
                Container(
                  padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
                  decoration: BoxDecoration(
                    color: const Color(0xFF1F2937),
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(color: Colors.white10),
                  ),
                  child: const Row(
                    children: [
                      Icon(Icons.info_outline, color: Color(0xFF38BDF8), size: 16),
                      SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          '若短剧遇到播放受阻或连续空响应，可点击「重置设备解封」换发全新注册ID。',
                          style: TextStyle(color: Colors.white70, fontSize: 12),
                        ),
                      ),
                    ],
                  ),
                ),
                // 当前设备身份展示卡片
                Container(
                  margin: const EdgeInsets.only(top: 6),
                  padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
                  decoration: BoxDecoration(
                    color: const Color(0xFF0F172A),
                    borderRadius: BorderRadius.circular(6),
                    border: Border.all(color: Colors.white12),
                  ),
                  child: Row(
                    children: [
                      const Icon(Icons.fingerprint, color: Color(0xFF10B981), size: 14),
                      const SizedBox(width: 6),
                      Expanded(
                        child: Text(
                          '当前设备ID: ${activeDid.isNotEmpty ? activeDid : "自动注册中"}',
                          style: const TextStyle(color: Color(0xFF94A3B8), fontSize: 11, fontFamily: 'monospace'),
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                      Container(
                        padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                        decoration: BoxDecoration(
                          color: const Color(0xFF10B981).withValues(alpha: 0.15),
                          borderRadius: BorderRadius.circular(4),
                        ),
                        child: const Text('已就绪', style: TextStyle(color: Color(0xFF34D399), fontSize: 10)),
                      ),
                    ],
                  ),
                ),
                const SizedBox(height: 10),
                Expanded(
                  child: Container(
                    padding: const EdgeInsets.all(12),
                    decoration: BoxDecoration(
                      color: const Color(0xFF030712),
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(color: Colors.white12),
                    ),
                    child: SingleChildScrollView(
                      child: SelectableText(
                        reportText,
                        style: const TextStyle(
                          color: Color(0xFFE5E7EB),
                          fontSize: 12,
                          fontFamily: 'monospace',
                          height: 1.4,
                        ),
                      ),
                    ),
                  ),
                ),
                const SizedBox(height: 12),
                Row(
                  children: [
                    Expanded(
                      flex: 4,
                      child: ElevatedButton.icon(
                        style: ElevatedButton.styleFrom(
                          backgroundColor: const Color(0xFF2563EB),
                          foregroundColor: Colors.white,
                          padding: const EdgeInsets.symmetric(vertical: 12),
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(10),
                          ),
                        ),
                        icon: const Icon(Icons.copy_rounded, size: 16),
                        label: const Text('复制日记', style: TextStyle(fontWeight: FontWeight.bold, fontSize: 13)),
                        onPressed: () async {
                          await Clipboard.setData(ClipboardData(text: reportText));
                          if (!mounted) return;
                          ScaffoldMessenger.of(context).showSnackBar(
                            const SnackBar(
                              content: Text('已复制诊断日记到剪贴板，可直接发送给开发者！'),
                              backgroundColor: Color(0xFF16A34A),
                            ),
                          );
                        },
                      ),
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      flex: 5,
                      child: ElevatedButton.icon(
                        style: ElevatedButton.styleFrom(
                          backgroundColor: const Color(0xFFDC2626),
                          foregroundColor: Colors.white,
                          padding: const EdgeInsets.symmetric(vertical: 12),
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(10),
                          ),
                        ),
                        icon: const Icon(Icons.refresh_rounded, size: 16),
                        label: const Text('重置设备身份', style: TextStyle(fontWeight: FontWeight.bold, fontSize: 13)),
                        onPressed: () async {
                          Navigator.pop(ctx);
                          if (!mounted) return;
                          ScaffoldMessenger.of(context).showSnackBar(
                            const SnackBar(
                              content: Text('正在换发全新红果设备 ID...'),
                              duration: Duration(seconds: 2),
                            ),
                          );
                          final fresh = await DuanjuCoreBridge.instance.resetDeviceSession();
                          final newId = fresh['deviceId']?.toString() ?? '';
                          if (!mounted) return;
                          ScaffoldMessenger.of(context).showSnackBar(
                            SnackBar(
                              content: Text('已换发新设备ID: $newId！'),
                              backgroundColor: const Color(0xFF16A34A),
                            ),
                          );
                        },
                      ),
                    ),
                    const SizedBox(width: 8),
                    OutlinedButton(
                      style: OutlinedButton.styleFrom(
                        foregroundColor: Colors.white70,
                        side: const BorderSide(color: Colors.white24),
                        padding: const EdgeInsets.symmetric(vertical: 12, horizontal: 12),
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(10),
                        ),
                      ),
                      child: const Text('清空'),
                      onPressed: () async {
                        await DuanjuCoreBridge.instance.clearDiagnosticLogs();
                        DiaryService.clear();
                        Navigator.pop(ctx);
                        if (mounted) {
                          ScaffoldMessenger.of(context).showSnackBar(
                            const SnackBar(content: Text('已清空日记记录')),
                          );
                        }
                      },
                    ),
                  ],
                ),
              ],
            ),
          ),
        );
      },
    );
  }

  /// 构建筛选区（与电视剧页风格一致：白底/半透明圆角卡片，首行主分类 + 次行排行，双向互动）
  Widget _buildFilterSection(ThemeService themeService) {
    return Container(
      width: double.infinity,
      margin: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
      padding: const EdgeInsets.symmetric(vertical: 12, horizontal: 16),
      decoration: BoxDecoration(
        color: themeService.isDarkMode
            ? Colors.white.withOpacity(0.1)
            : Colors.white.withOpacity(0.8),
        borderRadius: BorderRadius.circular(12),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          // 首行：主分类（全部、真人剧、漫剧、AI剧）
          _buildFilterRow(
            label: '分类',
            tabs: _categoryTabs,
            selectedTab: _selectedCategoryTab,
            onTabChanged: _onCategoryChanged,
          ),
          const SizedBox(height: 12),
          // 次行：排行（对标红果鉴官方四大榜单，与主分类双向联动）
          _buildFilterRow(
            label: '排行',
            tabs: _rankTabs,
            selectedTab: _selectedRankTab,
            onTabChanged: _onRankChanged,
          ),
        ],
      ),
    );
  }

  /// 构建单行筛选行（标题 + 横向胶囊标签）
  Widget _buildFilterRow({
    required String label,
    required List<String> tabs,
    required String selectedTab,
    required ValueChanged<String> onTabChanged,
  }) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          label,
          style: FontUtils.poppins(context,
            fontSize: 14,
            fontWeight: FontWeight.w500,
            color: Theme.of(context).textTheme.bodyMedium?.color,
          ),
        ),
        const SizedBox(height: 8),
        SingleChildScrollView(
          scrollDirection: Axis.horizontal,
          child: CapsuleTabSwitcher(
            tabs: tabs,
            selectedTab: selectedTab,
            onTabChanged: onTabChanged,
          ),
        ),
      ],
    );
  }

  /// 构建短剧网格
  Widget _buildDramaGrid(ThemeService themeService) {
    final bool isPC = DeviceUtils.isPC();
    final double screenWidth = MediaQuery.of(context).size.width;

    int crossAxisCount;
    double horizontalPadding;

    if (isPC) {
      if (screenWidth > 1200) {
        crossAxisCount = 6;
      } else if (screenWidth > 900) {
        crossAxisCount = 5;
      } else {
        crossAxisCount = 4;
      }
      horizontalPadding = 24;
    } else if (DeviceUtils.isTablet(context)) {
      // 平板模式：根据屏幕宽度动态展示 6～8 列
      crossAxisCount = DeviceUtils.getTabletColumnCount(context);
      horizontalPadding = 16;
    } else {
      crossAxisCount = 3;
      horizontalPadding = 12;
    }

    final double gridWidth = screenWidth - horizontalPadding * 2;
    final double spacing = isPC ? 16.0 : 12.0;
    final double cardWidth = (gridWidth - spacing * (crossAxisCount - 1)) / crossAxisCount;
    // 平板 6~8 列下卡片更窄,行间距收紧 + 文字区按 cardWidth 缩放,避免海报视觉松散
    final double mainAxisSpacing = isPC ? 16.0 : 12.0;
    // PC 大卡文字区给 22,手机/平板窄卡统一给 16,与 ShortDramaCard 内部缩字号一致
    final double textAreaHeight = cardWidth < 200 ? 16.0 : 22.0;

    return SliverPadding(
      padding: EdgeInsets.symmetric(horizontal: horizontalPadding),
      sliver: SliverGrid(
        gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
          crossAxisCount: crossAxisCount,
          mainAxisSpacing: mainAxisSpacing,
          crossAxisSpacing: spacing,
          childAspectRatio: cardWidth / (cardWidth * 1.5 + textAreaHeight),
        ),
        delegate: SliverChildBuilderDelegate(
          (context, index) {
            final drama = _dramaList[index];
            return ShortDramaCard(
              drama: drama,
              cardWidth: cardWidth,
              onTap: () => _onDramaTap(drama),
              onLongPress: () => _showDramaMenu(drama),
            );
          },
          childCount: _dramaList.length,
        ),
      ),
    );
  }

  /// 构建空状态
  Widget _buildEmptyState(ThemeService themeService) {
    return Center(
      child: Column(
        mainAxisAlignment: MainAxisAlignment.center,
        children: [
          Icon(
            Icons.movie_filter_outlined,
            size: 64,
            color: themeService.isDarkMode
                ? Colors.white.withOpacity(0.3)
                : Colors.grey[400],
          ),
          const SizedBox(height: 16),
          Text(
            '暂无短剧内容',
            style: FontUtils.poppins(context,
              fontSize: 16,
              fontWeight: FontWeight.w500,
              color: themeService.isDarkMode
                  ? const Color(0xFFb0b0b0)
                  : const Color(0xFF7f8c8d),
            ),
          ),
          const SizedBox(height: 8),
          Text(
            '下拉刷新试试',
            style: FontUtils.poppins(context,
              fontSize: 13,
              color: themeService.isDarkMode
                  ? Colors.white.withOpacity(0.4)
                  : Colors.grey[500],
            ),
          ),
        ],
      ),
    );
  }

  /// 构建错误状态
  Widget _buildErrorState(ThemeService themeService) {
    return Center(
      child: Column(
        mainAxisAlignment: MainAxisAlignment.center,
        children: [
          Icon(
            Icons.error_outline,
            size: 64,
            color: themeService.isDarkMode
                ? Colors.white.withOpacity(0.3)
                : Colors.grey[400],
          ),
          const SizedBox(height: 16),
          Text(
            _errorMessage ?? '加载失败',
            style: FontUtils.poppins(context,
              fontSize: 16,
              fontWeight: FontWeight.w500,
              color: themeService.isDarkMode
                  ? const Color(0xFFb0b0b0)
                  : const Color(0xFF7f8c8d),
            ),
          ),
          const SizedBox(height: 16),
          TextButton(
            onPressed: _refreshDramaList,
            child: Text(
              '重试',
              style: FontUtils.poppins(context,
                fontSize: 14,
                fontWeight: FontWeight.w500,
                color: const Color(0xFF27ae60),
              ),
            ),
          ),
        ],
      ),
    );
  }

  /// 构建底部指示器
  Widget _buildBottomIndicator(ThemeService themeService) {
    if (_isLoadingMore) {
      return const Padding(
        padding: EdgeInsets.all(16.0),
        child: PulsingDotsIndicator(),
      );
    }

    if (!_hasMore && _dramaList.isNotEmpty) {
      return Container(
        width: double.infinity,
        padding: const EdgeInsets.fromLTRB(16, 8, 16, 24),
        child: Column(
          children: [
            Container(
              width: 60,
              height: 2,
              decoration: BoxDecoration(
                color: themeService.isDarkMode
                    ? Colors.white.withOpacity(0.3)
                    : Colors.grey.withOpacity(0.4),
                borderRadius: BorderRadius.circular(1),
              ),
            ),
            const SizedBox(height: 12),
            Text(
              '已经到底啦~',
              style: FontUtils.poppins(context,
                fontSize: 14,
                color: themeService.isDarkMode
                    ? Colors.white.withOpacity(0.6)
                    : Colors.grey[600],
                fontWeight: FontWeight.w400,
              ),
            ),
            const SizedBox(height: 4),
            Text(
              '共 ${_dramaList.length} 部短剧',
              style: FontUtils.poppins(context,
                fontSize: 12,
                color: themeService.isDarkMode
                    ? Colors.white.withOpacity(0.4)
                    : Colors.grey[500],
                fontWeight: FontWeight.w300,
              ),
            ),
          ],
        ),
      );
    }

    return const SizedBox(height: 50);
  }
}

/// 精品短剧独立搜索弹窗（只检索红果精品短剧源，不混入常规影视）
class _ShortDramaSearchSheet extends StatefulWidget {
  final ValueChanged<ShortDrama> onDramaTap;

  const _ShortDramaSearchSheet({required this.onDramaTap});

  @override
  State<_ShortDramaSearchSheet> createState() => _ShortDramaSearchSheetState();
}

class _ShortDramaSearchSheetState extends State<_ShortDramaSearchSheet> {
  final TextEditingController _controller = TextEditingController();
  final FocusNode _focusNode = FocusNode();
  bool _isSearching = false;
  bool _hasSearched = false;
  String? _searchError;
  List<ShortDrama> _searchResults = const [];

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) _focusNode.requestFocus();
    });
  }

  @override
  void dispose() {
    _controller.dispose();
    _focusNode.dispose();
    super.dispose();
  }

  Future<void> _doSearch() async {
    final q = _controller.text.trim();
    if (q.isEmpty) return;
    _focusNode.unfocus();
    setState(() {
      _isSearching = true;
      _hasSearched = true;
      _searchError = null;
      _searchResults = const [];
    });
    try {
      final results = await ShortDramaDirectService.searchDramas(q)
          .timeout(const Duration(seconds: 15), onTimeout: () => const []);
      if (!mounted) return;
      setState(() {
        _searchResults = results;
        _isSearching = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _searchError = '搜索短剧失败: $e';
        _isSearching = false;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final isDark = Theme.of(context).brightness == Brightness.dark;
    final sheetHeight = MediaQuery.of(context).size.height * 0.82;
    return Container(
      height: sheetHeight,
      decoration: BoxDecoration(
        color: isDark ? const Color(0xFF18181B) : Colors.white,
        borderRadius: const BorderRadius.vertical(top: Radius.circular(20)),
      ),
      child: Column(
        children: [
          Container(
            margin: const EdgeInsets.only(top: 10, bottom: 8),
            width: 38,
            height: 4,
            decoration: BoxDecoration(
              color: isDark ? Colors.white24 : Colors.black12,
              borderRadius: BorderRadius.circular(2),
            ),
          ),
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 4, 16, 10),
            child: Row(
              children: [
                Expanded(
                  child: TextField(
                    controller: _controller,
                    focusNode: _focusNode,
                    textInputAction: TextInputAction.search,
                    onSubmitted: (_) => _doSearch(),
                    decoration: InputDecoration(
                      hintText: '搜索精品短剧（仅限短剧专库）',
                      prefixIcon: const Icon(Icons.search_rounded,
                          color: Color(0xFF22C55E)),
                      filled: true,
                      fillColor: isDark
                          ? Colors.white.withOpacity(0.08)
                          : Colors.grey[100],
                      contentPadding: const EdgeInsets.symmetric(
                          horizontal: 14, vertical: 10),
                      border: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(12),
                        borderSide: BorderSide.none,
                      ),
                    ),
                  ),
                ),
                const SizedBox(width: 8),
                ElevatedButton(
                  onPressed: _isSearching ? null : _doSearch,
                  style: ElevatedButton.styleFrom(
                    backgroundColor: const Color(0xFF22C55E),
                    foregroundColor: Colors.white,
                    padding: const EdgeInsets.symmetric(
                        horizontal: 16, vertical: 12),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(12),
                    ),
                  ),
                  child: const Text('搜索'),
                ),
              ],
            ),
          ),
          Expanded(
            child: _isSearching
                ? const Center(child: PulsingDotsIndicator())
                : _searchError != null
                    ? Center(
                        child: Text(
                          _searchError!,
                          style: const TextStyle(color: Colors.redAccent),
                        ),
                      )
                    : _hasSearched && _searchResults.isEmpty
                        ? Center(
                            child: Text(
                              '未找到相关短剧，换个关键词试试',
                              style: TextStyle(
                                color: isDark ? Colors.white38 : Colors.grey,
                              ),
                            ),
                          )
                        : !_hasSearched
                            ? Center(
                                child: Text(
                                  '仅搜索独立的「精品短剧」官方原画片库',
                                  style: TextStyle(
                                    color:
                                        isDark ? Colors.white38 : Colors.grey,
                                  ),
                                ),
                              )
                            : ListView.separated(
                                padding: const EdgeInsets.all(16),
                                itemCount: _searchResults.length,
                                separatorBuilder: (_, __) =>
                                    const Divider(height: 16),
                                itemBuilder: (context, index) {
                                  final d = _searchResults[index];
                                  return ListTile(
                                    contentPadding: EdgeInsets.zero,
                                    leading: ClipRRect(
                                      borderRadius: BorderRadius.circular(6),
                                      child: CachedNetworkImage(
                                        imageUrl: UserDataService
                                            .buildShortDramaImageUrl(d.cover),
                                        cacheManager:
                                            LunaCacheManager.instance,
                                        width: 48,
                                        height: 64,
                                        fit: BoxFit.cover,
                                        placeholder: (context, url) =>
                                            Container(
                                          width: 48,
                                          height: 64,
                                          color: isDark
                                              ? Colors.white12
                                              : Colors.grey[200],
                                        ),
                                        errorWidget: (context, url, error) =>
                                            Container(
                                          width: 48,
                                          height: 64,
                                          color: isDark
                                              ? Colors.white12
                                              : Colors.grey[200],
                                          child:
                                              const Icon(Icons.movie, size: 24),
                                        ),
                                      ),
                                    ),
                                    title: Text(
                                      d.name,
                                      maxLines: 1,
                                      overflow: TextOverflow.ellipsis,
                                      style: const TextStyle(
                                          fontWeight: FontWeight.w600),
                                    ),
                                    subtitle: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        const SizedBox(height: 4),
                                        Text(
                                          '共 ${d.episodeCount > 0 ? d.episodeCount : 80} 集 · 精品短剧官方原画',
                                          style: const TextStyle(
                                            fontSize: 12,
                                            color: Color(0xFF22C55E),
                                            fontWeight: FontWeight.w500,
                                          ),
                                        ),
                                        if (d.description.isNotEmpty) ...[
                                          const SizedBox(height: 2),
                                          Text(
                                            d.description,
                                            maxLines: 1,
                                            overflow: TextOverflow.ellipsis,
                                            style: TextStyle(
                                              fontSize: 11,
                                              color: isDark
                                                  ? Colors.white54
                                                  : Colors.black45,
                                            ),
                                          ),
                                        ],
                                      ],
                                    ),
                                    trailing: const Icon(
                                      Icons.play_circle_fill_rounded,
                                      color: Color(0xFF22C55E),
                                      size: 30,
                                    ),
                                    onTap: () {
                                      Navigator.pop(context);
                                      widget.onDramaTap(d);
                                    },
                                  );
                                },
                              ),
          ),
        ],
      ),
    );
  }
}
