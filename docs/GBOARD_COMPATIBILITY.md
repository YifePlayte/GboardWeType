# Gboard 兼容性与故障诊断

Gboard 内部类名、字段名和混淆名随版本变化。本模块**不按 `versionName` 硬性禁用内核**：
启动时始终通过 `DexKitCache` 结构化解析目标类、字段、键码/标点表与 Hook 签名，能解析
多少就安装多少 Hook。

## 失败如何呈现

- DexKit 解析失败或元数据/模块 APK 不可用时，Gboard 进程释放内核，并把
  `hookFailures`/`lastError` 写入 guest `runtime-status.json`。
- 解析成功但个别 Hook 未找到时，其余 Hook 继续工作；失败名称累计到 `hookFailures`。
- 模块首页状态卡与「自动学习」页展示 `hookFailures`、`engineError` 与 `issues`；
  首页加载到初始化异常时会弹出一次 Toast 提示，详情仍以状态卡为准。
- `logcat -s GboardWeType:*` 保留 `WeType kernel ready/degraded/released` 等诊断日志。

## 兼容矩阵

| Gboard 版本 | 状态 | 说明 |
| --- | --- | --- |
| 18.8.4（含 `18.8.4.<build>-<variant>`） | 已验证基线 | 当前发布基线；DexKit 结构化解析 + 18.8.4 字段/动作表 |
| 其他版本 | 尝试结构化适配 | 不按版本禁用；DexKit 能解析的 Hook 正常安装，失败项在模块 UI 显示 |

## 升级检查清单

1. 用 `adb shell dumpsys package com.google.android.inputmethod.latin | grep versionName`
   记录完整版本号。
2. 反编译新版 Gboard，确认 `DexKitCache` 各定位条件仍唯一命中：
   - `Candidate : text = '`、`DualCandidatesViewController`、`ImeProcessorManager`；
   - `AbstractHmmChineseDecodeProcessor` 的 `PREDICT` / `GESTURE_READING` 方法；
   - `ProcessorBasedIme` 与 `AbstractIme` 的键事件分发签名；
   - 键码表 `READING_TEXT_SELECT` / `PLAIN_TEXT` / `ALPHABET` / `CLEAR_ALL` 等；
   - 标点表 `SparseIntArray` / `SparseArray` 与引号对。
3. 在测试设备安装模块并导入官方微信输入法 APK，重启 Gboard 后检查：
   - 首页状态卡不显示降级，`runtime-status.json` 中 `hookFailures` 为空；
   - 26 键/9 键输入、候选、选词、删除、回车、滑行、联想、云候选正常；
   - `logcat -s GboardWeType:*` 出现 `WeType kernel ready` 与 `WeType engine ready`。
4. 若新版出现 Hook 失败或功能异常，根据模块首页/自动学习页显示的失败名称和
   logcat 更新 `DexKitCache` 定位条件/字段表，补测试或设备回归后提交发布。
5. 不要重新引入按版本号禁用整套内核的逻辑；版本差异应由结构解析和可见的
   运行时诊断处理。
