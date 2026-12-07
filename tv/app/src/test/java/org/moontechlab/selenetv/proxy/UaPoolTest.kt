package org.moontechlab.selenetv.proxy

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v2.9.6 回归：TV 端播放身份基线。
 *
 * 事故背景：2.9.0 建了 UaPool（按 host 稳定绑定），注释里写明要删掉
 * FastStreamProxy 的 `WHITELIST_USER_AGENTS` / `getRandomWhitelistUa()`，
 * 但实际漏做 —— 拉清单/拉分片仍在 SecureRandom 随机取身份。同一集的
 * 400 个分片可能轮换 4 个 UA，严格源上表现为偶发 403 / 偶发卡顿。
 *
 * 同时手机端同类缺陷已确认能造成「黑屏 + 00:00 / 00:00」：`fnv1a(host) % 4`
 * 把 7 个真实采集源里的 6 个绑到了非白名单身份（v.gsuus.com→华为、
 * hn.bfvvs.com→鸿蒙、hd.kuktxu.com→小米…），源站按 UA 白名单放行，
 * 被拦就拿不到 m3u8；而播放器对 manifest 解析失败是静默的 —— 只给空时间轴。
 *
 * 本测试把「默认身份 = 夸克」钉死，任何人改回哈希/随机都会先红。
 */
class UaPoolTest {

    /** v2.8.26 里硬编码的那一条，逐字对照。 */
    private val baselineQuarkUa =
        "Mozilla/5.0 (Linux; Android 14; 22081212C Build/UP1A.231005.007); " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.260 " +
            "Mobile Safari/537.36 Quark/7.4.3.700"

    @Before
    fun setUp() {
        UaPool.reset()
    }

    @After
    fun tearDown() {
        UaPool.reset()
    }

    @Test
    fun whitelistHeadIsBaselineString() {
        assertEquals(baselineQuarkUa, UaPool.whitelist[0].ua)
    }

    @Test
    fun defaultIdentityIsQuarkForRealHosts() {
        // 来自真实采集接口的实际 CDN 域名（gsyun / hnyun / jinyingyun / hhyun）
        val hosts = listOf(
            "v.gsuus.com",
            "hn.bfvvs.com",
            "play.hhuus.com",
            "hd.kuktxu.com",
            "v6.ppqrrs.com",
            "yv14.qwe132456.cc",
            "v6.adfg8.vip",
        )
        for (h in hosts) {
            assertEquals("host 漂移: $h", baselineQuarkUa, UaPool.forHost(h))
        }
    }

    @Test
    fun emptyAndMalformedHostResolveToQuark() {
        assertEquals(baselineQuarkUa, UaPool.forHost(""))
        assertEquals(baselineQuarkUa, UaPool.forHost(UaPool.hostOf("::::not a url")))
    }

    @Test
    fun headersCarryUaRefererAccept() {
        val h = UaPool.headers("https://v.gsuus.com/play/abc/index.m3u8")
        assertEquals(baselineQuarkUa, h["User-Agent"])
        assertEquals("https://v.gsuus.com/", h["Referer"])
        assertEquals("*/*", h["Accept"])
        assertTrue((h["Accept-Language"] ?: "").isNotEmpty())
    }

    @Test
    fun refererKeepsOriginOnly() {
        val h = UaPool.headers("https://hn.bfvvs.com/20261207/x/index.m3u8?t=1")
        assertEquals("https://hn.bfvvs.com/", h["Referer"])
        assertTrue(!(h["Referer"] ?: "").contains("20261207"))
    }

    @Test
    fun twoFailuresPromoteIdentity() {
        val host = "v.gsuus.com"
        val before = UaPool.forHost(host)
        assertEquals(baselineQuarkUa, before)

        UaPool.reportFailure(host, before)
        assertEquals("失败 1 次不应切换", before, UaPool.forHost(host))

        UaPool.reportFailure(host, before)
        val after = UaPool.forHost(host)
        assertNotEquals("失败 2 次应切换身份", before, after)
        assertEquals(UaPool.whitelist[1].ua, after)
    }

    @Test
    fun resetRestoresBaseline() {
        val host = "v.gsuus.com"
        val base = UaPool.forHost(host)
        UaPool.reportFailure(host, base)
        UaPool.reportFailure(host, base)
        assertNotEquals(base, UaPool.forHost(host))

        UaPool.reset()
        assertEquals(base, UaPool.forHost(host))
        assertEquals(baselineQuarkUa, UaPool.forHost(host))
    }
}
