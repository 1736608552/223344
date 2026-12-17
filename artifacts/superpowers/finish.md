# Finish Summary: v2.9.50

## 根因总结（同 Wi-Fi 手机流畅而车机/TV 报错无法播放）
1. **TV/车机端缺少官方原生加密注册（`nativeRegister`）与一致身份参数**：车机日志显示先走 `single_registered` 返 `code=200 len=0`，随后退回无风控背书的虚拟 `did=2284945933663204`，导致四大取流通道全部空包（`RESOLVE_EMPTY`）。手机端自 `v2.7.90` 起已优先走带 `X-Gorgon`/`X-Argus`/`tt-data` 签名的 `nativeRegister` 且共享同一组 `cdid/openudid/clientudid`。
2. **车机系统 DNS 拦截 `log.snssdk.com`（`elapsed=1ms`）**：日志明确报 `Unable to resolve host "log.snssdk.com": No address associated with hostname`。而红果原生链路 `HongguoStreamResolver.client` 与 `ContentRepository.defaultHttp` 未挂载 DoH 回落，且加密注册仅试 `log.snssdk.com` 单域名，未轮询 `log5-applog-lq.fqnovel.com` / `log5-applog-lf.fqnovel.com`。
3. **TV 端 V5 通道参数与恢复通道遗漏**：`executeMobileV5VideoModel` 漏传 `manifest_version_code`，且未对齐手机端的 `sinfonlineb/a` 双节点与 `recoverVideoTabV5`。

## 交付改动
- TV/车机端补齐 `nativeRegister`、`REGISTER_HOSTS` 轮询、`cdid/openudid/clientudid` 一致透传、`DohDns.fallbackDns`、`manifest_version_code`、`sinfonlineb/a` 双节点及 `recoverVideoTabV5`；
- 手机端同步 `MobileDohDns.fallbackDns` 挂载与 `nativeRegister` 多注册主机轮询；
- 补充 `FallbackDohDnsTest`（5 用例）与 `DeviceRegisterContractTest`（2 用例）并纳入 `verify.yml` 门禁。

## 代码审查与安全自检（Blocker / Major / Minor / Nit）
- Blocker / Major：0。无硬编码凭证、无越界反射、无 API 24+ 违规调用；`FallbackDohDns` 对 `localhost`/`127.0.0.1`/IPv4/IPv6 直接走系统 DNS，并过滤 `0.0.0.0`/`127.0.0.1` 屏蔽地址，带 5 分钟缓存与 60 秒熔断避免死循环。
- Minor / Nit：0。
