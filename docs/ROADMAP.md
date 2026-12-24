# GboardWeType 剩余技术债计划

> 不含 CI 启用事项（`.github/workflows/ci.yml.disabled` 待仓库配置 secrets 后单独处理）。

## Phase 0：验证与收尾（低风险，先做）

- [x] **剪贴板发送端真机验证**：设备A 上通过临时 helper 设置剪贴板 PNG，验证 `4814/60 → COS PUT → 4814/36`；服务端拉取到 version 9 type=6 并解密校验 MD5 一致；测试后已清理 helper/图片/导入状态并恢复搜狗默认。
  - 验收：设备A 日志出现 `clipboard sync sent image bytes=70 mime=image/png version=9`，服务端拉取并解密一致。
- [ ] **外部 Git 备份**：保留 `仓库外备份 bundle` 到首个正式签名 release 验证完成；确认不需要后再删。
- [x] **LICENSE**：已补 GPL-3.0 完整 `LICENSE`，README 标注项目与上游许可。

## Phase 1：稳定性与协议补齐（核心代码债）

- [ ] **生命周期清理**：给 `WeTypeKernel` 增加统一释放路径（注销 receiver、关闭三个 executor）；`WeTypePush` 去掉阻塞式 `latch.await(5s)` 或移到独立线程；`ClipboardSync` 媒体任务加取消/重试和统一关闭。
  - 验收：清除导入/引擎失败/重建后无线程/监听器残留。
- [ ] **错误处理收敛**：分批审计 `runCatching`，区分可忽略错误与关键错误；建立统一诊断入口，关键失败写入 `runtime-status.json` 和设置页状态。
  - 验收：关键路径失败不再只有 logcat。
- [ ] **LevelDB 快照读**：`UserDictStore` 改为对文件做大小/内容快照后再解析，或在文件变化时重试/校验；补并发写入测试。
  - 验收：引擎写入期间读取不崩溃、不返回半条记录。
- [ ] **Root/系统路径抽象**：抽 `PrivilegedFs`/`RootShell` 统一封装 `/proc/1/root/...`、libsu、超时和错误码；提供非 root 只读降级，UI 明确提示。
  - 验收：无 root 时不会卡死/崩溃，导入/清除按钮给出原因。
- [ ] **协议细节**：处理或明确忽略 `ClipboardMsg.extraInfo`、`TypeImageOri`；文本 COS 阈值改为读取官方配置或明确常量说明；`fuzzy_pinyin.h` 与 `WeTypeKernel.FUZZY_PAIRS` 用生成/校验保持一致；去掉 C 侧重复版本兜底。
  - 验收：协议字段有文档和单测覆盖。

## Phase 2：测试补齐（重构前先兜底）

- [ ] **协议 fixtures**：为 `WeChatPairing` 补请求/响应字节 fixture：protobuf 字段、签名、ECDH、AES/CTR 图片加解密、COS 上传下载重定向/域名限制。
- [ ] **状态机单测**：从 `ClipboardSync`/`DeviceGroupSync` 抽纯状态逻辑，覆盖版本推进、自消息过滤、回环抑制、媒体队列、清除。
- [ ] **Android 测试**：在 设备A 做 MediaStore 写入/清理、剪贴板图片设置、导入/清除路径的 instrumentation 或脚本化回归。
- [ ] **Native 测试**：为 `jinterop.c` 的队列/行协议/候选缓存抽可测试 C 单元，补队列溢出/iterator 释放压力测试。
- [ ] **新身份注册路径排查**：临时新身份调用 `/oauth_pubkey_v2` 返回 `400 invalid request parameter`（脚本复刻 WeChatPairing 请求）；需确认是服务端校验/字段变化还是请求构造问题，并验证无已有身份的首次配对流程。

## Phase 3：拆巨型文件与兼容层

- [ ] **拆 `WeTypeKernel`**：按输入适配、候选渲染、生命周期、广播桥、推送/设备组拆文件，保留 Gboard 适配边界。
- [ ] **拆 `ClipboardSync`**：拆成状态机、媒体传输/加解密、MediaStore 存储三块。
- [ ] **拆 `WeChatPairing`**：拆 codec/transport/identity/API；协议常量单一真源。
- [ ] **拆 `jinterop.c`**：按 JNI 表、候选队列、命令协议、网络/COS 桥拆 C 文件，定义稳定内部接口。
- [ ] **Gboard 兼容层**：增加版本能力检测/兼容矩阵和升级 checklist；失败时明确禁用内核并提示，而非只记日志。

## Phase 4：构建、发布与文档

- [ ] **版本/构建**：`versionCode` 改为可复现且不冲突方案（如 git 提交数或日期+序号）；依赖改 version catalog，加依赖校验/锁定；补 lint/detekt/ktlint 门禁。
- [ ] **部署脚本**：`deploy_test_device.sh` 标记仅测试用，避免误操作正式设备；参数化设备地址。
- [ ] **文档整理**：`PLAN.md`/`ENGINE_CONTRACT.md` 拆为当前文档与历史归档；新增 `ENGINE_UPGRADE.md` 升级检查清单；README/ARCHITECTURE 持续同步。

## 建议执行顺序

1. Phase 0（发送端验证 + 许可证确认）
2. Phase 1（生命周期、错误、LevelDB、root 抽象、协议细节）
3. Phase 2（协议/状态机/native 测试）
4. Phase 3（拆文件与 Gboard 兼容层）
5. Phase 4（构建/发布/文档）

## 需要确认的点

- 许可证选择（推荐 GPL-3.0）。
- 剪贴板发送端测试使用临时身份/独立测试组方案是否接受。
- 外部 Git bundle 是否在首个正式签名 release 后删除。
