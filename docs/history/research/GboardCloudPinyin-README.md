# GboardCloudPinyin

给 Gboard 中文拼音接入百度/搜狗云拼音的 LSPosed 模块。

## 功能

- 支持百度 Web、搜狗 `mobile_pb.php` 与微信输入法联网云拼音三个后端，可切换。
- 微信云拼音走官方 `wetype.weixin.qq.com/api_v2`（`4329/2`）。
- 微信身份支持两种方式：在模块设置里用六位配对码直接与官方微信输入法配对（设备名取真机型号 + `(Gboard)`），或导入已有的 `identity.json`。
- 云请求异步执行：先显示 Gboard 原生候选，拿到结果后再刷新，不阻塞按键。
- “云候选优先”开启时所有云候选排在原生候选之前；关闭时保留 Gboard 第一个候选，其余云候选从第二位插入。
- 云候选与原生候选去重；保留原生首词时，云 top 与原生第一相同则跳过。
- 云候选只注入候选第一页；展开/翻页时后续页不再重复，单字页保持原生候选。
- 可选发送光标前后文本作为上下文（仅搜狗）。
- 断网/请求失败时保持原生候选不变，失败结果不进缓存。
- DexKit 查询结果持久化缓存，避免每次启动重新扫描。

## 环境

- LSPosed API 102（`minApiVersion=102`）。
- 已验证：Gboard 18.8.3 arm64、Android 15 / 17。
- 模块 APK 仅包含 `arm64-v8a` 原生库。

## 构建

```bash
./gradlew :app:assembleRelease
# 输出: app/build/outputs/apk/release/GboardCloudPinyin-<version>.apk
```

需要 Android SDK 与 JDK（Gradle wrapper 会处理其余依赖）。

## 使用

1. 安装 APK。
2. 在 LSPosed 中启用模块，并确认作用域包含 `com.google.android.inputmethod.latin`。
3. 强制停止 Gboard（或重启设备）。
4. 打开模块设置页，选择云服务（百度/搜狗），按需开关“云拼音”“云候选优先”和“发送上下文”。

## 实现概要

- `hook/hooks/singlepackage/gboard/CloudPinyin.kt`
  - 从 `AbstractHmmChineseDecodeProcessor.z()` 取当前拼音串。
  - 在 `OutputProcessor.cx` 的 B=9 候选事件里合并云候选。
  - 在 `AbstractHmmChineseDecodeProcessor.aa` 拦截云候选选择并提交。
- `hook/utils/cloud/`
  - `CloudProvider` 接口；`BaiduCloudProvider` 走 `olimenew.baidu.com/py` JSON，
    `SogouCloudProvider` 走 `mobile_pb.php` protobuf（field 7 输入、16 版本、21 返回数、22 精确匹配，上下文 3/5）。
  - `WeChatCloudProvider`：`/api_v2` + `4329/2`，AES-ECB + `secp128r1` ECDH + SHA-256 头签名，响应 protobuf 解析。
  - `Secp128r1`：最小 ECDH 实现（Android 自带曲线库不支持该曲线）。
  - `CloudRepository`：provider 选择、缓存（key 含 provider）、失败回退、连续失败熔断、断网跳过。
- `hook/utils/DexKitCache.kt`
  - `DexKitCacheBridge` + SharedPreferences 缓存；缓存 tag 含 Gboard 包名与版本号。
  - 额外定位候选事件类与 `DualCandidatesViewController`，用于异步结果刷新。
- `activity/`
  - Miuix Compose 设置页，开关通过 LSPosed remote preferences 实时生效。

## 已知限制

- 首次输入某个拼音时，先显示原生候选，云结果返回后自动刷新候选条；命中缓存后即时合并。
- 网络不可用时直接跳过云请求，不影响本地输入；失败结果不写缓存。
- 百度/搜狗为非官方 Web 接口，微信为私有协议，均无 SLA，可能随时变更。
- 微信身份（`identity.json`）是设备凭据，等同于登录凭据，请勿提交或公开。
- 模块内配对会新建一个设备身份并加入官方设备组；可在官方输入法里移除。
- 微信云对中英混输/数字输入可能返回空，延迟约 140–200ms。
- 模块只支持 arm64 的 Gboard。

## 文档

- 目标与验证记录：[docs/GOAL.md](docs/GOAL.md)
