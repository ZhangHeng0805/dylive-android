# 直播监听录制（安卓版）· P0 验证版

纯安卓、不依赖电脑的抖音直播间「监听 + 录制」工具。这一版的目标不是好看，而是用最短路径验证三件事能不能在自己手机上成立：

1. 不登录、纯 HTTP 能不能拿到抖音的 flv 地址；
2. 锁屏 / 后台能不能连续录下来；
3. 录出来的文件能不能正常转成 mp4 并导出去。

工程：`cn.zhangheng.dylive` ｜ minSdk 29（安卓 10）｜ targetSdk 36 ｜ Kotlin 2.5 + Compose + OkHttp
工具链：AGP 9.5.3 / Gradle 9.9.4（腾讯镜像）/ compileSdk 36 / buildTools 36.1.0 / JDK 25（Android Studio 自带 jbr）

---

## 一、这一版做了什么

| 能力 | 实现 |
|---|---|
| 直播间监听 | 前台服务里每 120s 请求一次抖音 `room/web/enter` 接口，`status == 2` 判定在播 |
| 取流地址（A 路） | 先访问 `live.douyin.com` 拿 `ttwid` cookie，再按档位取 `flv_pull_url`，按 `FULL_HD1 > HD1 > SD1 > SD2 > LD1 > LD2` 排序，flv 优先 |
| 取流地址（B 路兜底） | 「兜底取流」按钮打开真实 WebView 加载直播间，拦截页面自己发出的 flv 请求；抓到的地址会被服务立刻使用 |
| 录制 | OkHttp 直写 flv 原始字节，不解码（CPU 接近 0）；每 10 分钟或 500MB 切一段 |
| 断流重连 | 读流 30s 无数据视为断流 → 重新取地址 → 退避 3/6/9…30s，连续 10 次失败收场 |
| 封片 | 每段录完用系统 `MediaExtractor + MediaMuxer` 转 mp4（不重编码、不引 ffmpeg），成功后删 flv |
| 保活 | `specialUse` 前台服务 + `PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_HIGH_PERF` + 常驻通知（带「停止录制」「停止监听」两个动作） |
| 打开录像目录 | 「打开录像目录」进 App 自带的目录页：从归档根逐层翻到 `主播[房间号]/日期/`，点 mp4 交给系统播放器；右上「系统管理器」可选一次 Download 目录授权（SAF），之后直达系统文件管理器 |
| 界面 | 对齐 PC 端「直播监听面板」：标题栏 + 三张统计卡（监控/直播中/录制中）+ 操作条 + 房间卡片（头像·抖音标签·房间ID·状态胶囊·封面·标题·开始时间·当前在线·清晰度·录制状态条·保存路径·操作按钮）+ 运行日志 |
| 监听 / 录制 | 两个独立开关：只开监听不录像；点「开始录制」才开录（开播即录），「停止录制」只停录制、监听继续 |
| 清晰度 | 界面显示中文档位：`FULL_HD1`→蓝光、`HD1`→超清、`SD1`→高清、`SD2`→标清、`ORIGIN`→原画 |
| 头像 / 封面 | 主播头像、直播间封面只在内存里给界面显示（不落盘、不进归档）；录制时另存一份 `…封面.jpg` 到归档目录 |
| 主播信息缓存 | 昵称、标题、头像拿到后就缓存（`SharedPreferences` + `cacheDir/room_avatar_<房间号>.jpg`）：冷启动、开始监听、开始录制先把上次的铺上，接口回来后自动刷成最新的 |
| 归档 | 与 PC 端同名同构：`【星曦向荣】直播监听工具/抖音/主播[房间号]/日期/`，文件名 `【主播】抖音直播录制yyyy-MM-dd HH-mm-ss[标题]`，同目录带 `…监听.log` 与 `…封面.jpg`；目录在**外部公共目录**的系统 **Download** 下（`/storage/emulated/0/Download/【星曦向荣】直播监听工具`），插数据线就能拉文件 |

刻意没做：弹幕、在线人数统计、历史报表、Web 控制台、多房间、公网映射、令牌鉴权。

---

## 二、安装与首次使用

1. 装包：Android Studio 直接 Run，或命令行 `.\gradlew.bat :app:assembleDebug`（产物在 `app\build\outputs\apk\debug\`；国产 ROM 会拦"未知来源"，按提示允许即可）。
2. 打开 App，允许通知权限（Android 13+ 必须，否则前台服务通知不显示）。
3. 点「电池优化」→ 把本应用设为**不优化**；再去系统设置里给：自启动、后台弹出界面、省电策略「无限制」。
4. 点「存储权限」→ 允许「所有文件访问」，录像才会落到公共目录；不给也能录，只是退回 `Android/data/cn.zhangheng.dylive/files/`。
5. 填直播间号：浏览器打开 `https://live.douyin.com/123456789`，斜杠后面那串纯数字就是。
6. 点「开始监听」只看状态；要录像再点「开始录制」（没开播也行，开播即录）。「停止录制」只停录制，监听继续。
7. 录完点「打开录像目录」直接翻到当天的录像，点文件就能播；想用系统文件管理器，点目录页右上「系统管理器」，在弹出的选择器里选 Download → 「使用这个文件夹」即可（只需授权一次）。

录像位置（目录与命名和 PC 端一致，可直接和 PC 录像合并）：
`/storage/emulated/0/【星曦向荣】直播监听工具/抖音/<主播名>[<房间号>]/<yyyy-MM-dd>/`
（没给「所有文件访问」时退回 `Android/data/cn.zhangheng.dylive/files/【星曦向荣】直播监听工具/…`）

```
【主播名】抖音直播录制yyyy-MM-dd HH-mm-ss[标题].flv → .mp4
【主播名】抖音直播录制yyyy-MM-dd HH-mm-ss[标题]-part2.flv → .mp4   （分段）
yyyy-MM-dd HH-mm-ss监听.log     ← 首行【主播】 - 标题 + 各档流地址，之后带时间戳逐条记
yyyy-MM-dd HH-mm-ss封面.jpg     ← 开播时自动从接口封面下载
```

---

## 三、P0 验证清单（按顺序做，四条全过才值得继续投入）

| # | 验证项 | 做法 | 通过标准 |
|---|---|---|---|
| 1 | A 路能不能拿到地址 | 房间**正在直播**时点开始监听，看日志 | 出现「开播：xxx ｜ 标题 ｜ 在线 n」并开始第 1 段 |
| 2 | 锁屏能不能续录 | 录起来后按电源键锁屏，等 30 分钟 | 回来日志里有分段记录、`已写` 持续增长，没出现「读流中断」 |
| 3 | 文件能不能播 | 点「打开录像目录」→ 进到当天目录 → 点 mp4 | 由系统播放器打开、时长与录制时长一致、音画正常 |
| 4 | 断流能不能自愈 | 录制中切飞行模式 30 秒再恢复 | 日志出现「N s 后重新取地址重连」，恢复后继续出新段 |

日志里 `status_code=`、`HTTP 4xx`、`无 data` 这些字样就是 A 路被风控挡了 —— 这时用「兜底取流」验证 B 路。

---

## 四、参数在哪改

`core/Prefs.kt`：

- `pollSec`：未开播探测间隔，默认 120s（太短费流量，太长错过开播前几分钟）
- `idleSec`：一场结束后的缓冲，默认 30s

`service/MonitorService.kt`：

- `MAX_SEG_BYTES = 500MB`、`MAX_SEG_MS = 10min`：分段阈值
- `MAX_RETRY = 10`：连续重连上限

---

## 五、已知限制 / 风险

- **A 路已实测可用（2026-12-25）**：`room/web/enter` 游客态纯 HTTP 返回 200 + 正常 JSON，不需要 a_bogus；但抖音随时可能收紧，日志仍保留 `status_code=`、`HTTP 4xx`、`无 data` 这类探针字样，被挡时直接走「兜底取流」。
- **B 路需要用户登录**：WebView 里可能要扫码登录才能出流；且页面在后台会被 Chrome 节流，刷新不及时属正常。
- **flv 地址有时效**：所以断流必须重取地址，代码里已经这么处理，别改成复用旧地址。
- **H.265 源**：部分高清档是 H.265，转出的 mp4 老播放器可能不认，遇到就换低一档。
- **封片失败不丢数据**：转换失败会保留 flv 不删，可用 `-c copy` 方式补转。
- **国产 ROM 杀后台**：代码解决不了，只能靠上面第 3 步的白名单 + 实测。

---

## 六、下一步（P1 计划）

1. A 路验证通过 → 补多房间（建议 2~3 路封顶）、Room 存房间/场次/分段、失败原因归类。
2. A 路不通 → 把 B 路升级成常驻：WebView 登录态持久化 + 定时轻量刷新，只在开播瞬间唤醒页面。
3. 封片失败率若偏高，再引入社区维护的 ffmpeg-kit 分叉做兜底转封装。

---

## 七、自己编译

本机已按现有环境配好（JDK 25 = Android Studio 自带 jbr、SDK 在 `E:\Users\Administrator\AppData\Local\Android\SDK`、`local.properties` 已写好 sdk.dir）：

```powershell
$env:JAVA_HOME = 'E:\Program Files\Android\Android Studio\jbr'
.\gradlew.bat :app:compileDebugKotlin   # 只做编译校验（日常用这个）
.\gradlew.bat :app:assembleDebug        # 需要装机器时再出包
```

Android Studio 直接 Open 项目根目录即可（Gradle 9.9.4 / AGP 9.5.3 / Kotlin 2.5.0 / compileSdk 36）。

---

## 八、真机实测记录（2026-12-25，小米平板 PadPro / Android 11 / API 30）

房间 `232551178364`（CCTV6 电影频道，FULL_HD1 1080p，约 5Mbps / 650KB/s）：

| 项 | 结果 |
|---|---|
| A 路取地址 | 通过。`开播：电影频道云影院 ｜ 直播丨CCTV6…` → `开始第 1 段：FULL_HD1` |
| 后台续录 | 通过。按 HOME 后 30s，文件 23.5MB → 43.3MB（+19.8MB） |
| 锁屏续录 | 通过。息屏 45s，42.3MB → 71.0MB（+28.7MB） |
| mp4 可播 | 通过。46.4MB 的 `seg_001.mp4` 被系统媒体框架解析出 75.7s 时长 |
| 断流自愈 | 通过。断开 Wi-Fi 1s 内判死（SocketException）→ 封片 → 退避 3/6/9/12/15s → 网络恢复后 0.4s 内重开第 6 段 |
| 编译告警 | 0（`--rerun-tasks` 全量重编复核） |

实测中修掉的三个问题（P0 期间暴露，已进代码）：

1. **明文 flv 被拦**：拉流地址是 `http://pull-*.douyinliving.com`，targetSdk 28+ 默认禁止明文，表现为 `CLEARTEXT communication ... not permitted`。已加 `res/xml/network_security_config.xml` 放行。
2. **网络抖动被误判成下播**：原来重连时只要取地址失败就结束本场。现在 `ResolveResult` 带 `retryable` 标记，网络/接口/风控类失败按退避继续重连，只有「接口正常但房间不在播」才收场。
3. **网络恢复后干等 120s**：服务注册 `NetworkCallback`，网络一恢复就打断探测/退避等待，立刻重试。
4. 附带：服务启动时会把上次被系统杀掉、只留 `.flv` 没封片的残留片段补封成 mp4。

