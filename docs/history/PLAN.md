> 注：本文历史记录中的 UIN、设备码、设备组 ID、匹配码等已替换为占位符；测试设备编号已泛化。

> 历史记录：本文保留开发过程、逆向结论与真机验证记录，部分版本/接口结论已过时；
> 当前架构与数据流见 `docs/ARCHITECTURE.md`，以代码和该文档为准。

# GboardWeType 计划与验证记录

## 架构

- 模块 App：只保留设置页和 Xposed remote preferences；**不运行引擎、不保后台**。
- Gboard 进程：hook 从模块 APK 解压引擎到 `app_wetype_engine_guest`，用
  `libgwt_engine.so`（fake-JNI harness）在本进程内通过 JNI + socketpair 运行
  daemon，加载微信 `libwxhld.so`，读取词库、建会话、处理按键、返回候选。
- `libandroi_.so`：假 `libandroid`，微信引擎的 `DT_NEEDED libandroid.so`
  在构建时被改写成它，避免依赖系统 AssetManager。
- Gboard hook：`WeTypeKernel` 保留 Gboard 输入链路，替换候选列表；
  当前拼音串来自 `AbstractHmmChineseDecodeProcessor.z()`。
- 云联想：使用官方 `libime_net.so` 真实网络栈；模块配对、设备组、词库、常用语与引擎共用同一个 4.0.2 身份（见文末「身份全部统一与移除宿主网络桥」）。开关 `enable_cloud_association` 通过 `CLOUD 0/1` 控制，关闭时零网络请求。

## 已验证（设备A，Android 15，x86_64 + arm64 转译）

### 引擎宿主

- 使用微信输入法 4.0.2 官方 APK 的 arm64 引擎库；`libwxhld.so` 需打两个补丁：
  - `scan_signature` 入口写 `ret`（0x22b33dc）。
  - fake appender 补丁（0x1f52700，cave 0x5d0b00，返回 0x1f5271c）。
  - 3.5.4 的对应地址保留在 `ENGINE_SPECS`（0x21c0884 / 0x1e650a0 / 0x59d08c）。
  - 升级后同步 `EngineGuest.PAYLOAD_VERSION`（现为 `wetype-4.0.2-v3`），
    强制设备重新解压引擎载荷。
- 在 Android 上必须提供 `libandroid.so` 的 fake `AAssetManager`，否则
  `config_dict` 在 `AAssetManager_fromJava` 崩溃。
- harness 的 `cls_name` 不能拒绝低于 4 GB 的指针；houdini 下 token 地址可能
  在低地址，否则所有候选文本解析为空。
- 词库全部加载（含 `hp_base.bin`），`config_dict -> 1`，`create_session -> 1`。
- 进程内启动 ~1.5 s，加载词库 ~0.4 s；输入 `nihao` 返回 40 个候选。
- libs 改为未压缩（`useLegacyPackaging = false`），DexKit 直接
  `System.loadLibrary("dexkit")`，已去掉路径兜底并验证 hook 初始化成功。
- 引擎搬进 Gboard 进程后不再需要模块后台/前台通知；实测 Gboard 进程内
  `libwxhld` 映射 3 个，模块 App 进程不存在，候选仍正常。
- 原生引擎的 stop→start 手动重启在 houdini 下会让 Gboard 进程崩溃
  （`Shutdown thread` SIGSEGV），因此不提供手动重启，只保留启动失败后的
  30 s 自动重试；设置页的“重启引擎”按钮仅提示强制停止 Gboard。
- 进程内 daemon 的 `cmd_fill()` 曾把“是否有下一条命令”的 `poll` 指向 fd 0
  （进程内是 `/dev/null`，永远可读），随后阻塞在命令 socket 上接收不到数据：
  首键要等到客户端超时发 `Q` 才被放行（30 s / 180 s / 300 s 与超时完全吻合）。
  改为 poll 同一个命令 socket 后，单键约 100 ms。

### Gboard 26 键

- hook `OutputProcessor.cx`（B=9）替换候选列表。
- `nihao` → `你好 | 👋 | 你号 | 你要 | 拟好 | 你还`。
- 点击“不还”上屏成功，日志 `WeType committed 不还 (index=0)`，引擎返回 `OK`。

### Gboard 9 键

- 设置 Gboard 中文为“9 键”后，hook 通过解码器类名区分布局：
  `HmmPinyinT9DecodeProcessor`（9 键）/ `HmmPinyinQwertyDecodeProcessor`（26 键）。
- 9 键时使用引擎原生 T9：新会话设 `keyboard_type=1`，每按一个键送对应的
  字母组（`mno`/`ghi`/`abc`…），由引擎完成数字串消歧。实测
  `64426` → `你好 | 你号 | 👋 | 你喊 | 你敢 | 你搞`，上屏与联想正常。
- 26 键仍送字母（`keyboard_type=0`），两条路径按布局自动切换。
- 实测原生 T9 不需要 `set_keyboard_layout`：`keyboard_type=1` 下单独送
  `mno` 即可出候选；直接送数字串（`64426`）返回空。`set_keyboard_layout`
  的 `KeyBoardItem` 数组只影响按键邻接等增强，暂不需要。
- T9 候选等待按“事件输入长度等于已按数字数、且每个字母落在对应键组内”
  判定精确命中（`t9_input_matches`），不再每键吃满 150ms 静默窗；实测单键
  `wait_cand` 从约 165–185ms 降到 36–103ms（exact=1）。
- 9 键左列音节选择改为直接在当前会话调用 `session_set_syllable_hint` 并等待
  重算结果（不再重建会话/重放输入，也移除了此前误用的
  `force_emit_pending_input`）；实测 `64` → 点 `mi` 得到「米/迷/咪/眯/密/蜜」，
  空格提交「米」。
- 9 键回归：`64` → `ni`；屏幕删除键（code 67）→ `o` 并刷新候选；空格提交
  「你」并出现联想；点击联想「号」→ 新联想；`清除` 键由 Gboard 原生清空组合。

### 云联想（引擎内置）

- 路线与官方 `:hld` 进程一致：宿主先 `WetapBusinessApi.initialize(...)` +
  `net_set_socket_ready_callback(true)`，再让引擎 `network_login`。
- `libwxhld.so` 的 `wxime_init_network` 是空函数、`wxime_is_login_status_ok`
  恒返回 0（objdump 确认），网络层完全由宿主提供；`libime_net.so` 提供
  `net_initialize` / `net_start_task_with_option`，引擎的云请求经它发出。
- 引擎在建会话时读取 `SessionConfig.CloudEngineConfig`；实测读取字段：
  `enable_cloud_search_by_input`、`enable_cloud_most_likely` 及其子配置
  （`process_input_config` 的 `return_cnt/predict_next_n/search_min_interval`）。
- 云结果**并入普通候选流**，不单独走 `onCloudEngineResult`：
  `CloudSearchByInputV2::Impl` 注册的是 `CandidateUpdatedEvent`，云完成 lambda
  嵌在其中（`libwxhld.so` 符号确认）；`onCloudEngineResult` 对应的事件类型是 6，
  由另一条路径触发。
- 事件类型表（`libwxhld_jni.so` 的 `create_session` 跳转表 + 冷块
  `GetStaticMethodID` 解析）：0 `onCandidateListUpdate`、1 `onCandidateSelected`、
  2 `onEmitInputToScreen`、4 `onSyllableListUpdate`、5 `onPendingInputUpdateV2`、
  **6 `onCloudEngineResult`**、7 `onCloudCorrectResult`、9 `onKeyBoardHotArea`、
  10 `onCloudGeneralSearchResult`、11 `onCloudTextRewrite`、
  12 `onCloudTextRecommend`、13 `onCloudLLMSearchResult`；>13 记
  `can not dispatch this type of event`。
- 开关：`enable_cloud_association` → 引擎命令 `CLOUD 0/1`（重建会话时生效）。
  关闭实测：`Request was launched = 0`、`NeedDoRequest = 0`、候选仍正常。
  开启实测：`Request was launched. Network task id N`、
  `resp_len:240`、`candidate_size:5`，候选条 `你号 | 你好 | 👋 | 你要 | ...`。
- 设备码：必须由 Gboard 进程内的 wetap SDK 生成，与进程 `device_info` 匹配；
  直接使用官方 4.0.2 的设备码会导致登录 `5001`。
- 旧的 hook 层直连 `4329/2`（`CloudRepository` / `WeChatCloudProvider`）已删除。
- 设备关联：`WeChatPairing.pair()` 走官方 `/oauth_pubkey_v2` → `/gen_uin_v2` →
  `4814/31`（bind）→ `4814/38`（poll），得到 uin + 私钥 + server_key。
- 词库/常用语同步：关联后用同一身份请求 `GetGroupInfo`（4814/34，
  `filter = bound|clipboard|hot_words|user_dict`），解析
  `GroupInfo{group_id=1, user_hot_words=4{version=2}, func_switch=5}`，
  通过 harness 命令 `GROUP gid,fs,hv` 写入 `SessionConfig.GroupSyncInfo`，
  并在引擎启动时把关联 uin 作为 `InitInfo.uin`。
- 引擎侧对应导出 `wxime_group_sync_info_changed`（JNI `group_info_changed`），
  说明组信息由宿主推入。
- COS 传输：引擎不自己传文件。`libwxhld_jni.so` 的 `on_client_cos_async_upload` /
  `on_client_cos_async_download` 构造 `ClientCosAPIParam{url, file_path, key,
  bucket_name}` 后调用静态 `onClientCosAPI(param, isDownload)`，返回 job id；
  完成后宿主调用 `client_cos_job_complete(job, err)`。官方 App 的实现只是拿
  **预签名 URL** 做一次 HTTPS PUT/GET（`com.tencent.wetype.plugin.hld.cos.b`），
  无需自行签名。本模块在 `WeTypeCos` 里用 `HttpURLConnection` 完成同样的传输，
  再经 `COSDONE job code` 命令回报引擎。
- 实测：上传 `Data sync complete, job cos id 1, err 0` → `UserDictFullSyncInfoUpdate err:0`；
  下载 `Data sync complete, job cos id 3, err 0` → 本地解密合并；热词
  `HandlePullResp err code 0`。

### 设备组管理（模块内）

官方客户端的设备组能力全在 `com.tencent.wetype.plugin.hld.group`（jadx）与
`general.hbc` 的 `src_General_DeviceSync`（hermes-dec 反编译）里；命令号来自
`src_SharedData_requests_cmd` 的 `TRANSFER_SUBCMDID`（全部是 4814 的子命令）：

| 子命令 | 名称 | 用途 |
| --- | --- | --- |
| 30 | `GetMatchCode` | 生成六位匹配码；响应 `{errCode=1, matchCode=2, expireAt=3, expiration=4(秒), errTips=5}` |
| 31 | `BindMatchCode` | 输入别人的码加入；响应 `{errCode=1, bindId=2, showReconfirm=3, deviceInfo=4, errTips=5}` |
| 32 | `RealBindMatchCode` | 本机生成码时确认对方加入（`bindId`）；响应 `{errCode=1, groupId=2, boundInfo=3}` |
| 33 | `ReleaseMatchCodeOrBind` | 取消匹配码 / 释放待确认的 bind |
| 34 | `GetGroupInfo` | 设备组信息；`GroupInfo{groupId=1, list=2(BoundInfo), clipboardMsg=3, userHotWords=4, funcSwitch=5}` |
| 38 | `FetchBindStatus` | 轮询 bind 结果 |
| 40 | `GetMatchCodeStatus` | 轮询「是否有人用我的码加入」；`{status=1(0 free/1 binding/2 nil), bindId=2, showReconfirm=3, deviceInfo=4}` |
| 79 | `UpdateDeviceInfo` | 改设备备注名 |
| 94 | `SyncUserWord` | 个人词库；响应 `{errCode=1, userAddWords=2, nlpsvrWords=3, userWordMaxCapacity=4}`，`UserWordV2{word=1, wordOrig=2, freq=3, lastUpdateTs=5, syllable=6, firstAddTs=7}` |

- 错误码（`GetGroupInfo.ErrCode`）：10001 失效、10002/10011 匹配码占用、
  10003 码错误、10006 拒绝、10007 已绑定、10008 设备数上限、10010 确认超时、
  10012 版本冲突、10013 不在组内。
- 「剩余时间」语义：`expiration` 是**秒数时长**，官方 UI 用
  `expiration * 1000 + start`（`start` = 生成时刻）做倒计时；不是绝对时间戳。
- **加入是自动同意的**：官方 `BindMatchCodeProvider`（`general.hbc`
  `src_General_DeviceSync_context_BindMatchCodeContext`）在轮询到
  `GetMatchCodeStatus.status == 1` 且 `bindId` 变化时直接把状态置为
  `PushBindConnect` 并调用 `realBindRemoteMatchCode(bindId)`（4814/32）；
  只有响应里 `showReconfirm == true` 时才改走 `PushBindReconfirm` 让用户确认。
  因此模块里不提供「同意/拒绝」按钮，只在 `showReconfirm` 时才显示确认；
  轮询放在 `DeviceGroupSync`（应用进程内，不依赖对话框打开），关掉弹窗也不会
  丢掉待确认的加入请求。
- 响应压缩：`/api_v2` 的响应体在较大时会先用 **Snappy** 压缩再加密，响应头
  `Kb-CompressionType: 2` 标记（`libime_net.so` 里有 `snappy::Compress` /
  `snappy::Uncompress`）；小响应是 `1`/不压缩。之前只解析小响应，所以没问题；
  另一台设备新增常用语后 `/34` 响应变大被压缩，才暴露「缺少业务体」。
  现在按头部解压，并用「解压后能否解析出字段 6」做兜底判断。
- **接管组合层（Gboard 中文 HMM 不再处理输入）**：软键盘按键在
  `ProcessorBasedIme.p(adao)` 汇合，`adao.b[0].d` 是 Android keycode
  （29–54 = A–Z，9–16 = 2–9，62 = 空格，67 = 退格）。模块在这里拦截拼音键，
  自己维护输入缓冲，中文解码处理器收不到按键，`HmmEngineInterfaceImpl`
  不再被调用；Gboard 只保留键盘布局与候选条 UI。
  - 候选：微信引擎 → 构造 Gboard 候选对象 → `OutputProcessor` 的候选消费者
    `a(List, candidate, boolean)` 直接推送。
  - 组合串：走 Gboard 自己的组合消费者
    `v(CharSequence, newCursorPosition, TextAttribute)`（内部最终调用
    `InputConnection.setComposingText`），显示在候选条上方。
  - 空格：提交引擎首候选（`setComposingText(word)+finishComposingText`），
    再 `select(index)` + 联想；退格：官方 `drop_last` 按编辑栈撤销（已选段/hint/
    待选字母），按返回候选事件的输入串同步缓冲与候选。
  - 回车：组合中直接把已输入字母串上屏（官方行为），不交给 Gboard，
    也不触发候选提交；无组合时放行给 Gboard。
  - 点选候选：`methodSelect` 钩子识别我们的候选标记，改为走同一套提交逻辑。
  - 部分选词（Gboard 的“已转换段”模型）：harness 启动时发 `OPT spans`，候选带
    `@C<覆盖字母数>:文本`。点短词时只把词加入组合（`shellSegments`），组合串显示
    `已选词 + 剩余拼音`（如 `测试 yi xia chang ju zi`），不写编辑器；`select_candidate`
    按官方传 `suffix=null`，引擎在会话内保留已选段并回调推送剩余拼音候选（带 cover），
    不重置会话。空格/标点提交 `已选词 + 终选词`，回车提交 `已选词 + 原始字母`；
    待选清空后退格经官方 `drop_last` 取消上一个已选段并还原为拼音。
  - 删除键左滑（18.8.4 资源 + 反编译依据）：中文拼音删除键的软键定义
    `res/FbX.xml`（key_id `0x7f0b0df8`，`res/jwc.xml` 在 COMPOSING 状态把
    view `0x7f0b04e2` 映射到它）是 `PRESS=DEL`(67)、`UP=DELETE_FINISH`(-10055)、
    `SLIDE_LEFT=CLEAR_ALL`(-10020，中文标签「清除」)。`afaf.ay(adao)` 在事件
    进入 IME 前处理 `-10020`（清组合并发 `IME_COMPOSING_CLEARED`）。中文拼音
    键盘元数据（`res/HqO.xml`/`res/ppk.xml`）没有 `ScrubDeleteMotionEventHandler`
    （`-10050/-10051/-10052` 只属于拉丁及拉丁衍生键盘）。适配层在服务键盘事件
    入口（`GoogleInputMethodService.bT(adao)`）观察 `-10020` 清空自有
    `shellBuffer/shellSegments`、候选与联想；`-10055` 仅作为删除键 UP 动作，
    不再用于推断左滑。
  - 9 键：数字缓冲直接保存 `'2'..'9'`，由 harness 的 `T` 命令按唯一
    `t9_group('2'..'9')` 表展开为字母组，引擎自行消歧。
- **26 键候选条刷新**：候选事件改为引擎回调推送（`NativeEngine.onEngineEvent` +
  harness `EV`），按 `PendingInputV2` 输入串匹配后推送；每次推送前调用候选 holder
  的父接口无参 void reset（`annp.l()`）。`candidateViewHolderInfo` 需沿 controller
  父类链查找 holder 字段（实际 controller 是 `LatinDualCandidatesViewController`
  子类），否则子类 `declaredFields` 查不到会累积旧候选。
- **软键事件里的 HEADER**：`adao.b` 可能先出现 `-10127` 的 HEADER；`readSoftKey`
  只接受正 keycode、阅读键 `-10003`、提交键 `-10009` 和符号页提交键 `-10043`，
  否则会把 HEADER 当成未知键而误走「提交首候选」（表现为删除键/展开箭头把首候选上屏）。
- **联想词删除**：提交后联想条可见时，删除键仍直接删除编辑器文本（对齐 Gboard
  原生与微信输入法 4.0.2：官方 `DeleteHandle` 在无待选输入时走
  `DELETE_TYPE_EDIT_TEXT`），模块只清 `associationVisible`/本地联想状态并
  `clearAssociations()` 隐藏联想条，然后把按键放行给 Gboard 原生处理，不再
  消费删除键；详见 `docs/history/ENGINE_CONTRACT.md` 第 22 节。
- **组合中标点**：动作码从 Gboard 键码表解析（`PLAIN_TEXT` / `ALPHABET`，
  `GboardActions`），文本经 `GboardPunctuation`（运行时读取 Gboard 的
  `AbstractHmmChineseDecodeProcessor.C`、`leg.a`、`lei.a` 表）转换后，在组合中
  先提交首候选再插入，避免符号插入到组合串前面；`?123`/globe/返回 等功能键
  不提交，保持组合。
- **数字页与 9 键 T9 的区分**：两者都是 `keyCode=7..16`、`data` 为数字。区别在
  `agmc.e`（intention）：9 键 T9 数字为 `DECODE`，数字页/符号页数字为 `null`。
  现在只有 `DECODE` 走 T9 组合，其余按字面数字处理（组合中先提交候选）。
- **分词键**：Gboard 中文在组合中把 Shift 键换成「词」键（`KEYCODE_APOSTROPHE`
  75，data 为 `'`）。组合中点击它向引擎发送官方 `process_input "u '"` 分词边界，
  同时把 `'` 插入组合显示；9 键与 26 键共用 `insertShellSeparators()`，按
  `'` 前已送按键数映射到引擎拼音字母位置，并用 `'` 替换该边界已有的音节空格
  （`xi'an`、`ce'shi`），末尾分隔符追加（`ce shi'`）。
  退格末尾 `'` 经 `drop_last` 删除引擎分隔符后本地移除 `'`，再按原顺序删字母/数字。
- **左列音节列（改按 Gboard 原生事件）**：Gboard 的左列点击本身就是软键动作
  `READING_TEXT_SELECT(-10003)`（`ReadingTextCandidateHolderView` 用
  `agkpVar.n(-10003, null, aegzVar)` 生成每行），事件经
  `InputBundle.handleSpecialEvent` → `ProcessorBasedIme.s(aegz, true)` →
  `BaseDecodeProcessor` 消息 10 → `AbstractHmmChineseDecodeProcessor.Z(aegz, z)`。
  因此不再自己解析 `ScrollViewInSoftKeyboard` 的 `ACTION_DOWN/MOVE/UP`：
  上下滑动交给 `ScrollViewInSoftKeyboard.onTouchEvent`（它自己按
  `scaledTouchSlop` 判拖动），点击由 Gboard 转成阅读候选事件。适配层改为
  hook `Z(aegz, z)`（`GboardRefs.methodReadingSelect`，按 `(candidate,
  boolean)Z` 且不同于常规选词 `aa` 的结构定位），收到注入的
  `READING_MARKER` 候选时向引擎发 `SYL <idx>`，其余放行。
- **音节 hint 与 cover 对齐（部分选词吞字母）**：`session_set_syllable_hint`
  会在引擎内部 pending input 里插入一个不可见的「已确定音节」分隔符，
  `Candidate.cover_input_len` 把分隔符也算进去。实测 `nijianting` 点左列
  `ni` 后「你」的 cover 变成 3（n、i、分隔符），旧实现直接按 3 截断
  `shellBuffer`，于是 `jianting` 丢了首字母 `j`（选「你」后组合变成
  `ianting`）。现已改为按同一候选事件的 `PendingInputV2` 可见输入坐标换算
  ``cover_input_len``：只数前 cover 个字符里的 ASCII 字母（已转换中文段不计、
  hint 分隔符计入），换算成「用户实际输入的字母数」，与 `shellBuffer`、
  `shellFed` 一致。
- **hint 的退格撤销**：Gboard 的编辑栈把「左列选音节」记成可撤销操作，退格先
  取消它而不是删拼音（`AbstractHmmChineseDecodeProcessor.ab` 的
  `TEXT_COMPOSING_DELETED` 分支与 `Stack` 操作码 3/4）。微信引擎的官方
  `drop_last`（`PinyinV2 DropLast`）会按编辑栈弹出最近一次操作（hint 为
  `replay syllable hint selection`、已选段为 `try pop confirmed_ / replay history`、
  否则删末尾字母），harness `DL 1` 后用返回事件输入串重同步已送字母。
  实测 `nijianting` → 左列 `ni` → 退格：`hint/op undone via drop_last`，候选恢复
  `covers=[10,10,6,6]`；再退格 `input=nijiantin`。
- **输入会话结束清残留**：与 Gboard `InputBundle` 一致——键盘收起
  （`onFinishInputView`）、换输入框（`onFinishInput`）或重新开始输入视图
  （`onStartInputView`）时丢弃未提交组合。适配层 hook 这三个服务方法
  （`GboardRefs.methodFinishInputView/methodFinishInput/methodStartInputView`）
  调用 `clearShellComposition()` 并重置引擎会话；实测组合中按返回键收起键盘，
  日志 `WeType leftover cleared on finishInputView` + `pending composition
  cleared`，再次展开键盘时组合为空。
- **工具栏与键盘模式**：网格菜单（设置/主题/单手/文本编辑/翻译/悬浮）、剪贴板、
  语音（首次弹麦克风授权，随后显示「正在初始化」）均正常；TestIME 现在声明
  `EditorInfo.contentMimeTypes = {"image/*"}` 并用 `InputConnectionWrapper.commitContent`
  接收，Gboard 剪贴板图片可走通 `commitContent(image/jpeg)`（贴纸/GIF 面板能打开，
  但 `sticker-pa.googleapis.com` 在当前网络不可达，内容加载失败属环境限制）。
  单手（左/右）与悬浮模式是 Gboard 自带行为，切换后 26 键仍可正常输入。
- **长句**：35 字母 / 14 音节（`nideceshianlilimianyoumeiyouchangjuzi`）可一次给出
  完整候选「你的测试案例里面有没有长句子」，空格整句上屏，符号页「？」正常补全。
  顶部组合串来自引擎的 `PendingInputV2.pendingInputs`（与官方客户端同一来源）：
  `PendingSelectedText.text` / `PendingExactlyMatch.match` 等拼出完整输入串，
  分隔符转空格后显示；`look_up_syllable_by_word` 只作为兜底（它最多返回 8 个音节）。
- **输入路径覆盖审计**（反编译 `classes*.txt` + 实测）：
  - `ProcessorBasedIme.p(adao)` 是所有软键/硬件键的汇合点；`p` 只被
    `AsyncProcessorBasedIme.p` 调用，`AsyncChineseProcessorBasedIme` 是中文入口。
    字母、T9 数字、空格、回车、退格、标点、符号页文本、分词键均在这里消费；
    Shift/Globe/?123 等功能键放行给 Gboard。
  - 硬件键盘：`input keyevent A/B` 实测进入 `p(adao)`（日志 `shell candidates`），
    由 WeType 组合，空格提交「吧」；不经过 HMM。
  - 提交漏斗 `AbstractHmmChineseDecodeProcessor.af`（`methodCommit`）已 hook，
    即使有路径走到 Gboard 自己的提交，也会换成 WeType 首候选。
  - 候选事件 `OutputProcessor.cx` 与候选消费者已接管；阅读列点击已接管。
  - **滑行输入（已改读 Gboard 原生解码结果）**：Gboard 原生滑行由
    `PinyinGestureHandler`/`AbstractGestureMotionEventHandler` 产生
    `GESTURE/GESTURE_FINISH` 事件，`AbstractHmmPinyinDecodeProcessor.o` 调
    `ovs.h` → `HmmGestureDecoder.nativeDecode` 写入 HMM 引擎。模块 hook 该入口，
    在 `GESTURE_FINISH` 后从 `HmmEngineInterfaceImpl` 读取 top candidate 的
    normalized token 串并喂微信引擎（删除自研 RDP 路径与实验开关）。
  - 语音：中文语音处理器是 `hmmvoice`（语音声学模型），不引用拼音
    `HmmEngineInterfaceImpl`；识别结果通过 `commitText` 直接上屏。
  - 剪贴板/粘贴/富内容：`commitText`/`commitContent` 直接到编辑器，不经过拼音 HMM。
  - 不在范围内：手写（`HmmHandwritingIme`）、注音（`ZhuyinHmmDecodeProcessor`）、
    韩文/日文等独立输入法仍使用各自引擎；英文 Alphabet 子类型也不受影响。
    拼音 HMM 的 `nativeBeginSession` 仍会在输入开始时建立会话，但没有按键输入，
    不会产出候选。

### 性能（设备A，26 键，实测）

- 单键引擎往返 `feed`：首键约 100ms（会话初始化），稳定 25–70ms；
  候选构建 + 推送 < 0.1ms。`feed` 现在在独立单线程 `GboardWeTypeFeed`
  执行，主线程不再等待引擎；UI 更新用 generation 校验丢弃过期批次。
  空格/标点/候选点击的提交排在同一队列之后：主线程块只做编辑器
  `commitText`/组合串和状态清理（实测 4–13ms），随后 `select` + 联想在
  feed 线程执行（实测 23–159ms），完成前后续按键的 feed 与 UI 更新都排在
  队列后面；联想结果再投递回主线程渲染。实测 80ms/键连打与 35 字母长句
  顺序正确，空格后立即连按 6/4 得到「你」+新组合「ni」。
- 提交：早期测量 `select` 首次约 0.8–0.9s（引擎一次性初始化）；现在
  引擎启动时发送一次 `WARM`（送 `a` → select → 触发联想 → 重建会话），
  把这次初始化移出用户提交路径。实测新进程首次真实 `select` 1–2ms、
  联想约 110ms，之后 <1ms；引擎 ready 会延后约 0.2s（后台线程，
  不占主线程）。联想等待保留 80ms 静默窗口，稳定提交总耗时约 95–100ms。
- 联想链：官方在 `select_candidate` 后由引擎通过 `onCandidateListUpdate`
  异步推送联想列表。harness 之前只处理 `onBatchEvent`，联想结果会留在
  JNI 回调里或取到 `select` 产生的旧批次。现在两种回调都入队，并在
  `get_most_likely_sequel` 之前清掉旧事件；点击联想词直接按官方参数选择
  该候选（`text/id` + 16 字节 AuxiliaryData + DisplayCandidates，
  `suffix=null`）。实测「我→其实」得到「是/也/想/就是/一直/觉得」，
  多级联想与后续按键均正常。另外把 `clearLocalState` 提前到提交阶段，
  避免清掉 `showAssociation` 刚设置的 `associationIndices`；点击第二个
  联想词现在正确发 `select index=1`。
- 云刷新 `LATEST`：超时从 900ms 降到 200ms；云开关关闭时完全不刷新。
  暂停 600ms 后下一键的额外等待从 230ms 降到 85ms；`wyyyy` 仍能刷出
  「网易云音乐」。
- 内存：空闲 PSS 约 252MB / RSS 364MB，长时间输入后约 291MB / 400MB
  （引擎词库与候选缓存）；空闲 CPU 0%。
- 帧：72 帧打字突发中 6.9% jank，50th 5ms、90th 15ms、95th 19ms；
  早期 99th 的 ~900ms 单帧来自首次 `select` 的一次性初始化，现已由
  启动预热承担。
- **云候选晚到**：引擎把云结果异步并入候选流，事件会留在 daemon 的候选队列里，
  只有下一次输入才会被取走，所以「第一次没有、第二次才有」。现在新增 harness
  命令 `RC <input>`（只取同输入的晚到候选，不追加输入），并在候选构建后按
  300/900ms 两次拉取，有更新就通过候选消费者重新推送候选条。
- 常用语在官方是引擎本地数据（`wxime_get_user_hot_word_by_rank`，
  `UserHotWordInfo{words, kind, flag}`）。模块 App 不加载引擎，因此
  Gboard 进程注册一个 `SNAPSHOT_REQUEST` 广播接收器：App 用 remote prefs 里的
  一次性 token 发请求，Gboard 校验 token 后把 `HOTW offset,limit` 的结果以 JSON
  广播回去。这样不联网、不缓存、也不需要模块 App 保后台。

### 兼容性

- **热重载已下线**：`META-INF/xposed/module.prop` 设 `autoHotReload=false`；
  `MainHook` 不再覆写 `onHotReloading/onHotReloaded`（libxposed 默认
  `onHotReloading` 返回 false，拒绝热重载），并移除设置页调用
  `XposedService.hotReloadModule` 的 `reloadAllTargets()`。安装模块更新后
  Gboard 进程不会热重载，需重启（force-stop）Gboard 加载新版本，避免热重载
  导致 Gboard 组合/候选/键盘状态混乱或不完整重载。
- 已验证版本：Gboard 18.8.3.1022711984-beta-arm64-v8a 与
  16.6.3.855170483-release-arm64-v8a。
- 跨版本回归方法：`pm install -r -d` 降级到 16.6.3（保留数据），测完重新
  安装 18.8.3 的 base + splits 恢复。
- 不同版本 R8 混淆名变化很大，hook 目标改为结构化解析：
  - 候选类/事件类：DexKit 按字符串定位。
  - 提交方法：按签名 `(String, String, int, boolean)` 定位
    （18.8.3 `af`，16.6.3 `ag`）。
  - 按键分发：在 `AbstractIme` 实现的接口中找同时声明 `(event)Z` 与
    `(event)V` 的方法对，据此确定按键事件类与主/次分发方法
    （18.8.3 `adao`/`p`/`b`，16.6.3 `lut`/`ff`/`g`）。
  - 事件内容：`event.a()` 取 code；事件数组项按类型识别 int code、
    enum intention 与 Object data；`SoftKeyView` 键码兼容 `h()`/`g()`；
    当前读音取无参 `CharSequence` 方法（`z()`/`y()`）。
  - `OutputProcessor` 的事件方法与输出消费者方法按签名定位
    （`dF`/`cx`、composing `s`/`v`、reading `N`）。
  - 手势滑行读取 Gboard 原生 `HmmGestureDecoder` 解码结果（hook
    `AbstractHmmPinyinDecodeProcessor.o` 的 `GESTURE_FINISH`，从
    `HmmEngineInterfaceImpl` 读 top candidate normalized token）；`-10055` 是 Gboard 的
    DELETE_FINISH（`defpackage/agpb` 键码表）即删除键 UP 动作，不是滑行或左滑
    信号；中文拼音删除键左滑是 `SLIDE_LEFT → CLEAR_ALL(-10020)`（`res/FbX.xml`
    + `res/jwc.xml`），在 `GoogleInputMethodService` 键盘事件入口
    （`bT(adao)`，按 `StartInputHistory` 字符串定位）观察并清空自有组合。
  - 左列 reading-select：18.8.4 由 `Z(aegz, boolean)` 处理（`aa` 是常规选词），
    两者都按「候选类 + boolean」的结构定位、用「不是 `aa`」区分；16.6.3 仍按
    `g(event)` 返回类型（`nhi`）与 `(event)Z` 处理器（`W/X/af`）兜底。
    命中注入的 `READING_MARKER` 候选时向引擎发 `SYL <idx>`。
- 16.6.3 实测：26 键 `nihao` → 「你号」+联想→点击「给我」后联想更新为
  「们/的/发/一个/打电话」；35 字母长句整句提交；9 键 `64` → 「你」+联想→「号」。
- DexKit 的 native 库在 LSPosed 模块类加载器中无法直接 `loadLibrary`
  （APK 内压缩），实现了从模块 APK 映射地址推导 `lib/arm64/libdexkit.so`
  并 `System.load` 的兜底。

## 待办

0. 引擎契约与差距见 `docs/history/ENGINE_CONTRACT.md`（18.8.4 反编译）；优先级最高的
   差距是“选中未上屏的撤销栈”和预测上下文。
1. 测试环境 `force-stop` 后 Gboard 子类型会回 9 键，可考虑自动切回 26 键。
2. 滑行：已接入 Gboard 原生手势解码（`GESTURE_FINISH` + `HmmGestureDecoder` 的
   token normalized string）；WeType 引擎无带分数多 token 接口，分数未参与重排。

## 更新引擎版本

`scripts/prepare_engine.py` 用 `ENGINE_SPECS` 按版本保存补丁点，新增版本只需要加一条：

```python
ENGINE_SPECS["4.0.2"] = {
    "sha256": "...",              # 官方 APK 的 SHA-256
    "scan_signature": 0x...,      # 词库完整性扫描函数入口（改为 ret）
    "fake_appender_site": 0x...,  # 日志 appender 调用点（跳到代码洞）
    "fake_appender_after": 0x..., # 代码洞执行完后返回的指令
    "cave": 0x...,                # 至少 0x70 字节的未用代码洞
}
```

定位方法（Ghidra / objdump）：

1. `scan_signature`：在 `config_dict` 前后找校验词库签名的函数；入口首指令是
   `stp x29,x30,[sp,#-96]!`（`0xA9BA7BFD`），补丁把它改成 `ret`（`0xD65F03C0`）。
   4.0.2 为 `0x22B33DC`，可用 `movk w9,#0x706d; movk w8,#0x3e79`（`"<empty>"`）
   与唯一调用点交叉确认。
2. `fake_appender_site`：找日志 appender 里 `ldr x8,[x0]; ldr x8,[x8,#24]; mov x1,sp; blr x8`
   这一小段（字节模式 `f9403900 a9007c3f 3d8003e0 f9400008 f9400d08 910003e1 d63f0100`），
   把第一条指令改成跳转到 `cave`；`fake_appender_after` 为紧随其后的指令
   （4.0.2：site `0x1F52700`，after `0x1F5271C`）。
3. `cave`：在同版本 RX 段 `.rodata` 零填充区里找一段 ≥0x70 字节、4 字节对齐
   的未用区域（4.0.2：`0x5D0B00`）。
4. 运行：

```bash
python3 scripts/prepare_engine.py --engine-version 4.0.2 /path/to/apk
```

5. 同步修改 `EngineGuest.PAYLOAD_VERSION`（当前 `wetype-4.0.2-v3`），强制设备重新解压引擎。


## 根源修复（2026-12-15）：引擎接口抽象与事件模型

按 18.8.4/微信 4.0.2 反编译证据替换“按现象修现象”的补丁：

1. **退格接入官方 `drop_last`**：`WxhldApi.drop_last(sessionId, n, aux)`
   （客户端 `i0.H1 → dropLastCharImpl → EngineCallImpl.dropLast`）。
   harness 新增 `DL <n>`；`EngineDaemon.dropLast` 返回刷新后的 `Batch`。
   `WeTypeKernel.backspaceShell` 普通组合直接 `DL 1`，不再 `C` 重置会话并重放
   整串；实测 `nihao` 退格：`drop_last n=1 ok=1 remaining=4`、`exact=1`，
   候选刷新为 `niha`。
2. **PendingInputV2 成为输入/cover 的唯一来源**：
   - 引擎事件自带 `pendingInputs` 可见字段（`PendingSelectedText.text` /
     `PendingExactlyMatch.match` / `PendingDeletion.deleted` /
     `PendingReplacement.from` / `PendingExchange.left`，对齐官方 `e1.h`）；
     字母序列与已送输入严格比对（T9 按键组匹配），删除 `quiet_ms` 静默窗与
     `exact_possible` 猜测（`WETYPE_QUIET_MS` 一并移除）。
   - `cover_input_len` 按事件自身 `pendingInputs` 的坐标换算：只数前
     `cover_input_len` 个字符里的 ASCII 字母（已转换中文段不入坐标；hint 的
     `PendingSelectedText("ni'")` 含分隔符计入坐标）。实测 `nijianting` 点左列
     `ni`：`covers=[10,2,6,6,6,4]`，`exact=1`，SYL 耗时 347ms→约 70ms；
     删除 `note_hint_separator`/`g_hint_seps` 长度推算。
   - 实测普通候选 `Candidate.candidateInfos` 为空（40 个候选 0 个带
     `CandidateInputSyllableWithCorrections`，仅个别特殊候选有），因此未使用
     `osu.c(ott)` 的 start/end；已移除诊断 `OPT diag`/`@X`。
3. **部分选词不再重置会话重放**：`select_candidate` 按官方候选点击传
   `suffix=null`；引擎回吐剩余输入候选事件并携带
   `PendingSelectedText(已选词) + 剩余拼音` 的输入坐标。`S` 直接返回剩余候选
   （实测 `你` 后 `covers=[8,8,8,8]`，无 `C`/重置），Kotlin 删除 `replayPending`。
4. **候选事件推送替代固定延时轮询**：harness `probe_listener` 经
   `jni_bridge` 调 Java `NativeEngine.onEngineEvent(input, known)`（只投递），
   Kotlin 通过 harness `EV <mode> <input>` 取队列最新匹配事件；删除
   `LATEST`/`RC`、`scheduleShellRefresh`（350/1000ms）与 `scheduleCloudRefresh`
   （300/900ms）。事件/联想校验改用提交时 `shellGeneration`，删除传空串自我
   禁用的 `isNewComposition("")`。
5. **DexKit 全部结构化定位**：候选/builder 字段按类型（CharSequence/String/
   enum/Object）；选词与阅读选词处理器按 DexKit `usingStrings`
   （`PREDICT`/`GESTURE_READING`）+ `(candidate,boolean)Z` 签名；reading 内容
   取 protected 无参 `CharSequence` 更新器；`adao`/`agmc` 动作、items、code、
   intention、data、`u` KeyEvent 及 `()I` 事件码全部按类型/签名解析；删除未用
   `GboardRefs` 字段与 `firstIntField`/“任意 enum/任意无参 int 方法”猜测。
   `softKeyViewCode` 只调用返回对象（非 primitive/String/View）的 0 参方法。
6. **清理死代码/诊断**：移除 `OPT tokens`/snapshots、`R`/`HK`/`RC`/`LATEST`/
   `OPT diag`、`g_tokens`/`g_snapshots`、`WETYPE_TEST_LEARN` 调试块；
   Kotlin 删除 `lastRenderedCandidates`、`Pending` 数据类等只写不读状态。
   已验证 26 键输入、左列 `ni` hint（covers `[10,2,6,6]`）、选「你」后剩余候选
   covers `[8,8,8,8]` 且无 reset、hint 退格撤销、候选点击提交「你号」。


## 根源修复（二）：官方预热、T9 单表、候选视图结构解析、标点/按键分类

- **WARM 原型替换为官方预热入口**：引擎命令 `WD` → `WxhldApi.warm_up_dict()`
  （`_Z12warm_up_dictP7_JNIEnvP7_jclass`）、`WS` → `WxhldApi.warm_up_session(sid)`
  （`_Z15warm_up_sessionP7_JNIEnvP8_jobjectl`）。依据：微信客户端
  `key/d.java:1425` 在 `onSessionCreateSuccess` 对中文 9/26 键按
  `engine_warm_up_interval=30s` 调 `engine/a.M0` → `engine/b.java:1505-1506`
  `WxhldApi.warm_up_session(sessionId)`，`WxhldApi.warm_up_dict()` 为其字典预热
  入口。`EngineDaemon` 启动发 `WD`+`WS`；harness `C` 新建会话后按 30s 节流
  调用 `warm_up_session`；删除送 `a`→选词→联想→重建会话的 `WARM` 原型。
  实测启动日志：`warm_up_dict fn=0x... ms=2`、
  `warm_up_session ok=1 ms=0`（引擎异步完成 `wxime_warm_up_session done`）；
  首次选词+联想约 190ms，无 >300ms 警告。
- **T9 表统一到 harness 单表**：`t9_group` 以数字 `'2'..'9'` 为键（唯一字母表），
  Kotlin 删除 `t9Letter`/`t9GroupOf`/`t9PatternMatches` 与 `else -> 'a'` 静默
  兜底。`shellFed`/`T` 命令/`EV 1` 匹配都传数字串；`appendShellKey` 拒绝非
  `'2'..'9'` 数字与未知字母键，不再猜测成 `a`。实测 9 键点 `6`→`4`：
  `t9 input=6` / `t9 input=4`，候选 `input=ni`、`covers=[2,2,...]`、`exact=1`，
  空格提交「你」并出现联想。
- **候选视图 holder/重置方法结构化**：`DualCandidatesViewController`（`afgh`）
  的顶部候选 holder 字段改为按结构定位（首个非静态 interface 字段，其接口带
  `List j(List)`，即 `anmw/anmv` 链），不再按 `"e"`；重置方法改为沿 holder
  接口父接口取唯一无参 void 方法（`annp.l()`），不再按 `"l"`。
- **标点对齐 Gboard 映射**：`AbstractHmmChineseDecodeProcessor` 静态
  `SparseArray C` 的 ASCII 映射（`$→￥`、`→。`、`<→《`、`>→》`、`\→、`、
  `^→……`、`_→——`）并入 `chinesePunctuation`；删除自造 keycode 表
  `PUNCT_BY_CODE`。（第四轮已进一步改为运行时读取 Gboard 表，删除手写映射。）
- **按键项过滤对齐 Gboard 解码器**：正向 keycode 全部接受；负码项只接受
  Gboard 解码器消费的 `PLAIN_TEXT`/`ALPHABET` 与 `READING_TEXT_SELECT`
  （动作码运行时读 `agpb` 表）；`fieldKeyAction` 过滤 DOWN/UP（对应
  `AbstractHmmPinyinDecodeProcessor.o` 忽略 `agkm.h`/`agkm.i`），物理 DOWN
  的 action 为 PRESS，仍按 `KeyEvent.ACTION_DOWN` 处理；内部通知
  （`SHOW_KEYBOARD_VIEW -10127` 等）不再靠 `data` 类型猜测。
### 编辑栈退格统一走官方 `drop_last`（2026-12-15 第三轮）

- 清理残留下线协议：删除 `SYLS`/`SYLH`、`hintSyllableById`/`replayWithHint`、
  `HintEntry`/`hintHistory`/`undoHint`/`replayShell`、`Batch.syllableIds`/`@I:`；
  空缓冲重置改名 `resetShellEmpty`。
- `backspaceShell` 不再自行预判撤销类型：调用 `daemon.dropLast(1)`，根据返回
  事件的 `input` 区分撤销已选段（`lastSegment.fed + beforeFed`）、撤销 hint/操作
  （等于 `beforeFed`）或删除最后一个待选字母（少一个），同步
  `shellSegments/shellBuffer/shellFed`；显示用分隔符 `'` 不送引擎本地删。
- 实测：
  - hint：`nijianting` 左列 `ni` → 退格 `hint/op undone via drop_last`，候选恢复
    `covers=[10,10,6,6]`；再退格 `input=nijiantin`。
  - 已选段：`nijianting` 选「你见」(cover6) → `input=ting`；退格
    `segment undone via drop_last word=你见` 恢复 `nijianting` 与
    `covers=[10,10,6,6]`；hint 后选「你」(cover2) → 退格同样恢复 `nijianting`。
  - 连续短切：`ceshiyixiachangju` 选「测试」→「一下」；退格撤销「一下」恢复
    `yixiachangju` 候选；删空待选后候选事件 `input=""`、`words=[测试] covers=[0]`；
    再退格撤销「测试」恢复 `ceshi`，再退格 `input=cesh`。
  - 9 键：`64` → `input=ni`；退格 → `input=o`；再退格清空组合与候选。
- 候选视图 holder 结构查找修正：`candidateViewHolderInfo` 沿 `superclass` 链
  查找首个带 `List j(List)` 的接口字段及父接口 `annp.l()`，修复只查
  `declaredFields` 导致子类 controller（`LatinDualCandidatesViewController`）
  找不到 holder、候选条停留在首键候选的回归（实测连续输入候选条正确刷新）。


## 根源修复（三）：输入上下文、Gboard 表驱动按键/标点、接口抽象

- **输入上下文**：按微信 `WxhldApi.set_text_around_cursor` / `engine/b.java:1419`
  接入 `TextAroundCursor{before,on,after,clipboard,reason}`。`WeTypeKernel` 从
  `InputConnection.getExtractedText` 取文本与选区拆分前后文（各上限 2000，
  切换输入框 reason=6），首键新会话、整词提交后及输入框切换时推送；
  `EngineDaemon` 新增 `TC <reason> hex...` 命令，harness 构造
  `TextAroundCursor` 调 `_Z22set_text_around_cursorP7_JNIEnvP8_jobjectlS2_i`，
  `C` 重建会话后自动重放。实测提交「你号」后 `WeType input context reason=0
  before=2`、bridge `[daemon] text_around_cursor ... before=6`。
- **Gboard 表驱动按键/标点**：DexKit 定位 Gboard 键码表（`agpb`）解析
  `READING_TEXT_SELECT/PLAIN_TEXT/ALPHABET/CLEAR_ALL` 等动作码，删除
  `-10003/-10009/-10043/-10020` 硬编码，正向键码改用 `KeyEvent.KEYCODE_*`；
  `GboardPunctuation` 运行时读取 `AbstractHmmChineseDecodeProcessor.C`、
  `leg.a`、`lei.a` 实现与 Gboard `T(agmc)` 一致的标点/全角/引号开合转换，
  删除手写 `chinesePunctuation`/`GBOARD_ASCII_PUNCT`。启动日志实测
  `WeType gboard tables fullWidth=33 overrides=7 quotes=4 actions=-10009,-10020`；
  26 键 `nihao` + 逗号上屏「你号，」。
- **PinyinEngine 抽象**：`EngineBatch`/`EngineSelectResult`/`EngineInputContext`
  移到 `PinyinEngine.kt` 顶层；接口新增 `select`/`setInputContext`/
  `candidateEventSink`；`WeTypeKernel` 组合路径改为 `PinyinEngine?`，仅
  WeType 快照/常用语等宿主操作保留 `weTypeEngine: EngineDaemon?`。
- 回归：最终 设备A 实测 26 键输入+标点、9 键 `64` → `input=ni` → 退格
  `input=o`；上下文/标点/动作解析日志均命中。
- 云候选来源证据补充：Gboard `aegz.q` / `nativeGetCandidateDataSourceMask`
  仅流入 metrics proto（`ouu.d` -> `auut.c`），WeType `Candidate.source` 是
  `cloud_source` 上报 ID（`report/E.java:9767`），云候选判定为 `kind
  65533/65531` 或 iterator source（`C1797p.g`），两者不是同一枚举，未伪造映射。


## 根源修复（四）：原生手势解码、EditorInfo SessionConfig、物理键盘数字

- **原生手势解码**：按 `AbstractHmmPinyinDecodeProcessor.o` →
  `ovs.h` → `HmmGestureDecoder.nativeDecode` 路径，hook
  `AbstractHmmPinyinDecodeProcessor.o(adao)Z`，仅处理 `GESTURE_FINISH` 事件，
  从 `ovs.b`(osu) → `osu.k`(HmmEngineInterfaceImpl) 读 top candidate token
  normalized string 拼成字母串交给 WeType。删除 `glidePoints`/`glideCenters`/
  `rdp`/`softKeyViewCode`/`PinyinGestureHandler.w,u`/`MotionEvent.g` hook 与
  `enable_glide_experimental` 设置。证据补充：`-10046 SOURCE_TOKEN` 是
  `HmmPinyinT9DecodeProcessor.o` 构造 `agmc[]+float[]` 的 T9 打分输入路径
  （`AbstractHmmChineseDecodeProcessor.V`），不是手势路径。实测 设备A：滑行
  `n→i` 日志 `WeType native gesture letters=ni`，候选 `[你, 尼, 呢, 泥]`。
- **EditorInfo SessionConfig**：依据 `i0.N2`（app_name=当前包名、email 输入类型
  33/209 → app_scene=2、text_place_holder=编辑器 hintText）与 `i0.J2`（编辑器
  action → return_key_type 映射），harness 新增 `APP <hex(name)> <scene> <ret> <hex(hint)>`
  命令设置 `g_sesscfg`（默认 app_scene=0）；`EngineDaemon` 新增
  `setSessionProfile`；`onStartInputView` 传入 EditorInfo。实测 bridge 日志
  `session_profile app="com.example.testime" scene=0 return_key_type=9 hint=0`；
  Settings 搜索框 `app="com.android.settings.intelligence" scene=0 return_key_type=6 hint=9`。
- **物理键盘数字**：硬件数字项的 `adao.b` 带 `intention=DECODE`（实测
  `code=8 text=1 data=1 intention=DECODE`），旧逻辑误走 T9。`readSoftKey` 用
  `fieldKeyKeyEvent` 标记 `physical`，物理数字改走字面数字分支；实测物理
  `1/2/3/0` 上屏 `1230`，物理字母 `n/i` 仍正常组合 `ni`。


## 根源修复（五）：空格/标点候选选择对齐 WeType 客户端、DexKit 去掉硬编码兜底

- **空格/标点提交**：反编译 `key/d.java` 确认空格/标点在中文 26 键走
  `CommitSelf` 分支 → `i0.s2` → `C2055y0` 取 `mCandidateList.get(0)`（`C3174q.n0`
  = `list.get(0)`）→ `R3(candidate, suffix=text)`。`jinterop.c` 读取
  `Candidate.most_likely_type` 并以 `@M:` 回传，`EngineBatch` 增加
  `mostLikelyTypes`；`commitShell` 删除 `covers == fedLen` 猜测，改为优先
  `most_likely_type ∈ {WHOLE_SEQ=11, LOCAL_LONG_WHOLE=32}`，否则首个候选。
  （**已撤销**：实测本地候选该字段恒为 0，客户端空格提交固定取首候选，
  已删除 `@M:`/`mostLikelyTypes`，见根源修复（八）。）
  实测 设备A：`ceshiyichangju` 候选 `mlt=[0,0,0,0]`，空格提交 `测试异常局 (index=0)`。
- **DexKitCache**：删除 `p` / `endsWith("adao")` legacy 硬编码名兜底，保留/新增按
  `ProcessorBasedIme` 方法参数结构（enum action + key items 数组）查找分发方法，
  18.8.4 启动 `WeType kernel ready` 正常。


## 根源修复（六）：去掉空 expected 的 quiet_ms 静默窗；记录两项引擎能力缺口

- **quiet_ms 移除**：`jinterop.c` 的 `daemon_wait_cand` 删除 `quiet_ms` 参数/分支，
  只做 PendingInputV2 输入串精确匹配（T9 按组匹配）或超时；联想 `A` 改为
  drop 旧事件 + 触发 `get_most_likely_sequel` + `daemon_wait_first(600)` 等当前
  sid 首个事件；`B`/`T`/`SYL` 在 `sent_known` 丢失时改用 `daemon_wait_first`，
  `T` 发送前补 `daemon_drop_events` 防止旧 T9 事件误匹配。实测 设备A：`nihao` +
  空格提交「你号」后 `association candidates=4 found=1`、`association shown 4`；
  9 键 `64` → `input=o`/`input=ni` 正常。
- **滑行分数缺口**：`WxhldApi` 仅 `process_input(sessionId, String, byte[])` /
  `process_handwrite_input`，无带分数多 token 接口；Gboard 的 `ScoredInput[]+float[]`
  分数无法送入 WeType 重排。
- **云候选 source 缺口**：WeType `Candidate.source` 为 `cloud_source` 上报 ID，
  客户端用 `kind 65533/65531` 或 `isCloudCandidate` 判云候选（`C1797p.g`）；
  Gboard `nativeGetCandidateDataSourceMask` 仅进 metrics proto，枚举不同，未映射。


## 根源修复（七）：核验 process_input/auxiliaryData 与 EditorInfo 映射边界

- **滑行分数边界核验**：`i0.C5` 通过 `WxImeUtil.T` 发送 `<d|u|c> <text>` 字符串，
  `auxiliaryData` 来自 `WxImeUtil.S` 的 `AuxiliaryData{x,y,timestampMs}` 16 字节
  （仅 `ime_enable_dynamic_correct` 开启时），`libwxhld.so` 断言其为
  `sizeof(InputCoordinate)` / 手写点数组；原生导出无 scored/token 输入接口，
  无法把 Gboard `ScoredInput[]+float[]` 送入 WeType 重排。
- **EditorInfo 映射补全**：按 `l1.t()` / `WxHldService.n()` / `F.j`（`FILE_SIZE_LIMIT
  = 1073741824 = IME_FLAG_NO_ENTER_ACTION`）补上 `IME_FLAG_NO_ENTER_ACTION` 时
  `return_key_type=0` 的分支；确认 `i0.N2` 的 EditorInfo 派生字段（app_name/app_scene/
  return_key_type/text_place_holder/keyboard_type）均已覆盖，其余为微信设置/功能开关。
  设备A 实测 `testime` 输入框 `imeOptions=0x40000006` → `return_key_type=0`；
  Settings 搜索 action SEARCH 无该标志 → `return_key_type=6`。
- **云 source 边界**：WeType `cloud_source` 上报 ID 与 Gboard metrics-only 的
  `nativeGetCandidateDataSourceMask` 枚举不同，保持不伪造映射。


## 根源修复（八）：加权输入路径穷举、most_likely_type 实测、遗留审计收尾

- **加权输入路径穷举**：`WxhldApi` 无 float[]/score 输入接口；所有 `byte[]`
  输入参数的语义是 `AuxiliaryData{x,y,timestampMs}`（`WxImeUtil.U/S/Q/Serialize`）；
  `set_keyboard_layout` 的 `KeyBoardItem` 只含 `x_left/x_right/y_bottom/y_top`；
  `session_set_bool_option` 只接收 `SessionOption` 开关。WeType 无法接收
  Gboard 手势的 `ScoredInput[]+float[]`，这是引擎能力边界。
- **most_likely_type 实测后删除死分支**：候选对象确实携带该字段，但本地候选
  （含 cover=21 的整句候选）实测全为 0；微信客户端空格提交固定
  `mCandidateList.get(0)`，从不读该字段。已删除 `WHOLE_SEQ/LOCAL_LONG_WHOLE`
  分支与 `@M:`/`mostLikelyTypes` 协议，提交索引固定 0。
- **遗留审计**：`isNewComposition` 自禁用调用已随 `showAssociation` 签名重构消失，
  守卫仅在 Gboard 原生 commit 漏斗使用且语义正确；旧审计列出的 `OPT tokens`/
  `SelectionSnapshot`/`g_cache_gen`/`lastRenderedCandidates` 均已不存在；
  删除无调用的 `DexKitCache.findMethod`。
- 回归 设备A：`zhongguorenminyinhang` → `中国人民银行`；`nihaoshijie` → `你好世界`；
  9 键 `64` → `input=ni`；物理 `1/2/3/0` → `1230`。


## 根源修复（九）：左侧音节提示 900ms 等待、T9 状态错位与删除竞态

- **SYL 等待旧输入串**：音节提示会改写引擎 pending input（ceshi→cesui/feshi，
  T9→beshi），旧代码 `daemon_wait_cand(sent, 900)` 精确匹配旧 sent 必然失败，
  实测每次等满 900ms；改为 drop 旧事件后 `daemon_wait_first(900)`，并用事件
  `input` 重同步 `sent`（T9 字母反查数字串，`resync_sent`）。
- **Kotlin 状态同步**：`hintSyllableIndex` 把 `shellFed`/`shellBuffer` 更新为
  `hinted.input`（26 键）；`backspaceShell` 对提示撤销导致的拼写/长度变化按事件
  `input` 重同步，T9 用 `t9DigitsOf` 映射回数字串，消除后续 `B`/`T` 2500ms 等待
  与 `backspace state mismatch`。
- **提示/删除竞态**：`backspaceShell` 的 `beforeFed`/`gen` 快照移入
  `feedExecutor` 内再 post 主线程（FIFO 排在提示更新后），避免丢弃 SYL 结果。
- 实测 设备A：提示 42-61ms（原 905ms），提示后立即删除约 56ms，T9 提示后继续输入
  19-22ms exact=1；回归 26 键整句、部分选词、T9、物理数字均正常。


## 根源修复（十）：长串输入卡死 = PendingInsertion 被拼进精确匹配输入串

- 现象：输入 `xeshotoziscjaohidhouwufeshohoufepibyinhiuzhrng` 后每个 `B`
  等满 2500ms，键盘疑似卡死；桥接日志 `candidate event input="...ohai"
  known=1 sent="...ohi" (not current)`。
- 根因：引擎动态纠错发出 `PendingInsertion`（类型 3，如 `hi` 间插入 `a`），
  官方 `e1.h`/`e1.i` 只拼接类型 0/1/2/4.from/5.left、不追加 insertion；
  harness 误把 insertion 拼进 pending 串，导致 `daemon_wait_cand` 精确匹配
  永远失败并吃满超时，`feedExecutor` 串行积压。
- 修复：`pending_input_field` 与 `capture_pending_input` 均排除
  `PendingInsertion`（同时修正 cover 坐标计数），对齐官方客户端。
- 实测：46 字符长串 138ms 型完且 46 批全 `exact=1`（20–30ms/批），无 2500ms
  警告；长串后退格/前缀 `xeshotoziscjaohi` cover 16 正确；26 键音节提示与
  9 键 T9 回归通过。

## 根源修复（十一）：大写字母被 lowercase 成小写拼音

- 现象：26 键 Shift/大写后按字母仍出现小写拼音候选（`input=a`）。
- 反编译依据：Gboard `AbstractHmmPinyinDecodeProcessor.n` 用
  `Character.isUpperCase` 排除大写，`leu.a` 仅匹配 `[a-z]`；大写应作字面英文。
- 根因：`WeTypeKernel.dispatchShellKeyInner` 把 `KEYCODE_A..Z` 一律送
  `appendShellKey`，其中 `softKey.text?.lowercase()` 把大写转小写喂引擎。
- 修复：新增大写分支，先 `commitShell(true)`（如有组合）再 `commitText`
  插入字面大写；无组合时更新输入上下文；组合提交后刷新 `pendingCommitContext`。
- 实测 设备A（APK `20261215231923`）：空组合 Shift+A → `A` 且无拼音候选，
  随后小写 `a` 正常候选；重复大写 `AA`、联想后 `A啊A`、组合中物理大写 `B`
  → `啊B`；`ceshi`/退格、9 键 `23744`、46 字符长串回归通过（无 2500ms 警告）；
  最终 APK 已 `install -r` 到 设备A 与 设备B。

## 根源修复（十二）：候选翻页只重置顶栏导致旧候选累积

- 现象：展开候选页选过一次侧边拼音后，候选翻页内容混入旧候选/错位。
- 反编译：`DualCandidatesViewController.f(List,aegz,boolean)` 是追加语义，
  顶部条取前缀后把剩余交给 `PageableCandidatesHolderView.k(List)`（直接
  `addAll`）；只有 `annp.l()` 会清空分页容器 `m`/页索引/当前页。
- 根因：候选视图 hook 只重置第一个 holder 字段（顶部固定条），没有重置可翻页的
  `afjo` 容器；每次刷新（按键/音节 hint/云刷新）都把剩余候选再次追加到旧分页。
- 修复：`candidateViewHolderInfo` 结构化收集全部 `List j(List)` holder 字段，
  在 `asyncList` 推送前对每个 holder 调用共享的 `annp.l()` 重置，再追加新列表。
- 自测（设备A）：修复前 `ceshi` hint 前 `more=68`，修复后 `34→0`，退格撤销 hint
  `35→0`；最终 APK `20261216011136` 回归 26 键 `ceshi` 侧边 `f`、9 键 `23744`
  侧边 `b` 正常，无崩溃；已安装 设备A 与 设备B。


## 云端管理页面：关联设备 / 常用语 / 语音个人词典（2026-12-16 第十四轮）

- **目标**：在模块 App 侧补齐微信输入法云端管理界面，尽量复刻官方交互：
  - 独立「关联设备」页：显示设备组全部设备（含本机），支持改名（本机及其他
    设备）、解除其他设备（已实现，按用户要求不实测删除）、匹配码生成/取消/
    确认、输入其他设备匹配码重新关联；兼容无设备组/被移出状态。
  - 独立「常用语」页：读取 Gboard 进程内微信引擎常用语，支持添加、编辑、
    置顶/取消置顶、删除，保留自定义输入码或由引擎生成默认输入码，限制
    1000 条/2000 字/输入码 2–8 字及重复校验。
  - 独立「语音个人词典」页：读取 `SyncUserWord` 的手动/自动来源词条，支持
    新增、编辑、删除、重复与 20 字/容量限制（来源 700）并展示来源标记与计数。
- **协议与桥接**：`WeChatPairing` 扩展 `4814/79` 设备改名、`4814/35` 解除设备、
  `4814/92/93/99` 词库增删改；`WeTypeKernel`/`EngineDaemon`/`jinterop.c` 扩展
  常用语分页读取与 `HOTWSET`（含 `words=null` 删除），字段以十六进制传输以保留
  换行/特殊字符。详见 `docs/history/ENGINE_CONTRACT.md` 第 20 节。
- **实测验收（设备A）**：设备组页面设备列表/本机改名（后恢复）/匹配码正常；
  个人词库新增、重复校验、编辑、删除、20 字校验与来源显示通过；常用语列表、
  自定义/自动输入码新增、编辑、置顶/取消置顶、删除、空/重复/短输入码校验通过。
  解除其他设备操作仅实现未执行。


## 云端管理页修正：移除首页配对入口与设备移出状态适配（2026-12-16 第十五轮）

- **背景**：设备A 已被其他设备移出设备组，模块「关联设备」页此前显示
  `加载失败：获取设备组信息失败（err 10020）`；同时首页残留「与微信配对」入口。
- **官方反编译核对（APK 4.0.2）**：
  - `plugin.hld.group.c.onTaskEnd` 从不读取 `GetGroupInfoRsp.errCode`，解析后
    直接以 `response.getGroup()` 更新本地 `GroupInfo`；`u(rsp)` 在
    `!hasGroup || groupId==0` 时只同步 `deviceRemarkName`，`j4` 比较后写入空组
    （本地 `kv_key_group_info` 变空，`a.e()` 在 `groupId==0` 时返回空列表）。
  - `PushUnBind`（event 6）触发 `refreshGroup`，`PushOnBoundListChange`（10）
    刷新 bound list；本地只更新组信息，不清理身份/uin/密钥/deviceCode。
  - RN `DeviceSyncDataContextProvider.handleNativeGroupInfo` 用 `bounds` 重建
    设备列表并在本机缺失时合成 `isSelf` 行（名称为本机名或安卓/苹果设备）；
    `groupId==0` 时 `hasBoundDevice=false` 仅禁用同步开关，仍显示本机行、
    「查看匹配码」与「关联设备」入口（官方无长连接 push 时需靠刷新拉取）。
  - 因此模块保留 `wechat_identity` 与已有设备身份；`fetchGroupInfo` 对齐官方
    忽略 `errCode`，无 group/`groupId==0` 返回空组（含 10020），并在
    `mapError` 同步映射 10020。
- **改动**：
  - `SPWeChatIdentity.kt` 删除首页「与微信配对」按钮、配对弹窗与相关字符串；
    「关联设备」始终进入独立设备页，未配对时「个人词库」也引导至该页输入匹配码。
  - `DeviceGroupPage.kt` 兼容空 `identity`（直接显示未加入/已移出卡片并可输入匹配码
    关联），加载到空组时显示「当前设备已不在设备组中」卡片并取消旧匹配码；
    每次成功拉取后把组信息或 `groupId=0` 推给 Gboard 进程以清除旧组同步。
  - `EngineProtocol`/`EngineBridge` 增加 `group_sync`；`WeTypeKernel` 接收后调用
    `EngineDaemon.setGroupSync`，`EngineDaemon` 支持 `GROUP 0,0,0` 并缓存待启动
    重放（`jinterop.c` 已支持 `gid<=0`）。
- **实测（设备A，APK `20261216102118`）**：
  - 首页仅剩「关联设备 / 常用语 / 语音个人词典」，无「与微信配对」；
  - 打开「关联设备」显示「当前设备已不在设备组中」卡片（原报错消失），
    「输入匹配码关联新设备」弹窗正常打开/取消，「刷新」仍保持被移出状态；
  - 不在设备组时「本机匹配码」卡片仍可见，点击「查看匹配码」成功生成六位码
    `<MATCH_CODE>`（倒计时 4:58），随后取消恢复正常（4814/30 不依赖 groupId，
    对齐官方 `groupId==0` 仍显示本机行「查看匹配码」的行为）；
  - 重启 Gboard 进程加载新模块后日志
    `WeType group sync id=0 fs=0 hv=0`，启动时同步空组不再报 group sync failed。


## 根源修复（十三）：音节 hint 后混合 PendingSelectedText 导致短选吞字（2026-12-16）

- 现象：`ceshiyix` 展开后依次选左侧 `ce / shi / yi / x`，再选「测试」「一」，
  `x` 被吞成「测试一」。
- 根因：有 hint 时选词后引擎返回单个 `PendingSelectedText.text="测试yi'x"`
  （选中中文 + 剩余带分隔符拼音）；`pending_input_field` 因含非 ASCII 整段跳过，
  `g_pi_cov` 为空，`cover_from_internal` 对 `raw>=total_letters` 一律按全部剩余
  字母算，导致「一」拿到 cover=3 提交整段。
- 修复：`g_pi_cov` 改为逐字符过滤非 ASCII、保留混合串中的拼音/分隔符
  （`"测试yi'x"` → `"yi'x"`）。
- 实测 设备A（APK `20261216115356`）：同一流程选「一」后组合条为 `测试一 x`，
  候选为 `input=x words=[想, 先, 小, 洗] covers=[1,1,1,1]`；无 hint 短选回归正常。


## 根源修复（十四）：联想条可见时删除键被吃掉（2026-12-16）

- 现象：提交候选后联想条可见，按删除键不删文本、只隐藏联想，再按一次才删字；
  与 Gboard 原生及官方微信输入法 4.0.2 均不一致。
- 依据：官方 `DeleteHandle` 在无待选输入时按 `DELETE_TYPE_EDIT_TEXT` 删除编辑框
  文本（联想仅展示）；设备A 真机对照：官方输入法提交「测试」后按删除得到「测」，
  Gboard 原生（关闭内核）同样得到「测」且候选条清空。
- 修复：`WeTypeKernel.dispatchShellKeyInner` 的无组合 `KEYCODE_DEL` 分支改为
  清本地联想状态并 `clearAssociations()` 后放行按键，不再消费删除键；有组合时
  保持 `drop_last` 编辑栈撤销。详见 `docs/history/ENGINE_CONTRACT.md` 第 22 节。
- 实测（设备A，APK `20261216121700`）：联想条可见按一次删除 → 文本「测」、
  候选条清空；回归 `ceshi` 删除 → `cesh`，短选「测试」后删除 → 恢复
  `ce shi yi x`；已 `install -r` 设备B。


## 根源修复（十五）：部分选词后组合条中文与拼音间距过大（2026-12-16）

- 现象：输入 `ceshiyixia` 选择部分候选「测试」后，组合条显示
  `测试       yi xia`，与 Gboard 原生 `测试yi xia` 不一致。
- 根因：harness 把 `PendingInput[]` 各段以空格拼接，生成 `@P:` 时把中文
  UTF-8 字节逐个替换为空格（`测试` 6 字节 → 6 空格 + 分隔空格）；Kotlin
  26 键 `pendingDisplay()` 只比较去空格后的字母串，仍命中该 `@P`，再叠加
  `shellDisplay()` 自己插入的分隔空格。
- 修复：`jinterop.c` 过滤非 ASCII 字节并把分隔符折叠为单空格；`WeTypeKernel`
  已选段与剩余拼音直接拼接，不再插空格。
- 实测（设备A，APK `20261216125150`）：`ceshiyixia` 选「测试」→ 组合条
  `测试yi xia`；退格撤销恢复 `ce shi yi xia`，候选与输入均正常。


## 根源修复（十六）：9 键分词键无效（2026-12-16）

- 现象：9 键输入 T9 后点 `'词` 无变化；Gboard 原生会显示 `ce shi'`
  （继续输入为 `ce shi' ce`）。
- 根因：分词键只把 `'` 加入 `shellBuffer`，而 9 键 `pendingDisplay()` 直接取
  引擎预测拼音 `batch.pinyin`，忽略 `shellBuffer` 中的显示分隔符。
- 修复：`WeTypeKernel.insertT9Separators()` 按 `'` 之前已送数字数把分隔符插回
  预测拼音对应字母位置（`ce shi'` / `ce' shi`）；退格先删本地分隔符，引擎
  输入保持数字串，与 26 键分词键一致。
- 实测（设备A，APK `20261216134413`）：`23744` + 分词 → `ce shi'`，继续 `23`
  → `ce shi' ce`；`23` + 分词 + `744` → `ce' shi`；退格删除分隔符/数字顺序正常。
  （此轮仅显示层，引擎真正分词见第十七轮。）


## 根源修复（十七）：分词键只显示未真正分词（2026-12-16）

- 现象：9 键与 26 键点分词键只显示 `'`，引擎仍按连续字母/数字处理：26 键
  `xi` + 分词 + `an` 仍按 `xian` 出「先」，没有按 `xi'an` 切出「西安」等双音节候选。
- 根因：此前仅在 `shellBuffer` 插入 `'` 做显示层分隔，从未把分词键送进引擎；
  官方 `key/d.R()` 对 `ToEngineSymbol` 会调用 `process_input("u " + "'")`，
  引擎 `PinyinV2Session` 将 `'` 记为 `PendingInputSeparator`，T9/26 键均可按边界切分。
- 修复：
  - `PinyinEngine`/`EngineDaemon` 新增 `separator()` → harness `SEP`；
    `jinterop.c` 发送官方 `process_input "u '"` 并等待当前输入候选事件。
    `SEP` 分支必须放在 `S <rank>` 选词分支之前，避免被
    `line[0]=='S' && line[1]!='Y'` 当成选词 `S 0`。
  - `WeTypeKernel` 分词键改为调用引擎 `separator()`；组合串仍保留 `'` 显示。
    退格末尾 `'` 先调用 `drop_last(1)` 删除引擎分隔符，再本地移除 `'`，
    已送字母/数字不变。
- 实测（设备A，APK `20261216164008`）：
  - 26 键（硬件 `xi` + 分词 + `an`）组合条 `xi'an`，候选
    `西安/锡安/西岸/熙岸`，空格提交「西安」；
  - 9 键软键盘 `94` → `xi`，分词 → `xi'`，继续 `26` → `zi' an`，候选
    `子安/西安/一按/一波`，不再给出整串 `xian` 的「先」；
  - 退格顺序正常：26 键 `xi'an` → `xi'a` → `xi'` → `xi`（日志
    `separator removed via drop_last`）→ `x`；9 键先删末尾数字，再删分隔符；
  - 回归：`ceshiyixia` 部分选「测试」后组合条仍为 `测试yi xia`（间距正常）；
  - 新 APK 已 `install -r` 设备B。


## 仓库清理：移除微信输入法提取物（2026-12-16）

- **编译流程**：`scripts/prepare_engine.py` 校验官方 APK SHA-256，提取引擎库到
  `app/src/main/jniLibs/arm64-v8a/`、提取词库到 `app/src/main/assets/config/beta/`，
  给 `libwxhld.so` 打两处补丁并替换 `libwxhld_jni.so`/`libandromeda.so` 的
  `libandroid.so` 依赖，同时由提取出的 `index.json` 生成
  `app/src/main/cpp/dict_table.h`。随后 Gradle 编译 CMake 的
  `libgwt_engine.so`/`libandroi_.so` 并打包全部引擎库与词库到 APK；运行时由
  `EngineDaemon` 从模块 APK 解压到 Gboard 私有目录再启动引擎。
- **清理内容**：
  - 将此前被 git 跟踪的 `libwetap_business.so`、`libwetap_business_jni.so`
    从索引移除；`.gitignore` 改为忽略 `jniLibs/arm64-v8a/*.so`，由
    `prepare_engine.py` 从 APK 提取。
  - `dict_table.h` 改为 `prepare_engine.py` 从提取的 `index.json` 生成并忽略，
    不再跟踪（同时修正版本字段随 APK 更新）。
  - `com/tencent/wetap/business/*.java` 原 JADX 反编译文件改写为手写的最小
    JNI ABI 声明/回调转发，不包含反编译实现代码。
- **验证**：删除 `dict_table.h` 后运行 `prepare_engine.py` 可重新生成并通过
  `assembleRelease`；设备A 安装 APK `20261216184702` 后日志
  `WeType engine ready` / `wetap initialize done` 正常。
- **注意**：旧提交历史中仍包含被移除的二进制/反编译文件 blob，正式开源前需
  重写历史或从干净初始提交发布。


## 根源修复（十八）：9/26 键统一分词显示（2026-12-16）

- 现象：26 键显示 `xi'an`，9 键显示 `xi' an`（多一个空格）。
- 根因：9 键直接取引擎预测拼音（音节间带空格），再单独用
  `insertT9Separators()` 插入 `'`，未去掉边界空格；26 键含 `'` 时走
  `shellBuffer` 原串回退，两套显示路径不一致。
- 修复：删除独立的 `insertT9Separators()`，`pendingDisplay()` 统一先得到
  引擎拼音（26 键仅在去空格后与输入字母一致时采用），再共用
  `insertShellSeparators()`：按 `'` 前已送按键数定位，边界已有音节空格时
  用 `'` 替换空格（`xi an` → `xi'an`、`ce shi` → `ce'shi`），末尾直接追加
  `'`（`ce shi'`）。
- 实测（设备A，APK `20261216165625`）：
  - 9 键 `94` + 分词 + `26` → `xi'an`，候选 `西安/子安/一波/一波三折`；
  - 26 键 `xi` + 分词 + `an` → `xi'an`，候选 `西安/锡安/西岸/熙岸`；
  - 9 键 `23` + 分词 + `744` → `ce'shi`；9 键 `23744` + 分词与 26 键
    `ceshi` + 分词均显示 `ce shi'`；
  - 新 APK 已 `install -r` 设备B。


## 根源修复（十九）：云端联想结果并入联想条（2026-12-16）

- **问题**：上下文联想本地结果有效，但引擎晚到的 `onCloudEngineResult`
  （`CloudEngineResult.type == 3` MostLikely）在 harness 中被直接释放，
  联想条只显示本地 20 项，与官方微信输入法相比缺少云端候选/表情。
- **修复**：
  - `jinterop.c` 捕获 `onCloudEngineResult` 的 `newIterator/type/version` 到
    `CloudEvent` 队列，新增 `CA` 命令；`A` 与 `CA` 按云端排序重建联想缓存
    （云端去重在前，本地独有追加），候选 id 一并保留，点击云端候选仍用
    原 `S <index>` 路径。
  - `jni_bridge.c` / `NativeEngine` 新增 `onCloudEngineEvent` 回调；
    `PinyinEngine` / `EngineDaemon` 增加 `cloudAssociation()`；`WeTypeKernel`
    在显示联想后及收到云端事件时拉取 `CA`，用 `associationEpoch`、
    `shellGeneration`、`associationVisible` 防止陈旧结果覆盖新输入。
- **实测（设备A，APK `20261216212726`）**：
  - `jintian` → 今天：本地 21 项 → 云端到达更新 28 项，首屏出现
    `ヾ(๑╹◡╹)ﾉ"`，点击云端表情正确上屏并触发下一轮联想；
  - `ceshi` → 测试：本地 20 项 → 云端到达更新 27 项，首屏显示
    `环境 / 的 / 一下 / ∠(ᐛ」∠)_ / 🤗`，点击 `一下` 正确上屏；
  - 云端开关关闭时不会产生 `onCloudEngineResult`，`CA` 返回 `UNCHANGED`，
    本地联想行为不变（代码路径保证）；
  - 设备A 已恢复搜狗并清空 Test input；新 APK 已 `install -r` 设备B。


## 联想条删除键行为调整（2026-12-17）

- **需求变更**：覆盖第十八轮后第 22 节的行为。无论联想来自本地、上下文还是
  云端，只要联想条可见且当前没有拼音组合，第一次按删除键必须只清空联想并
  恢复 Gboard 工具栏，不删除编辑器文本；第二次才删除文本。
- **修改**：`WeTypeKernel.dispatchShellKeyInner` 的 `KEYCODE_DEL` 无组合分支
  在 `associationVisible` 时清空联想状态并返回 `true` 消费按键；其余情况
  （无联想、有组合）保持原行为。
- **工具栏恢复修复**：仅把候选 holder 设 `GONE` 会绕过 Gboard managed 视图
  切换，`DualCandidatesViewController.f(emptyList)` 又直接 return，导致同级
  `AccessPointsBar` 工具栏不显示。改为空列表时调用控制器 `q()`（经
  `KeyboardViewController.hide` 隐藏候选并恢复工具栏），非空列表仍显式显示
  holder。
- **实测（设备A，APK `20261217173502`）**：`ceshi` → 空格提交「测试」→ 联想条
  27 项可见，按一次删除后文本仍为「测试」、联想清空并显示 Gboard 工具栏
  （网格/贴纸/GIF/剪贴板/麦克风）；再按一次变为「测」；`nihao` 提交「你号」
  后联想 12 项，删除一次清空联想并恢复工具栏、文本保持「测试你号」；组合
  删除仍正常。设备A 已恢复搜狗并清空 Test input；APK 已 `install -r` 设备B。


## 切换语言/键盘时清除未提交拼音（2026-12-21）

- 现象：输入一半拼音未选候选，点地球按钮切换语言或键盘后，组合拼音残留。
- 修复：
  - `onCurrentInputMethodSubtypeChanged` 更新 subtype 语言后调用
    `onInputSessionEnded("subtypeChanged")`，清空 shell 组合、候选与联想并重置引擎；
  - hook `InputMethodService.onWindowHidden` 作为切换输入法/隐藏窗口的兜底清理；
  - `clearShellComposition()` / `resetShellEmpty()` 额外显式
    `setComposingText("", 1)` + `finishComposingText()`，不依赖 Gboard consumer 对空文本的处理；
  - `clearLocalState()` 清空 `lastReading`，会话结束无组合时也清理残留联想。
- **实测（设备A，APK `20261221004032`）**：
  - 中文 9 键输入 `nihao` 组合中点击地球切英文 QWERTY：日志
    `leftover cleared on subtypeChanged`，`ni hao` 清除；
  - 中文拼音组合中切换 Sogou：日志 `leftover cleared on finishInputView`，
    切回 Gboard 编辑框为空；`ceshi` 空格提交「测试」及联想 20→27 项回归正常；
  - 设备A 已恢复搜狗并清空 Test input。


## 模块界面调整（2026-12-21）

- 参考 Miuix Example 设置页，将首页改为 `SmallTitle` + `Card` + `SwitchPreference` / `ArrowPreference` 结构。
- 设备关联、常用语、语音个人词典入口改为 `ArrowPreference` 行，不再使用按钮进入子页面；
  关联设备行显示已关联 Uin 或未关联说明。
- 移除首页冗余的「引擎 / 如何重启引擎」说明卡片及对应字符串。
- 测试输入改为 `SmallTitle` + Miuix `TextField`（`rememberTextFieldState`）；新增中英文测试输入字符串。
- 返回按钮与重启按钮改用 Miuix Icons（`MiuixIcons.Back` / `MiuixIcons.Refresh`）。
- 子页面导航改用 `miuix-nav` 的 `NavDisplay` + `navBackStackOf`，使用默认 `MiuixDefault`
  转场（进入/返回动画、圆角裁剪、遮罩），并在 Manifest 开启
  `android:enableOnBackInvokedCallback="true"` 支持预测返回。
- 「关联设备」页：
  - 移除顶部「刷新」按钮，改用 `PullToRefresh` 下拉刷新（补齐中英文刷新文案）；
  - 移除列表与匹配码卡片内的 `HorizontalDivider`，改为 Miuix 卡片连续分组；
  - 设备后的「编辑 / 解除」文字按钮改为 `MiuixIcons.Edit` / `MiuixIcons.Delete` 图标按钮，紧邻无间距；
  - 修正「我的设备」`SmallTitle` 额外 16dp 内边距导致的位置偏移。
- 「常用语」「语音个人词典」页：
  - 右上角文字按钮改为 `MiuixIcons.Add` 图标按钮；
  - 移除卡片内重复的添加按钮（常用语简介卡、词典简介与空态卡）；
  - 条目操作改为右侧图标按钮且紧邻无间距：常用语置顶/取消置顶（`Pin` / `Unpin`）、
    编辑（`Edit`）、删除（`Delete`），个人词典编辑（`Edit`）、删除（`Delete`）；
  - 常用语条目对齐「关联设备」行样式：常用语内容为标题、输入码为副标题，置顶状态由
    `Pin` / `Unpin` 图标体现；
  - 关联设备修改名称/输入匹配码弹窗在输入框与按钮之间补充间距；
  - 常用语编辑弹窗改用 state-based `TextField`（`rememberTextFieldState` +
    `InputTransformation`），对齐 Miuix Example。
- 弹窗生命周期：各页新增/编辑/删除/关联弹窗改为受控 `show` 状态并保持组合至退场动画
  完成，使用 `onDismissFinished` 清理目标状态；修复点取消/关闭时弹窗直接消失的问题。
- 键盘与弹窗修复：
  - Manifest 设置 `android:windowSoftInputMode="adjustResize"`，`MainActivity` 在
    `setContent` 前调用 `enableEdgeToEdge()`，修复键盘弹出时窗口 `adjustPan`
    叠加 `imePadding` 导致重启弹窗底部边界偏移；
  - 首页 `Scaffold` 使用 `Modifier.imePadding()`，测试输入结合 `BringIntoViewRequester`
    在键盘/视口尺寸变化时滚动，保证输入框完整显示在键盘上方；
  - Compose Foundation/Runtime 升级到 `1.13.0`、`compileSdk` 37.2，修复 1.12
    切换 BasicTextField 焦点时 IME 短暂隐藏再显示导致键盘弹出动画重复播放的问题。
- 关联设备、常用语、语音个人词典页均支持 `PullToRefresh` 下拉刷新（共用中英文刷新文案）；
  首次进入页面不再显示「正在加载…」占位文案，统一由 `refreshing = true` 触发
  `PullToRefresh` 刷新指示器展示加载状态。
- 错误状态统一使用 `ErrorCard`（居中卡片：标题「加载失败」+ 错误详情 +「下拉刷新重试」提示），
  移除各页错误卡片内的重试按钮及旧加载/重试文案。
- 首页与子页面统一使用 `PageScaffold`（单一 `Scaffold` + `ScrollBehavior` + `BlurredBar`
  背景模糊 + 内容 `layerBackdrop`），首页移除外层重复 `Scaffold`；首页与子页面共享同一
  页面框架与顶部模糊/折叠行为。
- 子页面 `LazyColumn` 补充 `scrollEndHaptic()` + `overScrollVertical()`，内容不足或滚动
  到顶时同样可触发 Miuix 越界回弹效果；`LazyColumn` 使用 `Modifier.fillMaxSize()`，
  底部空白区域同样可触发下拉刷新。
- 实测（设备A，APK `20261221145925`）：
  - 键盘弹出时重启弹窗位于键盘上方，取消/确认弹窗有正常退场动画；
  - 首页测试输入完整显示在键盘上方；常用语弹窗两个输入框切换时键盘保持显示不重播动画；
  - 子页面进入/返回滑动转场正常，系统返回可退出子页面；子页面滚动后顶部标题折叠为
    小标题、顶部模糊生效；短列表上滑/下拉可触发越界回弹；
  - 进入关联设备、常用语、语音个人词典页面时顶部显示下拉刷新指示器，手动下拉刷新正常；
    从页面底部空白区域下拉同样可触发刷新；常用语离线时展示统一错误卡片
    （加载失败 / 错误详情 / 下拉刷新重试）；
    常用语/语音个人词典仅保留右上角图标添加入口，条目右侧操作图标与关联设备行一致；
  - 常用语卡片为连续分组，标题为常用语内容、副标题为输入码；个人词典条目右侧为
    编辑/删除图标；
  - APK 已 `install -r` 至 设备A 与 设备B；设备A 已恢复默认输入法搜狗并清空 Test input。


## 修复状态恢复时 Parcelable 反序列化崩溃（2026-12-21）

- **现象**：偶尔打开模块 App 崩溃，`BadParcelableException: Parcelable protocol requires a
  Parcelable.Creator object called CREATOR on class i31`，发生在 `View.onAttachedToWindow`
  恢复保存状态时。
- **原因**：`i31` 是释放构建中被 R8 混淆的
  `androidx.compose.ui.platform.ParcelableMapHolder`。`usage.txt` 显示 R8 移除了其
  `CREATOR` 静态字段；Compose 保存状态写入 Bundle 后，系统恢复时通过反射查找
  `CREATOR` 失败并抛出 `BadParcelableException`。
- **修复**：`app/proguard-rules.pro` 增加 Parcelable 保留规则：
  ```
  -keepnames class * implements android.os.Parcelable
  -keepclassmembers class * implements android.os.Parcelable {
      public static final android.os.Parcelable$Creator CREATOR;
  }
  ```
- **验证**：构建 APK `20261221162302`；mapping/usage 确认 `ParcelableMapHolder` 类名保留、
  `CREATOR` 不再被移除；已 `install -r` 至 设备A 与 设备B。


## 云端输入候选（ProcessInput）合并修复（2026-12-21）

- **现象**：输入 `tanjimoxingjiangzhile` 时引擎已收到云搜索结果，但 Gboard 候选条只显示本地
  `谈及模型酱汁了`，与官方微信输入法的 `碳基模型降智了` 不一致。
- **原因**：引擎云结果异步到达时通过 `onCloudEngineResult` 发出
  `CloudResultEvent type=2`（官方 `ProcessInput`，与提交后联想 `MostLikely` 区分）。
  原 harness 的 `daemon_append_cloud_cands` 仅处理联想类型并明确跳过 `type == 2`；
  `WeTypeKernel.onEngineCloudEvent` 也只在联想条可见时刷新，输入组合阶段直接忽略云事件；
  因此云端输入候选不会进入 Gboard 候选列表。缓存命中时引擎会把云候选同步并入本地
  候选事件，所以此前表现为“有时候是别的”，缓存未命中时固定显示本地首候选。
- **修复**：
  - `jinterop.c`：`CloudEvent` 记录到达时的最近输入串；新增 `CI <input>` 命令，
    只取同会话、同输入、`type == 2` 的云端 iterator，按官方 ProcessInput 顺序把云端候选
    去重后放在本地候选之前；保留本地候选的 id/kind/cover 与顶部拼音，云端候选 cover
    按完整输入换算；非 `type == 2` 事件保留给 `CA`/联想路径；
  - `PinyinEngine` / `EngineDaemon` 新增 `cloudInput(input)` → `CI <input>`；
  - `WeTypeKernel.onEngineCloudEvent` 按当前状态分流：存在 shell 组合时调用
    `requestCloudInput()` 刷新候选条（校验 `shellGeneration` 与输入串），无组合且联想条
    可见时仍走 `requestCloudAssociation()`。
- **实测（设备A，APK `20261221175035`）**：
  - 新输入 `tanjimoxingjiangzhilema` 未命中云缓存：本地首候选先显示
    `谈及模型酱汁了吗`，随后 `CloudResultEvent type[2]` 到达，
    日志 `Input len:23, resp.body().candidate_size():1, first candidate text size:24`、
    `cloud input candidate[0] text="碳基模型降智了吗" cover=23`、`cloud input updated=1`，
    Gboard 刷新为 `碳基模型降智了吗 | 谈及模型酱汁了吗 | 谈及 | 谈`
    （covers `[23, 23, 5, 3]`）；空格提交「碳基模型降智了吗」成功，随后云端联想条
    更新为 `[？, 为什么, 怎么, 🤔, |･ω･｀), 我]`；
  - `tanjimoxingjiangzhile` 显示 `碳基模型降智了` 为首候选（云缓存命中路径），
    与官方微信输入法一致；
  - 设备A 已恢复搜狗默认输入法并清理临时文件/Test input；APK 已 `install -r` 至 设备A 与 设备B。


## 提高引擎候选数量上限（2026-12-21）

- **现象**：展开 Gboard 候选页后候选总数很少（本地 40 个封顶），且候选条首屏只有
  `谈及/演技/赶集` 等少量词，远少于官方微信输入法可翻页的候选列表。
- **原因**：`jni_bridge.c` 将 `WETYPE_MAX_CAND` 固定为 40，`jinterop.c` 的 `MAX_CAND`
  为 72；harness 每次只拉取 10 个候选并提前用完/释放 iterator，无法覆盖引擎实际返回的
  全部候选（`tanji` 实测本地 207 项、云合并后 212 项）。
- **修复**：
  - `jni_bridge.c`：`WETYPE_MAX_CAND` 提升到 2000；
  - `jinterop.c`：`MAX_CAND` 提升到 2000，`daemon_fetch_cands` 按官方
    `candidate_get_n(iterator, 32)` 的批量读取，拉全 iterator 后再交给 Gboard 分页。
- **实测（设备A，APK `20261221185950`）**：
  - 输入 `tanji` 日志 `WeType shell candidates 212 input=tanji words=[碳基, 探迹, 谈及, 演技]`；
    展开候选页可从原来的 2 页扩展到 8 页，首屏候选词由 3 个增加到 8 个
    （云合并成功时：`碳基 探迹 谈及 演技 赶集 谭记 淡季 探及`）；
  - 设备A 已恢复搜狗默认输入法并清理临时文件/Test input；APK 已 `install -r` 至 设备B；
    Gradle/Kotlin daemon 已停止。


## 长按候选词拖拽移除接入微信屏蔽词（2026-12-21）

- **需求**：Gboard 长按候选词拖拽移除时，把移除操作转发给微信引擎的候选屏蔽词机制。
- **实现**：
  - `DexKitCache` 解析候选构建器的可移除布尔字段（18.8.4 `aegw.f`）；`WeTypeKernel.createCandidate`
    仅对主候选（`KERNEL_MARKER`）设置该标记，读音列与联想条候选保持不可移除；
  - `WeTypeKernel` 在 `ProcessorBasedIme.dL` hook 中拦截主候选的删除事件并消费，
    通过 `feedExecutor` 调用 `EngineDaemon.blockCandidate(index, word)`；
  - `jinterop.c` 新增 `BLK <index> <wordhex>` 命令，复用候选拉取时缓存的
    `g_cid` 候选 id 调用官方 `add_word_to_user_block_list(session, word, candidateId, false)`；
  - 屏蔽成功后从当前 `EngineBatch` 移除该词（保留其余候选的原始引擎下标）并刷新候选条，
    最后一个候选被移除时清空候选视图；shell 与原生 HMM 候选路径均处理。
- **实测（设备A，APK `20261221211955`）**：
  - 中文 9 键输入后对首候选「弹力」长按上拖，日志
    `WeType remove candidate "弹力" index=0` → 引擎
    `wxime_add_word_to_user_block_list 弹力`、`[BLOCK] SetOption to_add=1, word=[弹力]`，
    候选条刷新为 `谭丽 | 套利 | 套机 | 陶粒 | ...`；
  - 另测移除下标 1 的「桃李」后，点击原下标 2 的「桃李满天下」仍正确提交（index=2）；
  - 设备A 已恢复搜狗默认输入法并清空 Test input，临时文件已清理。


## 修复云端候选合并栈溢出崩溃（2026-12-21）

- **现象**：测试机型（Android 17）上 Gboard 进程在输入长拼音触发云端候选合并时
  反复崩溃；tombstone 线程 `GboardWeTypeClo`，`Cause: stack pointer is not in a rw map;
  likely due to stack overflow`，崩溃点位于 `daemon_append_cloud_input` 的 `seen[]` 写入与
  `pthread_mutex_lock` 调用。
- **原因**：`daemon_append_cloud_input` / `daemon_append_cloud_cands` 在栈上分配
  `cloud_txt`、`new_txt` 各 `2000 × 256` 字节（合计约 1 MB）及 `seen` 等数组；
  `run_daemon` 另有 `line` / `keys` / `next` 各约 128 KB 栈缓冲，总栈帧远超线程栈上限。
- **修复**：上述大数组改为 daemon 单线程循环内复用的静态缓冲；`run_daemon` 栈帧从
  约 385 KB 降至约 1.9 KB，云端合并函数栈帧降至数 KB。
- **验证**：构建 APK `20261221214326`，objdump 确认栈帧大小；已安装至 设备A 与 设备B。


## 修复 tjmx 选「碳基」吞 m（2026-12-21）

- **现象**：设备B上输入 `tjmx` 选「碳基」后变成「碳基x」，`m` 丢失。
- **根因**：引擎在 26 键本地纠错下把 `tjm` 以 `edit_pinyin_once` 纠错匹配成
  「碳基」（`tan ji`），候选 `cover_input_len=3`，选择后自然只剩 `x`。
- **官方对照**：微信输入法 4.0.2 的 MMKV 设置中 `ime_enable_plus_mode=true`；
  反编译 `i0.N2` 显示 plus 模式分支不设置 `enable_local_correction`（默认 false），
  只启用 `enable_cloud_correction`。harness 此前无条件设置
  `enable_local_correction=true`，导致多出本地纠错候选（如 `tjmx` 下的「碳基」），
  与微信实际候选不一致。
- **修复**：移除此前自创的自然简拼覆盖 + `drop_last` 回退重选逻辑；`CLOUD` 命令
  按云开关同步 `enable_local_correction=!on`、`enable_cloud_correction=on`，
  `build_sesscfg_nested` 默认关闭本地纠错。
- **验证（设备A）**：`tjmx` 候选为 `[推荐吗, 推荐明显, 条件明显, 提交]`，不再出现
  「碳基」；`tanji` 仍正常输出 `[碳基, 探迹, 谈及, 演技]`。


## 微信候选行为核对与 wrixin/tanji 修复（2026-12-21/22 第二轮）

- **现象**：`tanji` 只有 4 个候选 `[碳基, 谈及, 演技, 赶集]`；`wrixin` 未纠正为「微信」，
  微信输入法为 `[微信, 违心, 威信, 唯心, 维信]`。
- **反编译核对（微信输入法 4.0.2 `base.apk`）**：
  - `i0.N2`：plus 模式下 `enable_local_correction=false`；
    `enable_cloud_correction = ime_plus_detail_spelling_correct && !isCurrentSpecialKeyboardInput`；
    `InputAugmenter.enable_keyboard_neighbour` 默认 true。
  - `wrixin → 微信` 属于本地 `kb_neighbour` 纠错；此前为云合并关闭
    `enable_keyboard_neighbour` 导致该纠错消失（用户 设备B 回归）。`tjmx → 碳基` 属于
    `edit_pinyin_once`，由 `enable_local_correction` 控制，plus 模式关闭，所以微信不出碳基。
  - `i0.OnCloudEngineResult` / `C0996a.f`：云端 type 2/3 结果由客户端处理；
    cloud input/correction 分支直接用云端候选列表替换当前候选，而不是追加到本地候选后。
  - 引擎 `CloudMerge` 在部分请求仍会 `discard cloud result: local prefix unavailable`；
    此前一次取满候选耗尽 iterator 会加重该问题。
- **修复**：
  - `CLOUD 1` 恢复官方配置：`enable_local_correction=0`、`enable_cloud_correction=1`、
    `enable_keyboard_neighbour=1`；`CLOUD 0` 关闭云并恢复本地纠错/键邻。
  - `daemon_append_cloud_input` 接受 type 2/3，并以云端候选列表替换本地候选（对齐
    `C0996a.f` 的 cloud input/correction 分支）；`g_cloud_obj` 改为全局保存以捕获跨线程回调。
  - `B/T` 主输入首次只取 32 个候选并保留 iterator，200ms 后由 `MORE` 续取剩余候选
    （上限仍 2000），再刷新候选条；非逐键路径保持原有全量读取。
- **验证（设备A，APK `20261222002823`）**：
  - `wrixin` 首批 32 个 `[微信, 违心, 威信, 唯心]`，`MORE` 后 942 个候选，前 4 与微信截图一致；
  - `tjmx` 首批 32 个 `[推荐吗, 推荐明显, 条件明显, 提交]`，无「碳基」；
  - `tanji` 首批 32 个 `[碳基, 探迹, 谈及, 演技]`，`MORE` 后 212 个候选；前 3 与微信一致。
- **剩余差距**：尚未完整移植微信客户端 `C0996a.f` 的候选过滤/分组（词频/单字/纠错分组）
  及 `alternative.a` 合并；引擎 `CloudPrefixUnavailable` 在部分请求仍会丢弃云结果，
  导致 `tanji` 第 4 个精确候选（谭记/毯技）与微信不完全一致。


## 引擎日志改为 logcat 并增加开关（2026-12-21）

- **需求**：引擎 stdout/stderr 原先重定向到 `work/bridge.log`，候选日志每键大量写盘；
  改为 logcat 输出并增加设置开关。
- **实现**：
  - `NativeEngine.start` 新增 `enableLog` 参数；`jni_bridge.c` 不再创建 `bridge.log`。
  - 开启时通过 `pipe` + 读取线程逐行转发到 logcat（tag `GboardWeTypeEngine`，级别 DEBUG）；
    关闭时 stdout/stderr 重定向到 `/dev/null`，无日志开销。
  - 管道写端设为 `O_NONBLOCK`，日志读线程跟不上时丢弃溢出日志，不能反压阻塞引擎线程
    （否则输入命令会 `took 2500ms` 超时）。
  - 设置页 Gboard 卡片末尾新增「引擎日志」开关（`enable_engine_log`，默认关闭，重启 Gboard 生效）；
    `WeTypeKernel` 创建 `EngineDaemon` 时读取该开关。
- **验证（设备A，APK `20261221231652`）**：默认关闭时 logcat 仅 `engine log: off`，旧
  `bridge.log` 时间/大小不变；打开开关并重启 Gboard 后，logcat 出现
  `GboardWeTypeEngine` 日志（输入 `tanji` 后共 337 行），`bridge.log` 仍未更新。


## 拼写 Plus / 辅助输入设置页（2026-12-22）

- **依据（微信输入法 4.0.2 反编译）**：`h1`、`PlusItemInfo`、`FuzzyPinyinInfo`、
  `i0.N2/P4/R4/S4/i5`。拼写 Plus 总开关为 `ime_enable_plus_mode`；plus 分支关闭
  `enable_local_correction`，按子开关设置云端搜索/纠错/Emoji/颜文字；关闭 plus
  后回退 `enable_local_correction = ime_plus_detail_spelling_correct`。
- **设置入口**：Gboard 卡片内新增「拼写 Plus」「辅助输入」两个子页；原顶层「云联想」
  开关移入拼写 Plus 页，并复用 `enable_cloud_association` 作为拼写 Plus 总开关，
  兼容旧配置。Gboard 卡片保留内核、引擎日志与新增子页入口。
- **拼写 Plus 开关映射**：

| 界面开关 | 微信键 | 模块键 | 引擎配置 / 行为 |
| --- | --- | --- | --- |
| 拼写 Plus · 高效输入 | `ime_enable_plus_mode` | `enable_cloud_association` | 总开关；控制 `CLOUD 1/0` 与云/本地纠错切换 |
| 智能拼写 | `ime_plus_detail_smart_spelling` | `plus_smart_spelling` | `enable_cloud_search_by_input`；off 时不影响 Emoji/颜文字触发的 `enable_cloud_most_likely` |
| 拼写检查 | `ime_plus_detail_spelling_correct` | `plus_spelling_correct` | plus on: `enable_cloud_correction`；plus off: `enable_local_correction` |
| Emoji | `ime_plus_detail_small_emoji` | `plus_emoji` | `LocalMostLikely/LocalProcessInput/CloudMostLikely.enable_normal_emoji` |
| 颜文字 | `ime_plus_detail_kao_emoji ` | `plus_kaomoji` | 对应三处 `enable_kao_emoji` |
| 小程序 / 表情包 | `ime_plus_detail_quick_send` / `ime_plus_detail_sticker_recommend` | — | 置灰不可打开（非候选预测） |
| 灵动表达 / 问 AI / 文字整理 / 排版成图 | `ime_plus_detail_inspiration` / `request_ai` / `text_polish` / `text_poster` | — | AI 重写/整理功能，置灰不可打开 |

- **辅助输入页面**：

| 功能 | 微信键 | 模块键 | 实现 |
| --- | --- | --- | --- |
| 双击空格输入句号 | `ime_enable_double_tap_space` | `enable_double_tap_space` | `WeTypeKernel.handleDoubleSpacePeriod`：400ms 内第二次空格且光标前为空格时替换为「。」 |
| 模糊拼音 | `ime_enable_fuzzy_syllables` + 19 个 `ime_enable_fuzzy_syllables_*` | `enable_fuzzy_pinyin` + `fuzzy_*` | 子页 19 对模糊音；映射 `fuzzy_pinyin.h` 位掩码 → `InputAugmenter.enable_*` |
| 英文键盘 - 单词自动改正 | `ime_enable_english_auto_correction` | `enable_english_autocorrect` | `enable_english_assisted_spelling_correction` |
| 输入后联想 | `ime_enable_associating` | `enable_association` | `showAssociation`/`requestCloudAssociation` 门控 + `enable_auto_most_likely` / `enable_text_recommend` |

- **引擎协议**：新增 `PLUS smart correct emoji kaomoji`、`AUX fuzzyMask english association`；
  `CLOUD` 为拼写 Plus 总开关。`daemon_new_session` 每次重建会话前重新应用
  `apply_plus_config`/`apply_aux_config`，避免初始 `enable_local_correction=0`
  覆盖 plus off 的本地纠错设置；`EngineDaemon.reset()` 在 `C` 前重发三组配置，
  并在构造后立即从共享偏好写入初始配置。
- **验证（设备A，APK `20261222010254`）**：
  - 默认配置日志：`plus=1 ... cloud_search=1 cloud_correction=1 local_correct=0`、
    `aux fuzzy=0 english=1 association=1`；`wrixin` 首批
    `[微信, 违心, 威信, 唯心]`（942 候选），`tanji` 首批
    `[碳基, 探迹, 谈及, 演技]`（212 候选），`tjmx` 首批
    `[推荐吗, 推荐明显, 条件明显, 提交]`（无「碳基」）。
  - 模糊拼音开启（默认 z/c/s、an/ang、en/eng、in/ing）日志 `aux fuzzy=387`，
    `zhi` 候选出现「子/字」；关闭后恢复 `fuzzy=0`。
  - 双击空格开启后连续两次空格，日志 `WeType double space period`，Test input
    由空格替换为「。」；恢复关闭。
  - 拼写 Plus 关闭日志 `plus=0 ... cloud_search=0 cloud_ml=0 cloud_correct=0 local_correct=1`，
    子开关置灰；重新开启后恢复默认。
  - 输入后联想关闭日志 `aux ... association=0`，提交 `nihao` 后无
    `WeType association shown`；重新开启后恢复默认。
  - 设备A 已恢复搜狗默认输入法、引擎日志关闭、内核开启、其他开关恢复默认，
    清理 Test input 与临时文件；APK 已 `install -r` 至 设备B。


## 对齐微信按需分页（2026-12-22）

- **微信原生依据（4.0.2 `classes3.dex` `WxEngineMgr`/`i0`）**：
  - 候选更新带 `mHasMoreCandidate` 与 `mCandidateIterator`；`l1()` 在过滤后候选数
    `w1(mCandidateList) < 25` 时调用 `checkIfFetchMoreCandidate(25)`。
  - `fetchMoreCandidateList` 按 `T1()` 批量从 iterator 拉取：普通 10/16、预取 20/26、
    硬件/替代词键盘 36；`mHasMoreCandidate = !hasMore`，结束时 `iterator.x(false)` 失效，
    新候选通过 `P5(..., newList=false, ...)` 追加而不是整表替换。
  - Gboard 自身则相反：HMM 引擎 `nativeFillCandidateList` 一次填满候选，`osu.g()` 迭代
    全部候选；分页是 `PageableCandidatesHolderView` 的展示层分页，不是引擎分页。
- **修复**：
  - `jinterop.c`：`FIRST_PAGE_COUNT=10`；`MORE <n>` 改为单次 `candidate_get_n(iterator, n)`
    增量追加并回复完整累计缓存；删除一次性拉完剩余的循环。
  - `WeTypeKernel.kt`：移除 200ms `scheduleMoreCandidates` 自动补全；只 hook
    `PageableCandidatesHolderView` / `LatinPageableCandidatesHolderView` 的
    `onVisibilityChanged`、`C()`，以及其共用父类 `eve.dl` 的页码变化（按类名过滤为
    Pageable holder），不 hook 原始触摸事件。更多候选页显示/翻页时按 Gboard 页容量
    至少准备当前页 + 提前一页（并保留微信 25 的阈值下限），同时记录 pending 目标，
    快速翻页时不会丢掉下一页预取；通过 holder `k(List)` 直接追加候选，保留 Gboard 的页位置。
  - `EngineDaemon.moreCandidates(count=10)` 发送 `MORE <count>`。
- **验证（设备A，APK `20261222012804` / `20261222014740`）**：
  - 输入 `wrixin`：仅首次 `WeType shell candidates 10`，无 200ms 自动 `MORE`。
  - 点击候选条展开箭头打开更多候选：连续 `more added=10 want=10 total=20/30/40/50/60`，
    一次准备两页（pageSize=24，top strip 占 6，holder 收到 54 个，满足当前页 + 提前一页）。
  - 点击更多候选区下翻箭头（页码变化）：`eve.dl` hook 触发预取
    `more added=10 total=70/80`，提前准备下一页；不再 hook `onTouchEvent`。
  - 点击新增候选「我」`select index=6` 正确部分选词并保留 `rixin` 组合候选。
  - 最终 APK 已 `install -r` 至 设备B；设备A 恢复搜狗默认输入法、关闭引擎日志、清理临时文件。


## 复刻微信 C0996a.f 云端候选过滤/分组/alternative.a 合并（2026-12-22）

- **微信客户端依据（4.0.2 `utils/a` 即 `C0996a.f`、`candidate/p.b`、`alternative.a`）**：
  - `C0996a.f` 先过滤全消费/空列表，再按 `contentType` 处理 cloud input/correction；
    候选等价按文本 + 生成组 + 图标 id（`p.b`），合并结果带 `hasMore` 与
    `updateChangeInfos`（`alternative.a`）。
  - 云端 iterator 本身已返回合并后的完整候选序列时，客户端过滤/去重不能把本地首屏
    或云端后续候选丢掉；本地 iterator 仍需保留给 `MORE` 增量续取。
- **实现**：
  - `jinterop.c` 新增 `CandCache`（`g_local_cache` / `g_cloud_cache`），展示缓存
    `g_ct/g_cid/...` 只作为最终结果；`daemon_fetch_cands_ex(use_local=1)` 写本地缓存，
    `daemon_fetch_more` 只向本地缓存追加并保持展示下标稳定，不再从云端替换后的列表
    中间继续取本地候选。
  - `daemon_append_cloud_input` 将 type 2/3 云端 iterator 写入独立云端缓存，
    `daemon_merge_cloud_input` 按 `C0996a.f` 的过滤/分组语义合并：过滤空项、
    云端组在前、本地组在后、按文本等价去重；保留本地拼音、cover、id/kind。
  - 选择/部分选词/长按移除继续按展示缓存下标走 `S`/`BLK`，云端和本地 id 均可选。
- **验证（设备A，APK `20261222021104`）**：
  - `wrixin` 首屏 10 个 `[微信, 违心, 威信, 唯心]`；展开更多候选仍按需 `MORE 10`
    追加到 60，无 200ms 自动拉取。
  - `tanjimoxingjiangzhile` 云端事件返回 208 项；合并日志
    `cloud merge local=10 cloud=208 kept_cloud=208 kept_local=0 filtered=10 total=208`，
    展示首屏 `[碳基模型降智了, 谈及模型酱汁了, 谈及, 谈]`；点击首候选
    `select index=0 candidate_count=208` 正确提交「碳基模型降智了」。
  - 设备A 已恢复搜狗默认输入法、引擎日志关闭、内核开启、Test input 清空与临时文件清理；
    最终 APK 已 `install -r` 至 设备B。


## 云端合并完整复刻（2026-12-22 第二轮）

- **重新核对微信 4.0.2 bytecode**：
  - `utils/a.java`（`C0996a.f`）中 `contentType == c0.b(ProcessInput)` / `c0.c(MostLikely)`
    直接进入 cloud-only 分支：对每个云端候选设置
    `showIconInCandidateView = p.g(c) && Y0.a.w() && !c.m0()`，返回
    `alternative.a(new ArrayList(cloud), hasMore, null)`；复杂合并/filterList 分支在
    `contentType` 判断之后不可达。空/全 consume 提前返回；其他 contentType 直接返回本地。
  - `candidate/p.java`：`p.b` = text + `CandidateIconInfo(type=6).id`；`d.equals` 再加
    `p.a` 的 candidateGenerateType 兼容（相等或均 ∈ {0,1}）；`p.g` = isCloudCandidate ||
    kind 65533/65531；`M0` = kind 132 || most_likely_type 6；`p.l` = 非动态表情/推荐且
    genType ∈ {0,1}；`i0.g2` 过滤 = 空候选、`C0.filterSet`（type 1/3 普通 emoji 去重）、
    `A0(D0())`+Paint 字形、动态表情黑名单/AI/自定义表情、`N.a.E1()` 纯数字等。
  - `alternative.a` = `(List<d> dataList, boolean hasMore, List<CandidateChangeInfo> updateChangeInfos)`。
- **实现（`jinterop.c`）**：
  - `CandCache` 增加 `flag/most_likely_type/origin_kind/source/input_scene/
    cloud_service_version/iconId/hasIcon/genType/candidateType/isCloud/showIcon/isConsume`；
    展示缓存同步镜像这些字段。
  - 实现 `cand_m0/z0/g0/d0/a0/is_hotword/is_cloud/pb_equal/equals/pl/all_consumed`、
    `blacklist`（BLK 成功后维护，等价 `i0.t`）、`cand_filter_keep`（`i0.g2` 宿主可判定
    部分）并在 `cache_append_page` 中过滤；过滤后为空且未到迭代尾时继续请求下一批。
  - `daemon_merge_cloud_input` 按 `C0996a.f` 精确可达分支重写（content_type：type 2→1、
    type 3→2；cloud-only 保留引擎原始顺序；记录 `hasMore`/`changeInfos` 状态）；
    `daemon_fetch_more` 用 `d.equals` 去重；`CandEvent` 记录 `CandidateList.type`。
  - `showIcon` 按 `Y0.a.w()`（`ime_enable_candidate_source`，默认 false）与 `!m0()` 计算；
    本宿主未接入 AI/自定义表情/替代词键盘，g2 中相关条件按关闭处理。
- **验证（设备A）**：
  - 重新构建并安装 APK `20261222083811` / `20261222085327`；构建通过。
  - 实测当前模拟器网络下引擎走 `Save cloud result`/`route_mask is 0` 自行合并，
    `tanjimoxingjiangzhile` 首屏仍为 `[碳基模型降智了, 谈及模型酱汁了, 谈及, 谈]`，
    `wrixin`/`tanji`/`tjmx` 候选正常。
  - 触发 `CloudEngineResult` 用例：快速输入未命中云缓存的
    `qingmingjieqianyuqingming`（`fasttype.py` 每键 100ms），引擎发出
    `CloudResultEvent type[2]` 与 `[daemon] cloud event sid=3 type=2`；`CI` 拉取
    542 项并输出 `cloud merge ctype=1 local=10 cloud=542 out=542 changes=0 hasMore=1
    showIcon=0 cloud_consumed=0 local_empty=0 branch=cloud_only`，云端首候选
    `清明节前舆情`（kind 65533 / source 23）在前；最终输入命中
    `cloud merge ctype=1 local=10 cloud=541 out=541 branch=cloud_only`，
    Gboard 显示 `WeType cloud input -> [清明节前与清明, 清明节千古情明, 清明节, 清明]`
    并 `WeType shell candidates 541`。
  - 联想/`MostLikely` 路径：`daemon_append_cloud_cands` 改为复用
    `cache_append_page`/`g2` 过滤/`d.equals` 判重，并输出
    `cloud association pull type=... raw=... kept=... filtered_g2=...` 与
    `cloud association merge type=... local=... cloud=... out=... branch=most_likely`。
    实测 `ceshi` 空格后 `WeType association shown 20` →
    `WeType cloud association -> [环境, 的, 一下, ∠(ᐛ」∠)_, 🤗, 了, ...]` →
    `WeType association shown 27`；日志 `command=A` 后
    `Emit cloud result with local candidate`、`association candidates=27 found=1
    cloud_updated=0 total=27`、`cloud association updated=0 total=27`（引擎自身合并）。
  - 触发 `onCloudEngineResult type=3`（MostLikely）端到端用例：快速输入未命中缓存的
    `jintianwanshangchishenme` + 空格，引擎发出 `Emit cloud result after local candidate`、
    `CloudResultEvent, type[3], version[787417668]` 与
    `[daemon] cloud event sid=3 type=3`；`CA` 拉取并输出
    `cloud association pull type=3 raw=21 kept=21 filtered_g2=0`、
    `cloud assoc candidate[0] text="呀" kind=65531 flag=0x401 mlt=17 cloud=1`、
    `cloud association merge type=3 local=13 cloud=21 out=21 kept_cloud=21
    kept_local=0 filtered_g2=0 branch=most_likely`、`cloud association updated=1
    total=21`；Gboard 先显示本地联想 13 项，随后刷新为
    `WeType cloud association -> [呀, 啊, 呢, (˘ω˘), 饭, 菜, 了, 好吃的, ？, 哦, 你, ...]`
    并 `WeType association shown 21`。
  - g2 谓词单元测试（临时 C 测试直接 include `jinterop.c`）：动态表情黑名单过滤、
    `C0.filterSet` 普通 emoji 重复过滤（type 1 过滤 / type 0 不过滤）、`p.b` text+icon id、
    `d.equals` genType 0/1 兼容、`M0`、`p.g`、`p.l` 共 18 项全部 PASS。
  - 测试后 设备A 已恢复搜狗默认输入法、关闭引擎日志、内核开启、清理 Test input 与临时文件；
    最终 APK `20261222090909` 已安装至 设备A 与 设备B（设备B 验证
    `versionName=20261222090909`）。


## g2 宿主条件补齐：Paint.hasGlyph 与数字键盘纯数字过滤（2026-12-22 第三轮）

- **依据（4.0.2 bytecode）**：
  - `i0.g2` 过滤条件 `A0(D0()) && !Z0.a.u0(s(), D0())`：`Z0.a.u0` 使用
    `Z0$s.c()` 构造的 `Paint(textSize=40f)`，先整串 `hasGlyph`，`D0()==false` 时再按
    `BreakIterator` 逐字素 `hasGlyph`。
  - `N.a.E1()` 即 `N.M0(EditorInfo.inputType)` 的 `D` 字段：`inputType & 0xF` 为
    2/3/4（NUMBER/PHONE/DATETIME）时 `bl=true`，而 `33/129/145/209/225` 与
    自定义短语/翻译/AI/自定义表情激活状态会将其置 false；`g2` 中
    `N.a.E1() && !F0()` 过滤掉非纯数字候选（`F0 = TextUtils.isDigitsOnly(R())`）。
- **实现**：
  - `EngineSessionProfile` 增加 `inputType`，`buildSessionProfile` 传入
    `EditorInfo.inputType`；`APP` 行协议新增第 5 字段，`jinterop.c` 记录
    `g_input_type`/`g_numeric_keyboard`（class 2/3/4）。
  - `NativeEngine.hasGlyph(String)` 用 `Paint(textSize=40f).hasGlyph` 实现；
    `jni_bridge.c` 增加 `gwt_has_glyph` 回调；`jinterop.c` 的 `cand_filter_keep`
    对 `a0` 候选按 `D0()` 走整串或字素簇 `hasGlyph`，并加入 `cand_text_is_digits`
    数字键盘过滤，过滤时输出 `[daemon] g2 filter glyph ...` 日志。
  - 其余 `g2` 条件（`t.a.u()` 自定义短语、`ai.h.a.x()` 请求 AI、
    `customemoji.b.a.y()` 自定义表情、替代词键盘）依赖微信宿主模块，本宿主按 false
    处理并在文档注明。
- **验证**：
  - 临时 C 单元测试直接 `#include "jinterop.c"`：16 项 PASS（ASCII/全角数字、
    `²` 非 Nd、数字键盘过滤/保留、`hasGlyph` false 过滤 type0/type1 普通 emoji、
    `hasGlyph` false 保留非 emoji、`filterSet` 重复 emoji、动态表情黑名单）。
  - 设备A 端到端（APK `20261222095301`）：日志
    `engine event: callback resolved (hasGlyph=yes)`；
    `session_profile app="com.example.testime" scene=0 return_key_type=0 hint=0 input_type=131073 numeric=0`；
    `wrixin` 首屏 `[微信, 违心, 威信, 唯心]`；快速输入
    `jintianwanshangchishenme` + 空格触发 `CloudResultEvent, type[3]`，
    `cloud association pull type=3 raw=11 kept=11 filtered_g2=0`、
    `cloud association merge type=3 local=1 cloud=11 out=11 kept_cloud=11 kept_local=0 filtered_g2=0 branch=most_likely`，
    Gboard 显示 `WeType cloud association -> [呀, 啊, 呢, (˘ω˘), 饭, 菜, 了, 好吃的, ？, 哦, 你]`。
  - 设备A 已恢复搜狗默认输入法、引擎日志关闭、Test input 清空与临时文件清理；
    APK 已安装至 设备A 与 设备B（设备B 验证 `versionName=20261222095301`）。


## g2 宿主状态与微信场景化批次（2026-12-22 第四轮）

- **依据（4.0.2 bytecode）**：
  - `i0.T1(boolean preFetch)`：`hardware.i.b()` 为真返回 36；`!N.C1(t.r) &&
    !D0.a.b(N.u0())` 时普通首屏 10 / 预取 26，大屏（`l1.V1()`：`w0.c` LARGE）
    16/20；`t.r`（替代词键盘）或大屏 T9 返回 36。
  - `i0.g2` 动态表情条件：`g0 && (blacklist || t.a.u() || ai.h.a.x() ||
    (!c0 && !u && customemoji.b.a.y()))`；`hardware.i.b()` 由
    `hardware.h.l(true)` 置位（`HardwareKeyProcessor.b`: "ime is changing to hardware
    mode"），`onConfigurationChanged`/`onViewClicked` 置回 false。
  - `utils/a.f`（C0996a.f）调用点复核：dex 中仅 6 个 UI 调用点
    （`ImeAlternativeWordGridScrollView.r`/`ImeAlternativeWordGridScrollViewT9.y`/
    `candidate/E.D`/`candidate/E.E`/`hardware/view/c.f`/`hardware/view/i.q`，传入
    contentType 均为 `c0.b` 或 `c0.c`）以及 `i0.L3`（`W` 仅在 cloud 非空时设为
    `c0.b`/`c0.c`）；`f` 在 0x167 对非 b/c 直接返回本地、0x191-0x205 对 b/c
    直接 `goto 3200`，因此 0x208-0x3199 的合并/filterList 分支不可达。
- **实现**：
  - `PinyinEngine.setHostState` / `EngineDaemon` 新增 `HOST` 协议（customPhrase、
    requestAi、customEmoji、alternativeWordsKeyboard、hardwareKeyboard、largeScreen）；
    `WeTypeKernel` 从 `Configuration` 判断大屏（横屏或 `smallestScreenWidthDp>=600`），
    硬件键盘状态按 `hardware.i.b()` 语义由真实实体按键事件置位、配置变化时清除。
  - `jinterop.c` 新增 `daemon_batch_size(preFetch)` 对齐 `T1`，首屏与 `MORE`
    使用场景化批次；`MORE n preFetch` 支持预取批次。`cand_filter_keep` 动态表情条件
    接入 `g_host_custom_phrase`/`g_host_request_ai`/`g_host_custom_emoji`。
  - `WeTypeKernel` 移除固定 `MORE_BATCH=10`，翻页时 `prefetch=true`，`MORE`
    由引擎按场景返回 10/16/20/26/36；连续加载时保留预取标志。
- **验证**：
  - 临时 C 单元测试 14 项 PASS（T1 批次 10/26/16/20/36 与动态表情宿主条件）。
  - 设备A 端到端（APK `20261222102325`）：`host_state customPhrase=0 requestAi=0
    customEmoji=0 altKb=0 hwKb=0 largeScreen=0`、`first_page batch=10`；
    `wrixin` 展开更多候选触发预取 `more added=26 want=26 prefetch=1 total=36`，
    随后继续追加至 62；无实体键盘时保持 10/26（模拟器虚拟键盘不误判硬件键盘）。
  - 设备A 恢复搜狗默认输入法、关闭引擎日志、清空 Test input 与临时文件；
    最终 APK 已安装至 设备A 与 设备B。


## 分页预取与候选上限优化（2026-12-22 第五轮）

- **目标**：减少快速输入和翻页时的引擎开销，保持微信式“首屏一批 + 后台预取一批 +
  用户翻页/展开按需一批”，同时提高候选上限与云端大列表处理性能。
- **实现**：
  - `WeTypeKernel.kt`：
    - 首屏候选更新后若 `built.size < 25`，120ms 防抖后请求一个预取批次；
      触发前检查 `shellGeneration`、`moreLoadingGen` 与当前已加载数量，快速输入只保留
      最后一次输入的预取。
    - 更多候选区 `onVisibilityChanged` 仅在已加载 <25 时拉一个普通批次
      （`minTotal=loaded+1`，`prefetch=false`）；移除 `C()` hook，避免 holder `k(List)`
      追加后触发反馈循环。
    - `eve.dl` 翻页 hook 用 `before` 记录 `eve.c`、`after` 比较真实页码变化，并用
      `lastPagePrefetch` 记录当前 generation 已预取页码；仅当 `page>0`、页码确实变化、
      `page>lastPagePrefetch`、未在加载且已加载 <(page+2)*pageSize 时请求一个预取批次，
      不再级联到目标页容量，追加后的无变化 `dl` 重入不会重复拉取。
    - `MAX_LOADED_CANDIDATES=10000`。
  - `jinterop.c`：`MAX_CAND=10000`；`cache_clear` 按 `c->n`、`cid_copies_clear`
    按 `g_ct_n` 清理，避免每次按键 O(MAX_CAND) 清零；云端输入/联想候选按每批 32 拉取；
    `daemon_reply_cands` 改为单动态缓冲区一次写出。
  - `jni_bridge.c`：`WETYPE_MAX_CAND=10000`；bridge 读取缓冲从 1 MiB 提升到 4 MiB。
- **验证（设备A，APK `20261222123740`）**：
  - 正常输入 `wrixin`：每键 `first_page batch=10`、`WeType shell candidates 10`，
    约 125ms 后 `more added=26 want=26 prefetch=1 total=36`；
    展开更多候选区时已加载 36（≥25），不产生额外 `MORE`。
  - 快速输入 `w`→`wr`（两键间隔约 65ms）：`w` 的预取被 generation 取消，仅 `wr`
    在 124ms 后预取 `more added=26 want=26 prefetch=1 total=36`。
  - 首屏后立即展开更多候选区（<25）：先 `more added=10 want=10 prefetch=0 total=20`，
    随后后台预取 `more added=26 want=26 prefetch=1 total=46`。
  - 更多候选区连续翻页：每次下翻只拉一个预取批次，`total` 依次 36→62→88→114；
    修复了 `dl` 无变化重入导致一次翻页连拉两批（36→62→88）的问题；快速连续点下翻
    无重复请求或崩溃。
  - 云输入 `qingmingjieqianyuqingming`：`cloud pull type=2 raw=541 kept=541 filtered_g2=0`、
    `cloud merge ctype=1 local=10 cloud=541 out=541 ... branch=cloud_only`、
    `response=CAND count=541`，Gboard 正常显示 541 项（32/批约 25ms）。
  - 联想回归 `jintian` + 空格：本地联想 22 项，云端 `cloud pull type=3 raw=29 kept=29`、
    `merge type=3 local=22 cloud=29 out=29 branch=most_likely`，Gboard 更新为 29 项；
    期间云输入大回复 `count=594` 亦正常。
  - 设备A 已恢复搜狗默认输入法、关闭引擎日志、清空 Test input 与临时文件；
    最终 APK 已 `install -r` 至 设备A 与 设备B。


## SessionConfig 对齐微信 4.0.2（2026-12-22 第六轮）

- **依据（4.0.2 `SessionConfig` 构造器与 `i0.N2`）**：
  - Java 默认值：`with_async_session_wrapper/with_search_candidate_instantly_session_wrapper=true`、
    `enable_pre_input=true`、`enable_auto_most_likely=true`、`enable_user_hot_word_recommend=true`、
    `enable_local_correction=false`、`InputAugmenter.enable_exchange/insert_at_middle/skip=true`、
    `CloudProcessInputConfig.return_cnt=3`；`Y0.z()` 默认 true（`predict_next_n=1`），
    `feature.a.y()`（`cloud_input_delay_req_time`）默认 0。
  - `i0.j5()` 写 `WubiConfig.enable_pinyin/emit_unique_candidate/wildcard_comment=true`；
    `i0.N2` 设 `enable_hw_rare_words=feature.a.Z()`（默认 true）、
    `enable_user_hot_area_record=P2()`、`enable_voice_recorder=enable_text_recommend`；
    `i0.Z4()` 的 `GroupSyncInfo.func_switch` 在 Plus 关闭时为 0。
  - `i0.N2` 的云搜索/云候选/云纠错/`enable_text_recommend` 均带 `!N.F1()`（特殊键盘输入）；
    特殊输入包含数字/电话/日期时间及邮箱/密码类 `inputType` 变体。
- **实现**：
  - `jinterop.c`：补齐 `WubiConfig` 三项；`enable_hw_rare_words=1`；
    `search_min_interval=0`；移除旧 `WETYPE_CLOUD_NATIVE` 路径的 `return_cnt=10`。
  - 新增 `is_special_keyboard_input()`，在 `APP`/`CLOUD`/`PLUS`/`AUX` 路径下同步云开关、
    `enable_text_recommend`、`enable_voice_recorder`、云 Emoji/颜文字子开关；`APP` 更新
    inputType 后立即重算。
  - 新增 `apply_session_host_flags()`：按 `P2()` 语义计算 `enable_user_hot_area_record`，
    并按 `i0.N2` 设置 `safe_mode=!plus`；`KB`/`HOST`/`APP` 更新后同步。
  - 新增 `apply_group_sync_config()`：`func_switch` 在 Plus 关闭时为 0；`GROUP` 命令
    保存原始值并重算。
- **验证（设备A，APK `20261222133028`）**：
  - 普通测试输入：`session_profile ... input_type=32769 numeric=0 special=0 cloud_search=1
    cloud_ml=1 cloud_correct=1 text_rec=1 local_correct=0 safe_mode=0`；
    `wrixin` 候选首屏/预取正常（`first_page batch=10` → `more added=26 ... total=36`）。
  - 临时数字输入测试应用：`input_type=2 numeric=1 special=1 cloud_search=0 cloud_ml=0
    cloud_correct=0 text_rec=0 local_correct=0`，确认特殊键盘守卫生效；测试后已卸载。
  - 云输入长串仍可触发 `cloud_search_by_input_v` 请求；联想 `jintian` + 空格
    `cloud pull type=3 raw=29 kept=29`、`merge type=3 local=22 cloud=29 out=29` 正常。
  - 设备A 已恢复搜狗默认输入法、关闭引擎日志、清空 Test input 与临时文件；
    最终 APK 已 `install -r` 至 设备B。


## 运行时导入微信输入法 APK（2026-12-22 第七轮）

- **目标**：模块 APK 不再打包微信引擎 `.so`/词库，改由用户在模块设置页导入官方微信输入法 APK；去掉构建期 `dict_table.h`，构建不再依赖微信 APK。
- **去除构建期载荷**：
  - 删除 `app/src/main/assets/config/beta/`、`app/src/main/jniLibs/arm64-v8a/*.so` 与 `app/src/main/cpp/dict_table.h`；release APK 由 152MB 降至约 3.7MB。
  - `jinterop.c` 不再 `#include "dict_table.h"`，改为在启动时解析 `$WETYPE_DICT_DIR/index.json`（`name/type/version/is_cell`，最多 128 项）。
  - `jni_bridge.c` 在启动引擎前按依赖顺序 `dlopen` guest `lib/` 下的微信库（`LD_LIBRARY_PATH` 不再体现在 APK native dir 时仍可加载）。
  - `WetapBusinessApi` 改为从 `WetapLibs.directory`（guest `lib/`）按绝对路径加载，跳过会触发 `LogLogic` JNI 注册的 `libwechatxlog.so`（仅作为依赖加载）。
- **导入与运行时补丁**：
  - 新增 `EnginePage`（设置页「微信输入法引擎」）：状态显示、选择/替换官方 APK、清除；`EngineImport` 用 SAF 复制并校验 SHA-256，仅接受 `EngineSpecs` 已知版本（4.0.2 / 3.5.4，见 `EngineSpecs.kt`）。
  - 导入成功后通过 root（libsu，`/proc/1/root/...` 进入 init mount namespace）把 APK 和 meta 写入 Gboard 私有目录 `app_wetype_engine_guest/engine-import.{apk,meta.json}`。
  - `EngineDaemon` 读取 guest 内 meta，校验 SHA-256 后从导入 APK 提取 libs/assets，在 Kotlin `EnginePatcher` 中执行与 `prepare_engine.py` 相同的两处 `libwxhld.so` 补丁及 `libandroid.so` → `libandroi_.so` 依赖重写；成功后写 marker `runtime:4.0.2:<sha256>` 并删除临时导入 APK；增加跨进程文件锁与并发保护。
  - `WetapLibs.directory` 指向 guest `lib/`；`EnginePage` 清除会同时删除本地与 guest 的导入文件。
  - `scripts/prepare_engine.py` 仅保留为本地 bundled 开发载荷辅助脚本，不再生成 `dict_table.h`。
- **验证（设备A，APK `20261222143200`，3.7MB）**：
  - 模块设置页选择 `/sdcard/Download/wetype.apk` 导入：提示「导入成功：4.0.2」，日志 `engine push ok=true out=OK`；guest 目录出现 `engine-import.apk`/`engine-import.meta.json`（属主 u0_a57）。
  - 停掉模块进程后冷启动 Gboard：日志 `Importing WeType 4.0.2 engine payload`、`[dict] index.json entries=40`、`WeType engine ready`、`WeType engine net -> OK 0`；`libwxhld.so`/`libwxhld_jni.so`/`libandromeda.so` 均从 guest `lib/` 映射；`engine.payload` 为 `runtime:4.0.2:<sha>`，临时导入 APK 已删除。
  - 输入 `wrixin`：`shell candidates 10` → `more candidates appended 26 total=36` 正常。
  - 测试后 设备A 已恢复搜狗默认输入法、关闭引擎日志、清空 Test input、移除临时文件；最终 APK 已安装至 设备A 与 设备B（设备B 需在设置页导入 APK）。


## 未导入引擎时的首页状态与功能禁用（2026-12-22 第八轮）

- **行为**：模块已激活但未导入官方 WeType APK 时，首页状态卡片显示「未导入微信输入法 / 请先在下方『微信输入法引擎』导入官方 APK 后使用」；除「微信输入法引擎」入口外，全部功能控件禁用：
  - Gboard 卡片：拼音内核开关、引擎日志开关、拼写 Plus、辅助输入、设备关联/常用语/语音个人词典（Test input 始终可输入，不受导入状态影响）。
  - 仅保留「微信输入法引擎」可进入以导入 APK；导入成功后由 `Main` 共享状态刷新，状态卡片恢复「已激活」、全部控件恢复可用；清除导入后重新禁用。
- **实现**：
  - `StatusCard` 增加 `engineImported` 状态（模块未激活仍优先显示 LSPosed 未激活提示）。
  - `Main.kt` 用 `EngineImport.readMeta(context)` 初始化共享 `engineImported` 状态，`EnginePage` 导入/清除时回调更新；`HomePage` 将状态传给 `StatusCard`、`gboard()`、`SPGboardEntries`、`SPWeChatIdentity`（`TestInputField` 不再接收导入状态，始终保持可输入）。
  - 新增字符串 `module_status_no_engine` / `module_status_no_engine_desc`（中英文）。
- **验证（设备A，APK `20261222144125`）**：
  - 临时移除本地 `meta.json` 后启动模块：截图确认首页状态卡片显示未导入提示，内核/日志开关、拼写 Plus、辅助输入、设备关联、常用语、语音个人词典全部置灰禁用，仅「微信输入法引擎」可点击；Test input 保持可用（后续按用户要求固定不受导入状态影响）。
  - 恢复 `meta.json` 后首页状态恢复「已激活」，所有控件恢复可用。

## Gboard hook 按导入状态启用与导入清理（2026-12-22 第九轮）

- **Gboard 侧实际 hook 门控**：新增 `EngineGuest.isImported()`；`WeTypeKernel.setup()` 在安装任何 hook 前检查 Gboard 私有目录 `app_wetype_engine_guest/engine-import.meta.json` 是否为受支持版本，未导入时直接记录 `WeType kernel skipped: engine not imported` 并跳过全部 hook 安装与引擎/网络初始化。
- **进程重启**：统一由 `HostRestart.restart()` / `restartGboard()` 处理（导入/清除与首页分区重启按钮共用），通过 root 执行 `killall com.google.android.inputmethod.latin` 杀掉 Gboard 进程，使其下次启动按最新导入状态重新决定是否安装 hook；不使用 `am force-stop`，避免重置默认输入法等副作用。
- **清理与覆盖语义（不通过模块 root 删除文件）**：
  - 模块侧仅用自身权限删除模块私有 `files/wetype/`，并把 remote preference `engine_imported=false`；root 仅用于重启 Gboard（`am force-stop`，如果是当前默认输入法则恢复默认设置）。
  - Gboard 启动时 `WeTypeKernel.setup()` 读到 `engine_imported=false`，用 Gboard 自己 uid 清空其 guest 目录（`assets/`、`lib/`、`work/`、`engine.payload`、导入 APK/meta 等）并跳过全部 hook。
  - 导入/替换：模块用最小 root 命令只写入 `app_wetype_engine_guest/engine-import.{apk,meta.json}`（meta 带新的 `importId`），不执行任何 `rm`；`EngineDaemon` 在 Gboard 进程内比较 marker 中的 `importId`，不一致时先清理自己目录下旧提取载荷再重新提取，避免旧版本残留。
- **未导入提示**：首页状态卡片保持简短提示（请先在下方「微信输入法引擎」导入官方 APK）；「微信输入法引擎」页显示所需官方版本信息：版本名称 `4.0.2`、版本号 `60201`、校验用 `SHA-256`（同时 APK 的 MD5 为 `c7e916d7e4f16696efd46cc8e8c86b24`）。
- **验证**：设备A上清除后 Gboard 下次启动清空 guest 目录并跳过 hook；重新导入后从零提取、`WeType kernel ready`/`WeType engine ready` 正常；导入/清除后默认输入法仍保持 Gboard。
- **UI**：移除「清除已导入的 APK」条目多余的 `summary = ""` 占位。


### 提交后首删被隐形联想吞掉修复（2026-12-22）

- **现象**：输入 `ces` 空格选择「测试」后，有时联想条肉眼不可见，但第一次删除键不删除「试」，而是清掉遗留的联想状态。
- **原因**：`associationVisible` 只由 WeType hook 自己维护；Gboard 在提交后自行清空/隐藏候选视图时没有同步该状态，且 `showAssociation` 在渲染失败或随后被隐藏时仍可能留下 true。删除键分支只看该布尔值，于是吞掉第一次 DEL。
- **修复**：
  - 缓存 Gboard 顶部候选 holder；删除键拦截前用 `isAssociationVisible()` 检查 holder 实际可见（`VISIBLE && isShown`），不可见则视为遗留状态并放行删除。
  - 候选视图 hook 收到非 WeType `asyncList` 的更新时同步清除 `associationVisible`。
  - `showAssociation` 在 `append.invoke` 成功后才置 `associationVisible = true`。


### 子页面导航收起输入法（2026-12-22）

- **现象**：测试输入框保持焦点并展开输入法时进入任意子页面，输入框未失焦，输入法仍展开。
- **修复**：`Main.kt` 的导航与返回统一先调用 `focusManager.clearFocus()` 并通过 `InputMethodManager.hideSoftInputFromWindow(windowToken, 0)` 收起输入法，再执行 `backStack` 入栈/出栈。


### 输入法确认失焦（2026-12-22）

- **行为**：输入框统一设置 `ImeAction.Done`，按输入法回车/确认通过 `rememberDismissFocusAction()` 清除焦点并收起输入法（与 Miuix 示例一致）；切换页面时仍统一清除焦点并收起输入法。
- **回退**：已回退“点击输入框外部清除焦点”的 `TapOutsideFocusBox` / `trackFocusBounds()`，点击空白处不再自动失焦。
- **验证（设备A，APK `20261222175553`）**：聚焦测试输入框后点击空白输入法保持展开；按回车确认后 `mInputShown=false`。


### 模块未激活时禁用全部设置项（2026-12-22）

- `SPSwitch` 统一按 `LocalServiceReady` 门控：模块未激活时所有开关禁用且不写入偏好。
- 首页 `SPGboardEntries`（拼写 Plus、辅助输入及引擎入口均要求服务就绪；前两者还要求已导入引擎）、`SPWeChatIdentity`、`TestInputField`、`SectionTitle` 重启按钮均按模块激活状态禁用。
- `AuxInputPage` 模糊拼音入口、`EnginePage` 导入/替换/清除操作按 `rememberServiceReady()` 禁用。


### 常用语内容恢复换行（2026-12-22）

- **反编译核对（微信输入法 4.0.2）**：`ImeCustomPhraseEditView` 使用的布局 `ime_custom_phrase_edit_view_layout`（`r/n/cu.xml`）中：
  - 常用语内容输入框 `content_desc` 未设置 `singleLine/maxLines`，且 `D()` 通过 `getLineCount()` 动态调整内容/容器高度 → 支持多行换行。
  - 输入码输入框 `input_code_desc` 明确 `android:singleLine=true` → 单行。
  - 其他我们实现中的语音个人词典词条、设备名称、匹配码均为单行语义；测试输入框非原始功能，保留单行 Done。
- **修复**：移除常用语内容输入框的 `ImeAction.Done` / `onKeyboardAction`，恢复默认多行与回车换行；输入码、个人词典、设备名称、匹配码与测试输入框继续按 Done 失焦。


### Android 17 加载提取库只读修复（2026-12-22）

- **现象（设备B，Android 17 / targetSdk 37）**：重新导入后引擎本体可用，但常用语为空。
- **日志**：`wetap device code generation failed` → `UnsatisfiedLinkError: Attempt to load writable file: /data/user/0/.../app_wetype_engine_guest/lib/libc++_shared.so`，随后 `WeType engine net -> null`。
- **原因**：Android 17 Safer DCL 原生扩展要求在 targetSdk 37 应用里 `System.load()` 的 `.so` 必须不可写；guest 提取库原为 0600，Java 侧 `WetapBusinessApi` 加载失败，wetap 初始化/引擎网络登录失败，云端常用语同步不下来。
- **修复**：`EngineDaemon` 在提取/打补丁后及 `payloadReady` 复用分支调用 `markLibrariesReadOnly()`，对所有 guest `lib/*.so` 执行 `setWritable(false, false)`（独立于 Java `System.load` 的原生 `dlopen` 引擎库不受影响）。
- **注意**：已失败的 Gboard 进程内 `WetapBusinessApi` 类已被标记初始化失败，需要重启 Gboard 进程后生效。
- **后续（常用语仍为空）**：重启后 `WeType engine net -> OK 0` 已恢复，但 `user_hot_word` 本地 DB 仍为 0 条。`GROUP` 命令此前只更新 `SessionConfig.GroupSyncInfo`，未通知引擎组信息变化。现在 `GROUP gid,fs,hv` 值变化时构造顶层 `com/tencent/wxhld/info/GroupSyncInfo` 并调用 `group_info_changed(env, NULL, info)`，触发引擎向云端拉取常用语/词库同步；相同值重复推送不重复触发。
- **Wetap 初始化与官方 `C2073q` 对齐**：此前 `WeTypeWetap.initialize` 固定 `uin=0`、`needGetUin=false`、`uniqueId=""`，wetap `onInitEnd` 返回 `code=100002`，导致 wetap/引擎网络任务失败（云回调 `err_code 200008`、无常用语拉取）。现在：
  - 传入设备组配对 uin（无 uin 时使用 `needGetUin=true` + 持久化 `unique_id.txt`），初始化后调用 `net_start_receive_notify()`；`onInitEnd(code=0)` 时缓存返回 uin。
  - 实测 设备A：`wetap initialize ... receiveNotify=true`、`wetap init end code=0 changed=false uin=0`、`wetap ws connected=true`。


### 清除导入时的持久化数据清理范围（2026-12-22）

- 清除导入后 Gboard 侧清理范围扩展为：
  - 整个 `app_wetype_engine_guest/` 目录（`deleteRecursively`：assets/lib/work、`engine.payload`、`engine-import.*`、`.prepare.lock`、wetap/词库/用户词典等全部引擎持久化数据）；
  - Gboard `shared_prefs/gboard_wetype_dex_cache.xml`（DexKitCache 持久化缓存，新增 `DexKitCache.clearCache()`，使用 `context.deleteSharedPreferences`）。
- 设备A 验证：清除后 guest 目录消失、`gboard_wetype_dex_cache.xml` 消失、模块 `files/wetype` 为空，日志 `WeType kernel skipped: engine not imported (guest + cache cleaned)`。


### 常用语为空处理：宿主网络桥替换 libime_net（2026-12-22，历史临时方案；已由文末定稿取代）

> 注：本节写于当时，曾把登录失败归因于真实 `libime_net`/Cronet 不可用；后续实测修正为身份参数不匹配。宿主桥现已删除，最终统一 4.0.2 身份方案见文末。

- **现象**：设备B 关联组存在、`GROUP` 已触发 `group_info_changed`，但常用语仍为空。日志中 wetap 初始化/ws 正常后，引擎仍报 `Cronet network login result 6001`（使用 `LinuxBridge` 时 `5001`），随后云任务 `err_code 200008, resp_len 0`，本地 `user_hot_word` 始终 `key size:0, value size:0`。
- **当时判断（已被文末复盘修正）**：当时认为引擎进程内真实 `libime_net.so` 的 wetap/Cronet 登录无法完成，引擎未进入已登录网络状态，`4814-user_hot_word_pull` 等同步任务无法正常回调；另发现旧 `fetchGroupInfo` 把 `GetGroupInfoRsp.hot_words` 的载荷字段（2）误当作版本号（应为字段 1），并请求了剪贴板位，该项修正保留。
- **方案（参考 vtype-linux 的宿主代理）**：不再走 wetap/Cronet，改为模块内构建 `libime_net.so` 桩（`app/src/main/cpp/net_stub.c`），`EngineDaemon.copyOwnLibraries()` 在每次启动时覆盖提取的 `libime_net.so` 为桩库；桩库转发 `net_initialize` / `net_start_task_with_option` 到 `libgwt_engine.so`（`jni_bridge.c`）再由 Kotlin `WeChatPairing.ApiClient` 按官方 `api_v2` 协议联网（`AES-ECB` + ECDH + 签名头 + Snappy，复用已关联身份）。
  - `net_initialize` 直接回调 `code=0`：引擎登录结果变为 `Cronet network login result 0`，`WeType engine net -> OK 0`。
  - `4329/2` 云搜索：返回完整解密响应；实测 设备A `err_code 0, resp_len 240`，云端候选正常并入。
  - `4814/34`（组信息/常用语）、`41`/`42`（增量同步）、`44`（全量同步元数据）转发服务器；`43` 本地回 `{1:0}`，`91` 本地回空包；`60`（COS 凭证）拒答。
  - `fetchGroupInfo` 请求过滤 `1|4|8`（去掉剪贴板位 2），`hotWordVersion` 改读字段 1；设备B 修复后 `hv=36`。
  - `InitInfo.exptInfo` 云超时设为 1500ms（此前默认 200ms，云回调容易被丢弃）。
  - `PAYLOAD_VERSION` 升至 `wetype-4.0.2-v2`；`payloadReady` 命中时也会刷新模块自带的 `libime_net.so`/`libandroi_.so` 并重新置只读。
- **验证（设备B，APK `20261222211329`）**：
  - `Cronet network login result 0` → `WeType group sync id=<GROUP_ID_OLD> fs=47 hv=36` → `DoRequest 4814-user_hot_word_pull` → `HandlePullResp err code 0` → `Hard merge, remote size 4` → `User hot word loaded, key size:4, value size:4`；重启复用本地 DB 仍为 `key size:4`。
  - 同步增量拉取 `4814/42` 回调 `err code 0`，日志仅出现未开启快照下载的 `4814/60 failed`。
  - 设备A 恢复默认搜狗输入法、关闭引擎日志、清理临时文件。


## 真实 libime_net 登录复盘与版本升级可维护性评估（2026-12-22 追加）

### 1. 真实登录失败根因（取代此前“Cronet/网络栈坏掉”的判断）

- **现象**：真实官方 `libime_net.so`（临时调试 worktree 中不覆盖成 `net_stub.c`）加载和 wetap WebSocket 都正常（`wetap ws connected=true`），但 `/oauth_pubkey_v2` 返回 HTTP 400，随后 `get dh fail, server error: 6001` / `Cronet network login result 6001`。当时误以为 6001 是 Cronet 登录错误码，甚至把响应体当成 `invalid header`。
- **实测抓包（临时给 `libime_net.so` 打进 PLT/函数日志 cave，再恢复原始日志库）**：
  - `CronetAPI::StartHttpRequest` 的真实请求头与 `HttpWithCronet::AddHeader` 打印值全部合法：`Kb-OsType=1`、`Kb-Version=4.0.2.60201`、`Kb-SystemVersion=35`、`Kb-PackageType=3`、`Kb-Scene=3`、`Kb-TaskId=2147483646`、`Kb-TraceId` 16 位小写字母、`Kb-BodyMd5` 大写 MD5、`Kb-Uin=<UIN_LEGACY>`、`Kb-DeviceCodeRestrictionV2=1`、`Content-Length=208` 等。
  - `Kb-Sign` 按协议串接 `Kb-OsType,Kb-Version,Kb-Scene,Kb-TimeStamp,Kb-BodyMd5,Kb-TraceId,Kb-TaskId + SALT` 做 SHA-256，与日志值一致；`Kb-BodyMd5` 与真实 body 字节严格一致（208 字节）。
  - `/oauth_pubkey_v2` 返回体其实是 6 字节 `fail\n\n`（`wire_len=6`），`6001` 是引擎把 HTTP 400 映射成的本地错误码，并不是网络栈/Cronet 故障。
  - 解密请求体 `ECDHPubKeyReq_V2` 后：field3（由 `Context+0x49` 决定，`net_initialize` 路径固定 0）、field4 为 wetap 设备码 `<DEVICE_CODE_WETAP>`、field5 为 `InitInfo.uin` = 配对身份 uin `<UIN_LEGACY>`；而该 wetap 设备码由 `WetapBusinessApi` 初始化时对应生成的 wetap uin 是 `<UIN_WETAP>`（缓存在 `work/b/uin.txt`）。
  - Python 服务器对照（同一请求体/头、同一时间戳与签名框架）：field3=1 或 field5 改为 wetap uin（<UIN_WETAP>）时 HTTP 200；field5 使用配对 uin 且 field3=0 时 HTTP 400 `fail\n\n`；field3=0 且无 field5 时为 400 `invalid request parameter`。说明服务端校验 body 中 uin 与 device_code 的绑定，问题在传入的 uin 身份不匹配。
  - 把 `EngineDaemon` 传给 `NativeEngine.start` 的 `WETYPE_UIN` 改用 `work/b/uin.txt` 的 wetap uin（与 `wechat_identity` 的 uin 区分）后，真实 `libime_net` 登录变为 `Cronet network login result 0`、`OnHandshakeEnd ... completed_handshake:1`，无需替换 `libime_net`。此前临时修改的 `libandroid_shim` 假 `ALooper` 不是根因，最终也不需要。
- **两个身份不能混用**：
  - `WeChatPairing` 旧配对身份：`device_code=<DEVICE_CODE_LEGACY>`、`uin=<UIN_LEGACY>`，按 3.5.4 兼容协议（`VERSION=3.5.4.57423`、`Kb-PackageType=2`、`Kb-SystemVersion=34`、`Kb-Scene=1`）注册和调用 `api_v2`；设备组/常用语/个人词典都挂在它的 uin 下。
  - 引擎真实 wetap 身份：`device_code=<DEVICE_CODE_WETAP>`、`uin=<UIN_WETAP>`，由 `WetapBusinessApi`/libwetap_business 在 4.0.2 流程（本机 `device_info + packageType=3 + systemVersion=35`）注册。实测把配对身份直接喂给 4.0.2 的 `net_initialize`（field3=0）或 `WeTypeWetap.initialize` 都会 400 `fail`；只有 wetap 身份对应的 uin 才能通过。
- **结论**：真实网络栈本身可用，登录坏是“引擎使用 wetap device_code，但 `InitInfo.uin` 填了配对身份 uin”的参数错配。直接替换宿主网络桥暂时不安全：否则引擎用 wetap uin 登录后，`4814/34/41/42/44` 和 `4329/2` 会查到 wetap 账号而不是已关联组的配对身份 uin，现有常用语/个人词典/设备组同步会失联。要彻底去掉宿主网络桥，需先把模块配对/设备组/个人词库/常用语全部统一到 wetap 身份（经 `libwetap_business`/`net_start_task` 走官方原生网络任务，清理 `WeChatPairing` 独立身份或迁移已有身份），再移除 `net_stub.c`、`jni_bridge.c` 的 `gwt_net_*` 和 Kotlin `EngineDaemon.performNetTask`/`ApiClient`。在身份统一前保留宿主桥是兼容现有已关联设备的现实方案。

### 2. 运行时导入/替换微信输入法版本的可维护性评估

| 风险点 | 当前实现 | 升级/换版时的影响 |
| --- | --- | --- |
| 版本校验与补丁偏移 | `EngineSpecs.kt`（Kotlin）与 `scripts/prepare_engine.py`（Python）各自硬编码 4.0.2/3.5.4 的 SHA-256、MD5 及 `scanSignature`/`fakeAppenderSite`/`fakeAppenderAfter`/`cave` 四个偏移 | 每次升级都要反汇编找偏移并同步改两处；漏改会导入失败或补丁错位；仅 `scan_signature` 校验了原指令模式，cave 区域未校验语义/空间内容 |
| 运行时二进制补丁 | `EnginePatcher` 直接改 `libwxhld.so` 指令（`ret`/分支 cave）并把 `libwxhld_jni.so`、`libandromeda.so` 的 `DT_NEEDED libandroid.so` 替换为 `libandroi_.so` | 依赖特定版本 `.text` 布局与 ELF 段/字符串；新版本函数重排、stripped 变化或依赖拆分就失效；补丁 cave 偏移越界/被新代码占用不会在编译期发现 |
| fake-JNI harness | `jinterop.c` 约 4.2k 行，硬编码 `com/tencent/wxhld/info/*` 类名、字段名/类型、方法名、字段序列化与 3.5.4/4.0.2 SessionConfig/回调默认值；缺字段走自动补全（空串/0/空对象） | 新版新增/改名 Java 字段或回调时不会报错，只会静默填默认值（行为漂移难定位）；需维护字段清单+verbose `[env]` 对照日志与回归用例 |
| 原生网络桥与协议漂移 | `net_stub.c` 替换 `libime_net.so`；`libgwt_engine.so` 只拦截 `4814/34,41,42,43,44,91,60` 与 `4329/2`；`WeChatPairing` 自行实现 `api_v2` 加密/签名/ECDH/Snappy 和 3.5.4 兼容身份协议；引擎版本/包类型/系统版本在 `jni_bridge.c` 与 Kotlin 多处硬编码 | 官方引擎/服务端协议升级时宿主桥不会自动跟随（例如 `api_v2` 字段、压缩、Endpoints、设备限制 v2/field3 语义、新任务命令）；版本字符串与真实导入版本还需人工同步 |
| 引擎/宿主耦合 | `EngineDaemon`/`WeTypeKernel` 固定 `PAYLOAD_VERSION`、候选上限、命令协议（`B/T/S/DL/EV/SYL/...`）、`WetapBusinessApi` 等 | 换引擎版本可能同时要改 C harness、Kotlin 命令层、JNI 桥、网络桥和文档；仅支持 `EngineSpecs` 白名单内 SHA-256 的 APK |
| 运行环境 | `libandroid_shim.c`（假 `AAssetManager`/`ALooper`）、guest 库只读（Android 17 Safer DCL）、进程内 fake JNI 与 Gboard hook | 新 Android 版本/新 Gboard 版本可能改变 JNI/AssetManager/ALooper/包类结构；目前靠运行时日志和真机回归验证，缺自动化冒烟测试 |

**建议（按收益/成本排序）**：

1. 把版本偏移、哈希、命令/协议常量收敛为单一真源（例如一个 JSON/生成脚本同时产出 Kotlin 与 Python 所需 spec，或 Python 直接调用 Kotlin 同一份校验逻辑），并在导入时校验 ELF 结构、函数字节模式与 cave 区域有足够空间。
2. 为每个受支持版本保留一组**最小自动登录/候选冒烟检查**：导入后验证 `libwxhld.so` 两处补丁字节、`libime_net.so` 真实加载、`Cronet network login result 0`、候选生成与一次云同步响应；换版前在 设备A上跑完再发布。
3. 若要彻底移除网络桥重实现，先把 `WeChatPairing` 的身份/密钥/设备组 API 迁移到 wetap 身份（复用 `libwetap_business`/`libime_net` 原生任务接口，避免再复制 `api_v2`），并用 `InitInfo.uin = work/b/uin.txt`（wetap uin）启动真实 `libime_net`；在此之前不要把配对身份 uin 传给真实引擎网络登录。
4. 在迁移完成前保持宿主桥为显式、可替换的边界层（`gwt_net_*` 接口+独立 `ApiClient`），并清理未使用的旧 wetap 代码或将其明确标为迁移预备；不要在多个 Kotlin/C 文件中继续扩散新的协议常量。
5. 长期目标是使用真实 `libime_net`/`libwxhld_jni` 的网络栈，减少自实现协议对微信服务端升级的脆弱性；当前已证明只差身份统一与配置对齐，而非网络栈不可用。


## 身份全部统一与移除宿主网络桥（2026-12-22 最终定稿）

本节取代前文“临时宿主网络桥”“保留 WeTypeWetap/wetap 身份”等阶段性结论。

### 实现

- **统一协议 402**：`WeChatPairing` 升级到官方 4.0.2 注册/请求协议
  （`PROTOCOL=402`、`VERSION=4.0.2.60201`、`Kb-SystemVersion=35`、
  `Kb-PackageType=3`、`Kb-Scene=1`）。新身份同时用于：
  - 模块 UI 的设备组/常用语；个人词典 API（`4814/34/30/31/32/40/79/35/92/93/94/99`）。
  - 引擎真实 `libime_net` 的 `/oauth_pubkey_v2` 登录（field3=0）与全部原生同步/云任务。
- **自动迁移旧身份且保留设备组**：`WeChatPairing.ensureUnifiedIdentity` 对旧
  3.5.4 身份注册新 4.0.2 身份；若旧身份在组内，用旧身份 `4814/30 createMatchCode`
  → 新身份 `4814/31 bindMatchCode` → 旧身份 `4814/40 matchCodeStatus` +
  `4814/32 realBind` → 新身份 `4814/38 pollBindResult`，并校验 groupId 一致。
- **身份持久化/跨进程同步**：
  - Gboard 进程把最终统一身份写入 `app_wetype_engine_guest/identity.json`；
    启动优先复用该文件或 pref 中的 protocol=402 身份，不再重复迁移。
  - 模块进程 `Activity Main` 打开后由 `IdentitySync.sync()` 用 root 读取
    guest `identity.json` 写回 remote pref `wechat_identity`；旧 pref 则执行迁移、
    同时写 pref 与 guest 文件。
  - Gboard 进程无法写 LSPosed remote preferences（`putString` 返回 false），因此
    guest 文件是 Gboard 侧持久化的权威副本。
- **真实登录与组同步时序**：`EngineDaemon.networkLogin()` 通过真实
  `EngineDaemon`→`jinterop.c` `harness_net_login` 调用 `init_network` +
  `network_login`，传统一身份的 `device_code`。登录异步完成（约 270ms 后
  `Cronet network login result 0`）；`WeTypeKernel` 等登录完成后再拉取
  `GetGroupInfo` 并下发 `GROUP gid,fs,hv`，避免启动即丢失组同步。
- **宿主网络桥彻底移除**：
  - 删除 `app/src/main/cpp/net_stub.c` 与 CMake stub 目标（模块 APK 不再携带
    `libime_net.so`）；`copyOwnLibraries()` 只复制 `libandroi_.so`。
  - 删除 `jni_bridge.c` 的 `gwt_net_*`/`netComplete`、`jinterop.c` 的
    `g_net_task_mid`/相关回调、`NativeEngine.netTaskHandler/onNetTask`、
    `EngineDaemon` 的 `ApiClient`/`netExecutor`/`performNetTask`。
  - 删除未使用的 `WeTypeWetap.kt`、`WetapLibs.kt`、
    `com/tencent/wetap/business/*.java` 与 proguard keep 规则。
  - 保留官方 COS 预签名 URL 的宿主 HTTPS 传输 `WeTypeCos`（与官方客户端一致，
    不是协议重实现）。
- **旧安装升级兼容（设备B 路径）**：
  - 提取 marker 加入 `EngineGuest.PAYLOAD_VERSION`（`wetype-4.0.2-v3`），旧 marker
    自动失效；仅 payload 版本变化且同一 importId 时保留 `work` 用户数据。
  - guest 缺少 `engine-import.apk` 时（旧版本成功后已删除）不先清空现有派生
    payload；模块打开后 `EngineImport.ensureGuestPayload()` 通过 root 把模块私有
    `files/wetype/wetype.apk` 与 meta 重新推送到 guest 并重启 Gboard，Gboard 再提取
    真实 `libime_net.so`。若模块 UI 未打开，Gboard 本轮启动会保留旧数据并等待刷新。
  - 模块本地 meta 缺 `importId` 时自动补齐并同步，避免每次打开重复推送。

### 设备A 实测（Android 15，x86_64+arm64 转译）

- **身份迁移与同步**：
  - 旧 3.5.4 身份 `<UIN_LEGACY>` 迁移到 4.0.2 身份 `<UIN_NEW>`，
    日志 `WeType identity migrated protocol=402`；加入原组 `<GROUP_ID>` 成功，
    `WeType group sync id=<GROUP_ID> fs=47 hv=1`。
  - 模块 UI 打开后 remote pref `wechat_identity` 变为 502 字节 protocol=402 JSON
    （原 489 字节旧 JSON），guest `identity.json` 为 495 字节同一身份；后续重启
    不再出现迁移日志，组 id 与新身份保持一致。
- **真实引擎网络与组同步**：
  - 新身份下真实 `libime_net.so`（1106432 字节）登录
    `Cronet network login result 0`；修复异步时序后日志
    `WeType group sync id=<GROUP_ID> fs=47 hv=2` 后出现
    `DoRequest 4814-user_hot_word_pull`、`4814-sync_user_dict_incremental_data`、
    `4814-user_clean_up_pull`、`4814-user_dict_ful_sync_fetch`、
    `4814-user_dict_full_sync`、`4814-apple_cos_token`，回调 `HandlePullResp ... err code 0`。
  - 云候选：在测试输入框输入 `nihao`，引擎真实网络发起 `DoRequest 4329-input`，
    回调 `Callback: 3, resp_len:108` / `Callback: 2, resp_len:240`，
    `Cloud callback arrived ... err_code 0`、`resp.body().candidate_size():1`，
    `Emit cloud search by input result`。
- **常用语云端闭环**：
  - 通过模块广播向引擎添加常用语「测试常用语」：`set_user_hot_word ok=1` →
    `Push to remote` → `4814-user_hot_word` 请求 `HandlePushResp err code 0` →
    `Current version updated to 2`。
  - 清空 guest `work` 并重启 Gboard：组同步 `hv=2` → `user_hot_word_pull` →
    `HandlePullResp group id <GROUP_ID>, version 2` → `Hard merge, remote size 1`
    → `User hot word loaded, key size:1, value size:1`。
- **词库/COS 全量同步**：
  - `4814-user_dict_full_sync` 上传/下载回调正常：`cos upload job=1 code=0`、
    `Cos job done, job id:1, err:0, state 2, job size: 1`、
    `Update self done, Encrypt key ver: 1`、`UserDictFullSyncInfoUpdate ... err:0`。
  - 日志 `user_dict_upload.cpp:106 Cos job done, but job id mismatch ... cache job id:-1`
    来自另一个未启动的 silent-upload 监听对象；实际 async 上传状态机
    `user_dict_upload_and_do:376` 已成功完成并更新状态，不影响全量同步。
- **升级自动重推验证**：
  - 安装新 APK `20261222231535`（删除宿主桥与 wetap 代码）后打开模块 UI：
    `engine push ok=true out=OK` → Gboard 重启 `Importing WeType 4.0.2 engine payload`
    → guest `libime_net.so` 恢复真实 1106432 字节 → marker 为
    `runtime:4.0.2:<sha>:test-unify1:wetype-4.0.2-v3`。
  - 旧 `work` 保留：启动即 `User hot word loaded, key size:1, value size:1`；
    随后 `Cronet network login result 0`、`WeType group sync id=<GROUP_ID> fs=47 hv=2`。
- **设备B 旧导入状态**：验证前保持原 APK/旧 guest stub 不动以保留在线常用语；
  升级到新 APK 后首次打开模块 UI 会走上述 `ensureGuestPayload` 自动重推并保留
  `work`；无模块交互时启动会保留旧派生数据等待刷新，不会先清空。

## 模块侧自动学习词库与同步详情页（2026-12-23）

- 设备关联区域只读入口「自动学习与同步」（`CloudPage.SYNC_STATUS` /
  `SyncStatusPage.kt`），支持下拉刷新，不提供任何写入或删除操作；中文资源补齐到
  `values-zh/strings.xml`（此前默认资源英文且 `values-zh` 缺少该页条目）。
- 自动学习词库展示（不再展示与外部常用语管理重复的 common phrases）：
  - 引擎将自动学习的用户词保存在 guest `work/userdict/v5/<timestamp>/` 的
    LevelDB（SSTable `*.ldb` + WAL `*.log`）。实际用户词 key 为
    `!v2u!<拼音>`，value 为若干条记录：每条 51 字节 header（offset 1 为
    u16 词字节长度，offset 7 为 u32 最近学习时间秒）后跟 UTF-8 词字节；
    同一个拼音可对应多个词。
  - 新增只读解析器 `UserDictStore`（纯文件读取，不调用引擎、不修改数据库）：
    解析 SSTable footer/index/data block（支持 Snappy 压缩）与 WAL 记录，
    按 user key 合并最新 sequence、跳过 tombstone，展开 value 中的多条词记录，
    按最近学习时间倒序返回词/拼音/时间，最多展示 1000 条并汇报总数。
  - 实测 设备B 本地词库解析出 4160 条词条（含「复测」「模块」「老版本」等
    最近输入学习词），按时间倒序；临时单测读取真实落盘副本验证通过。
- 同步机制与时间展示：
  - **增量同步时间来源修正**：`work/userdict/persistent_data/user_dict_upload.bin`
    首字段是引擎静默上传（`user_dict_upload.cpp`）的成功时间，由宿主功能配置
    `user_dict_upload_switch` 控制；本模块的假 JNI 宿主未提供
    `WxhldClientConfigAPI` 功能配置，日志 `TryUpload return, switch off`，该字段
    永远为 0，与增量同步无关。
  - 真正的增量推送/拉取成功时间持久化在 LevelDB 的
    `!dcsc!CurrentInfoV3` 最新 value：offset 8/16 为本地/云端消息 ID，
    offset 24/32 为设备组 ID/功能开关，offset 40/48 为上次增量推送/拉取成功
    时间（毫秒，`last_push_ok_time` / `last_pull_ok_time`）。`UserDictStore`
    按 sequence 取该 key 最新版本并解析；`user_dict_upload.bin` 继续提供同步配置
    更新时间与静默上传 max_msg_id。
  - 页面「本地同步状态」展示：上次增量上传成功时间、上次增量拉取成功时间、
    同步配置更新时间、本地消息 ID、云端消息 ID；设备组 ID/功能开关/设备数来自
    `GetGroupInfo`（4814/34）。
  - 页面说明设备组词库同步机制：4814 增量上传/拉取 + COS 全量上传/下载；
    常用语与语音个人词典走独立通道，不在此页展示。
- 页面顺序：简介、同步机制、本地同步状态、设备组在前，自动学习词库列表置于最后；
  列表上方不再显示排序提示小字。
- 设备A 实测（APK `20261223021726`）：
  - 启动同步日志 `PushIncremental, req id 3 done, local_msg_id updated to 4`、
    `HandlePullIncremental ... err code 0`；页面显示上次增量上传/拉取成功时间
    `2026-12-23 02:18:34`、同步配置更新时间 `2026-12-23 02:18:28`、
    本地消息 ID `5`、云端消息 ID `6`，设备组 ID `<GROUP_ID>`。
  - 页面底部「自动学习词库」显示最近学习词条（含「新闻」等）及拼音/时间，
    按最近学习时间排序；下拉刷新正常。
  - 测试后 设备A 已恢复搜狗默认输入法、关闭引擎日志、通过「清除已导入的 APK」
    清除导入状态，并清理 guest/DexKit/临时文件。


## 跨设备剪贴板同步（2026-12-23）

- 协议依据官方 4.0.2 客户端（`ImeClipBoardManager` / `GetGroupInfo` / `SendClipboardMsg`）：
  - 拉取：`GetGroupInfo`（4814/34）`filter=03`（设备列表 + 剪贴板），`currentClipboardVersion`
    传本地已知版本；响应 `GroupInfo.clipboardMsg`（field 3）含
    `version/type/binaryData/expireAt/expiration/fromUin/traceId`。
  - 上传文本：`SendClipboardMsg`（4814/36），`ClipboardMsg` type=1（`TypeTextOri`）、
    `binaryData` 为 UTF-8 文本、16 字符随机 `traceId`；响应返回版本号。
  - 群功能开关 `func_switch` bit 0（`FunctionSwitchClipboard = 1`，当前 `47`）控制是否同步；
    `fromUin` 等于本机、发送者不在设备组、超过有效期或类型的消息不应用。
- 实现（初版）：
  - `WeChatPairing` 新增 `fetchClipboardState`、`sendClipboardText`、
    `ClipboardMessage`/`ClipboardState` 解析；`syncTimestamp` 增加 5 分钟缓存避免轮询重复请求
    `/timestamp`。
  - 初版 `ClipboardSync` 每 3 秒用当前版本轮询并校验设备组成员；该轮询已在下方『剪贴板同步
    改为官方推送行为』中移除。
- 初版 设备A 实测（APK `20261223023747`）：
  - 启动 `WeType group sync id=<GROUP_ID> fs=47 hv=2` 后
    `clipboard sync configured group=<GROUP_ID> funcSwitch=47 uin=<UIN_NEW>`、
    `listener registered`。
  - 本地复制文本 `abc` 后日志 `clipboard sync sent chars=3 version=2`。
  - 临时注册第二设备（uin <UIN_TEMP>）加入设备组并从其发送
    `clipboard-sync-remote-test`：设备A 日志 `fetched version=3 type=1 from=...`、
    `applied remote chars=26 version=3`；在测试输入框 Ctrl+V 粘贴得到
    `clipboard-sync-remote-test`，验证系统剪贴板已被远端内容更新。临时设备已通过
    4814/35 解绑，设备组恢复原 4 台设备。
  - 测试后 设备A 恢复搜狗默认输入法、关闭引擎日志、清除导入状态及 guest/DexKit/临时文件。


## 剪贴板同步改为官方推送行为（2026-12-23）

- 官方 4.0.2 行为依据（jadx `com.tencent.wetype.plugin.hld.candidate.a0` /
  `model.q` / `group.c`）：
  - `PushClipboardMsg`（eventType 4，`Push.PushClipboardMsg{groupId=1,msg=2}`）
    主动推送后直接校验版本并及时应用；eventType 7 触发一次强制的
    `GetGroupInfo(filter=FilterClipboard)` 补拉。
  - `GetGroupInfo` 的剪贴板查询默认按约 60 秒节流（`kv_key_get_clipboard_timestamp`），
    仅在键盘窗口显示、WS 连接恢复（`WsConnectionResume`）等场景按需刷新，没有周期轮询。
  - eventType 2/5/6/8/9/10 为设备组/常用语/功能开关/成员变化，官方据此刷新组信息或
    更新开关。
- 实现：
  - 恢复最小 wetap business SDK 宿主（`com/tencent/wetap/business/*`、`WetapLibs` 与
    ProGuard keep），新增 `WeTypePush` 在 Gboard 进程内以统一 4.0.2 身份初始化
    `WetapBusinessApi`（scene=2、packageType=3、appVersion=4.0.2.60201）并调用
    `net_set_socket_ready_callback(true)` + `net_start_receive_notify()`；它只负责长连接
    推送，不替代引擎自身的真实 `libime_net` 登录/同步。
  - `WeTypePush` 转发 notify 与 WS 状态；`WeTypeKernel` 将 eventType 4/7 交给
    `ClipboardSync.onPushNotify`，2/5/6/8/9/10 解析 `PushGroupFuncSwitch` 后刷新
    `GetGroupInfo`、重新下发引擎 `GROUP` 并更新 `ClipboardSync.configure`。
  - `ClipboardSync` 移除 3 秒定时轮询：注册剪贴板监听后本地复制仍走 4814/36 上传；
    远端通过 eventType 4 直接解析 `PushClipboardMsg` 应用，eventType 7 强制拉取；
    `onStartInputView`（键盘窗口显示）与 WS 重连触发节流后的 `GetGroupInfo`，节流
    间隔 60 秒并持久化 `last_fetch_at`；校验版本、发送者、成员、有效期和 funcSwitch
    bit 0。`WeChatPairing` 新增 `parsePushClipboard` / `parsePushGroupFuncSwitch`。
  - 同步页/设备组页与 `GROUP_SYNC` 广播接口不变；清除导入 APK 仍清理剪贴板持久化状态。
- 设备A 实测（APK `20261223090117`）：
  - 导入 4.0.2 引擎后启动：`wetap init end code=0`、`wetap init finished=true`、
    `wetap receive_notify=true`、`wetap ws connected=true`；随后
    `WeType engine net -> OK 0`、`Cronet network login result 0`、
    `WeType group sync id=<GROUP_ID> fs=47 hv=2`、`clipboard sync configured ...`；
    输入 `nihao` 云端 4329 回调 `err_code 0` 正常，确认 wetap 长连接与引擎网络可并存。
  - 空闲超过 5 分钟 `last_fetch_at` 保持不变（无周期轮询）；打开键盘后
    `last_fetch_at` 更新一次，60 秒内再次打开键盘不重复刷新（节流生效）。
  - 使用仍在设备组中的旧身份 `<UIN_LEGACY>` 发送 `push-remote-test-123`：设备A 日志
    `clipboard sync push version=4 type=1 from=<UIN_LEGACY>`、
    `clipboard sync applied remote chars=20 version=4`，prefs `version=4`；证明推送直接
    应用且未依赖轮询。
  - 测试后 设备A 恢复搜狗默认输入法、关闭引擎日志、清除导入状态及 guest/DexKit/剪贴板
    prefs 和临时文件。


## 跨设备同步开关页与入口调整（2026-12-23）

- 协议依据官方 4.0.2 Hermes 页面（`general.hbc` 反编译）：
  - `RequestSync.SetGroupFuncSwitchReq`：`uin=1(uint64)`、`platform=2(uint32)`、
    `groupId=3(uint64)`、`funcSwitch=4(uint64)`；响应 `errCode=1(int32)`；
    对应 `4814/39`（`CMDID_SYNC_SET_GROUP_FUNC_SWITCH = 39`）。
  - `GroupFunctionSwitch` 位：`FunctionSwitchClipboard=1`、`FunctionSwitchUserHotWords=2`、
    `FunctionSwitchUserDict=4`、`FunctionSwitchVoiceRecap=8`。官方页面切换后调用该接口，
    成功后更新本地 GroupInfo。
- 实现：
  - `WeChatPairing` 新增 `FUNCTION_SWITCH_*` 位常量与 `setGroupFuncSwitch`（4814/39）。
  - 新增 `CrossDeviceSyncPage`（`CloudPage.CROSS_DEVICE_SYNC`）：
    - 「跨设备复制粘贴」（bit0）、「同步个人词库」（bit2）、「同步常用语」（bit1）三个开关；
    - 切换时保留其它位（AI 录音笔等），调用 4814/39；成功后立即广播
      `ACTION_GROUP_SYNC` 更新 Gboard 引擎组同步与剪贴板配置，失败回滚并提示。
  - 入口放在 `SPWeChatIdentity` 的「关联设备」下方；未关联设备时页面显示未关联提示。
  - 原「自动学习与同步」入口/页面标题改为「自动学习」，摘要改为「只读查看自动学习的词库」。
  - UIN 脱敏：关联设备摘要只显示「已关联」；设备组未知设备不再回退显示 UIN，显示「未知设备」。
- 设备A 实测（APK `20261223091555`）：
  - 首页「关联设备」下方出现「跨设备同步」，摘要显示「已关联」不带 UIN；
    进入页面显示三个开关且初始均开启（func_switch=47）。
  - 逐项开关往返测试：复制粘贴关闭/开启 46/47、个人词库关闭/开启 43/47、
    常用语关闭/开启 45/47；服务端 `GetGroupInfo.func_switch` 与 UI 状态一致，最终恢复 47。
  - 测试后恢复搜狗默认输入法、清除导入状态、guest/DexKit/剪贴板 prefs 与临时文件。


## 技术债清理（2026-12-23）

- 移除未使用的 `WeChatPairing.ApiClient` 旧宿主网络桥客户端。
- 移除 `EngineProtocol.ACTION_SNAPSHOT` / `EXTRA_SNAPSHOT_JSON` 与 `WeTypeKernel`
  的旧 snapshot 兼容分支；未知广播 action 直接返回 `unknown_action`。
- 移除 `EngineDaemon` 的 bundled 引擎回退路径；只接受运行时导入的官方 APK。
- 仅保留官方 4.0.2 支持：移除 `EngineSpecs` 中未验证的 3.5.4 条目与遗留
  `scripts/prepare_engine.py`、`jniLibs/assets/dict_table` 忽略项。
- 移除 `jinterop.c` 中仅由 `WETYPE_CLOUD_NATIVE`/`WETYPE_GROUP_SYNC` 环境变量
  启用的旧网络/组同步分支；默认版本字符串统一为 4.0.2。
- `ClipboardSync.clear()` 现在移除系统剪贴板监听并重置 `started`，修复监听器泄漏；
  `CrossDeviceSyncPage` 广播失败与 `EngineImport.writeGuestIdentity` 失败记录日志。
- 「跨设备复制粘贴」摘要改为仅描述文本（当前未实现图片剪贴板）。
- README 重写为当前运行时导入架构；ENGINE_CONTRACT 修正 wetap ABI 说明。
- 新增 JVM 单测：`Secp128r1` ECDH 对称性、`Snappy` literal/copy 解码、`EngineSpecs`
  白名单校验。
