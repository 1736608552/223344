package org.moontechlab.selenetv.data.server

import android.util.Log
import org.moontechlab.selenetv.data.SourcesRepository
import org.moontechlab.selenetv.data.local.LocalStore
import org.moontechlab.selenetv.model.LiveSource
import org.moontechlab.selenetv.model.SearchResource
import org.moontechlab.selenetv.service.ApiService

/**
 * 服务端模式的源仓库实现（v2.9.40 重写取数策略）。
 *
 * 搜索源列表改为「内存缓存 → 短超时网络 → 本地备份」三级取法。
 *
 * 旧实现是 1:1 委托 [ApiService.getSearchResources]，而该方法走 30s 超时的 apiClient。
 * 由于 SearchService.localSearch 是在**搜索协程的第一行**同步调用本方法，服务端慢 / 不通时
 * 整轮搜索被卡在 30s 上，一个源都不出 —— 现场表现就是「一直转圈、很久才出源」，
 * 且切换 DoH 开关毫无改善（这是 HTTP 请求超时，不是 DNS）。
 *
 * 源列表是「带本地备份、晚几秒到也无所谓」的静态数据，搜索首帧绝不该等它。
 */
object ServerSourcesRepository : SourcesRepository {
    private const val TAG = "ServerSources"
    private const val CACHE_TTL_MS = 3 * 60 * 1000L
    private const val FAST_TIMEOUT_MS = 4_000L

    @Volatile private var cached: List<SearchResource>? = null
    @Volatile private var cachedAtMs = 0L

    /** 源表被改过（导入订阅 / 切换模式）后调用，避免继续吐旧表。 */
    fun invalidateCache() {
        cached = null
        cachedAtMs = 0L
    }

    override fun getSearchResources(): List<SearchResource> {
        val now = System.currentTimeMillis()
        cached?.let { c ->
            if (c.isNotEmpty() && now - cachedAtMs < CACHE_TTL_MS) return c
        }

        // 1) 短超时网络拉取（4s 封顶，绝不用 30s 的通用客户端）
        val fetched = runCatching { ApiService.getSearchResourcesFast(FAST_TIMEOUT_MS) }.getOrNull()
        if (!fetched.isNullOrEmpty()) {
            cached = fetched
            cachedAtMs = System.currentTimeMillis()
            return fetched
        }

        // 2) 网络失败 / 超时：先用过期缓存，再用本地落盘的源表（含服务端源备份）
        cached?.let { c ->
            if (c.isNotEmpty()) {
                Log.w(TAG, "拉取源列表失败，使用上次成功缓存（${c.size} 个源）")
                return c
            }
        }
        val local = LocalStore.getSearchSources()
        if (local.isNotEmpty()) {
            Log.w(TAG, "拉取源列表失败，回退本地源表（${local.size} 个源）")
            return local
        }
        Log.e(TAG, "拉取源列表失败且本地无备份，搜索将无可用源")
        return emptyList()
    }

    override fun getLiveSources(): List<LiveSource> = ApiService.getLiveSources()
}
