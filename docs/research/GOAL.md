# GboardCloudPinyin — 目标与进度

## 目标

- LSPosed 模块，让 Gboard 中文拼音使用百度 Web（默认）、搜狗 `mobile_pb.php` 或微信联网云拼音。
- 取回全部云候选；默认云候选优先，也可关闭开关保留 Gboard 原生第一个候选。
- 云候选与原生候选去重；保留原生首词时，与原生第一个候选相同则跳过。
- 内置 DexKit 查询缓存（`DexKitCacheBridge` + SharedPreferences）。
- 提供云拼音总开关、云服务选择、云候选优先开关与上下文发送开关。
- 设备A 由助手测试；设备B 安装后由用户测试。

## 已验证（设备A，Gboard 18.8.3 arm64）

- 模块注入正常（热重载已下线，安装更新后需重启目标进程）；DexKit 动态定位正常（`aegz`、`OutputProcessor` 候选事件）。
- DexKit native：模块只打包 `arm64-v8a`，直接 `System.loadLibrary("dexkit")`；
  设备A 的 abilist 含 `arm64-v8a`，无需按 ABI 解压或写缓存目录。
- 搜狗 pb 请求：field 7 input、16 formatVersion=11、21 maxRet=32、22 onlyPerfectMatch；
  上下文 field 3/5（UTF-16LE）。
- 候选注入点在 `OutputProcessor.cx`（B=9 候选事件）。
  云候选以 rank=0 插入；关闭“云候选优先”时实测候选条为：
  `你好 | 米好 | 米浩 | 米号 | 米豪 | 密号 | …`，原生第一个保留在第一位。
- 展开箭头可看到全部云候选（祢好/米昊/米蒿/糸好/宓浩/弥昊/…）。
- 点击云候选可正常提交（实测选择“米好”后上屏）。
- 软键盘（点击屏幕按键）与物理键盘（`input text` 硬件按键事件）均验证通过：
  物理键盘输入 `nihao`（关闭云候选优先）得到 `你好 | 你号 | 泥嚎 | 拟好 | 倪好 | 尼嚎`，
  云 top 与原生第一相同（你好）时被跳过，从第二位的云候选继续。
- 云拼音总开关：关闭后新输入不再注入，恢复原生候选；打开后立即恢复。
- 云请求异步：先显示原生候选，结果到达后刷新；实测 `tierbotai` 先显示 `体而薄胎 | 提尔 | 题 | 体 | 提`，
  约 120ms 后刷新为 `替尔泊肽 | 提尔博泰 | 替尔伯肽`（百度，云候选优先）。
- 异步刷新点：`DualCandidatesViewController` 第二次收到列表时 holder 已满会跳过可见候选栏，
  因此对异步推送的列表实例先重置 holder 再重绘；同步缓存命中路径不重置。
- 失败处理：用 iptables 按 Gboard UID 阻断网络实测，原生候选不受影响；
  百度失败后回退搜狗，两者连续失败 2 次后各熔断 60s；恢复网络后云候选正常返回。
- 云候选只注入第一页：展开候选后只有首行含云候选，`ti`/`tie`/`t` 等后续页不再重复。
- 单字页（全部为单字候选）不注入云候选；异步结果仅在当前仍停留在第一页时刷新。
- 微信联网云拼音：支持模块内六位码配对（新建身份并加入设备组，设备名为真机型号 + `(Gboard)`），也支持导入 `identity.json`；走 `4329/2`；实测
  `yuanmengzhixing` → `元梦之星 | 圆梦之星 | 源梦之星`，
  `tierbotai` → `替尔泊肽 | 替尔博泰`；时钟偏移约 1.06s，延迟约 140–200ms。
- 云服务可切换百度/搜狗/微信；缓存按 provider 隔离，切换不串结果：
  - 百度：`yuanmengzhixing` → `元梦之星 | 源梦之星 | 圆梦之星`
  - 搜狗：`yuanmengzhixing` → `缘梦之星 | 圆梦之星 | 圆梦之行`
- 云候选优先开关（默认开）：
  - 开：`yuanmengzhixing` → `缘梦之星 | 圆梦之星 | 圆梦之行`（搜狗 top 优先）。
  - 关：`yuanmengzhixing` → `元梦之星 | 缘梦之星 | 圆梦之星`（保留 Gboard 首词）。
- 上下文开关：打开时请求带光标前后文本（日志 `ctx=2/0`），关闭后 `ctx=0/0`。
- 模块设置页在 x86_64 宿主进程与 arm64 Gboard 进程中均正常。

## 已知限制

- 首次输入某个拼音时先显示原生候选，云结果返回后刷新；命中缓存后即时合并。
- 云候选限定在候选条前列，更多候选通过候选条展开按钮查看。
- 百度/搜狗均为非官方 Web 接口，无 SLA。
- 模块 APK 仅含 arm64 库；x86_64 的 Gboard 需要另行打包。

## 关键文件

- `app/src/main/java/com/yifeplayte/gboardcloudpinyin/hook/utils/DexKitCache.kt`
- `app/src/main/java/com/yifeplayte/gboardcloudpinyin/hook/utils/cloud/`
- `app/src/main/java/com/yifeplayte/gboardcloudpinyin/hook/hooks/singlepackage/gboard/CloudPinyin.kt`
- `app/src/main/java/com/yifeplayte/gboardcloudpinyin/activity/sections/Gboard.kt`
