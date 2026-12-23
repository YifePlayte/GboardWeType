# GboardWeType 当前架构

本文描述当前代码的真实结构与数据流；`docs/PLAN.md`、`docs/ENGINE_CONTRACT.md`
保留为开发过程与逆向验证的历史记录，其中过期的版本/接口结论以本文和代码为准。

## 进程边界

```text
模块 App 进程 (com.yifeplayte.gboardwetype)
├── MainActivity / Compose + Miuix 设置页
├── 身份持久化与官方 APK 导入 (EngineImport, IdentitySync)
├── 4814/* 协议请求 (WeChatPairing)
└── 不包含 Service / 常驻线程；关闭界面后不保留后台组件

Gboard 进程 (com.google.android.inputmethod.latin)
├── LSPosed 注入 WeTypeKernel (hook)
├── DexKitCache：解析 Gboard 内部类与字段
├── EngineDaemon + NativeEngine (JNI)
│   ├── libgwt_engine.so：fake-JNI harness (jinterop.c / jni_bridge.c)
│   ├── libandroi_.so：假 libandroid (AAssetManager/ALooper)
│   └── 从官方 APK 提取的 libwxhld.so / libime_net.so / 词库
├── WeTypePush：wetap 长连接，接收设备组/剪贴板推送
├── ClipboardSync：系统剪贴板监听与 4814/34、4814/36 同步
└── WeTypeCos：引擎 COS 预签名 URL 上传/下载
```

模块 APK 不包含微信 APK、引擎 `.so`、词库或反编译代码。用户在设置页导入官方
4.0.2 APK 后，`EngineImport` 校验 SHA-256 并通过 root 推送到 Gboard 私有目录
`app_wetype_engine_guest/`；Gboard 进程首次启动时在进程内解压、修补并加载引擎。

## 身份与协议

- 统一身份为 4.0.2 / protocol 402，常量集中在 `engine/WeTypeProtocol.kt`。
- 模块 UI 通过 `WeChatPairing` 使用 `4814/*` 协议管理设备组、常用语、个人词典、
  跨设备剪贴板与功能开关；请求使用 ECDH 共享密钥 + AES + 手写 protobuf/Snappy。
- Gboard 进程内 `libime_net.so` 使用同一身份登录；`WeTypePush` 使用最小
  `com.tencent.wetap.business` JNI ABI 驱动官方 wetap 原生库接收推送。
- 设备组功能开关 bit：`clipboard=1`、`common phrases=2`、`user dict=4`、
  `voice recap=8`；`SetGroupFuncSwitch` 为 4814/39。

## 关键数据流

### 引擎导入与启动

1. `EnginePage` 选择官方 APK → `EngineImport.importFromUri` 计算 SHA-256，校验
   `EngineSpecs` 白名单，复制到模块私有目录并通过 `Terminal.exec`（带超时）
   推送到 Gboard guest 目录。
2. Gboard 启动时 `WeTypeKernel.setup` 检查导入标记；`EngineDaemon` 在进程内解压
   APK、调用 `EnginePatcher` 修补 `libwxhld.so` 并改写 `libandroid.so` 依赖。
3. `NativeEngine` 启动 harness，`EngineDaemon` 负责候选、选词、联想、云输入、
   COS、同步状态与词库读取。

### 跨设备同步

- **词库/常用语**：引擎按设备组配置做增量同步；`UserDictStore` 只读解析
  `work/userdict/` 下的 LevelDB（`!v2u!<拼音>` 自动学习词、`!dcsc!CurrentInfoV3`
  同步状态）。
- **剪贴板**：`ClipboardSync` 监听本机文本/图片剪贴板；小文本内联 TypeTextOri，
  大文本（>64KB）和图片经 4814/60 获取 HTTPS COS 地址上传，分别发送 TypeTextCos
  与 TypeImageCos（图片 AES/CTR 加密）；媒体下载/上传在独立 media executor 执行，
  远端更新由 wetap 推送（eventType 4/7）触发，无周期轮询，约 60 秒节流刷新。
  接收图片保存到 MediaStore（仅保留最近一张并清理旧条目）。
- **功能开关**：`CrossDeviceSyncPage` 调 4814/39 并广播给 Gboard 进程；
  Gboard 收到 wetap 推送或刷新设备组后，通过带 token 的 `ACTION_GROUP_CHANGED`
  广播回 UI，页面实时更新，下拉刷新作为兜底。

### UI ↔ Gboard 桥

- `EngineBridge` 使用一次性 requestId + token 的显式广播请求/回复，
  支持 `sync_status`、`hotwords_*`、`group_sync`。
- 首页状态、Hook 降级、自动学习与同步详情由 `WeTypeKernel` / `EngineDaemon`
  提供；Hook 安装失败与引擎错误写入 guest `runtime-status.json`，首页状态卡显示
  降级提示，「自动学习」页同时展示 `hookFailures`/`lastError`，logcat 输出
  `WeType kernel degraded`。Hook 进程日志默认只写 logcat；只有包/Hook 初始化、
  kernel ready/degraded/skipped/init failed 等少量生命周期行同时写入 LSPosed
  日志。模块 UI 的 root 命令统一走 `Terminal.exec()` 的 toybox `timeout` 包装，
  导入/清除在后台线程执行；清除导入会立即删除 guest 引擎目录与相关 prefs。

## 构建与验证

- 仅构建 `arm64-v8a`；`./gradlew :app:assembleRelease` 输出带时间戳的 APK。
- JVM 单测覆盖：`Secp128r1`、`Snappy`、`EngineSpecs`、`EnginePatcher`、
  `UserDictStore`、`WeChatPairing` 推送解析；CI 配置见 `.github/workflows/ci.yml`。
- 真机验证流程：设备A 导入官方 APK 冒烟、检查日志与同步状态，测试后清除导入并
  恢复默认输入法；设备B 仅安装更新/只读，不模拟交互。

## 已知边界

- Gboard hook 仍依赖 18.8.x 内部类/字段结构，升级可能失效；Hook 失败会记录并在
  自动学习页显示失败名称，但不会自动适配新版本。
- 引擎补丁仅支持官方 4.0.2 APK 的固定偏移；新版本需要重新分析并更新
  `EngineSpecs`。
- 剪贴板同步支持文本与图片：文本内联（TypeTextOri）或通过正文 COS（TypeTextCos），图片通过 4814/60 获取 COS 上传地址、AES/CTR 加密后以 TypeImageCos 发送，接收端下载/解密后写入 MediaStore 并设置系统剪贴板。
- root（libsu）是导入/清除/读取 guest 状态的硬依赖。
