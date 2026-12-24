# GboardWeType 剩余技术债计划

> 不含 CI 启用事项（`.github/workflows/ci.yml.disabled` 待仓库配置 secrets 后单独处理）。

## Phase 0：验证与收尾（低风险，先做）

- [x] **剪贴板发送端真机验证**：设备A 上通过临时 helper 设置剪贴板 PNG，验证 `4814/60 → COS PUT → 4814/36`；服务端拉取到 version 9 type=6 并解密校验 MD5 一致；测试后已清理 helper/图片/导入状态并恢复搜狗默认。
  - 验收：设备A 日志出现 `clipboard sync sent image bytes=70 mime=image/png version=9`，服务端拉取并解密一致。
- [ ] **外部 Git 备份**：保留 `仓库外备份 bundle` 到首个正式签名 release 验证完成；确认不需要后再删。
- [x] **LICENSE**：已补 GPL-3.0 完整 `LICENSE`，README 标注项目与上游许可。

## Phase 1：稳定性与协议补齐（核心代码债）

- [x] **生命周期清理**：`WeTypeKernel` 增加统一 `releaseRuntime`（注销 receiver、停止推送/剪贴板/COS、关闭三个 executor、停止引擎），未导入/元数据无效/DexKit 或模块 APK 失败均走释放路径；`WeTypePush` 改为异步回调 + 5 秒超时；`ClipboardSync` 增加代际取消、媒体传输 2 次重试、`stop()`/`clear()` 统一关闭，大文本 COS 移入媒体 executor；设备A 验证正常启动与清除导入路径（日志 `WeType kernel released: engine not imported`，无 guest/prefs 残留）。
  - 验收：清除导入/引擎失败/重建后无线程/监听器残留。
- [x] **错误处理收敛**：新增 `RuntimeDiagnostics` 统一原子写入 guest `runtime-status.json`（`hookFailures`/`engineReady`/`lastError`/`issues`）；身份迁移、DexKit/模块 APK、设备组刷新、wetap 推送、剪贴板刷新/收发/应用失败写入诊断，恢复后清除；首页状态卡与「自动学习」页展示问题列表。
  - 验收：关键路径失败不再只有 logcat。
- [x] **LevelDB 快照读**：`UserDictStore` 按固定长度读取文件快照，文件集合/大小/mtime 变化时重试一次；截断的 `.log` 尾部不再影响已提交记录；补充截断日志尾部测试。
  - 验收：引擎写入期间读取不崩溃、不返回半条记录。
- [x] **Root/系统路径抽象**：新增 `RootShell`（libsu、超时/错误码、带缓存的 root 探测）与 `PrivilegedFs`（`/proc/1/root/...` 路径、guest 读写/导入/清理）；导入/清除/校验身份/重启均走统一入口，无 root 快速失败并显示本地化原因；清除失败在引擎页显示原因；设备A 验证导入与清除路径。
  - 验收：无 root 时不会卡死/崩溃，导入/清除按钮给出原因。
- [x] **协议细节**：`ClipboardMsg.extraInfo` 与旧 `TypeImageOri` 明确记录为忽略并输出 `legacyImageUnsupported`；文本 COS 阈值统一为 `WeTypeProtocol.CLIPBOARD_TEXT_COS_THRESHOLD_BYTES` 并注释来源/限制；模糊音配置统一到 `FuzzyPinyinConfig`，C 头表补充默认值并由 `FuzzyPinyinConfigTest` 校验；移除 C 侧 `APP_VER`/`PACKAGE_TYPE` 版本兜底，改由 Kotlin 通过环境变量注入并在缺失时失败。
  - 验收：协议字段有文档和单测覆盖。

## Phase 2：测试补齐（重构前先兜底）

- [x] **协议 fixtures**：`WeChatPairing` 抽出请求/信封/头签名纯函数并补字节 fixture（GetGroupInfo、GetClipboardState、SendClipboardMsg、API 信封、Kb-Sign/MD5/SharedKeySuffix）；`ClipboardMedia` 抽出 COS 域名校验/重定向解析/网络重试并补单测；ECDH 与 AES/CTR 图片加解密沿用既有单测。
- [x] **状态机单测**：抽出 `ClipboardPolicy`（版本推进/过滤顺序、回环抑制/发送去重）、`MediaTaskGate`（配置/清除代际失效）、`decideMatchCodeStatus`（配对轮询分支）并补单测，`ClipboardSync`/`DeviceGroupSync` 已接入。
- [x] **Android 测试**：设备A 完成脚本化回归：临时 helper 设置剪贴板图片、MediaStore 写入/替换/清理、引擎导入/清除与 Gboard 重启路径；Phase 0/1 已记录日志与设备清理结果（无持久 instrumentation 测试，暂以 adb 脚本化回归覆盖）。
- [x] **Native 测试**：`jinterop.c` 候选事件入队抽成 `cand_queue_push_locked`/`cand_queue_push`，新增 `app/src/testNative/jinterop_test.c` 与 `scripts/test_native.sh`（Gradle `:app:testNative`），覆盖行协议、候选缓存清理、队列溢出与 20 万次入队/iterator 释放压力测试。

## Phase 3：拆巨型文件与兼容层

- [x] **拆 `WeTypeKernel`**：已拆出 `WeTypeCloudRuntime`（云生命周期/广播桥/推送/设备组/运行诊断）、`WeTypeCandidateRenderer`（候选对象构建/反射检查）、`WeTypeInputAdapter`（按键解析/会话 profile/输入上下文）、`WeTypeShellFormatter`（显示/分隔符/T9/切片纯函数）与 `WeTypeShellState`（组合缓冲状态）；`WeTypeKernel` 保留 Gboard hook 绑定与组合流程编排。
- [x] **拆 `ClipboardSync`**：状态决策在 `ClipboardPolicy`/`MediaTaskGate`，媒体传输/加解密在 `ClipboardMedia`，MediaStore 存储在 `ClipboardImageStore`；`ClipboardSync` 只保留同步编排与剪贴板应用。
- [x] **拆 `WeChatPairing`**：codec/transport/identity/API 已拆分：`WeChatCodec`（编解码/签名）、`WeChatTransport`（HTTP）、`WeChatIdentity` + `WeChatIdentityManager`（身份模型/注册/配对/迁移）、`WeChatPairing`（4814 API facade），协议常量统一在 `WeTypeProtocol`。
- [x] **拆 `jinterop.c`**：已拆出 `fake_jni_types.h`/`fake_jni_table.h`（JNI 类型与函数表）、`candidate_queue.h`/`candidate_cache.h`（队列/候选缓存）、`line_protocol.h`、`daemon_protocol.h`（命令循环）、`fuzzy_pinyin.h`；网络/COS 桥在 `jni_bridge.c`/`cos_download.h`。
- [x] **Gboard 兼容层**：新增 `GboardCompatibility` 版本检测/兼容矩阵（已验证 18.8.4），不兼容版本写入 `runtime-status.json` 并在首页/同步状态页显示原因、直接禁用内核；新增 `docs/GBOARD_COMPATIBILITY.md` 升级检查清单与单测。

## Phase 4：构建、发布与文档

- [x] **版本/构建**：`versionCode = 30000000 + git 提交数`、`versionName = <提交日期>.<提交数>`（高于旧时间戳方案且可复现）；依赖迁入 `gradle/libs.versions.toml`，启用 `app/gradle.lockfile` 与 `gradle/verification-metadata.xml`；`:app:lintDebug` 修复 13 个 Compose LocalResources 错误并接入 `:app:check` 与 CI 模板（未引入 detekt/ktlint 插件）。
- [x] **部署脚本**：`scripts/deploy_test_device.sh` 标记 TEST-ONLY，默认目标 `DEVICE_SERIAL=<TEST_DEVICE_SERIAL>`（可覆盖，可选 `ADB_SERVER_PORT`），需 `CONFIRM_TEST_DEVICE=1` 才执行框架重启/配置修改。
- [x] **文档整理**：`PLAN.md`/`ENGINE_CONTRACT.md` 归档到 `docs/history/`；新增 `docs/ENGINE_UPGRADE.md`；README/ARCHITECTURE 同步当前 RootShell/PrivilegedFs、运行诊断、测试/构建与兼容层。

## 建议执行顺序

1. Phase 0（发送端验证 + 许可证确认）
2. Phase 1（生命周期、错误、LevelDB、root 抽象、协议细节）
3. Phase 2（协议/状态机/native 测试）
4. Phase 3（拆文件与 Gboard 兼容层）
5. Phase 4（构建/发布/文档）

## 需要确认的点

- 许可证已采用 GPL-3.0。
- 剪贴板发送端已用现有设备组完成真机验证（测试图片可能短时同步到 设备B）。
- 外部 Git bundle 是否在首个正式签名 release 后删除。
