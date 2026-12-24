# 第三方输入法逆向记录

## 约束

- 设备B 只做只读提取（`pm path` / `adb pull` / 读取 prefs），不模拟 UI、不修改数据。
- 先判断“能否脱离原 App 重放”，再决定是否接入。

## Baidu 输入法小米版（com.baidu.input_mi 10.6.125.171）

### 静态证据

- `lib/arm64-v8a/libiptcore.so` 内含：
  - `http://olimenew.baidu.com/py?`
  - `http://srfsugcomm.baidu.com/py?`
  - `udpolimenew.baidu.com` / `udpolimeok.baidu.com`
- Java 侧云输入：
  - `com.baidu.input.ime.cloudinput.ICloudSetting`
    - `CLOUD_INPUT_TYPE_PY = 0`
    - `CLOUD_ENCRY_TYPE_AES = 1`、`CLOUD_COMPRESS_TYPE_GZIP = 1`
  - `CloudSetting`：请求加密类型 AES、响应 AES+GZIP
  - `com.baidu.input.PlumCore` 的 native 方法：
    - `PlCloudGetReqData`
    - `PlCloudInputBuf`
    - `PlCloudOutput`
  - `IptCoreNetMan.streamCreate(url, ...)`：URL 由 native 传入，Java 只负责 HTTP/UDP 传输
- 应用内主 host 为 `mime.baidu.com`（测试/预览另有 `mime-sh`、`mime-pm`）。

### 结论

- 小米版百度输入法的云拼音本质仍走 `olimenew.baidu.com/py` 这一公开 Web 接口；
  请求体/加密在 native 中组装，但**没有发现比公开接口更高质量的新词接口**。
- 我们现有的 `BaiduCloudProvider` 已覆盖该接口，实测 `元梦之星`、`替尔泊肽` 首选正确。
- **不建议**为了云拼音去复用百度 App 的 native 加密协议：成本高、收益低。

## 讯飞输入法小米版（com.iflytek.inputmethod.miui 8.1.8526）

### 静态证据

- 云拼音 URL 由服务端配置下发，不是硬编码：
  - `BlcConfigConstants.S_PINYINCLOUD_URL = "300005"`
  - `UrlAddressImport` 把它写入 `url_blc` 的 `pinyincloud`
  - `UrlAddresses.getUrlNonblocking("pinyincloud")` 读取
- 运行时把 URL 传给 native：
  - `XFInputCommonInfo.nativeSetPinyinVoiceCloudUrl(pycldUrl)`
  - `PinyinCloudAssociationHelper` / `KeystokeDelegate.getCldUrl()`
- native 核心 `libgeneralcore-jni-v1001.so`：
  - 含 `CloudPinyinResult` / `CloudPinyinCache` protobuf 描述
  - 含 DES（ECB/CBC）加密实现
- 请求由 native 引擎构造，Java 只负责 OkHttp 传输。

### 设备侧检查（设备B，只读）

- `/data/data/com.iflytek.inputmethod.miui/` 与 `/data/user_de/0/...` 只有
  `cache` / `code_cache`，没有 `shared_prefs`、`files`、`mmkv`，说明该输入法
  在 设备B 上尚未初始化/启动过，取不到运行时 `url_blc`。
- APK 内 `assets/adapter/default.ini` 与 dex 均未发现 `pinyincloud` 的默认 URL；
  URL 只来自 BLC 配置 `300005`。
- 因此不启动输入法（遵守 设备B 不模拟 UI）就无法拿到实际 URL。
- 即使拿到 URL，请求体和 DES 加密也在 native 中，重放需要进一步逆向 `libgeneralcore-jni-v1001.so`。

### 初步结论

- 可行性中等偏低：强依赖服务端配置，native 协议 + DES，且未见公开文档。
- 暂不进入接入排期；先拿到设备配置和运行日志再评估。

## 微信输入法（com.tencent.wetype 4.0.2）

### 静态证据

- 已从 设备B 完整拉取 `base.apk`（231,417,291 字节，单 APK）。
- 端侧模型（`assets/config/beta/`）：
  - `lmcn.bin` 14.7MB（中文语言模型）、`bwcn.bin` 27.9MB、`wltm.bin` 2.7MB、
    `ap.bin`、`swbd86.bin`、`wpen.bin`、`wtid.bin`、`editwordt9.bin`、
    `noun_tag_dict.bin`、`hwd_hand_write.bin` 31.5MB 等。
  - 推理运行时：`libtensorflowlite_c.so`、`libandromeda.so`、`libwxhld.so`。
- 云推荐链路：
  - `com.tencent.wetype.plugin.hld.model.WxEngineMgr`：
    `onCloudRecommendResult`、`insertCloudRecommendAssociationCandidate`、
    `updateCandidateListByCloudAssociationCandidate`、`clearRewriteCloudRecommendCandidateList`
  - protobuf：`ImeLocalCloudDict` / `ImeLocalCloudDicts`（`WordTag`）
  - 账号/鉴权：`GetWxToken`、`GetUserToken`、`GetGroupInfo`
- dex 中未发现公开的云拼音 HTTP 端点；可见域名主要是 Bugly、xmpush、
  `content.rconfig.qq.com` 等基础设施，业务接口走微信私有协议。

### 端侧引擎（Linux 移植参考）

社区已有把 **Android 版微信输入法引擎**搬到 Linux 的项目：

- `yu1745/wetype-ime-linux`：用 `libwxhld_jni.so` + 假 JNI 环境驱动引擎，
  从 APK 的 `assets/config/beta` 加载词库；本地候选、纠错、emoji、选词学习
  都不需要账号或网络。
- `zhl-HFUT/vtype-linux`：在其上补了云候选、词库同步、常用语；其说明明确
  “只用本地输入、不关联设备时不会联网”，云候选需要先和手机/Mac **配对**
  （六位关联码），设备身份文件相当于登录凭据。

引擎接口（`libwxhld.so` 导出）包括 `wxime_initialize`、`wxime_config_dict`、
`wxime_create_session`、`wxime_process_input`、`wxime_candidate_next`、
`wxime_select_candidate`，以及独立的 `wxime_cloud_*` 云调用。Linux 项目需要
对 `libwxhld.so` 打补丁（禁用 `scan_signature`、NOP `hyper_params` 守卫、
跳过 `hp_base.bin`），否则会 SIGSEGV。

在 设备B（Android 17 / arm64）上实测：直接 `dlopen` 微信 4.0.2 的
`libwxhld_jni.so` 会在依赖构造阶段崩溃（写只读页）；先以 `RTLD_GLOBAL`
预加载 `libwxhld.so` 后可以加载。用 3.5.4 引擎 + 假 JNI harness 在 设备B 上
已能走到 `wxime_initialize`（引擎自报 0.45.0）和 `create_session`，但
`config_dict` 加载 `hp_base.bin` 时仍会崩溃，离稳定产出候选还有距离。

### 结论

- 端侧离线 AI **确实存在且不需要账号/网络**，但脱离原 App 运行需要：
  假 JNI harness、引擎二进制补丁、约 116MB 词库、按版本适配；运行内存约
  80–160MB。工程量和维护成本都很高，不适合直接塞进 Gboard 的 LSPosed 模块。
- 云候选**不是**“按设备自动注册后即可用”：设备身份会自动生成，但云候选/
  同步需要和官方设备配对（六位码），因此 `wx-ime-sdk` 之类的协议实现也
  只解决了身份/配对，不等于云拼音接口。
- 结论：两个渠道分开评估。
  - 端侧：可行但重，除非单独做引擎宿主进程，否则不建议。
  - 云：需要配对，协议仍需逆向；优先级低于现成的百度/搜狗 Web 接口。

## 下一步

1. 讯飞：需要输入法在设备上初始化后才能拿到 BLC 下发的 `pinyincloud` URL；
   在“不模拟 设备B UI”的约束下暂不推进，除非用户愿意主动打开一次输入法。
2. 微信：静态确认已完成，结论为不可复用，不再投入。
3. 代码侧：保持 `CloudProvider` 抽象，默认百度 Web + 搜狗兜底。
