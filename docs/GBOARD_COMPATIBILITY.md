# Gboard 兼容性矩阵与升级检查清单

Gboard 内部类名、字段名和混淆名随版本变化。内核在加载前检查宿主
`versionName`；未验证版本会直接禁用内核，并在模块首页/同步状态页显示
`Unsupported Gboard version ...`，不会安装半套 Hook。

## 兼容矩阵

| Gboard 版本 | 状态 | 说明 |
| --- | --- | --- |
| 18.8.4（含 `18.8.4.<build>-<variant>`） | 已验证 | 当前发布基线；DexKit 结构化解析 + 18.8.4 字段/动作表 |
| 其他版本 | 未验证，禁用 | 需按下方清单验证后加入 `GboardCompatibility.SUPPORTED` |

## 升级检查清单

1. 用 `adb shell dumpsys package com.google.android.inputmethod.latin | grep versionName`
   记录完整版本号。
2. 反编译新版 Gboard，确认 `DexKitCache` 各定位条件仍唯一命中：
   - `Candidate : text = '`、`DualCandidatesViewController`、`ImeProcessorManager`；
   - `AbstractHmmChineseDecodeProcessor` 的 `PREDICT` / `GESTURE_READING` 方法；
   - `ProcessorBasedIme` 与 `AbstractIme` 的键事件分发签名；
   - 键码表 `READING_TEXT_SELECT` / `PLAIN_TEXT` / `ALPHABET` / `CLEAR_ALL` 等；
   - 标点表 `SparseIntArray` / `SparseArray` 与引号对。
3. 在 设备A 测试设备安装模块并导入官方微信输入法 APK，重启 Gboard 后检查：
   - 首页状态卡不显示降级，`runtime-status.json` 中 `hookFailures` 为空；
   - 26 键/9 键输入、候选、选词、删除、回车、滑行、联想、云候选正常；
   - `logcat -s GboardWeType:*` 出现 `WeType kernel ready` 与 `WeType engine ready`。
4. 将验证过的版本加入 `GboardCompatibility.SUPPORTED`，更新本文件矩阵与
   `GboardCompatibilityTest`，再提交发布。
5. 若 Hook 失败或新版本无法验证：保留 `SUPPORTED` 不变，用户升级 Gboard 后
   会看到明确禁用提示；不要通过放宽版本检查掩盖兼容问题。
