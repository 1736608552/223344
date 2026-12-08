import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.androidx.baselineprofile)
    kotlin("plugin.serialization") version "2.1.0"
}

// 稳定签名：从仓库根目录 key.properties 读取密码/别名，storeFile 默认指向已提交的 key.jks。
// CI 在构建前用 secrets 写出 key.properties；本地缺失时回退 debug 签名，保证可正常编译。
val keystorePropsFile = rootProject.file("key.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) FileInputStream(keystorePropsFile).use { load(it) }
}
val keystoreFile = rootProject.file(keystoreProps.getProperty("storeFile") ?: "key.jks")
val hasReleaseSigning = keystorePropsFile.exists() && keystoreFile.exists()

// 动态从 Monorepo 根目录 pubspec.yaml 或环境变量同步全端版本号
val pubspecFile = rootProject.file("../pubspec.yaml")
val (resolvedVersionName, resolvedVersionCode) = if (pubspecFile.exists()) {
    val versionLine = pubspecFile.readLines().firstOrNull { it.trim().startsWith("version:") } ?: ""
    val rawVersion = versionLine.substringAfter("version:").trim()
    val vName = rawVersion.substringBefore("+").trim().ifEmpty { "2.6.133" }
    val vCode = rawVersion.substringAfter("+", "20733").trim().toIntOrNull() ?: 20733
    vName to vCode
} else {
    (System.getenv("APP_VERSION") ?: "2.7.2") to (System.getenv("APP_BUILD_NUMBER")?.toIntOrNull() ?: 20802)
}

android {
    namespace = "org.moontechlab.selenetv"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.moontechlab.selenetv"
        minSdk = 23
        targetSdk = 36
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // v2.8.0: 两条维度 —— channel(渠道) × device(设备形态)。
    //   device=tv  : 纯遥控器电视包，BuildConfig.CAR_TOUCH=false，触摸相关代码在编译期就被关掉，
    //                包内不出现任何触摸专用元素（与加触摸之前的版本逐像素一致）。
    //   device=car : 车机触摸包，独立 applicationId（org.moontechlab.selenetv.car，可与 TV 包共存），
    //                单独出一个 APK，BuildConfig.CAR_TOUCH=true 才装配触摸按钮/进度条拖动。
    flavorDimensions += listOf("channel", "device")
    productFlavors {
        create("standard") {
            dimension = "channel"
            // v2.9.13: 切片池收紧只对海信包生效。标准包（含 armv7a/arm64 的普通电视、盒子）
            //   一律维持 32MB 池 / 12MB 单片 / 预取 4+6，不让特殊机型的内存策略影响其他用户。
            buildConfigField("boolean", "SMALL_CACHE_POOL", "false")
        }
        create("hisense") {
            dimension = "channel"
            applicationIdSuffix = ".hisense"
            versionNameSuffix = "-hisense"
            // 海信/VIDAA 电视专用：池 8MB / 单片 6MB / 预取 1+2。
            buildConfigField("boolean", "SMALL_CACHE_POOL", "true")
        }
        // v2.9.17: TV 低内存版（lite）—— 独立渠道包，专给「硬件下限」机型。
        //   触发机型：1.5~2GB RAM / 32 位固件 / 老 Android（如小米电视4A MITV4-ANSMO，
        //   Amlogic S905 系列 + Android 6.0.1 + 1.59GB）。这类设备播放普通采集源时，
        //   标准包的「32MB 池 + 12MB 单片 + 4+6 预取」在缓冲阶段峰值可达 ~120MB 堆外，
        //   32 位进程地址空间 + 192MB dalvik 上限撑不住，会被 LMK 直接杀进程（无 FATAL）。
        //
        //   与海信包的关系：同样是收紧档（SMALL_CACHE_POOL=true），但语义分开 ——
        //   海信包 = 品牌适配，lite 包 = 硬件下限适配。两者 applicationId 不同，
        //   可以并存安装，互不覆盖对方数据。
        create("lite") {
            dimension = "channel"
            applicationIdSuffix = ".lite"
            versionNameSuffix = "-lite"
            buildConfigField("boolean", "SMALL_CACHE_POOL", "true")
        }
        create("tv") {
            dimension = "device"
            buildConfigField("boolean", "CAR_TOUCH", "false")
        }
        create("car") {
            dimension = "device"
            applicationIdSuffix = ".car"
            versionNameSuffix = "-car"
            buildConfigField("boolean", "CAR_TOUCH", "true")
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file("release.keystore")
            storePassword = "lunatv2024"
            keyAlias = "lunatv"
            keyPassword = "lunatv2024"
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += listOf(
                "META-INF/INDEX.LIST",
                "META-INF/io.netty.versions.properties"
            )
        }
    }
    splits {
        abi {
            // 开启分包功能
            isEnable = true

            // 重置默认列表（默认包含所有架构）
            reset()

            // 明确指定要分离的架构
            // 注意：armv8 对应 "arm64-v8a"，armv7a 对应 "armeabi-v7a"
            include("arm64-v8a", "armeabi-v7a")

            // 不生成通用包，严格分离 a8v 和 v7a
            isUniversalApk = false
        }
    }
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation("androidx.compose.material:material-icons-extended:1.7.5")
    implementation("androidx.tv:tv-material:1.1.0-alpha01")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    implementation(libs.androidx.compose.animation.core)
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.androidx.media3.extractor)
    implementation(libs.libmpv)

    // Baseline Profile：运行期安装由 :baselineprofile 生成、随 release 打包的 app 级 profile（AOT 热路径）
    implementation(libs.androidx.profileinstaller)
    baselineProfile(project(":baselineprofile"))

    // Ktor Server
    implementation("io.ktor:ktor-server-core:2.3.12")
    implementation("io.ktor:ktor-server-netty:2.3.12")
    implementation("io.ktor:ktor-server-html-builder:2.3.12")
    
    // QRCode
    implementation("io.github.g0dkar:qrcode-kotlin:4.2.0")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}