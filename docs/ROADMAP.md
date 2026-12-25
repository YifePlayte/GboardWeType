# GboardWeType 剩余技术债计划

> CI 工作流见 `.github/workflows/ci.yml`（上传签名 APK 与测试报告）。
> 文中设备A为可修改测试设备，设备B为仅安装更新/只读设备。

## Phase 0：验证与收尾（低风险，先做）

- [x] **剪贴板发送端真机验证**：设备A上通过临时 helper 设置剪贴板 PNG，验证 `4814/60 → COS PUT → 4814/36`；服务端拉取到 version 9 type=6 并解密校验 MD5 一致；测试后已清理 helper/图片/导入状态并恢复搜狗默认。
  - 验收：设备A日志出现 `clipboard sync sent image bytes=70 mime=image/png version=9`，服务端拉取并解密一致。
- [x] **外部 Git 备份创建**：已在仓库外生成备份 bundle（约 1.7 MB，路径不写入仓库）。
- [ ] **外部 Git 备份清理**：正式签名 release 已验证完成；确认不需要后删除仓库外备份 bundle。
- [x] **LICENSE**：已补 GPL-3.0 完整 `LICENSE`，README 标注项目与上游许可。

## Phase 1：稳定性与协议补齐（核心代码债）

- [x] **生命周期清理**：`WeTypeKernel` 增加统一 `releaseRuntime`（注销 receiver、停止推送/剪贴板/COS、关闭三个 executor、停止引擎），未导入/元数据无效/DexKit 或模块 APK 失败均走释放路径；`WeTypePush` 改为异步回调 + 5 秒超时；`ClipboardSync` 增加代际取消、媒体传输 2 次重试、`stop()`/`clear()` 统一关闭，大文本 COS 移入媒体 executor；设备A验证正常启动与清除导入路径（日志 `WeType kernel released: engine not imported`，无 guest/prefs 残留）。
  - 验收：清除导入/引擎失败/重建后无线程/监听器残留。
- [x] **错误处理收敛**：新增 `RuntimeDiagnostics` 统一原子写入 guest `runtime-status.json`（`hookFailures`/`engineReady`/`lastError`/`issues`）；身份迁移、DexKit/模块 APK、设备组刷新、wetap 推送、剪贴板刷新/收发/应用失败写入诊断，恢复后清除；首页状态卡与「自动学习」页展示问题列表。
  - 验收：关键路径失败不再只有 logcat。
- [x] **LevelDB 快照读**：`UserDictStore` 按固定长度读取文件快照，文件集合/大小/mtime 变化时重试一次；截断的 `.log` 尾部不再影响已提交记录；补充截断日志尾部测试。
  - 验收：引擎写入期间读取不崩溃、不返回半条记录。
- [x] **Root/系统路径抽象**：新增 `RootShell`（libsu、超时/错误码、带缓存的 root 探测）与 `PrivilegedFs`（`/proc/1/root/...` 路径、guest 读写/导入/清理）；导入/清除/校验身份/重启均走统一入口，无 root 快速失败并显示本地化原因；清除失败在引擎页显示原因；设备A验证导入与清除路径。
  - 验收：无 root 时不会卡死/崩溃，导入/清除按钮给出原因。
- [x] **协议细节**：`ClipboardMsg.extraInfo` 与旧 `TypeImageOri` 明确记录为忽略并输出 `legacyImageUnsupported`；文本 COS 阈值统一为 `WeTypeProtocol.CLIPBOARD_TEXT_COS_THRESHOLD_BYTES` 并注释来源/限制；模糊音配置统一到 `FuzzyPinyinConfig`，C 头表补充默认值并由 `FuzzyPinyinConfigTest` 校验；移除 C 侧 `APP_VER`/`PACKAGE_TYPE` 版本兜底，改由 Kotlin 通过环境变量注入并在缺失时失败。
  - 验收：协议字段有文档和单测覆盖。

## Phase 2：测试补齐（重构前先兜底）

- [x] **协议 fixtures**：`WeChatPairing` 抽出请求/信封/头签名纯函数并补字节 fixture（GetGroupInfo、GetClipboardState、SendClipboardMsg、API 信封、Kb-Sign/MD5/SharedKeySuffix）；`ClipboardMedia` 抽出 COS 域名校验/重定向解析/网络重试并补单测；ECDH 与 AES/CTR 图片加解密沿用既有单测。
- [x] **状态机单测**：抽出 `ClipboardPolicy`（版本推进/过滤顺序、回环抑制/发送去重）、`MediaTaskGate`（配置/清除代际失效）、`decideMatchCodeStatus`（配对轮询分支）并补单测，`ClipboardSync`/`DeviceGroupSync` 已接入。
- [x] **Android 测试**：设备A完成脚本化回归：临时 helper 设置剪贴板图片、MediaStore 写入/替换/清理、引擎导入/清除与 Gboard 重启路径；Phase 0/1 已记录日志与设备清理结果（无持久 instrumentation 测试，暂以 adb 脚本化回归覆盖）。
- [x] **Native 测试**：`jinterop.c` 候选事件入队抽成 `cand_queue_push_locked`/`cand_queue_push`，新增 `app/src/testNative/jinterop_test.c` 与 `scripts/test_native.sh`（Gradle `:app:testNative`），覆盖行协议、候选缓存清理、队列溢出与 20 万次入队/iterator 释放压力测试。

## Phase 3：拆巨型文件与兼容层

- [x] **拆 `WeTypeKernel`**：已拆出 `WeTypeCloudRuntime`（云生命周期/广播桥/推送/设备组/运行诊断）、`WeTypeCandidateRenderer`（候选对象构建/反射检查）、`WeTypeInputAdapter`（按键解析/会话 profile/输入上下文）、`WeTypeShellFormatter`（显示/分隔符/T9/切片纯函数）、`WeTypeShellState`（组合缓冲与 drop_last 回删状态协调）、`WeTypeCandidatePaging`（候选分页状态机）与 `WeTypeEngineConfig`；`WeTypeKernel` 最终只保留 Gboard hook/生命周期适配层（组合流程迁入控制器见 Phase 5C）。
- [x] **拆 `ClipboardSync`**：状态决策在 `ClipboardPolicy`/`MediaTaskGate`，媒体传输/加解密在 `ClipboardMedia`，MediaStore 存储在 `ClipboardImageStore`；`ClipboardSync` 只保留同步编排与剪贴板应用。
- [x] **拆 `WeChatPairing`**：codec/transport/identity/API 已拆分：`WeChatCodec`（编解码/签名）、`WeChatTransport`（HTTP）、`WeChatIdentity` + `WeChatIdentityManager`（身份模型/注册/配对/迁移）、`WeChatPairing`（4814 API facade），协议常量统一在 `WeTypeProtocol`。
- [x] **拆 `jinterop.c`**：已拆出 `fake_jni_types.h`（JNI 类型）、`fake_jni_table.c`（JNI 函数表）、`daemon_candidates.c`（候选缓存/过滤/云端合并/拉取等待/会话辅助）、`candidate_queue.h`/`candidate_cache.h`（队列/候选缓存）、`line_protocol.h`、`daemon_protocol.c`（命令循环）、`fuzzy_pinyin.h`；跨单元共享声明在 `jinterop_internal.h`，网络/COS 桥在 `jni_bridge.c`/`cos_download.h`。
- [x] **Gboard 兼容层**：改为 DexKit 结构化解析优先，不按 `versionName` 硬禁用内核（已验证基线 18.8.4）；DexKit/部分 Hook 失败写入 `runtime-status.json` 的 `hookFailures`/`lastError`/`issues`，在首页状态卡与「自动学习」页展示，并在首页初始化异常时弹出 Toast；新增 `docs/GBOARD_COMPATIBILITY.md` 升级检查清单。

## Phase 4：构建、发布与文档

- [x] **版本/构建**：`versionCode = 30000000 + git 提交数`、`versionName = <提交日期>.<提交数>`（高于旧时间戳方案且可复现）；依赖迁入 `gradle/libs.versions.toml`，启用 `app/gradle.lockfile` 与 `gradle/verification-metadata.xml`；`:app:lintDebug` 修复 13 个 Compose LocalResources 错误并接入 `:app:check` 与 CI 模板（未引入 detekt/ktlint 插件）。
- [x] **部署脚本**：`scripts/deploy_test_device.sh` 标记 TEST-ONLY，目标由 `DEVICE_SERIAL` 显式指定（无硬编码默认，可选 `ADB_SERVER_PORT`），需 `CONFIRM_TEST_DEVICE=1` 才执行框架重启/配置修改。
- [x] **文档整理**：`PLAN.md`/`ENGINE_CONTRACT.md` 归档到 `docs/history/`；新增 `docs/ENGINE_UPGRADE.md`；README/ARCHITECTURE 同步当前 RootShell/PrivilegedFs、运行诊断、测试/构建与兼容层。

## Phase 5：剩余收尾（2026-12-24 审计）

### 5A 静默失败与诊断补齐（优先）

- [x] **COS 传输失败诊断**：`WeTypeCos` 上传/下载/入队失败写入 `RuntimeDiagnostics`（source `cos`，30 秒节流），成功后清除；`EngineDaemon` 暴露统一 report/clear 入口。
  - 验收：COS 失败不再只有 logcat，同步状态页可看到最近一次失败原因。
- [x] **guest 载荷刷新失败提示**：`EngineImport.ensureGuestPayload()` 返回 `GuestPayloadResult`（UpToDate/Refreshed/Failed + 明确原因），Main 收集为启动诊断 `RuntimeIssue` 并在首页状态卡显示（无 root/本地缺失/哈希不匹配/写入失败）。
  - 验收：手动破坏 guest payload/本地 APK 后打开模块能看到具体原因。
- [x] **身份/设备组轮询失败可见**：`IdentitySync.lastError` 汇入首页启动诊断；`DeviceGroupSync.pollError` 在匹配码卡片显示并在成功/清除后清空；`EngineImport.writeGuestIdentity` 返回 `Result` 并回传原因。
  - 验收：断网/服务端错误时设置页有可理解提示，恢复后清除。
- [x] **关键 `runCatching` 复核**：复核导入/引擎/同步/推送/身份/桥接路径；补充 engine receiver 注册失败（source `bridge`）与身份保存失败（source `identity-save`）诊断；其余保留的 `runCatching` 为 UI 反射探测、解析兜底或可重试的非关键路径。
  - 验收：不再有“关键失败只写 logcat”的路径。

### 5B 自动化测试与设备回归

- [x] **核心设备回归脚本**：新增 `scripts/regression_test_device.sh`（`DEVICE_SERIAL`/`CONFIRM_TEST_DEVICE=1`，不触碰设备B）：安装 APK、UI smoke、导入官方 APK、重启 Gboard 校验 `WeType engine ready`/`WeType kernel ready`/`runtime-status.json`、T9/26 键输入、回删、空格提交、联想条、删除、标点、清除导入并检查 guest/prefs 无残留、恢复原输入法与 subtype 历史。设备A实跑 `ALL REGRESSION CHECKS PASSED`；MediaStore/剪贴板图片仍沿用临时 helper 手工回归，不把 helper APK 放入仓库。
  - 验收：一条命令可在设备A重复执行并输出 PASS/FAIL 与清理结果。
- [x] **Native 协议单测**：`jinterop_test.c` 增加命令协议测试（`cmd_read`/`cmd_next_is_batch` 非阻塞读取、半行/长行截断、`hexv`/`hex_to_alloc`/`t9_group` 边界），`:app:testNative` 覆盖基础分支与异常输入。
- [x] **模块 UI 配对端到端**：已用临时双身份在设备A验证模块设置页首次无身份配对流程（`oauth_pubkey_v2 → gen_uin_v2 → 匹配码 → bind → 确认 → 设备组`），临时身份/文件已清理恢复。
  - 验收：不依赖宿主机 Python 脚本即可完成首次关联。
- [x] **核心输入级设备回归**：`scripts/regression_test_device.sh` 覆盖 T9 `nihao` 首候选提交，以及 26 键 `nihao` 输入、组合态回删（`niha`）、重打恢复、空格提交、联想条显示/隐藏、删除编辑器文本、标点提交；回归结束恢复默认输入法与 Gboard subtype 历史；设备A实跑 `ALL REGRESSION CHECKS PASSED`。

### 5C 残余文件拆分

- [x] **`WeTypeKernel` 解耦准备**：新增 `WeTypeShellState.planCommit`/`rawCommitText`/`clearComposition`（提交模式规划、分段转换与回删状态协调，单测覆盖 finish/partial/full/覆盖选词/清空）与 `WeTypeKeyRouter`（`SoftKey + WeTypeKeyActions + hasComposition → WeTypeKeyCommand`，单测覆盖数字/字母/大写/空格/删除/回车/分词/阅读列/标点）；新增 `WeTypeEditorHost`（InputConnection 提交/组合/上下文/双击空格句号）、`WeTypeCandidateHost`（OutputProcessor consumer/候选与联想发布/分页 holder 反射）两个窄宿主端口与 `WeTypeCompositionPipeline`（feed/main 串行、pending commit/context、`postAfterFeeds` 选择/联想回调，单测覆盖 partial/full/association/代际失效/清空）；`WeTypeKernel` 阶段一完成后约 2088 行（后续迁入控制器，见下项），`WeTypeShellState`/`WeTypeKeyRouter`/`WeTypeCandidatePaging`/`WeTypeCompositionPipeline` 均可独立单测；`docs/ARCHITECTURE.md` 已记录解耦边界。
  - 验收：JVM 单测覆盖新增状态、路由与提交管线分支，Gboard 输入回归通过（已完成）。
- [x] **拆 `WeTypeKernel` 组合流程**：新增 `WeTypeCompositionController`（约 1140 行）承接组合状态、按键分发、append/backspace/commitShell/fetch、候选/联想状态、分页预取、云候选事件与输入会话生命周期；控制器不直接依赖 `GboardRefs`/反射/候选渲染器，Gboard 动作码/标点/阅读列/候选对象构建下沉到 `WeTypeCandidateHost`。`WeTypeKernel` 缩到约 964 行，只保留 Gboard 兼容/生命周期、DexKit/反射、hook 注册/回调、云端 receiver 与适配转发。组合控制器复用 `WeTypeShellState`/`WeTypeKeyRouter`/`WeTypeCandidatePaging`/`WeTypeCompositionPipeline`/`WeTypeEditorHost`/`WeTypeCandidateHost`。JVM 单测、native 测试、lint、release 构建与设备A全量回归通过。
  - 验收：Gboard hook 注册、组合状态更新、候选发布边界清晰，真机输入回归通过（已完成）。
- [x] **将 jinterop 静态包含块转为真实编译单元**：新增 `jinterop_internal.h` 集中声明跨单元共享状态/函数；原 `fake_jni_table.h`/`daemon_protocol.h` 转为 `fake_jni_table.c`/`daemon_protocol.c`，`cos_download.h` 的跨单元入口同步去掉 `static`，CMake 与 `scripts/test_native.sh` 按独立编译单元构建并删除旧头文件。`:app:testNative`、`:app:testDebugUnitTest`、`:app:lintDebug`、`:app:assembleRelease` 通过；设备A真机回归通过（导入/引擎启动/T9 输入/清除）。
  - 验收：CMake 多文件编译通过，native 测试与真机引擎启动正常（已完成）。
- [x] **拆出候选/会话管理原生编译单元**：将候选缓存/谓词/过滤、云端候选合并、候选拉取与等待、会话回复/选择/上下文辅助迁入 `daemon_candidates.c`（约 1380 行），`jinterop.c` 缩至约 1355 行（达到 `< 1500` 目标），保留词库加载、对象回收、捕获回调、协议状态与 main；跨单元状态与辅助函数统一在 `jinterop_internal.h` 声明，无重复全局符号。`:app:testNative`（含新单元链接）、JVM 单测、lint、release 构建及设备A真机回归均通过。
  - 验收：`jinterop.c` < 1500 行，候选/会话模块独立编译链接，真机引擎启动与 T9 输入正常。
- [x] **拆 `WeChatPairing` 业务 API**：4814 业务 API 按组/剪贴板/个人词库拆到 `WeChatGroupApi`/`WeChatClipboardApi`/`WeChatDictionaryApi`；`WeChatPairing` 缩到 343 行，只保留协议模型、身份解析、API 传输与 facade。
  - 验收：协议 fixture 与状态机单测全部保持通过。
- [x] **收敛 `ClipboardSync` 发送/接收编排**：新增 `ClipboardTransfer` 承担发送/拉取传输编排（文本/图片 COS 上传、加密与图片 payload 编解码、大小校验、2 次重试与取消检查）；将图片/文本上传的获取地址、大小限制与重试合并为 `uploadWithRetry`，并移除 `ClipboardSync` 中重复的文本上限别名，改为直接引用 `ClipboardMedia`/`ClipboardPolicy` 常量。`ClipboardSync` 约 874 行、`ClipboardTransfer` 约 169 行，保留生命周期、同步状态/版本、抑制窗口与剪贴板应用。现有 Policy/Media 单测与回归保持通过；剩余应用/状态逻辑不再强行拆成回调接口，避免过度碎片化。

### 5D 质量门禁与仓库收尾

- [x] **仓库脱敏与测试脚本泛化**：清理历史文档/测试 fixtures 中真实 UIN、设备码、组 ID、匹配码、本地绝对路径、真机型号与测试包名；`scripts/deploy_test_device.sh`/`regression_test_device.sh` 强制显式 `DEVICE_SERIAL`；文档测试设备泛化为设备A/设备B。
  - 验收：当前跟踪文件扫描无真实身份凭据与本地绝对路径；JVM/native/lint 测试通过。
- [x] **质量门禁评估（暂不引入 detekt/ktlint）**：detekt/ktlint 是可选 Kotlin 静态分析与格式检查；当前 `:app:check` 已覆盖 JVM 单测、`:app:testNative`、Android lint 与 release 构建，而且当前未引入对应 Gradle 插件，无需为形式额外增加依赖、校验元数据与基线。
  - 验收：保留现有 `:app:check` 门禁，后续若出现实际 Kotlin 风格/复杂度问题再评估接入。
- [x] **插件版本目录化**：根项目 AGP/Kotlin 插件改为 `libs.plugins.*` alias，版本统一在 `gradle/libs.versions.toml`；依赖/插件版本单一来源。
  - 验收：依赖与插件版本只有一个来源，升级步骤可复现。
- [x] **历史研究文档清理**：删除与当前项目关系不大的 GboardCloudPinyin 时期研究文档（原 `docs/history/research/`），README 文档树同步。
  - 验收：当前文档与历史资料边界清楚。

### 5E 需要确认的发布事项

- [x] **分支策略**：已删除旧 `master`（`5a803b9`）并将 `clean` 重命名为 `master`；后续统一改名为 `main`，仓库仅保留单一 `main` 分支。
- [x] **CI 启用**：`.github/workflows/ci.yml` 已启用（push `main` / PR / `workflow_dispatch`），四个签名 secrets 已配置；运行单测、native 测试、lint、release 构建、`apksigner verify`，并上传 `app-release` APK 与 `test-reports`。
- [x] **正式签名 release 验证**：CI run `51761402537` 在 commit `9ffa094` 构建并上传 `GboardWeType-20261225.65.apk`；本地 `apksigner verify --verbose --print-certs` 验证通过（证书 DN `CN=Yife Playte`，SHA-256 `271c2cff8f0d360754a7c5273427c892c3c424ee5ceedae053c7c4f7fe5ab19d`）；产物为 GitHub Actions artifact `app-release`。
- [x] **Git 历史脱敏**：已用 `git filter-branch` 重写全部 60 个提交，清理历史中的旧 UIN/设备码/组 ID/匹配码、本地绝对路径、真机型号、测试包名、旧测试设备编号/端口与旧脚本名；已删除 `refs/original`、过期 reflog 并 `git gc --prune=now` 清除不可达对象。复扫所有可达提交与提交消息无残留；提交 hash 已变化，当前树与重写前一致。

## 剩余项评估（当前停止继续优化的边界）

- **5B 输入级设备回归 / UI 配对端到端**：已新增 `regression_test_device.sh` 覆盖安装/UI/导入/引擎启动/T9+26 键输入/回删/空格提交/联想条/删除/标点/清除/恢复；MediaStore 与剪贴板图片仍依赖临时 helper APK，配对 UI 自动化依赖界面文案，待 CI/设备农场或真实需求出现时再扩展。
- **5C 更深拆分**：`WeTypeKernel` 组合流程已迁入 `WeTypeCompositionController`，Kernel 仅保留 Gboard hook/反射/生命周期适配；`WeTypeShellState`/`WeTypeKeyRouter`/`WeTypeCandidatePaging`/`WeTypeCompositionPipeline` 均可单测，编辑器/候选输出走窄宿主端口；`jinterop.c` 约 1355 行，JNI 表/命令协议/候选会话管理均为独立编译单元，`daemon_candidates.c` 约 1380 行且职责内聚；`ClipboardSync` 已拆出 Policy/Media/ImageStore/Transfer 并消除重复上传编排。剩余工作主要是设备回归维护（当前设备A脚本覆盖 T9/26 键/回删/空格提交/联想/删除/标点/清除），无需继续为拆而行拆。
- **5D detekt/ktlint**：会新增插件依赖、校验元数据和大基线；当前 `:app:check` 已包含 JVM 单测、native 测试与 Android lint，暂不叠加额外风格门禁。
- **5E 外部 bundle**：CI 启用与正式签名 release 验证已完成（见 5E）；仓库外备份 bundle 删除需用户确认。

## 建议执行顺序

1. Phase 0–4（除外部 bundle 确认外已完成）
2. Phase 5A（静默失败与诊断补齐）
3. Phase 5B（自动化测试与设备回归）
4. Phase 5C（残余文件拆分）
5. Phase 5D（质量门禁与仓库收尾）
6. Phase 5E（仅剩外部 bundle 清理确认）

## 需要确认的点

- 许可证已采用 GPL-3.0。
- 剪贴板发送端已用现有设备组完成真机验证（测试图片可能短时同步到设备B）。
- 设备B最近安装版本为 `20261224.56`（仅安装更新/只读，默认 Gboard 未变；后续提交为文档/路线图变更，未重新构建或安装）。
- 外部备份 bundle 删除时机（正式签名 release 验证已完成）。
