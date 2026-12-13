# 红果 V5 签名的 Dart 移植（PC / iOS 短剧能播的最后一环）

## 一句话

把 Android 原生 `HongguoStreamResolver` 那两条签名链路（`signVideoDetail` / `executeMobileV5VideoModel`）
1:1 移植到 Dart，Windows / macOS / Linux / iOS 从此不再依赖 Kotlin 层。

## 为什么必须移植

`lib/services/duanju_core_bridge.dart` 原来只有一份 `_signHongguo()`，产出的是 2026-12-02 之前的
旧信封（`X-Gorgon` + `X-Khronos` + `X-SS-STUB`）。服务端现在只认 V5：

| 信封 | 头部 | `video_detail/v1` 结果 | 取流结果 |
|---|---|---|---|
| 旧（`_signHongguo`） | `X-Gorgon` `X-Khronos` `X-SS-STUB` | `HTTP 200` + 空 body，或只回前 3 集 | `HTTP 200` + 空 body |
| V5（本次移植） | `X-Khronos` `X-Helios` `X-Medusa` `X-SS-STUB`，`f21=369` | 全量分集 | 全量档位 + `spade_a` |

而 Android 那条通道是 MethodChannel 打到 Kotlin 的，Windows / iOS 上：

- `ios/Runner/AppDelegate.swift` 里**没有**任何 `hongguo_resolver` 注册；
- 桌面端根本没有 `libduanju_core.so`。

所以 PC 端「搜得到、点开一集都放不出来」不是 UI 问题，是签名层缺失。移植完这一层，
`duanju_core_bridge` 的两条链路（`_fetchHongguoAppEpisodeVids` / `_fetchHongguoAppPlaybackPlan`）
在所有平台走同一份 Dart 代码。

## 文件清单

```
lib/hongguo/
  bytes.dart             32 位掩码工具、hex、le32/be32/le64 读写、xorRepeat
  sm3.dart               SM3（GB/T 32905），纯 Dart
  md5.dart               MD5（RFC 1321），纯 Dart，注意长度字段是**小端**
  aes.dart               标准 AES-128 + CBC（无 padding），S-box 由 GF(2^8) 求逆 + 仿射变换生成
  aes_v3.dart            AesV3：协议私有 AES 变体，按 timestamp & 3 分 4 条分支
  vendor_constants.dart  MOBILE_V5_UA / magic / key / sbox / hashTable / DeviceIdentity
  signer.dart            HongguoSigner：varint、proto、iv、branch、hashF13、gorgon、
                         medusa、helios、playbackArgus、playbackLadon、playbackV5F13、
                         playbackV5Proto、playbackV5AES、playbackV5Medusa、playbackV5Helios、
                         signPlaybackV5Keys / signPlaybackV5 / signPlaybackV5VideoTab
  hongguo_client.dart    HongguoClient：一站式 video_detail 请求（可作为独立探针用）

lib/services/
  hongguo_v5_signer.dart V5 门面：videoDetail() / playback() / singleModel()
                         + 三套字段序常量 + 版本指纹常量

test/
  hongguo_v5_verify.dart 39 条黄金向量回归（dart run test/hongguo_v5_verify.dart）
```

## 三套字段序，不能混

服务端是**按自己的字段集合重算** query 再比对 `X-Medusa` 的，字段序错一位就静默空包，且**不报错**。

| 常量 | 项数 | 用在哪 |
|---|---|---|
| `kHongguoVideoDetailKeys` | 21 | `POST /novel/player/video_detail/v1/` |
| `kHongguoPlaybackKeys` | 14 | `POST /novel/player/multi_video_model/{player,preload}/v1` |
| `kHongguoSingleModelKeys` | 39 | `POST /novel/player/video_model/v1/`（单集兜底） |

## 移植时踩过的坑（改代码前先读）

1. **32 位掩码**：Kotlin `Int` 是 32 位环绕，Dart `int` 是 64 位。每个算术/移位都要
   `& 0xffffffff`，`ushr` 要写成 `(v & m32) >> n`，`Integer.reverse` 要自己实现（`rev32`）。
   漏一处，`X-Medusa` 就整串错，服务端只会回空包。
2. **两套 F13**：`hashF13`（551 旧信封用）和 `playbackV5F13`（V5 用）是**两个不同实现**，
   长得像但不能互相顶替。
3. **两套 medusa**：`medusa()`（551，固定 nonce，输出恒为 1004 字符）和
   `playbackV5Medusa()`（V5，随机 nonce，长度随 base64 变化）。测试断言方式也不同。
4. **`f21` 必须是 369**（`sint` 编码的 738）。旧值 377 直接空包，这个值在
   `playbackV5Proto` 里是硬编码的，别「顺手优化」。
5. **版本坐标必须自洽**：`version_code` / `version_name` / `update_version_code` /
   `manifest_version_code` / UA 全锁在 `74532` / `7.4.5.32`。任何一处退回 `73532` / `7.3.5.32`
   都会被网关判异常客户端。
6. **`X-SS-STUB` 取 gzip 之后字节的 MD5**，不是明文 body 的。所以 body 必须先 gzip，
   再拿同一份 `Uint8List` 去算 MD5 和发送，不能各算一遍。
7. **`cdid` 要持久化**：V5 的 `X-Medusa` 会把 `cdid` 编进设备指纹。每次请求现生成一个新 UUID
   等于每次都在换设备，风控必中。Dart 侧存在 SharedPreferences 的 `hongguo_unique_cdid_v2`。
8. **签名器要进程级单例**：`DeviceIdentity.processNonce` / `processStarted` 是进程级参数，
   重建签名器会让指纹跳变。`HongguoV5Signer.obtain()` 按 `deviceId|iid|cdid` 三元组缓存。

## 验证

### 1. 黄金向量（离线、可进 CI）

```bash
# 39 条：SM3 / MD5 / AES / AesV3 四分支 / playbackV5AES / 负 nonce 的 64 位运算 /
# Argus 已注册与未注册两条路径 / 三套字段序的 query 构造
dart run test/hongguo_v5_verify.dart
```

期望值来自一份独立转写的 Node 实现（用 OpenSSL 的 `crypto.createHash('sm3'|'md5')`、
`createCipheriv('aes-128-cbc')` 作底座），不是从本实现反推的，因此能真正发现移植偏差。
移植过程中它抓到过一个真实 bug：`md5.dart` 把长度字段写成了大端（SM3 是大端、MD5 是小端），
表现为只有 `MD5("")` 通过（长度全零），其余全错。

### 2. 端到端探针（联网，Linux 实跑）

```bash
dart run tool/hongguo_v5_probe.dart [seriesId]
```

2026-12-13 在 Linux 上的实测输出（纯 Dart 签名，无任何 Kotlin 层）：

```
[probe] 注册成功 device_id=2882240507037386 iid=2882240507041482
[probe] headers=[X-Khronos, X-Helios, X-Medusa, X-SS-STUB]
[probe] HTTP 200 len=65846
[probe] code=0 episodes=84                       ← 全量 84 集，不再是 3/84
[probe] playback[player/v1]  code=0 档位=5 有主地址=5 有spade_a=5
[probe] playback[preload/v1] code=0 档位=5 有主地址=5 有spade_a=5
```

这就是「PC 端点开一集都放不出来」的完整闭环：分集列表 + 5 档清晰度 + 每档的 CENC 密钥。

**两个必须注意的判定点**

- `video_detail` 用**随机** device_id 也能过（签名对就行），但 `multi_video_model/*` 取流对
  未注册身份一律回 `200 + len=0`。表现就是「列表 84 集、点开黑屏」。
  所以注册那一步（`_registerHongguoDeviceViaHttp`）不是可选项。
- `len=0` 一律先怀疑签名（`f21` / 字段序 / 32 位掩码），不要先去查播放器。

期望值来自一份独立转写的 Node 实现（用 OpenSSL 的 `crypto.createHash('sm3'|'md5')`、
`createCipheriv('aes-128-cbc')` 作底座），不是从本实现反推的，因此能真正发现移植偏差。
移植过程中它抓到过一个真实 bug：`md5.dart` 把长度字段写成了大端（SM3 是大端、MD5 是小端），
表现为只有 `MD5("")` 通过（长度全零），其余全错。

## 维护提示

- 服务端改版时的第一现场是 `video_detail` 的响应长度：`len=0` 说明签名整体被拒，
  `len>0` 但集数只有 3 说明 `biz_param` 或字段序变了。
- 想快速二分「是签名错还是参数错」：把 `duanju_core_bridge._signHongguo` 换回调用点
  （该函数保留着，带 `// ignore: unused_element`），如果旧信封也空包，说明问题在参数不在签名。
- `singleModel()` 目前只作为可用 API 保留，未接进主链路。要接的话放在
  `_fetchHongguoAppPlaybackPlan` 的 endpoint 轮询最后一位，别放前面 —— 它的 73932 指纹
  与主链路 74532 不一致，先命中会被判「版本混搭」。
