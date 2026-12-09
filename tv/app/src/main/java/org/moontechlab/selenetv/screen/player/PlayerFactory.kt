package org.moontechlab.selenetv.screen.player

import android.content.Context
import android.os.Build
import androidx.media3.datasource.DataSource
import org.moontechlab.selenetv.service.AppDataService
import org.moontechlab.selenetv.service.AppDataService.PlayerType
import org.moontechlab.selenetv.service.MediaHttp

/**
 * libmpv 的 ABI 下限（v2.9.18 修正）。
 *
 * 起因：小米电视4A（Android 6.0.1 / API 23 / armeabi-v7a）装 lite 包，每次起播都报
 *   UnsatisfiedLinkError: dlopen failed: cannot locate symbol "fseeko64" referenced by base.apk
 * 用 readelf 逐符号核对后确认：`dev.jdtech.mpv:libmpv:1.0.0` 的 **32 位** libmpv.so
 * 依赖 bionic 的 `fseeko64`（带 64 位 off_t 的版本），而 bionic 直到 **API 24 (Android 7.0)**
 * 才导出这个符号。API 23 上 dlopen 必然失败 —— 与内存、渠道包、切片池都无关。
 *
 * 对照（同一个 AAR 里）：
 *   arm64-v8a/libmpv.so  → UND fseeko@LIBC     （LP64 本来就是 64 位 off_t，API 21 可用）
 *   armeabi-v7a/libmpv.so → UND fseeko64@LIBC_N（API 24 才有）
 *
 * 所以 64 位仍是 21，32 位抬到 24。低于下限的设备直接不尝试 dlopen：
 * 既省掉每次起播的空转，也不再往诊断里写一条吓人的 ERROR。
 */
const val MPV_MIN_SDK_64 = 21
const val MPV_MIN_SDK_32 = 24

/** 兼容旧引用（PlayerScreen 等处曾按单一常量判断）；新代码请用 [isMpvAvailable]。 */
const val MPV_MIN_SDK = MPV_MIN_SDK_64

/** 当前进程是否 64 位。`Process.is64Bit()` 是 API 23+，更低版本退回 ABI 列表判断。 */
fun isProcess64Bit(): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        android.os.Process.is64Bit()
    } else {
        Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
    }

/** 本进程的 libmpv 最低 SDK：64 位 21，32 位 24。 */
fun mpvMinSdk(is64Bit: Boolean = isProcess64Bit()): Int =
    if (is64Bit) MPV_MIN_SDK_64 else MPV_MIN_SDK_32

/** libmpv 在当前 ABI + SDK 组合下能否 dlopen。纯函数，便于单测。 */
fun isMpvAvailable(
    sdkInt: Int = Build.VERSION.SDK_INT,
    is64Bit: Boolean = isProcess64Bit(),
): Boolean = sdkInt >= mpvMinSdk(is64Bit)

fun resolveEffectivePlayerType(
    requested: PlayerType,
    sdkInt: Int,
    is64Bit: Boolean = isProcess64Bit(),
): PlayerType =
    if (requested == PlayerType.MPV && !isMpvAvailable(sdkInt, is64Bit)) PlayerType.EXOPLAYER else requested

/**
 * 按设置 + 系统版本创建播放器后端。
 * @param userAgent 直播源 UA；点播传 null（用默认 DataSource）。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object PlayerFactory {

    /**
     * 本进程内 libmpv 是否已经初始化失败过。
     *
     * 32 位机型（armeabi-v7a）上 `dlopen("libmpv.so")` 需要一段连续的虚拟地址空间，
     * 而进程里已经躺着 Ktor/Netty/Compose/Coil 等一堆 so，碎片化时可能直接失败。
     * 这种情况下 `MPVLib.create()` 返回 null 或抛 UnsatisfiedLinkError —— 原来每次
     * 起播都会重新尝试一遍（慢 + 反复触碰 native 初始化，风险叠加）。
     * 失败一次就记下来，本进程后续统一走 ExoPlayer，至少保证能播。
     */
    @Volatile private var mpvBroken = false

    /** 「ABI/SDK 不支持」只在进程内说一次，避免每次起播都刷一条。 */
    @Volatile private var mpvUnsupportedLogged = false

    private fun noteMpvUnsupported() {
        if (mpvUnsupportedLogged) return
        mpvUnsupportedLogged = true
        val abis = Build.SUPPORTED_ABIS.joinToString(",")
        val sdk = Build.VERSION.SDK_INT
        val bit = if (isProcess64Bit()) "64" else "32"
        val need = mpvMinSdk()
        android.util.Log.i(
            "PlayerFactory",
            "本机不支持 libmpv（${bit}位进程，sdk=$sdk < 要求 $need；ABI=$abis），全程使用 ExoPlayer。" +
                "原因：libmpv 的 armeabi-v7a 库依赖 bionic fseeko64（API 24+）",
        )
        // 注意用 INFO：这是设备能力判定，不是故障。以前写成 ERROR 会让人误以为播放崩了。
        org.moontechlab.selenetv.hongguo.HongguoDiagnostic.log(
            "INFO", "player", "MPV_UNSUPPORTED",
            "本机 ABI/SDK 低于 libmpv 下限，已直接用 ExoPlayer（$bit 位 / sdk=$sdk / 需 $need）",
            mapOf("abi" to abis, "sdk" to sdk, "bit" to bit, "minSdk" to need),
        )
    }

    fun create(
        context: Context,
        userAgent: String? = null,
        preferMpv: Boolean = false,
        isShortDrama: Boolean = false,
    ): VideoPlayer {
        val decode = AppDataService.getDecodeModeSync()
        fun exo(): VideoPlayer {
            val ds: DataSource.Factory =
                if (userAgent != null) MediaHttp.dataSourceFactory(userAgent) else MediaHttp.dataSourceFactory
            return PlayerController(context, ds, decode)
        }

        fun mpvOrExo(mode: AppDataService.DecodeMode): VideoPlayer {
            if (mpvBroken) return exo()
            return try {
                MpvPlayerController(context, userAgent, mode)
            } catch (e: Throwable) {
                mpvBroken = true
                val abis = Build.SUPPORTED_ABIS.joinToString(",")
                android.util.Log.e(
                    "PlayerFactory",
                    "MPV 初始化失败（ABI=$abis, sdk=${Build.VERSION.SDK_INT}），" +
                        "本进程后续统一回退 ExoPlayer",
                    e,
                )
                org.moontechlab.selenetv.hongguo.HongguoDiagnostic.log(
                    "ERROR", "player", "MPV_INIT_FAILED",
                    "libmpv 初始化失败，已回退 ExoPlayer: ${e.javaClass.simpleName}: ${e.message}",
                    mapOf("abi" to abis, "sdk" to Build.VERSION.SDK_INT),
                )
                exo()
            }
        }

        // 短剧软解 / 非8对齐异常分辨率（如 1924x1080 HEVC Level 6.2）强制路由至 libmpv 纯 FFmpeg CPU 软解：
        // 彻底绕开 MediaCodec / OMX.google.hevc.decoder (Level 5.1上限) 与 Gralloc Surface NV12 stride 对齐花屏！
        // 仅在硬件解码模式下保持 ExoPlayer 零拷贝硬解默认路由。
        // v2.9.18：先判 ABI/SDK —— libmpv 32 位库要求 API 24，API 23 的机器 dlopen 必失败，
        // 不判就会每集都抛一次 UnsatisfiedLinkError（现场：小米电视4A / Android 6.0.1）。
        val mpvOk = isMpvAvailable()
        if (!mpvOk) noteMpvUnsupported()

        if (isShortDrama) {
            if (mpvOk && (preferMpv || decode == AppDataService.DecodeMode.SOFTWARE)) {
                return mpvOrExo(AppDataService.DecodeMode.SOFTWARE)
            }
            return exo()
        }

        val userType = resolveEffectivePlayerType(AppDataService.getPlayerTypeSync(), Build.VERSION.SDK_INT)
        val type = if (preferMpv && mpvOk) PlayerType.MPV else userType
        return when (type) {
            PlayerType.MPV -> mpvOrExo(decode)
            PlayerType.EXOPLAYER -> exo()
        }
    }
}
