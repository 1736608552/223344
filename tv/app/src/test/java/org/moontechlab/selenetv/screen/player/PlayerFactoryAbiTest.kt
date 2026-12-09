package org.moontechlab.selenetv.screen.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.moontechlab.selenetv.service.AppDataService

/**
 * libmpv ABI 下限的回归测试（v2.9.18）。
 *
 * 现场（小米电视4A / MITV4-ANSMO / Amlogic / Android 6.0.1 / 1.59GB / 32 位）：
 * 装 lite 包后每次起播都刷：
 *   MPV 初始化失败（ABI=armeabi-v7a, armeabi, sdk=23）
 *   UnsatisfiedLinkError: dlopen failed: cannot locate symbol "fseeko64" referenced by base.apk
 *
 * 用 readelf 逐符号核对 `dev.jdtech.mpv:libmpv:1.0.0`：
 *   arm64-v8a/libmpv.so   → UND fseeko@LIBC      （LP64 已 64 位 off_t，API 21 可用）
 *   armeabi-v7a/libmpv.so → UND fseeko64@LIBC_N  （bionic 到 API 24 才导出）
 * 所以不是内存问题、不是渠道包问题，是 .so 自身的 API 下限。
 */
class PlayerFactoryAbiTest {

    @Test
    fun `32 位进程在 API 23 上不允许用 MPV`() {
        assertFalse(isMpvAvailable(sdkInt = 23, is64Bit = false))
        assertEquals(
            AppDataService.PlayerType.EXOPLAYER,
            resolveEffectivePlayerType(AppDataService.PlayerType.MPV, 23, is64Bit = false),
        )
    }

    @Test
    fun `32 位进程到 API 24 才放开 MPV`() {
        assertFalse(isMpvAvailable(sdkInt = 23, is64Bit = false))
        assertTrue(isMpvAvailable(sdkInt = 24, is64Bit = false))
        assertEquals(
            AppDataService.PlayerType.MPV,
            resolveEffectivePlayerType(AppDataService.PlayerType.MPV, 24, is64Bit = false),
        )
    }

    @Test
    fun `64 位进程 API 21 起就允许 MPV`() {
        assertTrue(isMpvAvailable(sdkInt = 21, is64Bit = true))
        assertTrue(isMpvAvailable(sdkInt = 23, is64Bit = true))
        assertEquals(
            AppDataService.PlayerType.MPV,
            resolveEffectivePlayerType(AppDataService.PlayerType.MPV, 23, is64Bit = true),
        )
    }

    @Test
    fun `ExoPlayer 请求不受 ABI 下限影响`() {
        assertEquals(
            AppDataService.PlayerType.EXOPLAYER,
            resolveEffectivePlayerType(AppDataService.PlayerType.EXOPLAYER, 23, is64Bit = false),
        )
        assertEquals(
            AppDataService.PlayerType.EXOPLAYER,
            resolveEffectivePlayerType(AppDataService.PlayerType.EXOPLAYER, 34, is64Bit = true),
        )
    }

    @Test
    fun `低位 SDK 的 32 位判定仍走 24`() {
        assertEquals(24, mpvMinSdk(is64Bit = false))
        assertEquals(21, mpvMinSdk(is64Bit = true))
        // 兜底：API 21 的 32 位设备同样被挡住（bionic 连 __register_atfork 都没有，更别说 fseeko64）
        assertFalse(isMpvAvailable(sdkInt = 21, is64Bit = false))
    }
}
