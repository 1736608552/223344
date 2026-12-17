# Finish Summary: v2.9.51

## 根因总结（同 Wi-Fi 手机流畅而车机/TV 报错无法播放 & v2.9.50 手机打包拦截修复）
1. **TV/车机端缺少官方原生加密注册（`nativeRegister`）与一致身份参数**：车机日志显示先走 `single_registered` 返 `code=200 len=0`，随后退回无风控背书的虚拟 `did=2284945933663204`，导致四大取流通道全部空包（`RESOLVE_EMPTY`）。手机端自 `v2.7.90` 起已优先走带 `X-Gorgon`/`X-Argus`/`tt-data` 签名的 `nativeRegister` 且共享同一组 `cdid/openudid/clientudid`。
2. **车机系统 DNS 拦截 `log.snssdk.com`（`elapsed=1ms`）**：日志明确报 `Unable to resolve host "log.snssdk.com": No address associated with hostname`。而红果原生链路 `HongguoStreamResolver.client` 与 `ContentRepository.defaultHttp` 未挂载 DoH 回落，且加密注册仅试 `log.snssdk.com` 单域名，未轮询 `log5-applog-lq.fqnovel.com` / `log5-applog-lf.fqnovel.com`。
3. **TV 端 V5 通道参数与恢复通道遗漏**：`executeMobileV5VideoModel` 漏传 `manifest_version_code`，且未对齐手机端的 `sinfonlineb/a` 双节点与 `recoverVideoTabV5`。
4. **手机端 `MobileDohDns.kt` 编译语法与 `verify.yml` 覆盖盲区**：修复 `v2.9.50` 在 `MobileDohDns.fallbackDns` 误用 SAM lambda（`Dns { ... }` -> `object : Dns { override fun lookup(...) }`），并在 `.github/workflows/verify.yml` 补充 `android-kotlin-compile` 门禁。

## 代码审查与安全自检（Blocker / Major / Minor / Nit）
- Blocker / Major：0。三端校验（TV Kotlin + 手机 Kotlin + Dart analyze/tests）在 `verify/v2.9.51`（Run `49943531812`）全部通过。
- Minor / Nit：0。
