> 历史记录：本文保留开发过程、逆向结论与真机验证记录，部分版本/接口结论已过时；
> 当前架构与数据流见 `docs/ARCHITECTURE.md`，以代码和该文档为准。

# Gboard 中文引擎契约（18.8.4）

本文把 Gboard 中文输入法对“拼音引擎”的完整要求列成契约，作为 `WeTypeKernel`
（Gboard 适配）与 `EngineDaemon`（微信引擎实现）之间的边界依据。结论全部来自
18.8.4 APK 反编译（jadx-full）与真机日志，不是按现象猜测。

代码依据（本机临时反编译目录）：

- `com/google/android/apps/inputmethod/libs/chinese/ime/hmm/AbstractHmmChineseDecodeProcessor.java`
- `com/google/android/apps/inputmethod/libs/hmm/AbstractHmmDecodeProcessor.java`
- `com/google/android/apps/inputmethod/libs/pinyin/AbstractHmmPinyinDecodeProcessor.java`
- `defpackage/otw.java`（引擎会话接口）、`defpackage/osu.java`（HMM 实现）
- `defpackage/agpb.java`（键码表）、`defpackage/nyb.java`（删除完成事件）、
  `defpackage/vvi.java`（删除/撤销观察）、`defpackage/afxe.java`（硬件删除键映射）
- `defpackage/afaf.java`（GoogleInputMethodService）：`bT(adao)` 为键盘事件入口，
  `ay(adao)` 在事件进入 IME 前处理 `-10020 CLEAR_ALL`（清组合、发
  `IME_COMPOSING_CLEARED`）
- `com/google/android/libraries/inputmethod/motioneventhandler/scrubmove/ScrubDeleteMotionEventHandler.java`
  与 `ScrubMotionEventHandler.java`（`-10050/-10051/-10052/-10063` 的发出者）
- `defpackage/agyx.java`、`defpackage/agyo.java`、
  `BasicMotionEventHandler.java`（软键 PRESS/UP/SLIDE_LEFT 动作 → `adao`）
- 18.8.4 base APK 资源（`aapt2 dump xmltree`）：`res/FbX.xml`（删除软键
  `0x7f0b0df8` 的 PRESS DEL / UP DELETE_FINISH / SLIDE_LEFT CLEAR_ALL 定义）、
  `res/jwc.xml`（COMPOSING 状态下 view `0x7f0b04e2` → key_id `0x7f0b0df8`）、
  `res/pr9.xml` → `res/S5B.xml` → `res/Uve.xml`（ime_zh_cn 的键盘继承链）、
  `res/HqO.xml` / `res/ppk.xml`（中文拼音键盘的 motion_event_handler 列表）

## 1. 调用链

```
软键/硬件键 → ProcessorBasedIme.p/b(adao)
            → AbstractHmmChineseDecodeProcessor (V/W/Y/Z/aa/ab/ac)
            → 引擎会话 otw (osu 实现)
            → HmmEngineInterfaceImpl.native*
```

Gboard 的 IME 层本身不切拼音：候选、组合串、音节列、选词后的剩余输入、联想、
删除范围都由引擎状态机给出，上层只负责把结果画出来并提交文本。

## 2. 事件模型 `adao`

字段（`AbstractHmmChineseDecodeProcessor.V` 等使用）：

| 字段 | 含义 |
| --- | --- |
| `a` | 动作 `agkm`（DOWN/UP…） |
| `b` | `agmc[]` 键项：`d`=keycode、`f`=文本/data、… |
| `g` | `float[]`，与 `b` 对齐的按键/手势打分 |
| `i` / `j` | 事件时间 / 处理时间 |
| `k` | repeatCount |
| `u` | 原始 `KeyEvent` |

关键 keycode（`defpackage/agpb`）：

| code | 名称 | 用途 |
| --- | --- | --- |
| 7–16 | 数字键 | 9 键 T9 / 数字页 |
| 29–54 | 字母键 | 26 键 |
| 62 | 空格 | 提交待选 |
| 66 | 回车 | 结束输入/IME action |
| 67 | DEL | 单次删除 |
| -10003 | READING_TEXT_SELECT | 左列音节选择 |
| -10009 | PLAIN_TEXT | 标点/文本提交 |
| -10043 | ALPHABET | 符号页文本 |
| -10046 | SOURCE_TOKEN | T9/打分 token 输入（`HmmPinyinT9DecodeProcessor.o` 构造 `agmc[]+float[]` → `V(adao)`） |
| -10028 / -10029 | GESTURE / GESTURE_FINISH | 手势路径事件（`aykb`）→ `ovs.h` → `HmmGestureDecoder.nativeDecode` |
| **-10020** | **CLEAR_ALL** | **中文拼音删除键的 SLIDE_LEFT 动作；服务层清空组合** |
| **-10055** | **DELETE_FINISH** | **删除键 UP 动作（按下 67 后抬起都发）；不是滑动信号** |
| -10050 / -10051 / -10052 / -10063 | SCRUB_DELETE_START / SCRUB_DELETE / SCRUB_DELETE_FINISH / CANCEL | 仅挂了 `ScrubDeleteMotionEventHandler` 的键盘（拉丁及拉丁衍生键盘）的删除键横拖 |
| -10133 / -10134 / -10135 / -10136 | DELETE_WORD / WORD_OR_PUNCTUATION / SENTENCE / ALL | 按词/句/全部删除 |
| -10018 | IME_ACTION | 输入法动作键 |
| -10141 | REPLACE_TEXT | 文本替换 |
| -10164 | FINISH_COMPOSING | 结束组合 |

删除键的实际事件依据（18.8.4 反编译 + 资源）：

- 软键定义 `res/FbX.xml`（经 `ime_zh_cn` 的 `res/pr9.xml` → `S5B.xml` →
  `Uve.xml` 继承链引入）里，key_id `0x7f0b0df8` 的动作是：
  `PRESS` = `DEL`（repeatable）、`UP` = `DELETE_FINISH`、
  `SLIDE_LEFT` = `CLEAR_ALL`（popup_label 英文 "Clear" / 中文「清除」）。
  `res/jwc.xml` 在 `state="COMPOSING"` 下把删除键 view `0x7f0b04e2` 映射到
  key_id `0x7f0b0df8`。
- `afaf.ay(adao)` 是 `GoogleInputMethodService` 收到软键事件后的分发入口；它在
  调 IME `p(adao)` 前单独处理 `-10020`：`InputBundle` 分支执行
  `E("", 1, null)` 清组合、重置候选状态并发出 `IME_COMPOSING_CLEARED`。
  `-10055` 不是特殊事件，会继续走到 IME；`AbstractHmmPinyinDecodeProcessor.o`
  明确以 `if (adaoVar.a() != -10055)` 跳过它。
- 中文拼音键盘元数据 `res/HqO.xml` / `res/ppk.xml` 的 body motion handler 是
  `SpatialModelMotionEventHandler`、`InlineSuggestionScrubSpaceMotionEventHandler`、
  `PinyinGestureHandler`、`PinyinKeyboardLayoutHandler`，**没有**
  `ScrubDeleteMotionEventHandler`。该类只出现在 LatinPrime/LatinSymbols/
  LatinDigits/Password/Handwriting 等键盘 XML 中；它的构造参数为
  `agzn(67, true, 2, -10050, -10051, -10052, -10063, R.array ...)`
  （距离阈值 23pt/41pt），横拖 DEL 才发 `-10050`，移动发带整数步数的
  `-10051`，抬起发 `-10052`，cancellation 发 `-10063`；与 `-10055` 无关。

注意：**-10055 不是滑行输入，也不是左滑删除信号**。手势/滑行是
`-10028/-10029`（GESTURE/GESTURE_FINISH）路径事件，由 `HmmGestureDecoder.nativeDecode`
解码；`-10046`（SOURCE_TOKEN）是打分 token 输入路径（T9 等使用）。中文拼音删除键
左滑是软键的 `SLIDE_LEFT` 动作 `CLEAR_ALL (-10020)`。

## 3. 引擎能力矩阵（`otw`）

| 能力 | 引擎接口 | 语义 | 当前实现 |
| --- | --- | --- | --- |
| 会话 | `nativeBeginSession/FinishSession/Reset/Close` | 建/毁/清会话，配置键盘类型、云、词库 | harness `create_session` / `C` / `WARM` |
| 输入 | `I(agmc[], float[])`、`H(i,i2,agmc,otz)` | 键序列（含打分 token）→ 引擎解码 | `input` / `inputT9`；手势读取 Gboard `HmmGestureDecoder` 解码后的 normalized token |
| 单键 | `H(...)` + `a()` | 追加一个输入单元 | 每键 `B <letters>` |
| 删除 | `A(boolean)`、`B()`、`C(boolean)` | 删除一个输入范围；`z=true` 允许删除已转换/已选段 | 单击 67 逐字母退格；左滑 CLEAR_ALL(-10020) 清整段组合 |
| 撤销/编辑栈 | `J(idx,start)`、`F()`、`G()` | 选词压栈；删除时先取消选择/转换 | **缺**（选区立即提交，Gboard 无栈可撤） |
| 选词 | `v(aegz)`、`n(aegz)`、`k(aegz)`、`D/e` | 选中候选/高亮/读音选择/归属判断 | `selectDetailed`（`OPT spans` + suffix） |
| 候选事件 | `c(ott)`、`g()/h()/i()` | 候选迭代器、输入单元、音节列 | `Batch(words,covers,pinyin,syllables,ids,input)` |
| 组合串 | `f()`、`j(String)` | 待输入拼音串、音节边界 | `Batch.pinyin` + Gboard OutputProcessor |
| 提交 | `w()`、`C(true)`、`t()/u()` | 提交待选、清空状态 | `commitShell`（整段/部分） |
| 联想/预测 | `nativeFillPredictionCandidateList`、`nativeGetPrediction*` | 提交后下一词预测（含上下文长度） | `association()`（无上下文长度） |
| 云 | data source mask、`nativeRefreshData` | 云候选合并/来源 | `CLOUD 0/1`（拼写 Plus 总开关）、`RC`/`CI`/`CA`、晚到刷新 |
| 学习/词典 | `MutableDictionaryAccessorImpl`、`nativeAddInputEdge` | 选词后学习、用户词库 | 引擎内部完成 |
| 上下文 | `nativeHandleInputContext` | app/字段/光标上下文 | **未提供** |
| 运行时配置 | `x(String, boolean)` | 如按输入云搜索开关 | `CLOUD`、`PLUS`、`AUX`、`KB`、`GROUP` |

## 4. 关键语义

1. **选词是引擎状态机**：`osu.P(i)` 调 `nativeSelectCandidate` 并把选中范围压入
   `u`，`otx.J(3, start)` 通知编辑栈；引擎保留/缩减 pending input，随后回吐新的
   候选事件。上层不切拼音。
   - 我们的等价物：`OPT spans` 让候选带 `@C<cover>:text`；点短词时按官方候选点击
     路径传 `suffix=null`，引擎在会话内把选中词记为已转换段并回调推送剩余输入的
     候选事件（带正确 cover），不重置会话。适配层用 `shellSegments` 对齐客户端
     已转换段模型，可连续短切。
2. **组合文本 = 已选词段 + 待输入单元**：引擎的 `otw.c(ott)` 通过 `ott` 回调
   输出组合：`o(otq)` 给出已转换段（`nativeGetSegmentConvertedString`，即已点选
   的词），`n(otp)` 给出输入单元（拼音/置信串），`g()` 在单元间插分隔符；
   Gboard 的 `lfr`（候选条上方组合串）与 `lfs`（编辑器组合文本）据此拼出
   “测试 yi'xia'chang'ju'zi”这类整串，选中的词留在组合内，直到整段输入结束
   才提交。我们的适配层现在维护 `shellSegments`（词 + 原始键）：
   - 部分选词只把词加入组合显示 `已选词 + 剩余拼音`，不写编辑器；
   - 待选清空后按退格 = 由官方 `drop_last` 取消上一个已选段（见 4.4）；
   - 空格/标点把已选词与最后一个候选拼接后提交，回车提交已选词 + 原始字母；
   - 删除键左滑清空整个组合（含已选词）。
3. **删除与清空是两类事件**：引擎侧 `A(z)` 计算要删的输入范围（必要时先
   `F/G` 取消选中），Gboard 中文在普通删除键 `PRESS` 时发 67，走
   `ab(adao.k()) → osu.A(false)`；硬键盘 `KEYCODE_DEL` 的 `ACTION_UP` 由
   `afxe` 映射为 `DELETE_FINISH (-10055)`，软键抬起由 `UP` 动作也发 `-10055`。
   它只表示删除键动作结束，不包含滑动信息。
   - 中文拼音删除键的左滑不是 scrub-delete：`res/FbX.xml` 的软键定义把
     `SLIDE_LEFT` 绑定到 `CLEAR_ALL (-10020)`（`res/jwc.xml` 在 COMPOSING
     状态选中该 key_id），`afaf.ay(adao)` 在 IME 分发前清空组合并发出
     `IME_COMPOSING_CLEARED`。`-10050/-10051/-10052` 只属于显式挂了
     `ScrubDeleteMotionEventHandler` 的拉丁/拉丁衍生键盘。
   - 适配层按此契约处理：在服务键盘事件入口（`GoogleInputMethodService`
     `bT(adao)`，18.8.4）观察 `-10020`，中文且存在自有组合时调用
     `clearShellComposition()` 清空 `shellBuffer/shellSegments`、候选与联想，
     并同步组合为空；原事件继续交给 Gboard 原生清空逻辑。单击 67 仍逐字母退格；
     **不再**用“`-10055` 且距上一个 67 超过 200ms”推断左滑。
4. **编辑栈/撤销**：Gboard 记录“选中但未提交”的候选，退格先取消选择，再删输入
   （`AbstractHmmChineseDecodeProcessor.ab`：栈顶操作 3=`F()` 取消已转换段，
   4=`G()` 取消已选 token，1/2 走 `A(false)` 删输入，再 `TEXT_COMPOSING_DELETED`）。
   左列选音节同样是可撤销操作。整段提交后的文本撤销仍由编辑器/Gboard 自身处理
   （我们点整词即 `commitText` 上屏，Gboard 编辑栈看不到该提交）；未提交编辑栈
   则走官方 `drop_last`：
   - `WxhldApi.drop_last(sessionId, n, aux)` 在微信 `PinyinV2 DropLast` 中弹出最近
     一次编辑操作：待选字母、左列音节 hint（`replay syllable hint selection`）或
     已转换候选段（`try pop confirmed_` / `replay history`），不是简单删最后一个
     字母。harness `DL <n>` 调用它，并用返回候选事件的 `PendingInputV2` 可见输入
     串重同步已送字母计数。
   - 适配层不再保存 hint 历史或重建会话：`backspaceShell` 根据返回事件的 `input`
     区分撤销已选段（等于 `lastSegment.fed + shellFed`）、撤销 hint/操作（等于
     `shellFed`）或删除待选字母（少一个），据此同步 `shellSegments` /
     `shellBuffer` / `shellFed`；显示用分隔符 `'` 不送引擎，本地删除。
   - `cover_input_len` 仍按同一事件的 `PendingInputV2` 坐标换算成实际输入字母数
     （含 hint 的 `PendingSelectedText` 分隔符、不含已选中文段）。
5. **输入会话生命周期**：`GoogleInputMethodService.onFinishInputView/onFinishInput/
   onStartInputView` 会结束当前输入会话，`InputBundle` 随之 abort 组合。适配层
   同样在这三个入口丢弃未提交组合（`clearShellComposition()` + 引擎 reset），
   避免键盘收起再展开时残留上一次未上屏的拼音。
6. **预测/联想**：官方在 `aa(aegz, z)` 的非组合路径直接 `af(string, …, 3, true)`
   提交预测词，并在提交后重新取预测列表；预测上下文长度由 `nativeGetPrediction*`
   提供。我们的 `association()` 是提交后用 `isNewComposition` 判新的简化实现。

## 5. 适配层与引擎的职责

- **Gboard 适配层**（`WeTypeKernel`）：挂 `p/b` 事件、维护 Gboard 侧组合显示、
  把候选/音节推给 `OutputProcessor`、处理提交/删除/回车、与 Gboard UI 同步。
- **引擎契约**（`engine/PinyinEngine.kt`）：`EngineBatch`/`EngineSelectResult`/
  `EngineInputContext` 为适配层与引擎之间的中立数据模型；接口包含输入、删除清空、
  选词（含部分）、候选、联想、音节、输入上下文、配置与候选事件推送 sink。
  WeChat 的 `EngineDaemon` 实现该接口；换引擎只需换实现。
- **harness**（`jinterop.c`）：进程内加载微信引擎，命令协议（`B/T/S/DL/EV/SYL/
  WD/WS/TC/C/KB/CLOUD/PLUS/AUX/GROUP/OPT/BLK/MORE` 等）与 JNI 桥。

## 6. 差距（按对体验的影响排序）

1. 整词提交撤销：已 `commitText` 上屏的文本由编辑器撤销，Gboard 编辑栈看不到；
   未提交的待选字母/左列 hint/已选转换段已由官方 `drop_last` 撤销。
2. 预测/联想上下文：前后文已通过 `set_text_around_cursor` 交给引擎（见第 10 节），
   应用包名/邮件场景/回车键类型已通过 SessionConfig 交给引擎（见第 11 节）；
   仍缺学习结果/完整 EditorInfo 字段类型等个性化上下文。
3. 云候选来源/merge 语义：Gboard `nativeGetCandidateDataSourceMask` /
   `aegz.q` 只进入 metrics proto（`ouu.d` -> `auut.c`），不是 UI 行为；
   WeType `Candidate.source` 是 `cloud_source` 上报 ID（`report/E.java:9767`），
   云候选由 `kind 65533/65531` 或 iterator source 判定（`C1797p.g`），二者不是
   同一枚举，未伪造 bitmask 映射；只有云开关与晚到事件推送。
5. 部分选词后的引擎上下文：已改按引擎原生状态（`select_candidate` 传
   `suffix=null`，引擎在会话内保留已转换段 `PendingSelectedText` 与剩余拼音，
   并从其回调事件直接读取剩余候选与 cover，不再重置会话重放）。仍缺把已选段
   文本送回引擎打分的显式接口。
6. 滑行：已改为读取 Gboard 原生手势解码结果（见第 11 节）；WeType 引擎没有
   带分数的多 token 输入接口，目前把解码出的 normalized token 串按顺序送入
   `input`（分数不参与 WeType 重排）。

## 7. 本轮已落地

- 26 键回车直接上屏原始字母串（组合中）。
- 短词部分选词保留剩余拼音（`OPT spans` + `suffix=null`；引擎在会话内回调剩余
  候选与 cover，不重置会话，可连续短切）；组合串按 Gboard 的“已选词段 + 待输入
  单元”模型显示（如 `测试 yi xia chang ju zi`），选中的词留在组合内直到整段提交。
- 退格在待选清空后取消上一个已选词；删除键左滑按 Gboard 软键契约
  `SLIDE_LEFT → CLEAR_ALL(-10020)` 清空整段组合（含已选词）。
- 移除“-10055 且距上次 67 超过 200ms”的推断式左滑判定；`-10055` 仅按
  `DELETE_FINISH`（UP 动作）忽略，删除键左滑改为观察服务入口的 `-10020`。
- 左列音节列不再自己解析触摸：改为 hook Gboard 原生的阅读候选处理
  `Z(candidate, boolean)`（`GboardRefs.methodReadingSelect`），点击由 Gboard 的
  `READING_TEXT_SELECT(-10003)` 链路产生，上下滑动完全交给
  `ScrollViewInSoftKeyboard`。
- 音节 hint 与 cover 对齐：按候选事件自身的 `PendingInputV2` 坐标把
  `cover_input_len` 换算为实际输入字母数（修复 `nijianting` 选左列 `ni` 后选
  「你」吞掉 `j`）；hint 与已选段由官方 `drop_last` 撤销。
- 键盘收起/换输入框/重开输入视图时丢弃未提交组合，与 Gboard 的会话 abort 对齐。
- 新增 `PinyinEngine` 契约接口，`EngineDaemon` 实现它。


## 8. 根源修复记录（2026-12-15）

反编译依据与落点：

- **退格走官方 `drop_last`**：`WxEngineMgr.dropLastCharImpl` → `EngineCallImpl.dropLast`
  → `WxhldApi.drop_last(sessionId, dropN, aux)`（`WxhldApi.java:296`）。
  harness 新增 `DL <n>` 并调用官方 `drop_last`；普通组合、左列 hint、已转换段的
  撤销都走它，不再 `C` 重置会话重放。已送字母计数按返回事件的 `PendingInputV2`
  输入串重同步（见第 9 节）。
- **候选就绪判定不再靠静默窗**：`PendingInputV2.pendingInputs` 的可见字段
  （`PendingSelectedText.text` / `PendingExactlyMatch.match` /
  `PendingDeletion.deleted` / `PendingReplacement.from` / `PendingExchange.left`，
  与官方 `e1.h` 一致）即引擎当前输入串。事件按该字母序列与已送按键严格匹配
  （T9 按按键组），删除了 `quiet_ms`/`exact_possible` 的纠错时间窗猜测；
  已送输入失效仅因旧事件迟到或换会话。
- **cover 改由事件自身 PendingInput 坐标换算**：`Candidate.cover_input_len`
  是引擎内部输入串的字符坐标（含 hint 产生的 `PendingSelectedText` 分隔符
  `'`，不含已转换的中文段）。实测 `Candidate.candidateInfos` 在普通候选上为空
  （40 个候选 0 个带 `CandidateInputSyllableWithCorrections`，仅个别特殊候选有），
  因此用同一候选事件的 `pendingInputs` 可见文本前 `cover` 个字符里的 ASCII
  字母数得到用户实际按键覆盖数。删除 `note_hint_separator` 位置推算与
  `g_hint_seps`。
- **部分选词不再重放**：候选点击 `select_candidate` 按官方传 `suffix=null`
  （`Z.java` 候选点击路径），引擎在回调事件里返回 `PendingSelectedText(已选词)`
  + 剩余拼音候选（实际带 cover 8/8/...）；`S` 返回剩余候选而非 `PARTIAL`，
  Kotlin 删除 `replayPending`。会话内保留已选段上下文。
- **候选事件改推送**：`probe_listener` 在回调里经 `jni_bridge` 通知 Java
  `NativeEngine.onEngineEvent`（只投递主线程任务），Kotlin 用 harness 新命令
  `EV <mode> <input>` 取队列中匹配的最新事件；删除 `LATEST`/`RC` 与
  `scheduleShellRefresh`/`scheduleCloudRefresh` 的固定延时轮询
  （`350/1000ms`、`300/900ms`）。
- **结构化解析补齐**：`DexKitCache` 不再按混淆名取候选字段/构造器/选词方法：
  - 选词/阅读选词处理器由 DexKit `usingStrings`（`"PREDICT"` /
    `"GESTURE_READING"`）配合 `(candidate, boolean)Z` 签名定位；
  - candidate/builder 字段按类型解析（`CharSequence` 前两个为 text/secondary、
    唯一 `String` 为 description、enum 为 type、首个 `Object` 为 builder data）；
  - reading-content 取 protected 无参 `CharSequence` 方法（更新器；
    公开 final 只是读取缓存字段）；
  - `adao` 事件字段按类型解析：`agkm` action enum、`agmc[]` items（组件类型含
    int+enum+Object 字段）、`u` KeyEvent、`()I` 事件码；`agmc` 的 code/intention/
    data 同理。删除未使用的 `fieldCurrent/fieldHasNext/fieldOwner/
    fieldCandidateData/classCandidateDispatcher/classCandidateEvent`；
    事件/按键项读取不再“取第一个 int/任意 enum/任意无参 int 方法”。
- **事件推送替代轮询后**，候选条/云结果/组合串刷新都只在引擎事件到达时触发；
  联想显示以提交时的 `shellGeneration` 校验，删掉传空串自我禁用的
  `isNewComposition("")`。

`drop_last` 在存在已转换段/hint 时按 `PinyinV2 DropLast` 的 `try pop confirmed_`
/ `replay history` 语义取消最后操作而不是删除 pending 字母；harness 以返回事件
的 `PendingInputV2` 输入串重同步已送字母，适配层据返回 `input` 镜像编辑栈状态
（见第 9 节）。输入上下文、Gboard 表驱动按键/标点与 `PinyinEngine` 抽象见第 10 节；
剩余契约差距：应用/字段级个性化上下文（学习结果/完整 EditorInfo）、云候选来源
映射（证据为 metrics-only）、WeType 引擎无带分数多 token 接口（滑行分数不参与重排）。

已完成补充修复（2026-12-15 第二轮）：`WARM` 替换为官方 `WxhldApi.warm_up_dict`
+ `warm_up_session`（客户端 `key/d.java:1425` 的 30s 节流语义）；T9 表只保留
harness 的 `t9_group('2'..'9')`，删除 Kotlin `t9Letter` 的 `else -> 'a'` 兜底
与重复表；候选视图 holder/重置方法改为按接口结构定位（不再按 `e`/`l`）；
`chinesePunctuation` 合并 `AbstractHmmChineseDecodeProcessor.C` 映射并删除
自造 keycode 表；`readSoftKey` 负码项按 Gboard 文本动作数据形态过滤，不再用
负码白名单。


## 9. 编辑栈退格与候选视图结构修复（2026-12-15 第三轮）

- **清理重建协议**：删除 harness 的 `SYLS`/`SYLH`、`EngineDaemon.hintSyllableById`/
  `replayWithHint`、`PinyinEngine.replayWithHint`、`HintEntry`/`hintHistory`/
  `undoHint`/`replayShell`；`Batch.syllableIds` 与 `@I:` 协议移除；空缓冲退格
  重置改名 `resetShellEmpty`。音节 hint 只保留官方 `session_set_syllable_hint`
  的 `SYL <idx>`。
- **官方 `drop_last` 完成全部编辑栈撤销**：
  - 左列 hint：`nijianting` 选左列 `ni` 后 `covers=[10,2,2,2]`；退格返回事件
    `input="nijianting"`，日志 `hint/op undone via drop_last`，候选恢复
    `covers=[10,10,6,6]`；再退格 `input="nijiantin"`。
  - 已选段：`nijianting` 选「你见」(cover 6) 得 `input=ting`；退格返回
    `input="nijianting"`，日志 `segment undone via drop_last word=你见`，组合恢复
    为 `nijianting`、候选 `covers=[10,10,6,6]`。
  - 连续短切：`ceshiyixiachangju` 选「测试」(cover 5) → 剩余 `yixiachangju` 选
    「一下」(cover 5)；退格撤销「一下」恢复 `yixiachangju` 候选，再删待选字母；
    待选清空后候选事件 `input=""`、`words=[测试] covers=[0]`；再退格撤销「测试」
    返回 `input="ceshi"` 并恢复 `ceshi` 候选，再退格 `input="cesh"`。
  - 9 键 `64` → `input=ni` 候选「你」；退格 `input=o` 候选「哦」；再退格清空
    候选与组合。
- **候选视图 holder 查找跨父类**：实际 controller 是版本相关子类
  （18.8.4 为 `LatinDualCandidatesViewController` 继承
  `DualCandidatesViewController`），`declaredFields` 只查子类会得到 null，
  导致候选 holder 未 reset、候选条累积旧候选（首键 `c` 的「吃才车」一直留在
  首位）。`candidateViewHolderInfo` 现在沿 `superclass` 链查首个带
  `List j(List)` 的接口字段及其父接口无参 void `annp.l()`；实测连续输入
  `ceshiyixiachangju` 候选条正确刷新为「测试一下长句/测试一下常聚/…」。


## 10. 输入上下文、Gboard 表驱动按键/标点、接口抽象（2026-12-15 第四轮）

- **输入上下文接入官方 `set_text_around_cursor`**：
  - 微信客户端依据 `WxhldApi.set_text_around_cursor(sessionId, TextAroundCursor,
    reason)`（`WxhldApi.java:672`；客户端 `engine/b.java:1419 D0`）传递
    `TextAroundCursor{before,on,after,clipboard}`，reason 取
    `TextAroundCursorChangeReason`（默认 0、切换输入框 6、剪贴板变化 8），并在
    会话重建后按新 session 重发（`i0$C2010j0` 比较 `SetTextAroundCursor.sessionId`）。
  - 适配层从 `InputConnection.getExtractedText` 取编辑器文本与选区，按选区拆成
    before/on/after（各上限 2000 字符，与 `WxHldService.E1` 一致；切换输入框
    reason=6），在首键新会话、整词提交后（association 前）及输入框切换时推送；
    选择词由 `EngineDaemon.reset()` 保留并由 harness `C` 重建后自动重放。
  - harness 新增 `TC <reason> <beforehex|-> <onhex|-> <afterhex|-> <cliphex|->`，
    构造 `com/tencent/wxhld/info/TextAroundCursor` 调
    `_Z22set_text_around_cursorP7_JNIEnvP8_jobjectlS2_i`，`C` 重建后重放
    `g_tac`。
  - 实测：提交「你号」后 Kotlin 日志
    `WeType input context reason=0 before=2 on=0 after=0`；bridge 日志
    `[daemon] text_around_cursor sid=3 reason=0 ... before=6 on=0 after=0`；
    临时 JNI 读取日志确认引擎实际读取 `before="你号"`（已移除内容日志，最终只保留
    长度日志）。
- **按键动作与标点全部来自 Gboard 运行时表**：
  - DexKit 按字符串定位 Gboard 键码表类（`agpb`：`READING_TEXT_SELECT` /
    `PLAIN_TEXT` / `ALPHABET` / `CLEAR_ALL` 等 + 静态 String->Integer map），
    `GboardActions` 提供动作码；`WeTypeKernel` 不再写 `-10003/-10009/-10043/
    -10020` 常量，正向键码改用 `KeyEvent.KEYCODE_*`。
  - 标点转换按 Gboard `AbstractHmmChineseDecodeProcessor.T(agmc)` 实现
    `GboardPunctuation`：运行时读取 `AbstractHmmChineseDecodeProcessor.C`
    SparseArray（`$→￥`、`.→。`、`<→《`、`>→》`、`\→、`、`^→……`、`_→——`）、
    `leg.a` SparseIntArray（ASCII->全角码点，33 项）和 `lei.a` String[][]
    （4 组引号开合配对，按输入顺序切换）；删除手写 `chinesePunctuation`/
    `GBOARD_ASCII_PUNCT`/标点字符分类，`PLAIN_TEXT`/`ALPHABET` 的 String data
    统一走该转换。
  - 启动日志实测：`WeType gboard tables fullWidth=33 overrides=7 quotes=4
    actions=-10009,-10020`；26 键 `nihao` 后点逗号上屏「你号，」。
- **PinyinEngine 抽象补齐**：
  - `EngineBatch`、`EngineSelectResult`、`EngineInputContext` 移到
    `engine/PinyinEngine.kt` 顶层，接口新增 `select`、`setInputContext`、
    `candidateEventSink`；`WeTypeKernel` 组合路径字段改为 `PinyinEngine?`，
    仅 WeType 快照/常用语等宿主操作保留 `weTypeEngine: EngineDaemon?`。
  - 最终 设备A 回归：26 键 `nihao` + 逗号 → 「你号，」且联想正常；9 键 `64` →
    `input=ni`，退格 → `input=o`。


## 运行时导入微信输入法 APK（2026-12-22 第七轮）

- 模块 APK 不再包含微信引擎 `.so` 与 `assets/config/beta`，`dict_table.h` 已移除；词库表由 `jinterop.c` 运行时解析 `<WETYPE_DICT_DIR>/index.json`。
- 模块设置页「微信输入法引擎」调用 `EngineImport` 选择官方 APK，校验 `EngineSpecs` 中已知版本 SHA-256 后通过 root 写入 Gboard 私有目录 `app_wetype_engine_guest/engine-import.{apk,meta.json}`。
- `EngineDaemon` 启动时读取 meta：校验 SHA-256、提取 libs/assets，并在 `EnginePatcher` 中做与应用构建期相同的 `libwxhld.so` 两处指令补丁及 `libwxhld_jni.so`/`libandromeda.so` 的 `libandroid.so → libandroi_.so` 重写；成功后写 marker `runtime:<version>:<sha256>` 并删除临时导入 APK。
- `jni_bridge.c` 按依赖顺序从 guest `lib/` 预加载微信库；不再使用已删除的宿主网络桥，真实 `libime_net.so` 由 native dlopen 加载；wetap 业务层仅由 `WeTypePush` 用于推送长连接。
- 设备A 已验证导入、冷启动（模块进程停止）、词库解析 40 项、候选分页正常；设备B 安装同版本 APK 后需在设置页导入官方 APK。


## 11. 原生手势解码、EditorInfo SessionConfig 与物理键盘修复（2026-12-15 第五轮）

- **Gboard 原生手势解码替换自研 RDP**：
  - 反编译证据：`AbstractGestureMotionEventHandler.handle` 在抬手时发
    `GESTURE(-10028)` / `GESTURE_FINISH(-10029)` 事件，`data` 为 `aykb` 手势路径；
    `AbstractHmmPinyinDecodeProcessor.o(adao)` 调 `ovs.h(adao)` →
    `HmmGestureDecoder.nativeDecode(engine, pathBytes)` →
    `osu.d(nativePtr, otu)`（`nativeBulkInputWithNativePointer`）把解码结果写入
    HMM 引擎。`-10046 SOURCE_TOKEN` 分支在 `AbstractHmmChineseDecodeProcessor.V`
    是 T9 打分 token 输入路径（`HmmPinyinT9DecodeProcessor.o` 构造 `agmc[]` +
    `float[]`），不是手势路径。
  - 适配层改为 hook `AbstractHmmPinyinDecodeProcessor.o(adao)Z`：在
    `GESTURE_FINISH` 处理完后，从该处理器的 `ovs.b`（`otw/osu`）→ `osu.k`
    （`HmmEngineInterfaceImpl`）读取 top candidate 的 token（`c(0)` / `i(0,j)` /
    `u(token)` normalized string），拼成字母串交给 WeType（`startGlideComposition`）。
  - 删除自研 RDP：`glidePoints`/`glideCenters`/`glideLettersLocked`/`rdp`/
    `pointLineDistance`/`softKeyViewCode`、`PinyinGestureHandler.w/u` 与
    `AbstractGestureMotionEventHandler.g(MotionEvent)` hook、`enable_glide_experimental`
    设置项与开关；不再阻断 Gboard 原生手势管线。
  - 实测 设备A：26 键上滑 `n→i`，日志 `WeType native gesture letters=ni`，
    候选 `input=ni words=[你, 尼, 呢, 泥]`。
- **EditorInfo → SessionConfig（app_name / app_scene / return_key_type / text_place_holder）**：
  - 依据微信客户端 `i0.N2`：`app_name = 当前包名`、`app_scene = 2` 当
    `(inputType & 4095) == 33 || 209`（`l1.N1` 邮箱输入类型）；`i0.J2` 将编辑器
    action 映射到 `ReturnKeyType`（2 GO→1、3 SEARCH→6、4 SEND→7、5 NEXT→4、
    6 DONE→9、7 PREVIOUS→-1、默认 0）；`text_place_holder` 取
    `ImeEditState.getHintText()`（编辑器提示文本）。
  - harness 新增 `APP <hex(app_name)> <scene> <return_key_type> <hex(hint)>` 设置
    `g_sesscfg.app_name/app_scene/return_key_type/text_place_holder`（默认
    `app_scene=0`，与 `SessionConfig` 默认值一致）；`PinyinEngine` 新增
    `EngineSessionProfile` + `setSessionProfile`，`EngineDaemon` 在引擎启动/配置
    变化时下发；`WeTypeKernel.onInputSessionStarted(editorInfo)` 在 reset 前推送。
  - 实测 设备A：bridge 日志
    `[daemon] session_profile app="com.example.testime" scene=0 return_key_type=9 hint=0`；
    Settings 搜索框 `session_profile app="com.android.settings.intelligence" scene=0 return_key_type=6 hint=9`。
- **物理键盘数字修复**：硬件 `KeyEvent` 的数字项在 `adao.b` 中带
  `intention=DECODE`（实测 `code=8 text=1 data=1 intention=DECODE`），旧逻辑把它
  当 T9 数字消费（`1` 被忽略、`2..9` 进入 T9 组合）。`readSoftKey` 现在用
  `fieldKeyKeyEvent` 是否存在标记 `SoftKey.physical`；物理数字走字面数字分支
  （有组合先提交候选再插入字面数字，无组合放行），软键盘 T9 仍按 `DECODE` 走 T9。
  实测 设备A 物理键盘 `KEYCODE_1/2/3/0` 上屏 `1230`，无 T9 组合日志；物理字母
  `n/i` 仍正常组合为 `ni`。
- **按键事件过滤对齐 Gboard 语义**：`AbstractHmmPinyinDecodeProcessor.o` 明确忽略
  `agkm.h`/`agkm.i`（DOWN/UP），只处理 PRESS 等动作；`readSoftKey` 通过
  `fieldKeyAction` 过滤 DOWN/UP（物理 DOWN 的 action 是 PRESS，仍由 KeyEvent
  ACTION_DOWN 处理）。负码不再按 `data` 形态猜测：只接受 Gboard 解码器消费的
  `PLAIN_TEXT`/`ALPHABET` 与 `READING_TEXT_SELECT`，其余负码内部通知跳过。


## 12. 空格/标点提交候选选择与 DexKit 结构化兜底（2026-12-15 第六轮）

- **空格/标点提交不再按 `covers == fedLen` 猜整句候选**：
  - 反编译证据：WeType 客户端 `key/d.java` 的 `R(keyParam)` 用 `P.b(text)` 分类按键；
    空格/标点在中文 26 键下返回 `symbol.i.CommitSelf`（`utils/P.java:c()` 非字母非数字
    符号均走 `CommitSelf`），`K(keyParam, CommitSelf)` 调 `i(this, text, 0L, 2, null)`
    → `g(text, pressTime)` → `i0.s2(new C0543d(text, pressTime, ...))`；`s2` 通过
    `C2055y0` 取 `mCandidateList` 第 0 项（`C3174q.n0` = `list.get(0)`）并调用
    `R3(candidate, suffix=text, ...)`，即**提交候选列表首个候选**并把按键文本作为
    suffix 传给引擎。引擎 `Candidate` 还带 `most_likely_type`
    （`MostlikelyType.WHOLE_SEQ=11`、`LOCAL_LONG_WHOLE=32`）。
  - harness `daemon_fetch_cands` 读取 `Candidate.most_likely_type` 存入 `g_cmlt`，
    `daemon_reply_cands` 在 spans 模式输出 `@M:<t0>,<t1>,...`；`EngineBatch` 增加
    `mostLikelyTypes` 并解析 `@M:`。（**第 15 节已撤销**：实测本地候选该字段恒为 0，
    客户端空格提交也不读它，现固定取首候选。）
  - `WeTypeKernel.commitShell` 删除 `covers.getOrNull(it) == fedLen` 猜整句的启发式：
    优先取 `most_likely_type` 为 11/32 的候选，否则取首个候选（对齐 WeType
    `mCandidateList.get(0)`）。
  - 实测 设备A：输入 `ceshiyichangju` 候选
    `words=[测试异常局, 测师夷长技, 测试仪常聚, 测试] covers=[14,14,14,5] mlt=[0,0,0,0]`，
    空格提交 `测试异常局 (index=0)`，EditText 文本为 `测试异常局`。
- **DexKitCache 删除硬编码名字兜底**：移除 `it.name == "p"` +
  `parameterTypes[0].name.endsWith("adao")` 的 legacy fallback，改为按结构查找
  `ProcessorBasedIme` 单参 boolean 分发方法（参数类含 enum action 字段 + 非基本类型
  数组字段），并配对同事件类型的 void 分发；在 18.8.4 上启动日志
  `WeType kernel ready` 正常。


## 13. 去掉空 expected 的 quiet_ms 静默窗；滑行分数与云候选 source 能力审计（2026-12-15 第七轮）

- **空 expected 不再用时间窗猜测**：
  - `daemon_wait_cand` 删除 `quiet_ms` 参数和静默窗分支，只做「PendingInputV2 输入串
    与已送按键精确匹配（T9 按按键组）或超时」的确定等待。
  - 联想 `A`：先 `daemon_drop_events` 丢弃旧事件，再调用 `get_most_likely_sequel`，
    然后 `daemon_wait_first(600)` 等当前 `g_active_sid` 的第一个新事件；不再等
    80ms 静默窗。实测 设备A：`association candidates=4 found=1`，
    `WeType association shown 4`。
  - `B`/`T`/`SYL` 在 `sent_known` 丢失（超长输入溢出）时改用
    `daemon_wait_first`（调用前已 `daemon_drop_events`）；正常路径仍按精确输入串匹配。
    `T` 发送按键前补 `daemon_drop_events`，避免旧 T9 事件与新按键组匹配。
  - 回归 设备A：26 键 `nihao` + 空格提交「你号」并显示联想 4 项；9 键 `6`/`4` →
    `input=o` → `input=ni`。
- **滑行分数能力缺口（证据）**：`WxhldApi` 的输入接口只有
  `process_input(long sessionId, String str, byte[] auxiliaryData)` 与
  `process_handwrite_input(long, HandWritePoint[])`（`libwxhld_jni.so` 导出
  `_Z13process_input...`、`_Z23process_handwrite_input...`，无 scored/token 输入符号）。
  Gboard 原生手势路径用 `ScoredInput[]` + `float[]` 分数（`AbstractHmmChineseDecodeProcessor.V`
  → `osu.I/H`），WeType 引擎没有对应的带分数多 token 接口；适配层只能读取
  Gboard 解码后的 normalized token 串再按普通 `input` 喂给 WeType，分数不参与重排。
- **云候选 source 能力缺口（证据）**：WeType `Candidate.source` 是 `cloud_source`
  上报 ID（`model/report/E.java:9767`），客户端判定云候选用 `C1797p.g`：
  `isCloudCandidate || kind == 65533 || kind == 65531`（`candidate/C1797p.java:219`），
  `C1785d.e` 里 `U0(C1797p.g(c))` 反推 `isCloudCandidate`。Gboard 的
  `nativeGetCandidateDataSourceMask` 只流入 metrics proto（`ouu.d` → `auut.c`），
  与 WeType `source` 不是同一枚举，无法做无损映射；适配层仍以 WeType 自身候选列表
  顺序为准，不伪造 source 字段。


## 14. 引擎输入接口与上下文边界核验（2026-12-15 第八轮）

- **`process_input` 的 `str` / `auxiliaryData` 真实语义（排除“可替代滑行分数”的可能）**：
  - 微信客户端 `engine/b.java:1203-1231`：`EngineCallImpl.processInput` 调
    `WxhldApi.process_input(sessionId, str, auxiliaryData)`；
    `i0.C5` 调 `engine.a.f0(session, strT, bArrS)`，其中
    `strT = WxImeUtil.T(processType, keyParam)` 返回
    `processType.getValue() + " " + keyParam.text`（`S` 枚举值 `d`/`u`/`c`，
    `WxImeUtil.java:1163-1172`）；
    `bArrS = WxImeUtil.S(keyParam)` 仅在 `Y0.B()`（`ime_enable_dynamic_correct`）时
    返回 `AuxiliaryData(x, y, timestampMs)` 的 16 字节序列
    （`AuxiliaryData.Serialize`：int32 x、int32 y、int64 timestampMs，
    `WxImeUtil.java:1131-1137/441-475`），不是 token 分数。
  - 原生库 `libwxhld.so` 字符串可见 `VModeV2::Impl::ProcessInput(std::string_view,
    const AuxiliaryData *)`、`auxiliary_data.size() == sizeof(InputCoordinate)`、
    `auxiliary_data.size() == num * size`（后者对应手写点数组），没有 scored/token
    输入接口；`libwxhld_jni.so` 导出表中输入相关只有 `process_input`、
    `process_handwrite_input`、`session_set_syllable_hint`、`drop_last` 等。
  - 结论：Gboard 手势的 `ScoredInput[] + float[]` 分数无法通过 WeType 现有 API
    表达，适配层保留“读 Gboard 解码后的 normalized token 串 → 普通 input”的路径；
    这是引擎能力边界，不是未接入的现成接口。
- **EditorInfo → SessionConfig 字段核验（已全部覆盖）**：
  - `i0.N2` 中所有来自 `EditorInfo`/输入框的字段：`app_name`（`c2()`/`Y0.L1()` 的
    WeChat 能力特判）、`app_scene`（`l1.N1()`：`inputType & 4095 == 33 || 209` → 2）、
    `return_key_type`（`l1.t()` → `WxHldService.n()` → `i0.J2`）、
    `text_place_holder`（`ImeEditState.getHintText()`）、`keyboard_type`
    （`i0.Q2(currentLevelKeyboard)`：ChineseT9→1，ChineseQwerty→0）。
  - `l1.t()` / `WxHldService.n()` 细节：`imeOptions & IME_FLAG_NO_ENTER_ACTION`
    时 `n()` 走 `F.j`（`FILE_SIZE_LIMIT=1073741824` = `IME_FLAG_NO_ENTER_ACTION`），
    普通键盘返回 actionType 1（Go），`i0.J2` 默认映射为 0；已据此在
    `buildSessionProfile` 中先判 `IME_FLAG_NO_ENTER_ACTION` 返回 0，再按 action 2..7
    映射。其余 SessionConfig 字段（`safe_mode`/`enable_hw_*`/`input_augmenter`/
    cloud configs 等）来自微信设置/功能开关而非 EditorInfo，未伪造映射。
    - 本地纠错对齐：4.0.2 实际设置 `ime_enable_plus_mode=true`（设备A `files/mmkv/wxkb`
      中 `01 01`），`i0.N2` 的 plus 分支不设置 `enable_local_correction`（默认 false），
      设置 `enable_cloud_correction = ime_plus_detail_spelling_correct && !isCurrentSpecialKeyboardInput`
      （默认 true）；`InputAugmenter.enable_keyboard_neighbour` 保持默认 true（`wrixin→微信`
      依赖它）。harness 的 `CLOUD 1/0` 现为拼写 Plus 总开关：开启时
      `enable_cloud_search_by_input=smart`、`enable_cloud_most_likely=smart||emoji||kaomoji`、
      `enable_cloud_correction=spelling_correct`、`enable_local_correction=false`；关闭时云配置
      全关、`enable_local_correction=spelling_correct`。子开关由
      `PLUS <smart> <correct> <emoji> <kaomoji>` 下发；辅助输入由
      `AUX <fuzzyMaskHex> <english> <association>` 下发（模糊音位掩码见
      `app/src/main/cpp/fuzzy_pinyin.h`，英文开关写
      `enable_english_assisted_spelling_correction`，联想开关写
      `enable_auto_most_likely`/`enable_text_recommend`）。`daemon_new_session` 在每次
      `create_session` 前重新应用以上配置。
    - SessionConfig 与 4.0.2 `SessionConfig`/`i0.N2` 对齐：`WubiConfig` 补齐
      `enable_pinyin/emit_unique_candidate/wildcard_comment=true`；`enable_hw_rare_words=true`；
      `search_min_interval=0`（`feature.a.y()` 默认值）；`enable_user_hot_area_record` 按
      `P2()`、`safe_mode=!plus`、`enable_voice_recorder=enable_text_recommend`；
      `GroupSyncInfo.func_switch` 在 Plus 关闭时为 0；云搜索/云候选/云纠错/`enable_text_recommend`
      增加 `!N.F1()` 特殊键盘守卫（数字/电话/日期时间及邮箱/密码类 inputType），
      `APP` 更新 inputType 后重算。`enable_ask_ai`/`enable_text_poster`/`enable_copy_writing`/
      云改写/书影音/资源展示因 Gboard 无对应界面保持关闭；`enable_tags` 未复刻。
    - 微信客户端 `i0.OnCloudEngineResult` / `C0996a.f`（`utils/a.java`）在 4.0.2
      bytecode 中：空/全 consume 提前返回；`contentType` 非 `ProcessInput`/`MostLikely`
      直接返回本地列表；`ProcessInput`/`MostLikely` 走 cloud-only 分支，逐个云端候选设置
      `showIconInCandidateView = p.g(c) && Y0.a.w() && !c.m0()`（`new ArrayList(cloud)`，
      保留引擎返回的云端顺序），并返回 `alternative.a(dataList, hasMore, updateChangeInfos)`。
      `C0996a.f` 的复杂本地/云端合并与 `filterList` 分支在 `contentType` 判断之后不可达，
      但仍保留 `alternative.a` 的 `hasMore`/`changeInfos` 状态与 `p.b`（text+icon id）/
      `d.equals`（再加 candidateGenerateType）/`M0` 用户热词/`p.l` 等谓词。
    - `jinterop.c` 分开维护本地缓存 `g_local_cache` 与云端缓存 `g_cloud_cache`；`CandCache`
      保存微信 `candidate.d` 字段（`flag/most_likely_type/origin_kind/source/input_scene/
      cloud_service_version/iconId/genType/candidateType/isCloud/showIcon/isConsume`）。
      `cache_append_page` 按 `i0.g2` 过滤（`C0.filterSet` 重复普通 emoji、黑名单动态表情、
      空候选；`Paint.hasGlyph` 经 `NativeEngine.hasGlyph` 回调实现，对应 `Z0.a.u0` +
      `Z0$s` 的 `Paint(textSize=40f)`：`D0()` 为真时整串 `hasGlyph`，否则按字素簇近似
      逐簇检查；`N.a.E1()` 数字键盘纯数字过滤由 `APP` 第 5 个字段 `input_type` 推导，
      `TYPE_CLASS_NUMBER/PHONE/DATETIME` 时只保留 `TextUtils.isDigitsOnly` 候选；
      AI/自定义表情/自定义短语/替代词键盘模块本宿主未接入，相关 `g2` 条件按 false 处理），
      并把过滤结果用于首屏/`MORE` 按需续取（过滤后为空且未到迭代尾时继续拉一批）。
      `daemon_merge_cloud_input` 对齐可达分支：空/全 consume、`content_type != 1/2`
      本地透传、`content_type==1/2` cloud-only 输出；`CI` 传入 type 2->`c0.b`(1)、
      type 3->`c0.c`(2)，并保留本地首屏与后续 `MORE` 缓存。`daemon_fetch_more` 按
      `d.equals`（text+candidateGenerateType+icon id）追加本地新候选。联想/`MostLikely`
      路径的 `daemon_append_cloud_cands` 同样复用 `cache_append_page`（字段提取+g2 过滤）
      与 `d.equals` 判重，不再只按文本去重；`onCloudEngineResult type=3` 实测日志
      `cloud association pull type=3 raw=21 kept=21 filtered_g2=0`、
      `cloud association merge type=3 local=13 cloud=21 out=21 branch=most_likely`。
      分页对齐微信 `WxEngineMgr`：`B/T` 主输入首屏按 `T1(false)` 取一批
      （普通手机 10、大屏 16、硬件/替代词/大屏 T9 36）并保留 iterator；
      首屏候选更新后若已加载 <25，120ms 防抖后预取一个 `T1(true)` 批次
      （普通 26、大屏 20、硬件/替代词/大屏 T9 36），generation 变化或已有加载时取消/跳过。
      `MORE <n> [preFetch]` 每次只从 iterator 增量取一批，回复完整累计缓存。
      `WeTypeKernel` 仅 hook Gboard `PageableCandidatesHolderView` 的
      `onVisibilityChanged` 与父类 `eve.dl`：更多候选区显示且已加载 <25 时只拉一个普通
      批次（`prefetch=false`）；翻页时比较 `eve.c` 确认真实页码变化，仅当 `page>0`、
      `page>lastPagePrefetch` 且已加载 <(page+2)*pageSize 时请求一个预取批次；
      追加后 holder `k(List)` 引起的无变化 `dl` 重入不会重复触发；不 hook `C()` 与原始触摸事件。
      新候选通过 holder `k(List)` 追加，不重置整页。候选安全上限统一为 10000
      （`jinterop.c MAX_CAND`、`WeTypeKernel MAX_LOADED_CANDIDATES`、
      `jni_bridge.c WETYPE_MAX_CAND`）；`cache_clear`/`cid_copies_clear` 只遍历已用数量。
      云端候选按每批 32 拉取（`candidate_get_n(..., 32)`），`daemon_reply_cands`
      使用单缓冲区一次写出，bridge 读取缓冲提升至 4 MiB 以容纳大候选列表。
      动态表情 g2 条件由 `HOST` 命令下发宿主状态：`customPhrase`/`requestAi`/
      `customEmoji` 对应 `t.a.u()`/`ai.h.a.x()`/`customemoji.b.a.y()`，当前 Gboard
      宿主未实现对应界面时保持 false，但引擎侧逻辑与微信一致（任一为真即过滤动态表情，
      黑名单条件始终生效）；`alternativeWordsKeyboard`/`hardwareKeyboard`/`largeScreen`
      用于分页批次。`Z0.a.u0` 的 `BreakIterator` 字素切分用组合符/变体选择符/肤色/ZWJ
      近似。
- **云候选 source 边界**：WeType `Candidate.source` 是 `cloud_source` 上报 ID
  （`report/E.java:9767`），客户端云候选判定为 `isCloudCandidate || kind == 65533 ||
  kind == 65531`（`candidate/C1797p.java:219`），`C1785d.e` 用
  `U0(C1797p.g(c))` 反推；Gboard 的 `nativeGetCandidateDataSourceMask` 只进入
  metrics proto（`ouu.d` → `auut.c`），两者不是同一枚举，无法做无损映射。
- 回归：设备A 启动 `WeType kernel ready`；`dumpsys input_method` 显示测试输入框
  `imeOptions=0x40000006`（`IME_FLAG_NO_ENTER_ACTION | IME_ACTION_DONE`），按
  `l1.t()`/`WxHldService.n()` 语义 `return_key_type` 应为 0，实测
  `session_profile app="com.example.testime" scene=0 return_key_type=0 hint=0`；
  无该标志的 Settings 搜索框（action SEARCH）此前实测
  `app="com.android.settings.intelligence" scene=0 return_key_type=6 hint=9`。


## 15. 加权输入路径穷举、most_likely_type 实测与遗留审计收尾（2026-12-15 第九轮）

- **加权/打分输入路径穷举（确认无可用接口）**：
  - `WxhldApi` 全部 native 声明中，带 `float[]`/`score` 的只有
    `reset_wevis_device_score_info(WevisDeviceScoreInfo)`（设备性能分，不是输入）。
    其余携带 `byte[]` 的输入类接口只有：
    `process_input(session, str, byte[])`、`drop_last(session, n, byte[])`、
    `select_candidate(session, text, id, suffix, aux, DisplayCandidates[], last)`、
    `pre_select_candidate(...)`（客户端源码中无调用）、
    `session_set_syllable_hint(session, id, len, syllable, aux)`、
    `add/remove_word_to_user_block_list`、`delete_user_history`、`set_fl_skey`。
  - `auxiliaryData` 统一来自 `WxImeUtil.U(index, timestampMs)` →
    `AuxiliaryData{x:int32,y:int32,timestampMs:int64}` 的 16 字节（`P/Q/Serialize`），
    `select_candidate` 传 `U(candidateIndex, elapsedRealtime)`，
    `process_input` 传 `S(keyParam)`（同一 `AuxiliaryData(x,y,timestamp)`）；
    没有 token/score 字段。
  - `set_keyboard_layout(session, KeyBoardItem[], KeyBoardItem[], int)` 的
    `KeyBoardItem` 只有 `x_left/x_right/y_bottom/y_top` 四个 int（键位矩形），
    不是打分输入。
  - `session_set_bool_option(session, option, boolean)` 的 option 是
    `SessionConfig.SessionOption`（emoji/云联想等开关），无 token/score 入口。
  - 结论：WeType 不存在“带分数多 token”输入路径；Gboard 手势的
    `ScoredInput[]+float[]` 无法端到端传入，保留 normalized token 串路径是唯一可行实现。
- **`Candidate.most_likely_type` 实测**：
  - 探针直接打印引擎候选对象字段（`candidate fields`）确认对象里确实有
    `most_likely_type` 字段（n=12 字段列表中包含），但本地候选（含长输入
    `zhongguorenminyinhang` 的整句候选 `中国人民银行` cover=21）实测全部为 0：
    `mlt=[0,0,0,0]`、`cand#0 mlt=0 kind=128 cover=1 ...`。
  - 微信客户端选择路径 `key/d.java R() → K(CommitSelf) → i0.s2 →
    C2055y0 → C3174q.n0(mCandidateList)` 就是 `list.get(0)`，从不读
    `most_likely_type`。因此删除上轮加入的 `WHOLE_SEQ(11)/LOCAL_LONG_WHOLE(32)`
    分支及 `@M:` 协议/`EngineBatch.mostLikelyTypes` 字段，空格/标点固定取首候选，
    与客户端逐行一致。
- **遗留审计项收尾**：
  - `isNewComposition` 守卫复核：旧审计指出的 `showAssociation(batch, "")` 自禁用
    调用已不存在（`showAssociation` 现只接收 `EngineBatch`）；守卫语义为
    “异步选词/联想返回时若 `lastReading` 已变化则丢弃”，仅用于 Gboard 原生
    commit 漏斗，逻辑有效。
  - 死代码复核：`jinterop.c` 的 `OPT tokens`/`SelectionSnapshot`/`g_cache_gen`/
    `R`/`HK`、`WeTypeKernel.lastRenderedCandidates` 均已不存在；
    `DexKitCache.findMethod` 无调用，已删除。
- 回归（设备A）：启动 `WeType kernel ready`；`zhongguorenminyinhang` + 空格
  提交 `中国人民银行 (index=0)`；`nihaoshijie` + 空格提交 `你好世界 (index=0)`；
  9 键 `6`/`4` → `input=o`/`input=ni`；物理键盘 `1/2/3/0` → `1230`。


## 16. 左侧音节提示与删除键卡顿的根源修复（2026-12-15 第十轮）

- **左侧音节选择偶发延迟（实测 905ms）**：
  - 现象复现：输入 `ceshi` 展开候选页选左侧音节 `sui`/`b`/`f`，日志
    `engine command SYL 2 took 905ms`，bridge `wait_cand took 900 ms exact=0`。
  - 根因：`session_set_syllable_hint` 会改写引擎当前 pending input（例如
    `ceshi` → `cesui` / `feshi` / T9 下 `beshi`），而 harness `SYL` 仍用
    `daemon_wait_cand(sent, 900, ...)` 去精确匹配**旧的**已送按键串 `sent`；
    事件输入永远不等于旧 `sent`，每次提示都等满 900ms 超时才返回。
  - 修复：`SYL` 在 `daemon_drop_events` 后改用 `daemon_wait_first(900)` 等当前
    会话首个新事件，并用事件带回的 `g_last_input` 重同步 `sent`
    （`resync_sent`：26 键用字母串；T9 用 `t9_digit_for` 把字母反查回按键组数字串）。
  - Kotlin `hintSyllableIndex` 同步引擎权威输入：26 键把 `shellFed`/`shellBuffer`
    的字母替换为 `hinted.input`（`replaceShellFedLetters`，保留显示分隔符）。
    修复前 `shellFed` 仍是旧串，后续按键 `B` 与引擎新输入不匹配会再等满 2500ms。
- **T9 模式 sent 表示不一致**：`DL`/`SYL` 的事件输入是拼音字母，而 T9 的 `sent`
  是数字串；新增 `t9_mode` 状态（`T` 置 1、`B/L`/`C` 置 0），所有事件重同步
  都走 `resync_sent`，避免 T9 后续 `T`/`B` 匹配失败等 2500ms。
- **提示与删除并发竞态**：
  - 现象：选中左侧音节后立刻按删除，可能丢弃提示结果或状态错位导致后续删除/输入
    卡顿。
  - 根因：`backspaceShell` 在点击时于主线程提前捕获 `beforeFed` 并递增
    `shellGeneration`，使仍在 `feedExecutor` 中的 `SYL` 返回结果因 `gen` 变化被丢弃；
    且捕获的是提示前的旧状态。
  - 修复：`backspaceShell` 把状态快照（`beforeFed`/`lastSegment`/`gen`）放进
    `feedExecutor` 任务里再 `mainHandler.post` 执行（main 队列 FIFO，保证排在
    前面 feed 任务的提示状态更新之后），再调用 `drop_last`。
  - `drop_last` 回包若与旧状态不同（提示撤销导致拼写/长度变化），按事件
    `input` 重同步 `shellFed`/`shellBuffer`（T9 经 `t9DigitsOf` 映射回数字串），
    不再出现 `backspace state mismatch` 卡死。
- 实测（设备A，修复后）：
  - 26 键 `ceshi` 选左侧 `f`：`syllable hint ... found=1 input="feshi"`，
    日志时间戳 22:01:37.767 → 37.828（约 61ms，无 900ms 警告）。
  - 提示后输入 `a`：`input batch chars=1 ... exact=1`，wait_cand 48ms；删除回
    `feshi`，再删按提示撤销回 `ceshi`（`state resynced via drop_last input=ceshi`）。
  - 提示后立刻删除（同一 `adb shell` 连发 tap+keyevent）：提示 38.120 应用，
    删除 38.176 完成并 `state resynced`（约 56ms）。
  - T9 `23744` → 展开选左侧 `b`：`syllable hint ... input="beshi"`，约 42ms；
    提示后立刻删除 `drop_last ... input="ceshi"` 约 235ms（含 adb 200ms 间隔）；
    提示后继续按 `4`：`t9 input=4 ... wait_cand 19-22ms exact=1`。
  - 回归：`zhongguorenminyinhang` + 空格 → `中国人民银行`；`ceshichangju`
    选「测试」+ 空格 → `测试长句`；9 键 `64` → `ni` → 删除 `m`；
    物理 `1/2/3/0` → `1230`。


## 17. 长串输入「引擎卡死」：PendingInsertion 被误拼进输入串（2026-12-15 第十一轮）

- **现象**：26 键输入 `xeshotoziscjaohidhouwufeshohoufepibyinhiuzhrng`
  （用户截图长串）后键盘像卡死：`engine command B i took 2505ms`，随后
  `B d/h/o/u/w/...` 每次按键都等满 2505ms，输入/删除严重积压。
- **桥接证据**（修复前 设备A）：
  ```
  [daemon] candidate event input="xeshotoziscjaohai" known=1
           sent="xeshotoziscjaohi" (not current)
  [daemon] wait_cand took 2500 ms exact=0 skipped=0 found=1
  ```
  且抓到引擎写入的 pending 字段：
  ```
  PendingExactlyMatch.match = "h"
  PendingInsertion.insertion = "a"   （类型 3）
  PendingExactlyMatch.match = "i"
  ```
  引擎在输入到 `...ohi` 时产生动态纠错插入（`hi`→`hai`），
  `PendingInputV2.pendingInputs` 带出 `PendingInsertion`；此后每个候选事件都
  多出该字符，`daemon_wait_cand(sent)` 的精确匹配永久失败。
- **根因**：`jinterop.c` 的 `pending_input_field` / `capture_pending_input`
  把 `PendingInsertion.insertion` 也拼进了可见输入串。官方微信客户端
  `e1.h(PendingInput[])`（engineProcessText）与 `e1.i`（文本/坐标构建）只
  拼接类型 0/1/2/4(`from`)/5(`left`)，类型 3 只记录位置、**不追加文本**
  （`e1.c` 的 `c()` 调试串才有 `+insertion+`）。多出的字符使 harness
  永远匹配不上已送按键，每个 `B` 吃满 2500ms 超时，`feedExecutor` 串行
  积压造成「引擎卡死」假象；同时 `g_pi_cov` 多计字符也会使 `cover_input_len`
  坐标换算偏移。
- **修复**：`pending_input_field` 与 `capture_pending_input` 均不再处理
  `PendingInsertion`，与官方 `e1.h`/`e1.i` 对齐（分隔符仍保留用于坐标换算）。
- **实测（设备A，修复后）**：
  - 长串 46 字符 `input text` 耗时 138ms，46 批全部 `exact=1`、`wait_cand`
    20–30ms，无 2500ms 警告；候选 `covers=[46, 46, 4, 4]`，长串后删除立即
    变为 45 字符并刷新候选。
  - 插入触发前缀 `xeshotoziscjaohi`（16 字符）候选 `covers=[16, 4, 4, 4]`，
    cover 坐标换算正确。
  - 回归：26 键 `ceshi` 展开选左音节 `f` → `feshi` 候选，退格回 `ceshi`
    （`state resynced`）；9 键 `23744` → `ceshi`、`44` → `h`/`hh`
    （`t9 input=4` 4–13ms exact=1）。

## 18. 大写字母被当成小写拼音（2026-12-15 第十二轮）

- **现象**：26 键先点 Shift/大写锁定，再按字母，输入仍进入拼音候选
  （`WeType shell candidates 40 input=a words=[啊, ...]`），大写字母被报成错误拼音。
- **反编译依据**：
  - Gboard 18.8.4 `AbstractHmmPinyinDecodeProcessor.n(agmc)` 显式排除
    `Character.isUpperCase(agmc.f.charAt(0))`；
  - `defpackage/leu.java` 的 `leu.a` 只识别 `[a-z]`，`leu.b` 识别 `[a-zA-Z]`，
    大写字母不属于拼音解码输入。
- **根因**：`WeTypeKernel.dispatchShellKeyInner` 把所有 `KEYCODE_A..KEYCODE_Z`
  交给 `appendShellKey`，后者用 `softKey.text?.lowercase()` 转成小写喂给
  WeType 引擎；大写字母从未按字面文本上屏。
- **修复**：
  - 在普通字母分支前新增大写分支：`KEYCODE_A..KEYCODE_Z` 且文本首字符为
    `'A'..'Z'` 时，`postAfterFeeds` 内若有待提交组合先 `commitShell(true)`，
    再 `commitText(text, 1)` 插入字面大写字符，清理联想与本地状态；无组合时
    捕获输入上下文并投递 `setInputContext`。
  - 组合提交后重新捕获 `pendingCommitContext`（包含刚插入的大写字符），使后续
    引擎 select/association 拿到正确光标上下文。
- **实测（设备A，最终 APK `20261215231923`）**：
  - 空组合 Shift+A：EditText `A`，日志仅 `input context before=1`，无
    `shell candidates input=a`；随后按小写 `a` 恢复 `shell candidates input=a
    words=[啊, 阿, 哎, 吖]`（EditText 保持 `A` 为组合态），Shift 自动复位。
  - Shift+A、Shift+A、小写 `a`：EditText `AA`，随后候选 `input=a`；空格提交
    组合得到 `A啊`；联想显示时 Shift+A 输出 `A啊A` 且日志 `associations hidden`。
  - 组合 `a` 存在时物理键盘输入大写 `B`：先提交 `啊` 再插入 `B`，日志两次
    `input context`（`before=1` → 插入后 `before=2`）、`shell committed 啊`，
    EditText `啊B`。
  - 回归：26 键 `ceshi` → `input=ceshi covers=[5]`，退格 → `input=cesh`；
    9 键 `23744` 预测串 `a→ce→ces→cesh→ceshi`，退格回 `cesh`；46 字符长串
    46 批全 `exact=1`（`wait_cand` 23–28ms），无 2500ms 警告，
    `covers=[46, 46, 4, 4]`。

## 19. 候选翻页错乱：只重置顶部候选条，未重置翻页候选容器（2026-12-16 第十三轮）

- **现象**：候选词翻页（展开更多候选后的分页）在选过一次侧边音节后内容不对：
  分页里混入旧输入/旧候选，新候选追加在后面。
- **反编译依据**：
  - Gboard 18.8.4 `defpackage/afgh.java` 的
    `f(List, aegz, boolean)`（DualCandidatesViewController）是**追加**语义：
    固定顶部候选条 `FixedSizeCandidatesHolderView.j(list)` 取走可见前缀，剩余
    候选通过 `afjo.k(list)` 交给 `PageableCandidatesHolderView`；
  - `PageableCandidatesHolderView.k(List)` 直接 `this.m.addAll(list)`，不会清空
    旧分页；清空分页的 `annp.l()`（`PageableCandidatesHolderView.l()`）才重置
    `m`、分页索引 `r` 与当前页。
- **根因**：`WeTypeKernel` 的候选视图 hook 只通过 `candidateViewHolderInfo`
  找到第一个持有者字段（顶部固定条 `e`/`anmw`）并在 `asyncList` 更新前调用其
  `l()`；可翻页的更多候选持有者字段（`t`/`afjo` → `PageableCandidatesHolderView`）
  从未重置。每次按键刷新、音节 hint、云刷新都只清顶栏，然后把剩余 34+ 条再次
  追加到旧分页尾部。
- **实测（设备A，临时埋点对比）**：
  - 修复前 `ceshi` 展开后选侧边音节 `f`：hint 刷新日志
    `DBG candidate view before list=40 more=68 sample=[昂, 安, 按, ...]`（旧串
    残留），继续追加会到 103；
  - 修复后 hint 刷新 `more=34 → afterReset=0`（只剩当前 `ceshi` 溢出），后续
    退格撤销 hint 的刷新 `more=35 → afterReset=0`（只剩 hint 结果溢出）。
- **修复**：`candidateViewHolderInfo` 收集控制器中所有满足「非静态接口字段且接口
  暴露 `List j(List)`」的持有者字段（顶部条 + 可翻页候选容器），共享同一
  `annp.l()` 重置方法；在 `list === asyncList` 的新候选推送前对全部持有者调用
  `l()`，再交给 `DualCandidatesViewController.f()` 追加。覆盖按键刷新、音节
  hint、云刷新、联想显示/清空。
- **回归（设备A，最终 APK `20261216011136`）**：
  - 26 键 `ceshi` → 展开 → 选侧边 `f` → `input=feshi words=[反而是, 发, 放, 分]`；
  - 9 键 `23744` → 展开 → 选侧边 `b` → `input=beshi words=[不饿是, 吧, 不, 把]`；
  - 无崩溃，已 `install -r` 至 设备A 与 设备B。


## 20. 云端管理页面与引擎常用语读写桥接（2026-12-16 第十四轮）

- **页面结构**：新增 `activity/pages` 下独立页面并由 `Main.kt` 路由状态切换，
  `SPWeChatIdentity` 提供「关联设备 / 常用语 / 语音个人词典」入口（返回键由
  `BackHandler` 处理）；首页已移除「与微信配对」按钮及配对弹窗，未配对/被移出
  时统一在「关联设备」页输入匹配码完成关联。旧 `DeviceGroupDialog.kt` 已删除。
- **设备组协议**（`WeChatPairing`，复用微信 `4814` 加密通道）：
  - `GetGroupInfo` (4814/34)：`group=1`、`errCode=2`、`deviceRemarkName=3`；
    `GroupInfo{groupId=1,list=2,clipboardMsg=3,userHotWords=4,funcSwitch=5}`，
    `BoundInfo{uin=1,deviceInfo=2}`，
    `GroupDeviceInfo{name=1,platform=2,bindTime=3,clientVersion=4,supportFileTransfer=5,deviceOriginName=6}`。
    官方客户端不检查 `GetGroupInfoRsp.err_code`，只要无 `group` 或 `groupId==0`
    就按空设备组处理（`group/c.java` 的 `onTaskEnd` 覆盖空 `GroupInfo`；
    设备A 被移出后服务端实际返回 `err_code=10020` 且无 `group`，旧实现误报错）。
    现在无 group / `groupId==0` 均进入「当前设备已不在设备组中」状态，
    `mapError` 中 `10013/10020` 也映射为不在设备组；后端列表缺少本机时按官方
    RN 逻辑用本机名称/备注合成「本机」行。被移出只清本机设备组状态，不删除
    `wechat_identity` 中的 uin/密钥/device_code。`groupId==0` 时官方仍显示
    本机行与「查看匹配码」（`GetMatchCode` 4814/30 只依赖本机 uin/密钥/设备信息，
    不依赖 groupId；仅同步开关因 `hasBoundDevice=false` 禁用），模块同样在
    不在设备组/被移出状态保留「本机匹配码」卡片并允许生成/取消。
  - `UpdateDeviceInfo` (4814/79)：`deviceRemarkNames=3`，
    `DeviceRemarkName{uin=1,deviceRemarkName=2}`，响应 `errCode=1`；本机与组内
    其他设备共用同一路径（实测本机改名后 `GroupDeviceInfo.name` 更新、
    `deviceOriginName` 保留原设备名）。
  - `Unbind` (4814/35)：`UnbindReq{uin=1(本机),platform=2(本机平台=1),unbindUin=3(目标)}`，
    `UnbindRsp` 空消息；UI 仅对本机以外的设备显示「解除」并二次确认
    （实现，按用户要求不实测删除）。
  - 匹配码沿用 `4814/30/31/32/33/38/40`：页面生成/取消、`DeviceGroupSync`
    轮询确认、以及输入另一台设备匹配码用已有身份重新 `pair` 关联。
- **个人词库协议**（`4814/94/92/93/99`）：
  - `SyncUserWordRsp`：`errCode=1`、`userAddWords=2`、`nlpsvrWords=3`、
    `userWordMaxCapacity=4`；`UserWordV2{word=1,wordOrig=2,freq=3,lastUpdateTs=5,syllable=6,firstAddTs=7}`。
  - `AddUserWordReq/DelUserWordReq{words=1}`、`UpdateUserWordReq{oldWord=1,newWord=2}`，
    响应均为 `errCode=1`。
  - 列表合并手动（`userAddWords`）与自动（`nlpsvrWords`）来源，按首现词去重、
    保留来源并按最近添加时间倒序；容量为空时回退 700。UI 对齐官方 RN：
    单字词上限 20 字、容量上限、重复校验、删除确认文案与来源标记。
- **常用语读写桥接**（模块 App ↔ Gboard 进程内引擎）：
  - `WeTypeKernel` 的 snapshot Receiver 扩展为带 `token` + `request_id` +
    `action` + `payload` 的请求/应答广播（`EngineBridge` 封装在
    `utils/EngineBridge.kt`），复用原 `SNAPSHOT_REQUEST/REPLY` 动作名；支持
    `hotwords_list`（分页 offset/limit）、`hotwords_set`、`hotwords_delete`
    及旧 `snapshot` 兼容响应；新增 `group_sync` 动作，页面刷新得到设备组/空组
    时把 `groupId/funcSwitch/hotWordVersion` 推回 Gboard 进程（空组推 0）。
  - `EngineDaemon` 新增 `hotWordsPage` / `allHotWords` / `setHotWord`；
    `setGroupSync` 允许 `groupId<=0` 发送 `GROUP 0,0,0` 清除旧组并缓存待引擎
    就绪后重放（`jinterop.c` 将 `gid<=0` 置 `info_unknown=1`）；启动时
    `WeTypeKernel` 用同一 `fetchGroupInfo` 同步，被移出后不再保留旧组。
    `jinterop.c` 的 `HOTW` 响应改为 UTF-8 十六进制字段
    `kind,flag,id,key,words,file_path,thumb`（避免换行/逗号破坏协议），新增
    `HOTWSET kind flag id key words` 命令（`words=NULL` 表示删除），直接调用
    `get_user_hot_word_by_rank` / `set_user_hot_word`。
  - 置顶/取消置顶提交同一条记录 `flag=1/0`；编辑保留原 `id/key/kind/flag`；
    删除提交 `id/key` + `words=null`（官方 `i0.q5` 路径）；新增留空输入码由
    引擎自动生成（实测英文词 `AutoKeyWord` 生成 `aut`）。
  - UI 校验：常用语非空、内容上限 2000 字、数量上限 1000 条、同文重复、
    自定义输入码 2–8 字并转小写；沿用官方提示语（首 3 字/拼音首字母提示、
    最多添加等）。引擎未就绪显示离线错误并可重试。
- **实测（设备A，最终 APK `20261216022027`）**：
  - 设备组页面加载全部 5 台设备（本机 + 4 台其他设备），本机改名
    `TestDeviceName` 成功回显并保留原设备名，随后恢复原名；
    「查看匹配码」生成六位码与倒计时正常；关联弹窗正常。
  - 个人词典：读取服务器词库（`VID` 自动来源，容量 700）；新增
    `TestWordXYZ` 后计数 `2 / 700`、来源为手动；重复新增提示「该词已存在」；
    编辑为 `TestWordABC` 成功；删除恢复为 `1 / 700`；超过 20 字提示
    「输入字数超过限制」。
  - 常用语：读取 3 条现有常用语（`mrf/qqq/zss`）；新增自定义输入码
    `tpabc` 与自动输入码 `aut` 成功；编辑内容保留置顶状态；置顶/取消置顶
    切换正确；删除成功；空内容、重复内容、空输入码/短输入码校验路径生效。


## 21. 音节 hint 后短选吞字修复（2026-12-16）

- **现象**：26 键输入 `ceshiyix` → 展开候选页 → 依次点左侧音节 `ce / shi / yi / x`
  → 选「测试」→ 选「一」，后面的 `x` 被吞（直接提交「测试一」）。
- **根因**：有 syllable hint 时选中「测试」后，引擎把已转换中文与剩余待选拼音
  合并在同一个 `PendingSelectedText.text` 中，事件为 `"测试yi'x"`（无 hint 时
  则是分开的 `PendingSelectedText("测试")` + `PendingExactlyMatch("yi")` +
  `PendingExactlyMatch("x")`）。`jinterop.c` 的 `pending_input_field` 原先只要
  字符串含非 ASCII 就整段跳过，导致 `g_pi_cov` 变空；`cover_from_internal`
  在空 internal 下把 `raw_cover >= total_letters` 一律算成覆盖全部剩余字母
  （该事件 raw cover：`一下`=5、`一`=3，total=3），于是「一」被算成
  cover=3 而不是 2，整段被提交。
- **修复**：`pending_input_field` 累积 `g_pi_cov` 时按字符过滤非 ASCII，保留
  混合字符串中的拼音与 hint 分隔符（`"测试yi'x"` → `"yi'x"`），仍排除中文
  已转换段。该事件 `yi'x` 长度 4，raw=5 截断后覆盖全部 3 个字母（一下），
  raw=3 得到 `yi'` 中 2 个字母（一），保留 `x`。
- **实测（设备A，APK `20261216115356`）**：
  - 按复现步骤操作，选「一」后组合条显示 `测试一 x`，日志
    `WeType shell candidates 40 input=x words=[想, 先, 小, 洗] covers=[1, 1, 1, 1]`，
    `x` 不再被吞；
  - 无 hint 的 `ceshiyix` → 「测试」→ 短选单字同样保留 `x`，回归正常。


## 22. 联想条可见时删除键只隐藏联想、不删除文本（2026-12-16）

> 注：本节为当轮记录；后续需求已调整为“无拼音且联想条可见时删除键先清空联想并恢复 Gboard 工具栏、不删除文本”，见第 28 节。

- **现象**：提交「测试」后联想条显示「一下/消息/…」，按一次删除键输入框文本
  仍是「测试」，只是联想条被隐藏；再按一次才删掉「试」。
- **对比依据**：
  - 官方微信输入法 4.0.2 反编译：`plugin/hld/delete/c.java` 的 `DeleteHandle`
    在无待选输入时按 `deleteTargetType = 2`（`DELETE_TYPE_EDIT_TEXT`）交给
    `key/d.java` 的 `z()` → `m()` 删除编辑框文本；联想候选只是提交后的候选
    展示，不参与删除键消费。设备A 真机对照：官方输入法提交「测试」+ 联想条
    可见，按一次删除即得到「测」。
  - Gboard 原生（关闭内核开关）同样一次删除即「测试」→「测」，候选区清空。
- **根因**：`WeTypeKernel.dispatchShellKeyInner` 的 `KEYCODE_DEL` 分支在
  `associationVisible` 时调用 `clearAssociations()` 后直接返回 `true`，把删除键
  消费掉，导致第一次只隐藏联想。
- **修复**：无组合时不再消费删除键——若 `associationVisible`，清本地
  `associationIndices`/`associationVisible` 并在主线程 `clearAssociations()`，
  然后返回 `false` 让 Gboard 原生删除编辑器文本；有组合时仍走
  `backspaceShell()` → 官方 `drop_last` 撤销已选段/hint/字母。
- **实测（设备A，APK `20261216121700`）**：
  - 26 键 `ceshi` + 空格提交「测试」出现 20 项联想，按一次删除 → EditText
    「测」、候选条清空（日志 `associations hidden`），与 Gboard 原生/官方一致；
  - 回归：`ceshi` 组合删除 → `cesh`；`ceshiyix` 选「测试」后删除 → 撤销已选段
    恢复 `ce shi yi x` 与 `ceshiyix` 候选（`segment undone via drop_last`）；
  - 新 APK 已安装至 设备A（内核开关已恢复 ON）与 设备B（`install -r`）。


## 23. 部分选词后组合条中文与拼音间距过大（2026-12-16）

- **现象**：输入 `ceshiyixia` 选择部分候选「测试」后，左上角组合条显示
  `测试       yi xia`，已选中文与剩余拼音之间有约 7 个空格的空白；Gboard
  原生同场景显示 `测试yi xia`（中文与拼音直接相连）。
- **根因**：harness `capture_pending_input()` 把 `PendingInput[]` 各段用空格
  连接（已选 `PendingSelectedText("测试")` + 剩余 `yi`/`xia` → `"测试 yi xia"`）；
  `daemon_fetch_cands()` 生成 `@P:` 时把非字母字节统一替换为空格，中文
  UTF-8 6 个字节变成 6 个空格再加分隔空格，形成 7 个前导空格。
  Kotlin `pendingDisplay()` 的 26 键分支用 `pinyin.replace(" ", "")`
  与剩余 `shellBuffer`（`yixia`）比较仍相等，于是返回带前导空格的 `@P`；
  `shellDisplay()` 又在已选段与 pending 之间插入一个空格，空白进一步放大。
- **修复**：
  - `jinterop.c` 生成 `@P` 时跳过非 ASCII 字节（中文已选段不进入剩余拼音），
    仅保留 ASCII 字母并把分隔符折叠成单个空格、去除首尾空格；清理后为空时
    不覆盖候选自身的音节串。
  - `WeTypeKernel.shellDisplay()` 已选段与剩余拼音直接拼接（保留空串分支），
    对齐 Gboard 原生已转换段显示。
- **实测（设备A，APK `20261216125150`）**：
  - `ceshiyixia` → 选「测试」，组合条显示 `测试yi xia`（与 Gboard 原生一致，
    中文与拼音无额外空白）；
  - 退格撤销已选段恢复 `ce shi yi xia`，候选恢复 `测试一下/测试仪/测试/侧室`；
  - 普通整串 `ce shi yi xia` 候选与拼音分隔正常。


## 24. 9 键分词键无效（2026-12-16）

- **现象**：9 键组合中输入 T9 数字后点 `'词`（分词键），组合条无任何变化；
  26 键同键会显示 `'`。Gboard 原生 9 键在 `23744` 后点分词键显示
  `ce shi'`，继续输入 `23` 显示 `ce shi' ce`。
- **根因**：分词键分支把 `'` 追加到 `shellBuffer`，但 9 键 `pendingDisplay()`
  直接返回引擎预测拼音 `batch.pinyin`（`ce shi`），完全忽略 `shellBuffer`
  中的显示分隔符，所以 `'` 不可见；退格时又会先本地删除该分隔符，表现为按键
  无效果。
- **修复**：新增 `insertT9Separators()`：统计 `shellBuffer` 每个 `'` 之前已送
  数字数，在引擎预测拼音（字母数与已送数字数对应）的相应字母位置插回 `'`
  （音节间显示为 `ce' shi`；末尾显示为 `ce shi'`）；多次分词与后续继续输入
  保持位置。退格仍先本地删除末尾 `'`，再经 `drop_last` 删除数字；该版仅解决
  显示层，引擎侧真正分词见第 25 节。
- **实测（设备A，APK `20261216134413`，9 键软键盘）**：
  - `23744` → `ce shi`，点分词键 → `ce shi'`；继续输入 `23` → `ce shi' ce`；
  - 干净输入 `23` → 分词 → `744` → `ce' shi`，候选仍为 `测试/不是/大师/大事`；
  - 连续退格时先删末尾 `'`（无 `drop_last` 日志）再删数字并刷新拼音候选。


## 25. 分词键真正送入引擎（2026-12-16）

- **现象**：第 24 节仅解决显示层分隔；引擎实际输入仍是连续字母/数字，
  26 键 `xi` + 分词 + `an` 仍按 `xian` 出「先」，9 键 `94` + 分词 + `26`
  也未按 `xi'an` 切分。
- **官方协议**：`key/d.R()` 对 `ToEngineSymbol` 调用 `i0.t4("'")`/`k5(9,true)`，
  核心是 `process_input` 发送 `"u " + "'"`；引擎 `PinyinV2Session` 将 `'`
  记录为 `PendingInputSeparator`，T9 与 26 键模式都按该边界重新切分。
- **修复**：
  - `PinyinEngine.separator()` / `EngineDaemon.separator()` → harness `SEP`；
    `jinterop.c` 发送 `process_input "u '"` 并等待与当前已送按键匹配的候选事件
    （T9 按按键组模式匹配）。`SEP` 分支移到 `S <rank>` 选词分支之前，修复
    `SEP` 被 `S` 前缀条件截获成 `S 0` 选首候选的问题。
  - `WeTypeKernel` 分词键改走引擎 `separator()`，组合显示仍保留 `'`；
    退格末尾 `'` 走 `drop_last(1)` 删除引擎分隔符后再本地移除 `'`。
- **实测（设备A，APK `20261216164008`）**：
  - 26 键硬件 `xi` + 分词 + `an`：组合条 `xi'an`，候选
    `西安/锡安/西岸/熙岸`，空格提交「西安」；
  - 9 键软键盘 `94` + 分词 + `26`：组合条 `zi' an`，候选
    `子安/西安/一按/一波`（双音节候选，无「先」）；
  - 退格：`xi'an` → `xi'a` → `xi'` → `xi`（`separator removed via drop_last`）
    → `x`；9 键先删末尾数字再删分隔符；
  - 回归：`ceshiyixia` 部分选「测试」组合条 `测试yi xia`，间距正常；
  - 新 APK 已 `install -r` 设备B。


## 26. 9/26 键统一分词显示（2026-12-16）

- **现象**：26 键组合条 `xi'an` 无空格，9 键为 `xi' an`（`'` 后多一个空格）。
- **根因**：9 键 `pendingDisplay()` 直接用引擎预测拼音（音节以空格分隔），
  `insertT9Separators()` 只在字母位置插入 `'`，保留原空格；26 键含 `'` 时
  因去空格比较不相等而回退 `shellBuffer` 原串，导致两种模式显示路径不同。
- **修复**：移除独立 T9 实现，`pendingDisplay()` 统一取得引擎拼音后调用共用
  `insertShellSeparators()`（26 键仍仅在引擎拼音去空格后与输入字母一致时采用，
  否则回退原始输入）。`insertShellSeparators()` 按 `'` 前已送按键数映射字母
  位置；边界已有音节空格时用 `'` 替换该空格，末尾分隔符直接追加，因此
  `xi an` → `xi'an`、`ce shi` → `ce'shi`、`ce shi'`。
- **实测（设备A，APK `20261216165625`）**：
  - 9 键 `94` + 分词 + `26`：组合条 `xi'an`，候选 `西安/子安/一波/一波三折`；
  - 26 键 `xi` + 分词 + `an`：组合条 `xi'an`，候选 `西安/锡安/西岸/熙岸`；
  - 9 键 `23` + 分词 + `744`：`ce'shi`；9 键 `23744` + 分词与 26 键
    `ceshi` + 分词均为 `ce shi'`；
  - 新 APK 已 `install -r` 设备B。


## 27. 云端联想结果并入联想条（2026-12-16）

- **现象**：本地联想条已正常显示，但引擎晚到的云端 MostLikely 结果被 harness 丢弃；
  官方微信输入法同一提交会在本地联想后追加/更新云端候选（包括表情联想）。
- **官方依据**：`i0.OnCloudEngineResult` → `C2015l` 读取 `new_iterator` 并按
  `CloudEngineResult.type/version` 交给 `C2413a.f` 与 `ImeCandidateView.updateCloudResult`
  合并；`type == 2` 为 ProcessInput，其余（本引擎实测 `type == 3`）为 MostLikely；
  `C2413a.f` 在 MostLikely 下保留本地可见前缀、按云端排序插入云端独有候选，
  并以 candidate.text/生成类型去重。
- **修复**：
  - `jinterop.c`：`onCloudEngineResult` 不再直接 `release_event`，而是按 session
    入 `CloudEvent` 队列（`it/sid/type/version`，容量 8），丢弃旧会话/溢出项；
    输入、分词、退格、选词、音节提示、重置会话与退出时清理陈旧 iterator。
    `A` 命令在等待本地联想后也会合并已到达的云端结果；新增 `CA` 命令读取
    晚到云端结果，按云端顺序重建联想候选缓存（云端去重在前，本地独有在后），
    保留每个候选的 id 以便点击仍走 `S <index>`。
  - `jni_bridge.c`/`NativeEngine`：新增 `gwt_cloud_event` → `onCloudEngineEvent()`；
    `PinyinEngine` 增加 `cloudEventSink`/`cloudAssociation()`，`EngineDaemon` 接入
    `CA` 与事件注册。
  - `WeTypeKernel`：`showAssociation()` 渲染后主动拉取云端结果，`onEngineCloudEvent`
    在联想条可见时刷新；用 `associationVisible`、`associationEpoch` 与
    `shellGeneration` 过滤陈旧结果，避免新输入后旧云联想覆盖候选条。
- **实测（设备A，APK `20261216212726`）**：
  - 新进程输入 `jintian` + 空格：本地联想 21 项先显示，随后云端事件 `type=3`
    到达，联想条更新为 28 项，首屏出现云端表情联想
    `ヾ(๑╹◡╹)ﾉ"`；点击该云端联想（index=3）成功上屏并继续下一轮联想；
  - 新进程输入 `ceshi` + 空格：本地联想 20 项先显示，云端结果到达后更新为
    27 项，首屏显示 `环境 / 的 / 一下 / ∠(ᐛ」∠)_ / 🤗`；点击 `一下`（index=2）
    正确上屏，后续云联想正常；
  - 所有候选（本地/云端）共用同一 `associationIndices` + `g_cid` 索引；
  - 设备A 已恢复搜狗默认输入法并清空 Test input；最终 APK 已构建为
    `GboardWeType-20261216212726.apk` 并以 `install -r` 安装到 设备B。


## 28. 联想条可见且无拼音时删除键先清空联想（2026-12-17）

- **需求**：任何情况下只要联想词存在且当前没有拼音组合（如上下文联想），
  按一次删除键应清空联想条、恢复显示 Gboard 工具栏，并且不删除文本框内容；
  再次按删除键才按 Gboard 原生删除文本。
- **实现**：
  - `WeTypeKernel.dispatchShellKeyInner` 的 `KEYCODE_DEL` 分支在无 shell 组合
    且 `associationVisible` 时，清空 `associationIndices`、
    `associationVisible=false` 并投递 `clearAssociations()`，返回 `true` 消费
    本次删除键；无联想时返回 `false` 交给 Gboard 删除文本。有拼音组合时仍走
    `backspaceShell()` → `drop_last`，不受影响。
  - 候选视图 hook 在空列表时不能只把 holder 设 `GONE`：Gboard
    `DualCandidatesViewController.f(emptyList)` 会直接 return，手动改
    visibility 会绕过 managed 视图切换，导致同级 `AccessPointsBar` 工具栏
    不恢复。改为调用 `DualCandidatesViewController.q()`，经
    `KeyboardViewController.hide` 隐藏候选并恢复工具栏；非空列表仍显式将
    holder 设为 `VISIBLE`。
- **实测（设备A，APK `20261217173502`）**：
  - `ceshi` + 空格提交「测试」显示联想条（27 项，含云端联想），按一次删除：
    文本框仍为「测试」，日志 `WeType associations hidden`，候选条清空并显示
    Gboard 工具栏（网格/贴纸/GIF/剪贴板/麦克风）；再按一次删除变为「测」；
  - `nihao` 候选条正常显示，空格提交「你号」后联想条更新为 12 项，删除一次
    清空联想并恢复工具栏、文本保持「测试你号」；
  - 设备A 已恢复搜狗默认输入法并清空 Test input；APK 已 `install -r` 至 设备B。


## 29. 切换语言/键盘时清除未提交拼音（2026-12-21）

- **现象**：输入一半拼音、尚未选择候选时，点击地球按钮切换语言或键盘，
  原组合拼音仍残留在编辑器中。
- **原因**：
  - Gboard 内部切换 subtype 只回调 `onCurrentInputMethodSubtypeChanged`，
    原 hook 仅更新 `subtypeLanguage`，没有清理自有组合状态；
  - 切换到其他输入法时，`onFinishInputView`/`onFinishInput` 虽会触发清理，
    但 Gboard 的 composing-text consumer 在文本变为空时不一定继续调用
    `InputConnection.setComposingText`，编辑器的 composing 区域可能保留；
  - 清理后 `lastReading` 也可能残留，切到英文后旧拼音串仍可能影响原生候选替换。
- **修复**：
  - `onCurrentInputMethodSubtypeChanged` 回调中调用 `onInputSessionEnded("subtypeChanged")`
    清空自有组合并重置引擎；
  - 增加 `InputMethodService.onWindowHidden` hook 作为切换输入法/隐藏键盘时的兜底；
  - `clearShellComposition()` 与 `resetShellEmpty()` 显式调用
    `InputConnection.setComposingText("", 1)` + `finishComposingText()`；
  - `clearLocalState()` 同步清空 `lastReading`；会话结束时若无组合也清理残留联想。
- **实测（设备A，APK `20261221004032`）**：
  - 中文 9 键组合中输入 `nihao`（组合条 `ni hao`）后点击地球按钮切到英文
    QWERTY：日志 `WeType leftover cleared on subtypeChanged`，组合条与编辑框
    中的 `ni hao` 均清除；
  - 中文拼音组合中输入 `nihao` 后切换输入法（Sogou）：日志
    `WeType leftover cleared on finishInputView`，切回 Gboard 后编辑框为空、
    `WeType input context reason=6 before=0`；
  - 回归 `ceshi` → 候选 `测试/侧室/策士/车是`，空格提交「测试」并显示联想 20→27 项正常；
  - 设备A 已恢复搜狗默认输入法并清空 Test input。


### 引擎网络（真实 libime_net + 统一 4.0.2 身份，2026-12-22 定稿）

- **已移除宿主网络桥**：删除 `net_stub.c` 与 `gwt_net_*`/`netComplete`/Kotlin
  `EngineDaemon` 网络任务实现；`libime_net.so` 使用官方 4.0.2 APK 提取的真实库。
  `EngineDaemon.networkLogin()` 发送 `NL <identity.device_code>`，harness 先
  `init_network` 再 `network_login`，走真实 `libime_net`/Cronet/WebSocket。
- **单一身份**：`WeChatPairing` 升级到 4.0.2（`PROTOCOL=402`、
  `VERSION=4.0.2.60201`、`Kb-SystemVersion=35`、`Kb-PackageType=3`、
  `Kb-Scene=1`），模块设备组/常用语/个人词典与引擎登录/同步共用同一
  `uin`/`device_code`/密钥。旧 3.5.4 身份在 Gboard 启动时自动注册新 4.0.2 身份，
  若属于设备组则走六位匹配码流程加入同一组，验证 groupId 一致后迁移。
- **身份持久化**：Gboard 进程把统一身份写入 guest `identity.json`；模块 UI
  进程通过 `IdentitySync` 用 root 读回并写回 remote pref `wechat_identity`，
  同时保留/补充 guest 文件，重启不再重复迁移。
- **真实登录异步**：登录结果晚于 `NL` 返回（日志 `Cronet network login result 0`），
  `WeTypeKernel` 在登录完成后才广播 `GROUP`，避免首次全量组同步丢失。
- **官方行为依据**：真实 `libime_net` 的 `/oauth_pubkey_v2` HTTP 400 `fail`
  是 field5 `InitInfo.uin` 与该身份 `device_code` 不匹配（并非 Cronet 坏掉）；
  4.0.2 统一身份下服务端同时接受引擎登录（field3=0）与 scene=1 的 `api_v2`。
  旧宿主网络桥已删除；当前仅保留 `WeTypePush` + 最小 `com.tencent.wetap.business` ABI，
  用于在 Gboard 进程内接收官方 wetap 推送。
- 详细 设备A/设备B 验证与升级重导流程见 `docs/history/PLAN.md` 文末「身份全部统一与移除宿主网络桥」。
