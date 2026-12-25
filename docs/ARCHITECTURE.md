# WeBoard 当前架构

本文描述当前代码结构；`docs/history/PLAN.md` 与 `docs/history/ENGINE_CONTRACT.md`
是开发/逆向过程的历史归档，过期接口以本文和代码为准。

## 进程边界

```text
模块 App 进程 (io.github.yifeplayte.weboard)
├── MainActivity / Compose + Miuix 设置页
├── EngineImport + EnginePayloadProvider（本地导入与只读 ContentProvider，无需 root）
├── HostRestart + RootShell（仅重启 Gboard 使用 root；无 root Toast 提示）
├── IdentitySync / DeviceGroupSync / EngineBridge（广播桥读取 guest 身份/运行状态）
├── WeChatPairing API + WeChatCodec / WeChatTransport / WeChatIdentity / WeChatIdentityManager
└── 无 Service/常驻线程；关闭界面后不保留后台组件

Gboard 进程 (com.google.android.inputmethod.latin)
├── LSPosed 注入 WeTypeKernel（Gboard hook 适配/生命周期）
│   ├── WeTypeCompositionController（组合状态、按键、候选/联想与云事件编排）
│   ├── WeTypeEditorHost / WeTypeCandidateHost（窄宿主端口）
│   ├── WeTypeCompositionPipeline（feed/main 串行与 pending commit）
│   ├── WeTypeCandidateRenderer（候选对象构建/反射）
│   ├── WeTypeInputAdapter（按键解析/会话 profile/输入上下文）
│   ├── WeTypeShellFormatter / WeTypeShellState（组合显示、缓冲、回删与提交规划）
│   ├── WeTypeKeyRouter（Gboard SoftKey + 动作码 → 组合命令）
│   ├── WeTypeCandidatePaging（候选预取/翻页/结束状态机）
│   ├── WeTypeEngineConfig（模块开关/宿主状态 → 引擎 option）
│   └── WeTypeCloudRuntime（推送/设备组/广播/运行诊断）
├── DexKitCache：结构化解析 Gboard 内部类/字段/动作表（不按版本硬禁用）
├── RuntimeDiagnostics：统一写入 guest runtime-status.json
├── EngineDaemon + NativeEngine (JNI)
│   ├── libgwt_engine.so：fake-JNI harness (jinterop.c / jni_bridge.c)
│   ├── jinterop_internal.h / fake_jni_types.h / fake_jni_table.c
│   ├── daemon_candidates.c / daemon_protocol.c / candidate_queue.h / candidate_cache.h
│   ├── line_protocol.h / fuzzy_pinyin.h / cos_download.h
│   ├── libandroi_.so：假 libandroid
│   └── 从官方 APK 提取的 libwxhld.so / libime_net.so / 词库
├── WeTypePush：wetap 长连接（异步初始化 + 重试）
├── ClipboardSync：剪贴板监听、同步状态与远端应用
│   ├── ClipboardTransfer：发送/拉取、COS 上传、加密 payload、大小限制与重试编排
│   ├── ClipboardPolicy / MediaTaskGate：状态与代际取消
│   ├── ClipboardMedia：COS 传输、AES/CTR、域名/重定向校验
│   └── ClipboardImageStore：MediaStore 保存/清理
└── WeTypeCos：引擎 COS 预签名 URL 上传/下载
```

模块 APK 不包含微信 APK、引擎 `.so`、词库或反编译代码。用户在设置页导入官方
4.0.2 APK 后，`EngineImport` 校验 SHA-256 并保存到模块私有目录；Gboard 进程启动时
`WeTypeKernel` 通过只读 `EnginePayloadProvider` 拉取 meta/APK 到私有目录
`app_wetype_engine_guest/` 并在进程内解压、修补和加载引擎。仅重启 Gboard 使用 root，
无 root 时 `HostRestart` 弹 Toast 提示。

### WeTypeKernel 解耦边界（已完成）

- **Gboard 适配层 `WeTypeKernel`**（约 964 行）：
  - 生命周期与兼容性检查、引擎/云端 receiver、DexKit 反射与 Gboard hook 注册/回调。
  - 只把按键/候选/提交/生命周期事件转发给 `WeTypeCompositionController`，自身不再持有组合缓冲、候选状态、分页或 feed/main 管线。
- **组合控制器 `WeTypeCompositionController`**（约 1140 行）：
  - 持有组合 shell、候选/联想状态、分页状态、engine input/reading 状态与云候选事件。
  - 承接按键分发、append/backspace/commit/fetch、候选/联想发布、分页预取与引擎事件。
  - 不直接依赖 `GboardRefs`、Gboard 反射或候选渲染器；只通过窄端口与纯状态组件工作：`WeTypeShellState`、`WeTypeKeyRouter`、`WeTypeCandidatePaging`、`WeTypeCompositionPipeline`、`WeTypeEditorHost`、`WeTypeCandidateHost`。
  - `WeTypeCandidateHost` 额外承接 Gboard 动作码/标点转换、阅读列候选解析、候选列表与联想候选对象构建；`WeTypeKernel` 适配层持有 `GboardRefs` 并只做 hook 注册/回调转发。
- **可独立 JVM 单测的组件**：ShellFormatter/ShellState、KeyRouter、CandidatePaging、CompositionPipeline、ClipboardPolicy/Media、协议 fixtures 等；Gboard 集成行为由设备A回归覆盖（T9/26 键、回删、空格提交、联想条、删除、标点、清除恢复）。

## 身份与协议

- 统一身份为 4.0.2 / protocol 402，常量集中在 `engine/WeTypeProtocol.kt`；C 侧通过
  `WETYPE_APP_VER`/`WETYPE_PACKAGE_TYPE` 环境变量接收，缺失时启动失败。
- 模块 UI 通过 `WeChatPairing` 使用 `4814/*` 协议管理设备组、常用语、个人词典、
  跨设备剪贴板与功能开关；请求使用 ECDH 共享密钥 + AES/ECB + 手写 protobuf/Snappy，
  纯编码与头签名在 `WeChatCodec`，HTTP 在 `WeChatTransport`。
- Gboard 进程内 `libime_net.so` 使用同一身份登录；`WeTypePush` 驱动官方 wetap 原生库
  接收推送；`WeTypeCloudRuntime` 负责初始化/重试/设备组刷新/广播。
- 设备组功能开关 bit：`clipboard=1`、`common phrases=2`、`user dict=4`、
  `voice recap=8`；`SetGroupFuncSwitch` 为 4814/39。

## 关键数据流

### 引擎导入与启动

1. `EnginePage` 选择官方 APK → `EngineImport.importFromUri` 计算 SHA-256，校验
   `EngineSpecs` 白名单并保存到模块私有目录；随后尝试通过 `HostRestart`（root）重启
   Gboard，无 root 时 Toast 提示。
2. Gboard 启动时 `WeTypeKernel.setup` 检查导入标记并从 `EnginePayloadProvider` 同步
   meta，再用 `DexKitCache` 结构化解析目标类/字段/Hook 签名；解析失败写入
   `runtime-status.json` 并释放内核，个别 Hook 失败记录到 `hookFailures` 后继续运行。
   `EngineDaemon` 按需从 Provider 拉取 APK、在进程内解压并调用 `EnginePatcher`
   修补库后加载 `NativeEngine`。清除操作通过广播让 Gboard 自行清理 guest 数据，
   无需 root。
3. `RuntimeDiagnostics` 统一原子写入 `runtime-status.json`
   （`hookFailures`/`engineReady`/`lastError`/`issues`）；模块 UI 通过
   `EngineBridge` 广播向 Gboard 读取运行状态/身份并写回身份，首页状态卡与「自动学习」页
   展示降级/错误/问题列表，恢复后清除对应问题。

### 跨设备同步

- **词库/常用语**：引擎按设备组配置做增量同步；`UserDictStore` 对 LevelDB 文件做
  大小/mtime 快照并重试读取，解析 `!v2u!<拼音>` 自动学习词与 `!dcsc!CurrentInfoV3`
  同步状态。
- **剪贴板**：`ClipboardSync` 监听本机文本/图片；≤64KB 文本内联 `TextOri`，大文本
  `TextCos`，图片经 4814/60 获取 HTTPS COS 地址、AES/CTR 加密后发送 `ImageCos`；
  接收图片写 MediaStore `Pictures/WeType`（只保留最近一张）。媒体任务在独立
  executor 上带代际取消和 2 次重试；`ClipboardPolicy` 统一版本推进/过滤/回环抑制。
  更新由 wetap eventType 4/7 触发，无周期轮询，约 60 秒节流刷新。
- **功能开关**：`CrossDeviceSyncPage` 调 4814/39 并广播给 Gboard 进程；Gboard 收到
  wetap 推送或刷新设备组后，通过带 token 的 `ACTION_GROUP_CHANGED` 广播回 UI。

### UI ↔ Gboard 桥

- `EngineBridge` 使用一次性 requestId + token 的显式广播请求/回复，支持
  `sync_status`、`hotwords_*`、`group_sync`。
- 首页/同步状态页展示 Hook 降级、引擎错误与运行诊断问题；Hook 进程日志默认只写
  logcat，仅包/Hook 初始化、kernel ready/degraded/skipped/released 等少量生命周期行
  写 LSPosed 日志。

## 构建与验证

- 仅构建 `arm64-v8a`；`versionCode = 30000000 + git 提交数`，`versionName` 为
  `<提交日期>.<提交数>`，APK 名 `WeBoard-<versionName>.apk`；依赖与插件版本在
  `gradle/libs.versions.toml`，带 `app/gradle.lockfile` 与
  `gradle/verification-metadata.xml`。
- 验证命令：`./gradlew :app:testDebugUnitTest :app:testNative :app:lintDebug :app:assembleRelease`。
- JVM 单测覆盖协议 fixtures、状态机、COS/加解密、用户词库快照、模糊音、兼容版本、组合回删/候选分页状态机与组合提交管线；
  `:app:testNative` 分别编译 `fake_jni_table.c`/`daemon_protocol.c`/`daemon_candidates.c` 与测试入口，覆盖行协议/候选缓存/队列压力/命令协议。
- 真机回归：`scripts/regression_test_device.sh` 自动执行安装、UI smoke、导入官方 APK、
  启动校验、T9/26 键输入、组合回删、空格提交、联想条显示/隐藏、删除、标点、清除与恢复；
  同时恢复 Gboard subtype 历史与默认输入法；MediaStore/剪贴板图片沿用临时 helper
  手工回归。设备B仅安装更新/只读。
- Gboard 兼容矩阵见 `docs/GBOARD_COMPATIBILITY.md`，引擎升级见
  `docs/ENGINE_UPGRADE.md`。

## 已知边界

- Gboard hook 不按 `versionName` 硬禁用；18.8.4 为已验证基线，其他版本通过
  DexKit 结构化解析尝试适配，解析/Hook 失败在模块首页与「自动学习」页可见。
- 引擎补丁仅支持官方 4.0.2 APK 的固定偏移；新版本需重新分析并更新 `EngineSpecs`。
- 只有重启 Gboard 依赖 root（libsu）；无 root 时 Toast 提示，导入/清除/身份与状态同步无需 root。
