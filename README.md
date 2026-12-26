# WeBoard

<a href="https://github.com/Xposed-Modules-Repo/io.github.yifeplayte.weboard/releases"><img alt="GitHub all releases" src="https://img.shields.io/github/downloads/Xposed-Modules-Repo/io.github.yifeplayte.weboard/total?label=Downloads"></a> <a href="https://github.com/Xposed-Modules-Repo/io.github.yifeplayte.weboard/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/Xposed-Modules-Repo/io.github.yifeplayte.weboard?label=Release"></a> <a href="https://github.com/YifePlayte/WeBoard/stargazers"><img alt="GitHub stars" src="https://img.shields.io/github/stars/YifePlayte/WeBoard?style=flat"></a> <a href="https://github.com/YifePlayte/WeBoard/issues"><img alt="GitHub issues" src="https://img.shields.io/github/issues/YifePlayte/WeBoard"></a> <a href="https://github.com/YifePlayte/WeBoard/blob/main/LICENSE"><img alt="GitHub license" src="https://img.shields.io/github/license/YifePlayte/WeBoard"></a>

用微信输入法（WeType）4.0.5 的拼音引擎接管 Gboard 中文候选的 LSPosed 模块。

## 工作方式

- **模块 App**：只提供设置页、官方 APK 导入、设备关联/同步开关等界面，不常驻后台。
- **Gboard 进程**：LSPosed 注入 `WeTypeKernel`，在进程内加载 fake-JNI harness（`libgwt_engine.so`）和从用户导入的官方 WeType APK 提取的引擎库/词库；引擎、wetap 推送长连接、剪贴板同步都在 Gboard 进程内运行。
- **引擎**：26 键/9 键候选、选词学习、联想、拼写 Plus、云输入、设备组词库/常用语同步均由 WeType 引擎完成。
- **跨设备能力**：统一使用 4.0.5（protocol 402）身份；设备组、常用语、个人词典、剪贴板同步、功能开关通过 `4814/*` 协议与官方服务端交互；剪贴板支持文字与图片（文字内联/大文本 COS，图片经 4814/60 获取 COS 上传地址并 AES/CTR 加密）；剪贴板更新使用 wetap 推送（eventType 4/7），无周期轮询；开关变化通过广播实时同步到设置页。
- **无引擎载荷仓库**：仓库不包含微信 APK、引擎 `.so`、词库或反编译代码；用户在设置页导入官方 4.0.5 APK 后，由设备端校验、提取并修补。

## 目录

```text
app/src/main/java/io/github/yifeplayte/weboard/
├── activity/        Compose/Miuix 设置页（首页、关联设备、跨设备同步、常用语、个人词典、自动学习、引擎等）
├── engine/          引擎宿主（EngineDaemon）、运行时导入/补丁、wetap 推送、COS、词库读取
├── hook/            LSPosed 注入入口、Gboard hook（WeTypeKernel）、云协议与剪贴板同步
└── utils/           UI↔Gboard 广播桥、身份同步、设备组匹配码、重启等
app/src/main/java/com/tencent/wetap/business/
                     最小 wetap JNI ABI 声明（用于加载官方 wetap 原生库）
app/src/main/cpp/
├── jinterop.c / jni_bridge.c  fake-JNI harness 主体与 Java NativeEngine JNI 桥
├── jinterop_internal.h / fake_jni_types.h / fake_jni_table.c  内部共享声明、JNI 类型与假 JNI 表
├── candidate_queue.h / candidate_cache.h  候选事件队列与候选缓存
├── daemon_candidates.c / daemon_protocol.c  候选/会话管理与命令协议编译单元
├── line_protocol.h / fuzzy_pinyin.h / pinyin_scheme.h  行协议、模糊音与 T9 方案
├── cos_download.h / jni.h  COS 下载桥与 JNI 声明
├── libandroid_shim.c  假 libandroid（AAssetManager/ALooper）
└── CMakeLists.txt   构建 libgwt_engine.so 与 libandroi_.so
docs/
├── ARCHITECTURE.md  当前架构与数据流（以本文和代码为准）
├── GBOARD_COMPATIBILITY.md  Gboard 兼容矩阵与升级检查清单
├── ENGINE_UPGRADE.md  微信输入法引擎升级检查清单
├── ROADMAP.md       剩余技术债与阶段计划
├── TODO.md          发布/CI 待办
└── history/         开发与逆向历史归档（PLAN.md / ENGINE_CONTRACT.md）
.github/workflows/ci.yml  JVM/原生单测 + lint + release 构建（上传签名 APK 与测试报告）
scripts/deploy_test_device.sh  仅测试设备的 LSPosed 部署脚本（需显式确认）
scripts/test_native.sh  宿主机 C 测试（行协议/候选缓存/队列/命令协议）
scripts/regression_test_device.sh  测试设备核心回归（导入/启动/清除，需显式确认）
```

## 构建

```bash
./gradlew :app:testDebugUnitTest :app:testNative :app:lintDebug :app:assembleRelease
# 输出: app/build/outputs/apk/release/WeBoard-<提交日期>.<提交数>.apk
```
`versionCode = 30000000 + git 提交数`（保持高于旧时间戳方案且可复现）；依赖版本在
`gradle/libs.versions.toml`，并带 `app/gradle.lockfile` 与
`gradle/verification-metadata.xml`。

仅构建 `arm64-v8a`；模块 APK 不包含微信引擎库/词库。CI 工作流见
`.github/workflows/ci.yml`（push `main` / PR / `workflow_dispatch`；校验签名并上传 `app-release` APK 与 `test-reports`）。

### 签名

签名参数通过环境变量读取（见 `app/build.gradle.kts`）：

| 环境变量 | 含义 |
| --- | --- |
| `SIGNING_STORE_FILE` | jks 文件路径 |
| `SIGNING_STORE_PASSWORD` | keystore 密码 |
| `SIGNING_KEY_ALIAS` | 密钥别名 |
| `SIGNING_KEY_PASSWORD` | 密钥密码 |

配置 `SIGNING_STORE_FILE` 后 release 使用正式签名；未配置时本地保留 debug 签名回退，保证可直接安装测试。

GitHub Actions 使用四个 secrets：`SIGNING_KEYSTORE_BASE64`（`base64 -w0 release.jks`）、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD`。工作流把 base64 解码到 `$RUNNER_TEMP/release.jks` 并写入 `$GITHUB_ENV`；未配置 `SIGNING_KEYSTORE_BASE64` 时跳过并使用 debug 回退。

```bash
SIGNING_STORE_FILE=/绝对路径/release.jks \
SIGNING_STORE_PASSWORD=**** \
SIGNING_KEY_ALIAS=your-alias \
SIGNING_KEY_PASSWORD=**** \
./gradlew :app:assembleRelease

apksigner verify --print-certs app/build/outputs/apk/release/WeBoard-*.apk
```

### CI 产物

每次构建上传两个 artifact：

| Artifact | 内容 |
| --- | --- |
| `app-release` | `WeBoard-<version>.apk`（正式签名 APK） |
| `test-reports` | 单元测试报告目录 |

免登录下载最新构建（[nightly.link](https://nightly.link) 只支持 `*.zip` 下载）：

```text
https://nightly.link/YifePlayte/WeBoard/workflows/ci/main/app-release.zip
```

## 使用

1. 安装 APK，在 LSPosed 中启用模块，作用域勾选 `com.google.android.inputmethod.latin`。
2. 打开模块设置页，在「微信输入法引擎」导入官方微信输入法 4.0.5 APK（SHA-256 校验后，若授予 root 会自动重启 Gboard）。
3. 首次输入时 Gboard 从模块只读 Provider 拉取导入信息并在私有目录 `app_wetype_engine_guest/` 解压加载引擎；之后正常使用 Gboard 26 键/9 键中文输入。
4. 需要跨设备同步时，在「设备关联」中用六位匹配码关联另一台设备；在「跨设备同步」中控制复制粘贴/个人词库/常用语开关。
5. 模块设置页只用于配置，关闭后不需要保持后台。

## 已知限制

- 引擎运行在 Gboard 进程内，内存与稳定性风险由 Gboard 进程承担。
- Gboard hook 通过 DexKit 结构化解析适配，不按版本号硬禁用；18.8.4 为已验证基线，其他版本的部分 Hook 失败会在模块首页/「自动学习」页显示（并弹出初始化异常 Toast）。
- 引擎库补丁依赖官方 4.0.5 APK 的固定版本（SHA-256 校验），其他版本需补充 `EngineSpecs` 与补丁偏移。
- 仅支持 `arm64-v8a`；仅重启 Gboard 使用 root（无 root 时 Toast 提示），导入/清除/身份与状态同步无需 root。
- 引擎与词库归腾讯所有，仓库不包含、不再分发；使用需遵守腾讯条款。

## 上游与许可

- 本项目以 **GPL-3.0** 发布，完整条款见 `LICENSE`。
- fake-JNI harness / 引擎补丁思路来自 [yu1745/wetype-ime-linux](https://github.com/yu1745/wetype-ime-linux)
  与 [zhl-HFUT/vtype-linux](https://github.com/zhl-HFUT/vtype-linux)（均为 GPL-3.0）。
- 其余代码为本项目实现。
