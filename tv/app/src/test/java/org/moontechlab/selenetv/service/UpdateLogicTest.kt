package org.moontechlab.selenetv.service

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.moontechlab.selenetv.model.GithubAsset
import org.moontechlab.selenetv.model.GithubRelease
import org.moontechlab.selenetv.model.UpdateInfo

class UpdateLogicTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val sampleJson = """
        {
          "tag_name": "v1.2.2",
          "name": "v1.2.2",
          "body": "更新日志内容",
          "published_at": "2026-05-28T17:36:10Z",
          "assets": [
            {"name":"SeleneTV-v1.2.2-arm64-v8a.apk","browser_download_url":"https://example.com/a.apk","size":30870406,"content_type":"application/vnd.android.package-archive"},
            {"name":"SeleneTV-v1.2.2-armeabi-v7a.apk","browser_download_url":"https://example.com/b.apk","size":28551167,"content_type":"application/vnd.android.package-archive"}
          ]
        }
    """.trimIndent()

    @Test
    fun parsesReleaseJson() {
        val release = json.decodeFromString<GithubRelease>(sampleJson)
        assertEquals("v1.2.2", release.tagName)
        assertEquals("更新日志内容", release.body)
        assertEquals(2, release.assets.size)
        assertEquals("SeleneTV-v1.2.2-arm64-v8a.apk", release.assets[0].name)
        assertEquals("https://example.com/a.apk", release.assets[0].browserDownloadUrl)
        assertEquals(30870406L, release.assets[0].size)
    }

    @Test
    fun comparesVersionsNumerically() {
        assertTrue(UpdateLogic.compareVersions("1.2.10", "1.2.2") > 0)
        assertTrue(UpdateLogic.compareVersions("v1.3.0", "1.2.9") > 0)
        assertTrue(UpdateLogic.compareVersions("1.2", "1.2.0") == 0)
        assertTrue(UpdateLogic.compareVersions("1.2.2", "1.2.3") < 0)
        assertEquals(0, UpdateLogic.compareVersions("bad", "1.2.2"))
    }

    private val assets = listOf(
        GithubAsset("SeleneTV-v1.2.2-arm64-v8a.apk", "https://example.com/a.apk", 1, ""),
        GithubAsset("SeleneTV-v1.2.2-armeabi-v7a.apk", "https://example.com/b.apk", 2, ""),
    )

    @Test
    fun selectsAssetByDeviceAbiPriority() {
        val r64 = UpdateLogic.selectAsset(listOf("arm64-v8a", "armeabi-v7a"), assets)
        assertEquals("arm64-v8a", r64?.first)
        assertEquals("https://example.com/a.apk", r64?.second?.browserDownloadUrl)

        val r32 = UpdateLogic.selectAsset(listOf("armeabi-v7a", "armeabi"), assets)
        assertEquals("armeabi-v7a", r32?.first)

        assertNull(UpdateLogic.selectAsset(listOf("x86_64", "x86"), assets))
        assertNull(UpdateLogic.selectAsset(listOf("arm64-v8a"), emptyList()))
    }

    private fun release(tag: String, assets: List<GithubAsset>) =
        GithubRelease(tagName = tag, name = tag, body = "log", assets = assets)

    @Test
    fun buildsUpdateInfoOnlyWhenNewerAndAssetPresent() {
        val abis = listOf("arm64-v8a", "armeabi-v7a")

        val info = UpdateLogic.buildUpdateInfo(release("v1.3.0", assets), "1.2.2", abis)
        assertNotNull(info)
        assertEquals("1.3.0", info?.version)
        assertEquals("arm64-v8a", info?.abi)
        assertEquals("https://example.com/a.apk", info?.apkUrl)

        assertNull(UpdateLogic.buildUpdateInfo(release("v1.2.2", assets), "1.2.2", abis))
        assertNull(UpdateLogic.buildUpdateInfo(release("v1.3.0", emptyList()), "1.2.2", abis))
    }

    private val sampleInfo = UpdateInfo(
        version = "1.3.0", title = "v1.3.0", changelog = "log",
        apkUrl = "https://example.com/a.apk", apkSize = 1, abi = "arm64-v8a",
    )

    @Test
    fun shouldPromptHonorsSkipAndCooldownExceptManual() {
        val now = 1_000_000L
        val sixHours = 6 * 60 * 60 * 1000L

        assertTrue(UpdateLogic.shouldPrompt(sampleInfo, null, 0L, now, manual = false))
        assertFalse(UpdateLogic.shouldPrompt(sampleInfo, "1.3.0", 0L, now, manual = false))
        assertFalse(UpdateLogic.shouldPrompt(sampleInfo, null, now + sixHours, now, manual = false))
        assertTrue(UpdateLogic.shouldPrompt(sampleInfo, "1.3.0", now + sixHours, now, manual = true))
    }

    @Test
    fun cooldownConstantIsSixHours() {
        assertEquals(6 * 60 * 60 * 1000L, UpdateLogic.COOLDOWN_MILLIS)
    }

    @Test
    fun selectsHisenseAssetWhenHisenseDevice() {
        val mixedAssets = listOf(
            GithubAsset("LunaTV-Mobile-v2.6.122-arm64-v8a.apk", "https://example.com/mobile-arm64.apk", 1, ""),
            GithubAsset("LunaTV-TV-arm64-v8a-v2.6.122.apk", "https://example.com/tv-arm64.apk", 2, ""),
            GithubAsset("LunaTV-TV-armeabi-v7a-v2.6.122.apk", "https://example.com/tv-armv7.apk", 3, ""),
            GithubAsset("LunaTV-TV-hisense-v2.6.122.apk", "https://example.com/tv-hisense.apk", 4, "")
        )
        // 普通设备：选 TV 对应的 arm64 包，绝不选 mobile 包或 hisense 包
        val rNormal = UpdateLogic.selectAsset(listOf("arm64-v8a", "armeabi-v7a"), mixedAssets, isHisenseDevice = false)
        assertEquals("arm64-v8a", rNormal?.first)
        assertEquals("https://example.com/tv-arm64.apk", rNormal?.second?.browserDownloadUrl)

        // 海信设备：优先选 hisense 专属包
        val rHisense = UpdateLogic.selectAsset(listOf("arm64-v8a", "armeabi-v7a"), mixedAssets, isHisenseDevice = true)
        assertEquals("hisense", rHisense?.first)
        assertEquals("https://example.com/tv-hisense.apk", rHisense?.second?.browserDownloadUrl)
    }

    // ==================== v2.9.4：更新版本来源仲裁 ====================

    @Test
    fun extractsTagFromRedirectLocation() {
        assertEquals(
            "v2.9.2",
            UpdateLogic.extractTagFromUrl("https://github.com/1736608552/LunaTV-Release/releases/tag/v2.9.2"),
        )
        assertEquals(
            "v2.9.3",
            UpdateLogic.extractTagFromUrl("https://ghfast.top/https://github.com/o/r/releases/tag/v2.9.3"),
        )
        assertNull(UpdateLogic.extractTagFromUrl(null))
        assertNull(UpdateLogic.extractTagFromUrl("https://github.com/o/r/releases"))
        // 导航链接不能被当成版本号
        assertNull(UpdateLogic.extractTagFromUrl("https://github.com/o/r/releases/tag/latest"))
    }

    @Test
    fun extractsTagFromHtmlPage() {
        val html = """<html><body><a href="/1736608552/LunaTV-Release/releases/tag/v2.9.2">v2.9.2</a></body></html>"""
        assertEquals("v2.9.2", UpdateLogic.extractTagFromHtml(html))
        assertEquals("v2.9.2", UpdateLogic.extractTagFromHtml("href=\"/o/r/releases/tag/v2.9.2\""))
        assertNull(UpdateLogic.extractTagFromHtml("no tag here"))
        assertNull(UpdateLogic.extractTagFromHtml(null))
    }

    /**
     * 事故复现：pubspec 已推到 2.9.3，但 GitHub 上只发布到 2.9.2。
     * 必须以已发布的 v2.9.2 为准 —— 否则拼出来的 releases/download/v2.9.3/... 全是 404，
     * 用户侧就是「提示能更新、点了装不上」。
     */
    @Test
    fun publishedTagAlwaysWinsOverPubspecVersion() {
        assertEquals("v2.9.2", UpdateLogic.pickVersionTag("v2.9.2", "2.9.3"))
        assertEquals("v2.9.3", UpdateLogic.pickVersionTag(null, "2.9.3"))
        assertEquals("v2.9.3", UpdateLogic.pickVersionTag("  ", "2.9.3"))
        assertNull(UpdateLogic.pickVersionTag(null, null))
        // 非版本 tag 不得穿过仲裁（探针把 latest 之类误捞回来时兜住）
        assertEquals("v2.9.3", UpdateLogic.pickVersionTag("latest", "2.9.3"))
        assertNull(UpdateLogic.pickVersionTag("latest", "not-a-version"))
    }
}
