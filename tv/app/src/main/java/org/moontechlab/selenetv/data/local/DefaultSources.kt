package org.moontechlab.selenetv.data.local

import org.moontechlab.selenetv.model.SearchResource

/**
 * 内置默认搜索源表（v2.9.40）。
 *
 * 用途：**最后兜底**。电视裸网下有三种情况会拿不到服务端源表 ——
 *   1. 服务端部署在 Vercel，电视到该域名的链路差 / 被阻断；
 *   2. 搜索过程中服务端 2.5s 无结果，首源兜底切到本地直连，而直连又要拉源表；
 *   3. 首次安装、本地备份还没写入。
 * 这三种情况下若源表为空，搜索会直接报「没有可用的搜索资源」，整页无源。
 *
 * 这份表与服务端 `/api/search/resources` 的默认配置同源（key 完全一致，
 * 保证播放记录 / 换源 / 聚合分组按同一 key 对齐）。它是兜底而非主路径：
 * 服务端能通时永远优先用服务端表，用户自定义订阅也优先于它。
 */
object DefaultSources {

    val SEARCH_SOURCES: List<SearchResource> = listOf(
        SearchResource("01_glgl_live", "⚡咕噜专线代理解析 (Live M3U8)", "http://glgl.tv/live.m3u8?url=", from = "config"),
        SearchResource("02_1ljx_main", "⚡1号线路 (咕噜官方主力解析)", "https://1ljx.com/?url=", from = "config"),
        SearchResource("03_1ljx_api", "⚡1号线路 (API直连切片)", "https://1ljx.com/api.php?url=", from = "config"),
        SearchResource("04_ucyy_accelerator", "🦉UC影音加速专线 (ucyy)", "http://ucyy.cn/?url=", from = "config"),
        SearchResource("05_xmflv_jx", "⚡虾米极速秒播解析", "https://jx.xmflv.com/?url=", from = "config"),
        SearchResource("06_playerjy_jx", "⚡金鹰蓝光大片解析", "https://jx.playerjy.com/?url=", from = "config"),
        SearchResource("07_jsonplayer_jx", "🎬M3U8切片聚合通用解析", "https://jx.jsonplayer.com/player/?url=", from = "config"),
        SearchResource("08_lz_slice", "🟢量子专线(秒播切片)", "https://cj.lziapi.com/api.php/provide/vod/", from = "config"),
        SearchResource("09_hn_res", "🔴红牛资源(超清综合)", "https://www.hongniuzy2.com/api.php/provide/vod/", from = "config"),
        SearchResource("10_bf_line", "⚡暴风专线(高速秒播)", "https://bfzyapi.com/api.php/provide/vod/", from = "config"),
        SearchResource("11_jy_movie", "🦅金鹰影视(蓝光大片)", "https://jyzyapi.com/api.php/provide/vod/", from = "config"),
        SearchResource("12_gs_speed", "🚀光速专线(高并发节点)", "https://api.guangsuapi.com/api.php/provide/vod/", from = "config"),
        SearchResource("13_xl_hot", "⭐新浪影视(热播更新)", "https://api.xinlangapi.com/xinlangapi.php/provide/vod/", from = "config"),
        SearchResource("14_ikun_pure", "🐥iKun资源(纯净秒播)", "https://ikunzyapi.com/api.php/provide/vod/", from = "config"),
        SearchResource("15_zd_slice", "🎬最大资源(超清切片)", "https://zuidazy.me/api.php/provide/vod/", from = "config"),
        SearchResource("16_sb_stable", "⚡速播资源(稳定加速)", "https://subocaiji.com/api.php/provide/vod/", from = "config"),
        SearchResource("17_hh_4k", "💎豪华资源(4K蓝光专线)", "https://hhzyapi.com/api.php/provide/vod/", from = "config"),
        SearchResource("18_uk_direct", "🐬U酷资源(极速直连)", "https://api.ukuapi.com/api.php/provide/vod/", from = "config"),
        SearchResource("19_my_line", "🐱猫眼资源(极速专线)", "https://api.maoyanapi.com/api.php/provide/vod/", from = "config"),
        SearchResource("20_js_slice", "⚡极速资源(秒开切片)", "https://jszyapi.com/api.php/provide/vod/", from = "config"),
        SearchResource("21_yh_anime", "🌸樱花动漫(专属番剧)", "https://m3u8.apiyhzy.com/api.php/provide/vod/", from = "config"),
    )
}
