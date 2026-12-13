package org.moontechlab.selenetv.screen.player

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import org.moontechlab.selenetv.hongguo.HongguoDiagnostic

/**
 * 视频色彩标记探针（v2.9.25）
 *
 * 目的只有一个：把「画面偏黑是不是色彩范围错配」这件事变成有数据可判的一条日志。
 *
 * 为什么必须自己打：Media3 的 `MediaCodecRenderer` 只在能力表不匹配时打
 * `Format exceeds selected codec's capabilities`，**从不输出 colorInfo**；
 * 系统层的 `MediaCodec` / `OMXNodeInstance` 在 Amlogic 的 Android 7 上也不打色彩标记。
 * 所以设备上 `logcat | grep colorInfo` 永远是空的 —— 不是没抓对关键词，是没人打。
 *
 * 两个采集点，互补：
 *   ① `AnalyticsListener.onVideoInputFormatChanged` —— 容器/解码器给出 Format 的瞬间；
 *   ② `Player.getVideoFormat()`（首帧渲染后读一次）—— 解码器 configure 完成、
 *      把 `MediaFormat.KEY_COLOR_RANGE` 合并进 Format 之后的最终值。
 *
 * 输出一行，键值全 ASCII，方便 `grep ColorProbe`：
 *
 *   ColorProbe: trigger=input mime=video/hevc 1920x1080 fps=25.00
 *               colorInfo=BT709/LIMITED/SDR range=LIMITED space=BT709 transfer=SDR hdr=NO bit=8/8
 *
 * 判读：
 *   - `range=LIMITED` + 画面偏黑 + UI 文字正常 → 片源是有限范围，被设备按全范围输出，
 *     黑位 16 被映射到 0，暗部整段压死。这类要改的是**渲染链路的范围标记**或设备 HDMI 范围，
 *     不是亮度补偿。
 *   - `range=FULL` + 画面发灰发白 → 反向错配。
 *   - `colorInfo=null` → 容器和解码器都没报，设备按默认处理；此时偏黑基本是设备侧
 *     HDMI 范围 / 图像模式，要在电视或盒子的系统设置里改。
 */
@OptIn(UnstableApi::class)
object ColorProbe {

    private const val TAG = "ColorProbe"

    /** 挂在 ExoPlayer 上的分析监听器；只关心视频输入格式变化。 */
    fun analyticsListener(): AnalyticsListener = object : AnalyticsListener {
        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            emit(format, "input")
        }

        /**
         * v2.9.27：把「实际选中的解码器」打出来。
         *
         * 为什么必须打这一条：32 位与 64 位的行为差异，有一半概率不是「同一个解码器对 range
         * 的处理不同」，而是「两边根本选了不同的解码器」——
         * 32 位固件上 `OMX.amlogic.hevc.decoder` 常缺失（用户日志里就有
         * `MediaCodecInfo NoSupport hvc1.1.6.L186`），于是 ExoPlayer 回落到
         * `c2.android.hevc.decoder` 软解，而软解输出的是**未标注 range 的 YUV**。
         *
         * 判读：
         *   decoder 含 `amlogic` / `amvdec` → 硬解，range 走 VPP；
         *   decoder 含 `c2.android` / `OMX.google` → 软解，range 由 GPU 合成决定；
         *   两条路的修法不同，所以必须先看到名字。
         */
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            val bit = if (isProcess64Bit()) "64" else "32"
            val surface = if (isProcess64Bit()) "surface_view" else "texture_view"
            val soft = decoderName.contains("c2.android") || decoderName.contains("OMX.google") ||
                decoderName.contains("FFmpeg")
            val line = "trigger=decoder decoder=$decoderName kind=${if (soft) "SOFT" else "HARD"}" +
                " bit=$bit sdk=${android.os.Build.VERSION.SDK_INT}" +
                " abi=${android.os.Build.SUPPORTED_ABIS.joinToString(",")} surface=$surface"
            Log.i(TAG, line)
            HongguoDiagnostic.log("INFO", "player", "VIDEO_DECODER", line)
        }
    }

    /**
     * 输出一行色彩标记。[trigger] 只用于区分采集点：
     * `input` = 输入格式变化，`first_frame` = 首帧后从 Player 读回，`manual` = 诊断面板手动触发。
     */
    fun emit(format: Format?, trigger: String) {
        if (format == null) {
            val line = "trigger=$trigger colorInfo=null（当前没有选中视频轨，无法判定）"
            Log.i(TAG, line)
            return
        }

        val sb = StringBuilder(160)
        sb.append("trigger=").append(trigger)
        sb.append(" mime=").append(format.sampleMimeType ?: "?")
        sb.append(' ').append(format.width).append('x').append(format.height)
        sb.append(" fps=")
        if (format.frameRate > 0f) sb.append(String.format(java.util.Locale.US, "%.2f", format.frameRate))
        else sb.append('?')

        val ci = format.colorInfo
        if (ci == null) {
            // 三方源常见：HLS 的 VIDEO-RANGE 缺省，MP4 没写 colr box，解码器也没回报。
            sb.append(" colorInfo=null（容器与解码器均未报色彩标记，设备按默认处理）")
        } else {
            // ColorInfo.toString() 形如 BT709/LIMITED/SDR，与系统日志「颜色=BT709/有限范围/SDR」同源
            sb.append(" colorInfo=").append(ci.toString())
            sb.append(" range=").append(rangeName(ci.colorRange))
            sb.append(" space=").append(spaceName(ci.colorSpace))
            sb.append(" transfer=").append(transferName(ci.colorTransfer))
            sb.append(" hdr=").append(if (ci.hdrStaticInfo != null) "YES" else "NO")
            sb.append(" bit=").append(ci.lumaBitdepth).append('/').append(ci.chromaBitdepth)
        }

        val line = sb.toString()
        Log.i(TAG, line)
        // 同时进诊断面板 —— 电视上没有 adb，用户在「面板 → 诊断」里就能看到这一行并截图。
        HongguoDiagnostic.log("INFO", "player", "COLOR_INFO", line)
    }

    private fun rangeName(v: Int): String = when (v) {
        C.COLOR_RANGE_LIMITED -> "LIMITED"
        C.COLOR_RANGE_FULL -> "FULL"
        else -> "UNSPEC($v)"
    }

    private fun spaceName(v: Int): String = when (v) {
        C.COLOR_SPACE_BT709 -> "BT709"
        C.COLOR_SPACE_BT601 -> "BT601"
        C.COLOR_SPACE_BT2020 -> "BT2020"
        else -> "UNSPEC($v)"
    }

    private fun transferName(v: Int): String = when (v) {
        C.COLOR_TRANSFER_SDR -> "SDR"
        C.COLOR_TRANSFER_ST2084 -> "PQ"
        C.COLOR_TRANSFER_HLG -> "HLG"
        C.COLOR_TRANSFER_LINEAR -> "LINEAR"
        C.COLOR_TRANSFER_SRGB -> "SRGB"
        C.COLOR_TRANSFER_GAMMA_2_2 -> "G22"
        else -> "UNSPEC($v)"
    }
}
