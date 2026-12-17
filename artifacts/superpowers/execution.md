# Execution Log: v2.9.51

## 已完成改动
- `tv/app/src/main/java/org/moontechlab/selenetv/service/DohDns.kt`：新增 `FallbackDohDns`（纯 JVM 可测），暴露 `DohDns.fallbackDns`。
- `tv/app/src/main/java/org/moontechlab/selenetv/hongguo/VendorConstants.kt`：对齐 `sinfonlineb`/`sinfonlinea` 双节点、`mobileV5DeviceLevel = 1` 及 `device` 画像版本常量。
- `tv/app/src/main/java/org/moontechlab/selenetv/hongguo/DeviceRegister.kt`：补齐 `nativeRegister`（`tt-data` + `X-Gorgon` + `X-Argus`）、`encodeQuery`、`ttDecrypt`、`gzip`、`REGISTER_HOSTS` 轮询，并让 `registerSingleRegistered` 接收并绑定 `cdid/openudid/clientudid`。
- `tv/app/src/main/java/org/moontechlab/selenetv/hongguo/PlaybackDeviceSession.kt`：与手机端对齐优先走 `nativeRegister`，备用走同源 `cdid/openudid/clientudid` 的 `registerSingleRegistered`。
- `tv/app/src/main/java/org/moontechlab/selenetv/hongguo/HongguoStreamResolver.kt`：挂载 `.dns(DohDns.fallbackDns)`，补齐 `mobile_v5` 缺失的 `manifest_version_code`、`sinfonlineb/a` 双节点与 `recoverVideoTabV5`。
- `tv/app/src/main/java/org/moontechlab/selenetv/hongguo/ContentRepository.kt`：挂载 `.dns(DohDns.fallbackDns)`，同步失败换号逻辑。
- `android/app/src/main/kotlin/com/example/lunatv/MobileDohDns.kt`、`DeviceRegister.kt`、`HongguoStreamResolver.kt`、`ContentRepository.kt`：对称补齐 `fallbackDns`（采用匿名对象 `object : Dns` 兼容 OkHttp Kotlin `interface Dns`）与 `nativeRegister` 多注册主机轮询。
- `tv/app/src/test/.../FallbackDohDnsTest.kt`、`DeviceRegisterContractTest.kt` 与 `.github/workflows/verify.yml`：新增 7 个单元测试，并在 `verify.yml` 补齐 `android-kotlin-compile`（`flutter build apk --debug --target-platform android-arm64`）检查任务。
- `pubspec.yaml`、`FIXLOG.md`：更新版本号至 `2.9.51+20979`。

## 验证与 CI 结果
- `python3 tool/tv_api_level_probe.py --self-test`：12/12 通过
- `python3 tool/tv_api_level_probe.py --verbose`：扫描 174 个 Kotlin/Java 源文件，FAIL 0 处
- `python3 .git/hooks/pre-commit`：Kotlin 源码文件词法 AST 闭合审查全部通过
- `python3 .github/scripts/generate_release_notes.py "v2.9.51"`：正常生成发行说明
- GitHub Actions `verify/v2.9.51`（Run `49943531812`, commit `2f0878b`）：`kotlin-compile`、`dart-analyze`、`android-kotlin-compile` 三项全部 `completed / success`。
