# Plan: v2.9.50 修复车机/TV 红果短剧设备注册与域名解析失败

## 问题定位
1. **原生注册通道缺失**：TV/车机端 `DeviceRegister` 未同步移动端的 `nativeRegister`（`tt-data` 加密 + `X-Gorgon` / `X-Argus` 签名），且 `PlaybackDeviceSession` 调用 `registerSingleRegistered` 时未传入一致的 `cdid/openudid/clientudid`。plaintext 注册返 `code=200 len=0` 或无风控背书后回落虚拟设备，导致四大取流通道全部 `len=0`。
2. **`log.snssdk.com` 在车机端被系统 DNS 拦截 (`elapsed=1ms`)**：车机/部分路由器 DNS 屏蔽字节统计域名 `log.snssdk.com`，而 `HongguoStreamResolver.client` 与 `ContentRepository.defaultHttp` 仅使用 `Dns.SYSTEM`，且 `ttEncrypt` / `nativeRegister` 仅请求单域名 `HOST`（未轮询 `fqnovel.com` 备用注册域名）。
3. **V5 签名字段与备用节点差异**：TV 端 `executeMobileV5VideoModel` 请求体参数未传 `manifest_version_code` 且未轮询 `sinfonlineb`/`sinfonlinea` 双节点；`ContentRepository.stream` 失败时未同步 `playbackSession.rotate`。

## 实施步骤
1. `tv/.../service/DohDns.kt`：抽取可单元测试的 `FallbackDohDns` 辅助类并暴露 `DohDns.fallbackDns`（未开全局 DoH 时优先系统 DNS，仅当系统 DNS 解析抛异常或空结果时自动经 `ALI -> DNSPOD` DoH 救援；开启全局 DoH 时先 DoH 后系统，均带 5 分钟缓存与 60 秒失败熔断）。
2. `tv/.../hongguo/VendorConstants.kt` & `DeviceRegister.kt` & `PlaybackDeviceSession.kt`：同步 `nativeRegister`、传递一致的 `cdid/openudid/clientudid`、全注册通道统一轮询 `REGISTER_HOSTS`（`log.snssdk.com`、`log5-applog-lq.fqnovel.com`、`log5-applog-lf.fqnovel.com`）。
3. `tv/.../hongguo/HongguoStreamResolver.kt` & `ContentRepository.kt`：挂载 `.dns(DohDns.fallbackDns)`、对齐 `manifest_version_code` 与双 V5 节点轮询、补充失败换号逻辑。
4. `android/.../MobileDohDns.kt`、`DeviceRegister.kt`、`HongguoStreamResolver.kt`、`ContentRepository.kt`：对称补齐 `REGISTER_HOSTS` 轮询与 DoH 异常回落兜底。
5. 新增 TV 单元测试（验证 `FallbackDohDns` 与 `DeviceRegister.urls()` / 签名注册主机列表）、接入 `.github/workflows/verify.yml` 白名单并执行本地 `pre-commit`、`tv_api_level_probe.py`，随后推 `verify/v2.9.50` 跑 CI 并发布 `v2.9.50`。
