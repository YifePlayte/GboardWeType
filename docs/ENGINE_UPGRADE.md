# 微信输入法引擎升级检查清单

当前模块固定适配官方微信输入法 **4.0.5**（protocol 402）。升级引擎版本时按顺序检查：

1. **APK 白名单与补丁**
   - 计算新 APK SHA-256，更新 `engine/EngineSpecs.kt` 的版本、SHA-256、`scanSignature`、
     `fakeAppenderSite`、`fakeAppenderAfter`、`cave` 偏移。
   - 核对 `EnginePatcher` 的 `libwxhld.so` 补丁点、`libwxhld_jni.so` 与
     `libandromeda.so` 的 `libandroid.so → libandroi_.so` 重写。
   - 运行 `./gradlew :app:testDebugUnitTest`，确认 `EnginePatcherTest`/`EngineSpecsTest`。
2. **fake-JNI harness（`jinterop.c`）**
   - 用 verbose 模式对比新版本 `SessionConfig`/`InputAugmenter`/`GroupSyncInfo`/
     `NetworkInfo`/`PendingInput`/`Candidate`/`CandidateList` 字段与回调。
   - 更新默认值、候选字段提取、补丁偏移与缺失字段兜底；确认 `g2` 过滤/合并语义。
   - 运行 `./gradlew :app:testNative`（行协议、候选缓存、队列溢出/iterator 释放）。
3. **协议与身份**
   - 更新 `engine/WeTypeProtocol.kt` 的 `VERSION_NAME`/`VERSION_CODE`/`APP_VER`/
     `PROTOCOL`/`PACKAGE_TYPE`/`SYSTEM_VERSION`；Kotlin 通过环境变量注入 C，C 侧不得
     再添加版本兜底。
   - 核对 `WeChatCodec` 请求字段、签名头、`WeChatPairing` 4814 子命令与响应解析，
     更新 `WeChatPairingTest` 字节 fixture。
   - 核对 `libime_net` 登录、wetap 推送初始化参数和 `WeTypePush` 场景/包类型。
4. **引擎状态与配置**
   - 核对模糊音开关（`fuzzy_pinyin.h` 与 `FuzzyPinyinConfig` 由单测校验一致）。
   - 核对 `EngineDaemon` 的命令集（`B/T/S/MORE/CLOUD/PLUS/AUX/GROUP/NL` 等）、
     词库路径、LevelDB 解析与同步状态字段。
5. **真机回归**
   - 在测试设备导入新 APK，重启 Gboard，检查 `runtime-status.json` 无
     `hookFailures`/`lastError`，日志出现 `WeType engine ready`、`WeType kernel ready`。
   - 验证 26 键/9 键输入、候选/选词/删除/联想/云候选、设备组同步、剪贴板文本与图片。
   - 测试后清除导入并恢复默认输入法；更新本文件与 `docs/ROADMAP.md` 记录。

> Gboard 宿主升级见 `docs/GBOARD_COMPATIBILITY.md`；两者需分别验证。
