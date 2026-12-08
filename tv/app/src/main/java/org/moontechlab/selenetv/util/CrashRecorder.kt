package org.moontechlab.selenetv.util

import android.content.Context
import android.os.Build
import android.os.Debug
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃落盘器（v2.9.12）
 *
 * 背景：TV 端播放链路的 Java 异常几乎全被 `try/catch (Throwable)` 兜住了
 * （PlayerFactory、FastStreamProxy、HongguoLocalServer、MpvPlayerController…），
 * 所以用户在电视上看到的「闪退」只可能落在三类里：
 *
 *  1. **Java/Kotlin 层漏网的未捕获异常** —— 本类能落盘完整堆栈；
 *  2. **native crash**（libmpv / libav* / GPU 驱动 / 32 位地址空间耗尽）——
 *     进程被 SIGSEGV/SIGABRT 直接带走，Java handler 不会执行，
 *     只能靠 `adb logcat` 里的 `DEBUG` / `tombstone`；
 *  3. **系统 LMK 因内存超限强杀** —— 只有 `lowmemorykiller` /
 *     `ActivityManager: Killing` 日志。
 *
 * 本类把第 1 类钉死，同时把「机型 / ABI / 是否 32 位 / 堆占用 / native 堆」
 * 一并写进去，用来区分第 2、3 类：
 *  - 堆栈里出现 mpv / avcodec / MediaCodec => native
 *  - maxMemory 与 totalMemory 接近 => 极可能被 LMK 杀
 *
 * 落盘两处（后一处方便 `adb pull`）：
 *  - filesDir/last_crash.txt
 *  - getExternalFilesDir(null)/last_crash.txt
 */
object CrashRecorder {
    private const val TAG = "CrashRecorder"
    private const val FILE_NAME = "last_crash.txt"

    /**
     * 安装全局兜底 handler。
     *
     * 必须在 Application.onCreate 最早调用，并且**保留原 handler**：
     * 写完自己的文件后继续走系统默认流程，否则系统崩溃对话框 / logcat
     * 的 FATAL EXCEPTION 都会消失，反而更难排查。
     */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is CrashHandler) return
        Thread.setDefaultUncaughtExceptionHandler(CrashHandler(app, previous))
    }

    private class CrashHandler(
        private val app: Context,
        private val previous: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            runCatching { write(app, thread, throwable) }
                .onFailure { Log.e(TAG, "崩溃落盘失败: ${it.message}") }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun write(context: Context, thread: Thread, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))

        val rt = Runtime.getRuntime()
        val heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576
        val heapMaxMb = rt.maxMemory() / 1048576
        val nativeHeapMb = runCatching { Debug.getNativeHeapAllocatedSize() / 1048576 }
            .getOrDefault(-1L)
        val abis = Build.SUPPORTED_ABIS.joinToString(",")
        val is32Bit = Build.SUPPORTED_ABIS.none { it.contains("64") }

        val sb = StringBuilder()
        sb.appendLine("=== LunaTV TV crash ===")
        sb.appendLine("time       : ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        sb.appendLine("thread     : ${thread.name}")
        sb.appendLine("abi        : $abis (${if (is32Bit) "32-bit" else "64-bit"})")
        sb.appendLine("sdk        : ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})")
        sb.appendLine("device     : ${Build.MANUFACTURER} ${Build.MODEL} / ${Build.DEVICE}")
        sb.appendLine("heap       : ${heapUsedMb}MB used / ${heapMaxMb}MB max")
        sb.appendLine("nativeHeap : ${if (nativeHeapMb >= 0) "${nativeHeapMb}MB" else "n/a"}")
        sb.appendLine("lowRam     : ${runCatching { (context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice }.getOrDefault(false)}")
        sb.appendLine("--- stack ---")
        sb.appendLine(sw.toString())

        val text = sb.toString()
        Log.e(TAG, text)

        val targets = buildList {
            add(File(context.filesDir, FILE_NAME))
            context.getExternalFilesDir(null)?.let { add(File(it, FILE_NAME)) }
        }
        for (f in targets) {
            runCatching {
                f.parentFile?.mkdirs()
                f.writeText(text)
            }
        }
    }

    /**
     * 取出上一次崩溃的内容并删除文件（一次性上报）。
     * 由 Application.onCreate 调用，写进诊断日志，用户能在日记里直接看到。
     */
    fun readPrevious(context: Context): String? {
        val f = File(context.filesDir, FILE_NAME)
        if (!f.exists()) return null
        val text = runCatching { f.readText() }.getOrNull()
        runCatching { f.delete() }
        return text?.takeIf { it.isNotBlank() }
    }
}
