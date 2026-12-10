package org.moontechlab.selenetv.screen.player

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/**
 * 强制视频输出量化范围的渲染器（v2.9.26）
 *
 * 解决的现象：**系统菜单、设置页、封面图全部正常，唯独播放画面整体偏黑**，
 * 而且换片源、换盒子都一样。
 *
 * 为什么是这个原因：
 *   系统 UI 走的是 GPU 合成的 RGBA 通道，量化范围由 SurfaceFlinger 按屏幕配置处理；
 *   视频走的是 VPU 硬件解码 → VPP → 显示控制器，中间有一段 YUV 的量化范围协商。
 *   两边是**完全独立的两条链路**，所以「UI 亮、视频黑」只可能是视频这条链路的范围算错了。
 *
 * 具体错在哪：
 *   片源是有限范围（16–235，绝大多数 HDR/SDR 影视内容都是），
 *   但解码器 configure 时没拿到 `KEY_COLOR_RANGE`（三方源普遍缺 colr box / VIDEO-RANGE），
 *   于是按平台默认值输出。晶晨（Amlogic）平台的默认值是 **全范围 0–255**，
 *   而电视的 VPP 按 **有限范围 16–235** 解读 ——
 *   结果 16 以下的黑全部被当成越界值裁掉，0–16 这一段压成纯黑，
 *   观感就是「暗部糊成一片、整体发黑」。
 *
 * 修法：
 *   在 `getMediaFormat` 返回前，把 `KEY_COLOR_RANGE` 显式写成 `COLOR_RANGE_LIMITED`（值 1）。
 *   解码器按 16–235 输出，与电视的解读口径对齐，黑位恢复。
 *
 * 为什么不是无条件强制：
 *   HDR（PQ / HLG）片源的传输特性必须保持不变，强行改范围会破坏色调映射。
 *   所以只对 SDR 片源生效；HDR 片源原样放行。
 *
 * 为什么不需要版本判断：
 *   `KEY_COLOR_RANGE` 是 API 21 的常量、`COLOR_RANGE_LIMITED` 是 `static final int`，
 *   编译期内联成字面量 1，运行时不会触发 NoSuchFieldError（与 v2.9.22 修的那类
 *   API 24 方法调用是两回事 —— 那是方法调用，这是常量）。
 */
@OptIn(UnstableApi::class)
class RangeForcedVideoRenderer(
    context: Context,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long,
    enableDecoderFallback: Boolean,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    maxDroppedFramesToNotify: Int,
    /** 运行时开关：true = 强制有限范围。留成 lambda 便于后续接设置项而不重建渲染器。 */
    private val shouldForce: () -> Boolean,
) : MediaCodecVideoRenderer(
    context,
    mediaCodecSelector,
    allowedJoiningTimeMs,
    enableDecoderFallback,
    eventHandler,
    eventListener,
    maxDroppedFramesToNotify,
) {

    @SuppressLint("InlinedApi")
    override fun getMediaFormat(
        format: Format,
        codecMimeType: String,
        codecMaxValues: CodecMaxValues,
        codecOperatingRate: Float,
        deviceNeedsNoPostProcessWorkaround: Boolean,
        tunnelingAudioSessionId: Int,
    ): MediaFormat {
        val mediaFormat = super.getMediaFormat(
            format,
            codecMimeType,
            codecMaxValues,
            codecOperatingRate,
            deviceNeedsNoPostProcessWorkaround,
            tunnelingAudioSessionId,
        )

        if (!shouldForce() || isHdr(format)) return mediaFormat

        try {
            mediaFormat.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        } catch (t: Throwable) {
            // 个别解码器拒绝该键（少见）。失败就保持平台默认，不影响播放。
            android.util.Log.w(TAG, "设置 KEY_COLOR_RANGE=LIMITED 失败，保持平台默认: ${t.javaClass.simpleName}")
        }
        return mediaFormat
    }

    private fun isHdr(format: Format): Boolean {
        val ci = format.colorInfo ?: return false
        return ci.colorTransfer == C.COLOR_TRANSFER_ST2084 || ci.colorTransfer == C.COLOR_TRANSFER_HLG
    }

    private companion object {
        const val TAG = "RangeForcedRenderer"
    }
}
