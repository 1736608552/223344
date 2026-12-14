package org.moontechlab.selenetv

import android.app.Application
import android.util.Log
import coil.EventListener
import org.moontechlab.selenetv.data.local.LocalStore
import org.moontechlab.selenetv.service.AppDataService
import org.moontechlab.selenetv.server.RemoteControlServer
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.request.CachePolicy
import coil.request.ErrorResult
import coil.request.ImageRequest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.moontechlab.selenetv.service.SubscriptionService
import org.moontechlab.selenetv.ui.MoonToast

/**
 * 自定义 Application 类，用于配置 Coil 图片加载
 */
class SeleneApplication : Application(), ImageLoaderFactory {

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()

        // ★ v2.9.12: 崩溃落盘要在一切初始化之前装上。
        //   TV 播放链路里 Java 异常基本被 try/catch(Throwable) 吞掉，
        //   「缓冲中闪退」要么是 native crash、要么被系统 LMK 杀，
        //   要么就是这里漏网的未捕获异常。先把最后一种钉死，并把
        //   ABI/位数/堆占用一起写文件，便于判断另两种。
        org.moontechlab.selenetv.util.CrashRecorder.install(this)
        org.moontechlab.selenetv.util.CrashRecorder.readPrevious(this)?.let { last ->
            android.util.Log.e("SeleneApplication", "上次运行发生未捕获异常:\n$last")
            // 塞进短剧诊断日志：播放页的「诊断报告」里能直接看到
            org.moontechlab.selenetv.hongguo.HongguoDiagnostic.log(
                "ERROR", "crash", "LAST_CRASH", last.take(1500),
            )
        }

        // 初始化 AppDataService
        AppDataService.init(this)
        LocalStore.init(this)

        // 异步预热加载红果短剧 53 张官方原版 WebP 高清表情进内存
        org.moontechlab.selenetv.service.danmaku.HongguoEmojiManager.init(this)

        Log.d("SeleneApplication", "Application initialized")
        
        // 启动遥控器 Web 服务器
        startRemoteControlServer()

        // 启动 FastStreamProxy 极速流媒体并发环回代理与智能切片引擎
        // 传 Context：让它按设备内存档位定切片池（32 位/低内存机型 32MB -> 8MB）
        org.moontechlab.selenetv.proxy.FastStreamProxy.start(this)

        // 本地模式启动后台刷新订阅：不阻塞 onCreate，失败仅 toast
        if (AppDataService.isLocalModeSync()) {
            applicationScope.launch {
                val ok = SubscriptionService.refreshAndPersist()
                if (!ok) withContext(Dispatchers.Main) { MoonToast.show("订阅刷新失败") }
            }
        }

        // v2.9.42：连接保活 —— 这才是「网页端快」的根因。
        //
        //   实机实测（关软路由、国内裸网直连 la.fn1.xx.kg）：
        //     新建连接 TCP 0.24s + TLS 0.49s，抖动到 1.2~1.5s，偶发 4.3s / 91s 直接黑洞；
        //     复用同一条连接 time_appconnect=0.000s、TTFB 0.26s。
        //   浏览器页面一开就握着一条 HTTP/2 长连接，所以它「又快又准」；
        //   电视端每次搜索都重新握手，这就是「很久才出源」的固定开销。
        //
        //   这里启动后先预热一次，之后每 3 分钟对源表接口打一次 4s 封顶的轻量请求
        //   （失败静默），把 TCP/TLS 连接一直养在 OkHttp 共享连接池里 ——
        //   sseClient 由 MediaHttp.httpClient newBuilder 派生，共用同一个池。
        //   源表结果同时进缓存，搜索时连源列表都不用等。
        if (!AppDataService.isLocalModeSync() && !AppDataService.getServerUrlSync().isNullOrBlank()) {
            applicationScope.launch {
                while (true) {
                    runCatching { org.moontechlab.selenetv.data.server.ServerSourcesRepository.prewarm() }
                    kotlinx.coroutines.delay(3 * 60 * 1000L)
                }
            }
        }
    }
    
    private fun startRemoteControlServer() {
        thread {
            if (RemoteControlServer.start()) {
                Log.i("SeleneApplication", "Remote control available at http://<device-ip>:${RemoteControlServer.getPort()}/remote_control")
            }
        }
    }
    
    override fun onTerminate() {
        super.onTerminate()
        RemoteControlServer.stop()
        org.moontechlab.selenetv.proxy.FastStreamProxy.stop()
    }
    
    private var imageLoaderInstance: ImageLoader? = null

    override fun newImageLoader(): ImageLoader {
        val loader = ImageLoader.Builder(this)
            .okHttpClient {
                createUnsafeOkHttpClient()
            }
            .memoryCache {
                coil.memory.MemoryCache.Builder(this)
                    .maxSizePercent(org.moontechlab.selenetv.util.DeviceMemoryManager.getCoilMemoryCachePercent(this))
                    .build()
            }
            .memoryCachePolicy(CachePolicy.ENABLED)
            .diskCachePolicy(CachePolicy.ENABLED)
            // 低端机（armv7a / 2GB / 海信）优化：海报/剧照都是不透明图，用 RGB_565（2 字节/像素）替代
            // 默认 ARGB_8888（4 字节/像素），位图内存腰斩、解码更快、GC 抖动更少；画质几乎无损。
            .allowRgb565(true)
            .crossfade(true)
            .eventListener(ImageEventListener())
            .build()
        imageLoaderInstance = loader
        return loader
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        org.moontechlab.selenetv.util.DeviceMemoryManager.handleTrimMemory(imageLoaderInstance, level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        org.moontechlab.selenetv.util.DeviceMemoryManager.handleLowMemory(imageLoaderInstance)
    }
    
    /**
     * 创建信任所有证书的 OkHttpClient
     * 用于解决某些 CDN 证书不被信任的问题
     */
    private fun createUnsafeOkHttpClient(): OkHttpClient {
        try {
            val trustAllCerts = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            })
            
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, trustAllCerts, java.security.SecureRandom())
            
            return OkHttpClient.Builder()
                .dns(org.moontechlab.selenetv.service.DohDns)
                .sslSocketFactory(sslContext.socketFactory, trustAllCerts[0] as X509TrustManager)
                .hostnameVerifier { _, _ -> true }
                .callTimeout(5, java.util.concurrent.TimeUnit.SECONDS) // 图片整体加载上限,超时即落「暂无封面」
                .addInterceptor(ImageHeaderInterceptor())
                .addInterceptor(ImageLoggingInterceptor())
                .build()
        } catch (e: Exception) {
            Log.e("SeleneApplication", "Failed to create unsafe OkHttpClient", e)
            return OkHttpClient.Builder()
                .dns(org.moontechlab.selenetv.service.DohDns)
                .callTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .addInterceptor(ImageHeaderInterceptor())
                .addInterceptor(ImageLoggingInterceptor())
                .build()
        }
    }
    
    /**
     * 图片请求头拦截器
     * - 默认注入 PC UA + 豆瓣 Referer，绕过豆瓣防盗链
     * - 若请求 host 命中已登录的自托管服务（/api/image-proxy 等），追加 Cookie 用于鉴权
     */
    private class ImageHeaderInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val originalRequest = chain.request()
            val builder = originalRequest.newBuilder()
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36")
                .header("Referer", "https://movie.douban.com/")

            val serverHost = AppDataService.getServerUrlSync()
                ?.toHttpUrlOrNull()
                ?.host
            if (serverHost != null && originalRequest.url.host == serverHost) {
                AppDataService.getCookiesSync()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { builder.header("Cookie", it) }
            }

            return chain.proceed(builder.build())
        }
    }
    
    /**
     * 图片加载日志拦截器
     * 记录失败的图片请求
     */
    private class ImageLoggingInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val response = chain.proceed(request)
            
            return response
        }
    }
    
    /**
     * 图片事件监听器
     * 记录图片解码失败等错误
     */
    private class ImageEventListener : EventListener {
        override fun onError(request: ImageRequest, result: ErrorResult) {
            Log.w("CoilImg", "图片加载失败 data=${request.data} cause=${result.throwable}")
        }
    }
}
