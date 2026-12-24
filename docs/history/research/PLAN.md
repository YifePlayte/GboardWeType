# 第三方云联想/云拼音逆向计划

## 背景

当前模块已抽象 `CloudProvider`，内置百度 Web 接口与搜狗 `mobile_pb`。
下一步评估小米定制版百度/讯飞输入法，以及微信输入法的端侧联想能力，
判断是否存在可复用、可维护的接口或模型。

原则：

- 设备B 只做只读提取（`pm path` / `adb pull`），不模拟 UI、不修改应用数据。
- 每个来源先验证“能否脱离原 App 重放”，再决定是否接入。
- 逆向结论记录到 `docs/REVERSE.md`，接入代码保持在 `CloudProvider` 之下。
- 不引入需要登录、设备绑定、动态签名或付费配额的接口。

## Phase A：百度输入法小米版

目标：`com.baidu.input_mi` 10.6.125.171（arm64）。

1. 拉取 base.apk 与 splits，记录版本/ABI。
2. 静态定位云拼音：
   - URL / host 字符串（`olime`、`baidu.com`、`/py`、`cloud`）
   - protobuf/nano 类、请求字段
   - JNI 库（`lib*.so`）与加密/签名逻辑
3. 判断请求是否依赖：
   - 登录态 / Cookie / 设备 ID
   - 动态签名 / 加密（native 或 Java）
   - 时间戳 / nonce / 证书绑定
4. 用 Python/curl 重放最小请求，测试 `yuanmengzhixing`、`tierbotai` 等词。
5. 输出：接口、字段、加密、延迟、质量、可行性结论。

## Phase B：讯飞输入法小米版

目标：`com.iflytek.inputmethod.miui` 8.1.8526（arm64）。

1. 拉取 APK，定位云拼音入口与网络层。
2. 重点检查：
   - 讯飞自有协议 / protobuf
   - `libiflytek*` native 加密、签名、设备指纹
   - 是否必须走讯飞账号/AppID
3. 若能重放，测试新词/专名质量；若强绑定，记录原因并放弃。
4. 输出：同 Phase A。

## Phase C：微信输入法（wetype 4.0.2）

目标：评估“端侧 AI 联想词”是否可复用。

1. 拉取 APK，检查：
   - `assets/`、`models/`、`*.tflite` / `*.onnx` / 自定义模型
   - JNI 推理库、模型加载代码、授权/校验逻辑
   - “拼写Plus”云端接口是否独立于账号/设备
2. 判断端侧模型能否脱离原 App：
   - 模型是否加密/签名绑定
   - 推理依赖是否可单独调用
   - 许可证/隐私条款是否允许复用
3. 若不可复用，记录为“仅供产品参考”，不进入接入排期。
4. 输出：模型清单、调用链、可行性结论。

## Phase D：接入决策

对每个可行来源：

1. 新增 `CloudProvider` 实现（若协议简单）。
2. 设置页增加 provider 选项；默认仍为百度 Web。
3. 统一缓存/超时/回退；上下文仅传给支持的 provider。
4. 更新 README、GOAL、隐私说明。
5. 真机验证（先 设备A，后 设备B 由用户测试）。

## 交付物

- `docs/REVERSE.md`：每个 App 的接口/加密/质量/结论。
- 代码：仅接入通过“可脱离原 App 重放”验证的 provider。
- 计划状态：本文档按 Phase 更新。
