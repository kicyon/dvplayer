# 交付说明：Android 播放缓冲改「按分钟缓存时间窗」（item 164）

- 基线：master `5585fad`（动手前已 fetch github 核对 tip 一致）
- 工作区：`/Volumes/data/orca/workspaces/dvplayer/medaka`，分支 `wurxxx/load-project-skills-7`
- **未 commit、未推送**；调研报告（diatom）未动
- 验证环境：JDK 17 + `scripts/android/env.sh`；gradle 全量 `./gradlew test` BUILD SUCCESSFUL

## 1. 做了什么

预读预算从「播放缓冲 MB 设置值」改为 **min(MB 硬上限, 估算码率 × 缓存分钟数)**：

- 新增设置「缓存时长」：2 / 5 / 10 / 30 分钟、无限制，**默认 10 分钟**，存 `dv_playback`（键 `cache_minutes`，0 = 无限制）。
- 「播放缓冲」MB 设置保留为**硬上限**，副标题澄清为「单文件缓存上限，原盘调大」。
- mpv 与 Media3 两引擎接**同一份预算函数** `CacheBudget`（:player 模块纯函数）。
- Kotlin `MediaInfo` 补一行 `sizeBytes: Long? = null` 绑定（协调者裁决选项 A）：
  Rust core 的 `size_bytes` 本就在序列化，纯加法补全、不动 Rust；
  「文件大小 ÷ 时长」这路码率估算由此接通。
- mpv 起播后按 `file-size` / `duration` 的真实码率**运行时精化**预算一次（`demuxer-max-bytes` 可运行时改，已实测）。
- 「无限制」档 = 旧行为（仅 MB 上限）；TV 骨架经兼容入口 `setCacheSizeMb` 保持原行为不变。

diff stat（10 个文件修改 + 3 个新增，276+/31-）：

```
 apps/android/app-phone/.../PlaybackHolder.kt       |   6 +-
 apps/android/app-phone/.../PlaybackSession.kt      |  32 +-
 apps/android/app-tv/.../TvPlaybackSession.kt       |   3 +-
 apps/android/core/.../Models.kt                    |   2 +    （sizeBytes 绑定一行）
 apps/android/data/.../PlaybackPrefs.kt             |  35 +-
 apps/android/design/.../DvGlyph.kt                 |   8 +-   （新增 Clock 图标）
 apps/android/player-media3/.../Media3Player.kt     |  20 +-
 apps/android/player-mpv/.../MpvPlayer.kt           | 101 +-
 apps/android/ui-phone/.../SettingsScreen.kt        |  87 +-
 docs/UI-DESIGN.md                                  |  13 +-
 新增 apps/android/player/.../CacheBudget.kt        （预算纯函数）
 新增 apps/android/player/.../CacheBudgetTest.kt    （12 个单测）
 新增 apps/android/data/.../PlaybackPrefsTest.kt    （5 个单测，Robolectric）
```

关键 hunk：

- `core/Models.kt`（+2 行，协调者裁决选项 A）：`MediaInfo` 加 `sizeBytes: Long? = null`，
  绑定 Rust 已序列化的 `size_bytes`（serde camelCase 对上）；纯加法、默认 null。
- `CacheBudget.budgetBytes(capMb, cacheMinutes, estimatedBitRateBps)`：
  `capBytes = capMb.coerceIn(128,8192)×1MiB`（沿用旧取值域）；`minutes ≤ 0` 直接返回 cap；
  否则 `min(cap, bps × minutes × 60 / 8)`，bps 为 null 时用 `DEFAULT_BIT_RATE_BPS = 2 Mbps`。
- `CacheBudget.backBytes(budget) = max(64MiB, budget/2)`——回看缓存保持现有比例语义按预算折算（见 §2.4）。
- `MpvPlayer.setCacheBudget(capMb, windowMinutes, estimatedBitRateBps)`（替换原 `setCacheSizeMb` 主体）：
  load 前下发 `cache=yes` + `demuxer-max-bytes`（纯字节整数）+ `demuxer-max-back-bytes`；
  `setCacheSizeMb(mb)` 保留为兼容入口 = `setCacheBudget(mb, 0, null)`（无限制档，TV/测试页行为不变）。
- `MpvPlayer.maybeRefineCacheBudget()`（pollLoop 内 `checkStartup` 之后调用）：
  起播后读到 `duration > 0` 且 `file-size > 0` 时，按 `file-size×8/duration` 重算预算，
  与当前值不同才下发并打日志（`DvMpv` 标签「缓存预算精化」）；每文件一次，直播流 30s 后放弃。
- `MpvPlayer.load()` 增加一行精化状态复位（新文件重新精化）；DV/HDR/init 判定代码未动。
- `Media3Player(context, bufferBytes: Long = 512MiB)`：构造参数从 MB 改为预算字节，
  `setTargetBufferBytes` 直接收预算值。
- `PlaybackSession`：新构造参数 `cacheMinutes`（默认 0 = 无限制）；属性 `estimatedBitRateBps`
  （`serverInfo.video.bitRate` 优先，次选 `serverInfo.sizeBytes ÷ 时长`，时长取
  `max(mediaDurationMs, source.durationSeconds×1000)`）；Media3 构造与 mpv `setCacheBudget`
  都走 `CacheBudget`。`keep-open` 行未动。
- `PlaybackHolder.open()`：一次性读 `PlaybackPrefs`，把 `bufferSizeMb` + `cacheMinutes` 传进会话。
- `SettingsScreen`：播放组新增 `CacheDurationRow`（下拉菜单，Clock 图标，「无限制」排最后），
  位于「默认内核」与「播放缓冲」之间；`BufferSizeRow` 仅改文案/KDoc。

## 2. 设计取舍（报回）

### 2.1 码率估算落地策略（实际数据源）

任务给的混合策略按代码实际可用数据源落地如下：

1. **服务器流码率**：`serverInfo.video.bitRate`（Kotlin 绑定已有；Rust 侧 fnos 取
   `bps/bit_rate/bitrate`、Emby/Jellyfin 取媒体信息，models.rs:511）。>0 直接采信。
2. **文件大小 ÷ 时长**：`estimateBitRateBps` 第 2 参。Rust 核心 `MediaInfo.size_bytes`
   （models.rs:446，fnos/Emby/Jellyfin/本地四个适配器都已序列化，serde camelCase）
   原本在 Kotlin 侧 `MediaInfo` 没有声明、被 `ignoreUnknownKeys` 丢弃。按任务红线就此停下报回，
   协调者裁决**选项 A**：Kotlin `MediaInfo` 加一行 `sizeBytes: Long? = null`（纯加法、不动 Rust、
   不重编 native、hunk 与 162 的 PlaySource.dvProfile 错开），`PlaybackSession` 调用侧补传
   `serverInfo?.sizeBytes`。至此这路接通：本地小片起播即有真实码率估算，不必等精化。
3. **临时默认码率**：`DEFAULT_BIT_RATE_BPS = 2 Mbps`。取保守值的理由：默认 10 分钟档初始预算
   150MB < 512MB 硬上限，保证「先小、起播后按真实码率上调」，而不是「先按上限拉满再缩」
   （mpv 调小 max-bytes 只是停止新预读，已缓存的包要等播放消费才释放，缩不回来）。
4. **运行时精化（mpv）**：实测 mpv 0.42 有 `file-size` 属性（本地与 HTTP 都可用，HTTP 走
   Content-Length），起播后 `file-size×8/duration` 即真实码率——**本地小片（Owner 场景）
   靠这条路兜住**，不依赖元数据大小。每文件精化一次，30s 拿不到 duration（直播）放弃。

### 2.2 档位与默认值

{2, 5, 10, 30 分钟, 无限制}，默认 10 分钟，与任务建议一致；设置页交互沿用现有
`BufferSizeRow` 的下拉菜单模式（DropdownMenu + 选中勾），无交互模式冲突。
落盘值经 `normalizeCacheMinutes` 校验，非法值回默认档。

### 2.3 「缓存时长」与 MB 上限的交互口径

**预算 = min(MB 硬上限, 估算码率 × 分钟数)**，两者谁小用谁：

- 小片（码率×分钟 < 上限）：按时间窗缓存，不再整文件拉满；
- 高档码率片（码率×分钟 > 上限）：被 MB 上限兜住，与现行为一致（行为不回退）;
- 「无限制」档：只受 MB 上限（= 旧行为），作为逃生门排在菜单最后。

生效路径：设置改动 → `PlaybackHolder.open()` 新建会话时读 `PlaybackPrefs` → 传入
`PlaybackSession` → 引擎 load 前下发。**播放中不热切换**（播放页进不了设置页，与
「播放缓冲」旧语义一致）；同一会话复用（旋转/回前台）不重读设置。

### 2.4 back-bytes 折算

保持现有 `max(64, 值/2)` 比例语义，把「值」从 MB 设置换成预算：
`demuxer-max-back-bytes = max(64MiB, 预算/2)`。预算 < 128MiB 时由 64MiB 下限兜底——
回看缓存只在用户向回拖进度条时填充，向前预读严格受预算约束，保留下限不破坏回拖体验，
也不违背「预读受分钟数约束」的意图。（旧代码 `max(64, size/2)` 里 64 的下限在
size ≥ 128 时其实永不生效，此语义原样保留。）

### 2.5 已知边界（如实说明）

- **起播初瞬的短暂过量预读**：码率两路都拿不到时（元数据无 bitRate 且无 size，或时长未知）
  初始预算 = min(上限, 2Mbps×分钟)，精化落地前（本地约 0.3–1s，网络源视打开速度）demuxer
  可能已读入几十 MB；之后停止增长、随播放消费释放。sizeBytes 绑定补上后，凡元数据有
  大小+时长的源起播即按真实码率给预算，此窗口只剩「两者皆缺」的源。比旧行为
  （直接拉满到文件尾/512MB）有本质改善，但不是「一字节都不多」。
- **Media3 无运行时精化**：`DefaultLoadControl` 建好后不可改；预算在会话创建时按当时元数据
  算好（切内核/换集会新建会话重算）。
- **TV 骨架**：`TvPlaybackSession` 仍固定 512MB（经兼容入口，行为与旧版逐字节一致），
  未接「缓存时长」设置——TV 设置页尚不存在，属骨架范围外。
- **预算无下限**：极低码率 × 2 分钟档可能只有几 MB 预算，按用户选择如实执行，未加人为下限。

## 3. 验证

### 3.1 单测（17 个，全过）

`CacheBudgetTest`（:player，12 个）：无限制档=cap、负数档、取小逻辑两向、cap 取值域
coerce、精确算术（8Mbps×5min=300,000,000B）、默认码率分支、小片场景（300MB/2h → 预算
24–28MB 量级且 < 文件 1/10）、码率估算各分支（bitRate 优先/穿透、size÷duration、
缺时长/缺大小 → null）、backBytes 折算与 64MiB 下限。

`PlaybackPrefsTest`（:data，Robolectric，5 个）：默认 512MB/10 分钟、选择跨实例持久化、
无限制档往返、损坏存储值回默认、normalize/label 纯函数。

结果：`:player:testDebugUnitTest`、`:data:testDebugUnitTest` 全过（期间修过一处测试自身把
十进制 MB 误写成 MiB 的断言错误，产品代码无改动）；sizeBytes 绑定落地后复跑，12+5 仍全过。

### 3.2 gradle 全量

sizeBytes 绑定落地后按协调者要求复跑 `./gradlew testDebugUnitTest`（全部模块）
**BUILD SUCCESSFUL**（42s，231 tasks）：**373 个测试，0 失败，0 错误，2 跳过**
（跳过为既有 @Ignore 项）。此前 `./gradlew test`（debug+release 双变体）亦全过；
`:app-phone:compileDebugKotlin`、`:app-tv:compileDebugKotlin`、`:player-mpv`、
`:player-media3`、`:ui-phone`、`:core` 编译均通过。

### 3.3 宿主机 mpv 0.42 实证（比模拟器更硬的证据）

模拟器 mpv 播放停摆（调查报告 §问题②.3，swiftshader 环境问题，起播后 duration 不更新，
精化路径在模拟器上根本无法触发），故改用宿主机同版本 mpv（v0.42.0-dev，与 Android
构建同源）做机制实证，IPC 探针脚本在
`/private/var/folders/yv/rzq878d168l8ysh97hdg0jn80000gn/T/opencode/mpv-*.py`：

1. **预算约束生效**：`demuxer-max-bytes=2MiB` 播 94MB 样本，`demuxer-cache-duration`
   稳定在 0.5–0.9s（≈2MiB/码率），cache-time 紧跟播放位置——预读被严格压在预算内；
2. **运行时可改**：播放中 `set_property demuxer-max-bytes 48MiB/8MiB` 均 success，
   读回新值，缓存水位跟随（`update_opts → prune_old_packets`，demux.c:2700）；
3. **`file-size` 可用**：本地文件与 HTTP（Content-Length）起播后都报出精确字节数
   （40959958），配合 `duration` 即真实码率；
4. **纯字节整数写法可用**：`demuxer-max-bytes=26214375`（无单位）success 且精确读回
   ——新代码不再用 `MiB` 后缀的依据；
5. **限制在视频流选中时严格生效**（探针教训：`--no-video` 只读小音频流会显得「没限制」，
   实际 App 视频流始终选中）。

### 3.4 代码级生效路径追踪（设置页 → 内核）

1. **设置页**：`SettingsScreen.kt` 播放组 `CacheDurationRow` → `prefs.chooseCacheMinutes(档位)`；
2. **持久化**：`PlaybackPrefs.chooseCacheMinutes` → `normalizeCacheMinutes` 校验 →
   `sp.putInt("cache_minutes")`（文件 `dv_playback`）；
3. **读取**：`PlaybackHolder.open()` 新建 `PlaybackPrefs` → `cacheMinutes` 属性
   （读取时同样过 `normalizeCacheMinutes`）→ 构造参数传入 `PlaybackSession`；
4. **预算计算**：`PlaybackSession.estimatedBitRateBps`（`serverInfo.video.bitRate` 优先，
   次选 `serverInfo.sizeBytes ÷ 已知时长`）→ `CacheBudget.budgetBytes(bufferSizeMb, cacheMinutes, bps)`；
5. **mpv 下发**：init 的 `engine is MpvPlayer` 分支 `setCacheBudget` → `applyCacheBudget`
   （`cache=yes`、`demuxer-max-bytes=预算字节`、`demuxer-max-back-bytes=max(64MiB,预算/2)`），
   先于 `engine.load(source.url)`；起播后 pollLoop `maybeRefineCacheBudget` 按
   `file-size/duration` 精化一次；
6. **Media3 下发**：`Media3Player` 构造参数 `bufferBytes` → `DefaultLoadControl
   .setTargetBufferBytes`（ExoPlayer 建好后不可改，无精化）。

### 3.5 模拟器

未跑：播放停摆为已记录的环境问题（§问题②.3），起播后 `duration` 不更新意味着精化
路径与缓存水位在模拟器上都观测不到；以 §3.1 单测 + §3.3 宿主实证 + §3.4 代码追踪为准。

## 4. 范围确认

- **未 commit、未推送**（工作区留改动待协调者安排 162 先行、本案 rebase 在后）；
- **Rust core/ 未动、未提升版本号、未重编 native**——`size_bytes` 在 Rust 侧本就存在，
  按协调者裁决（选项 A）仅在 Kotlin `Models.kt` 加一行 `sizeBytes: Long? = null` 绑定
  （纯加法、默认 null 不影响既有反序列化；hunk 在 MediaInfo 类 :407-412，与 162 的
  PlaySource.dvProfile 区域错开约 60 行，rebase 无冲突）；
- keep-open 播完释放**未动**（相邻问题，备注：`keep-open=yes` 下播完缓冲不释放，
  属相邻问题，Owner 未要求，未静默扩大）；
- PlaybackMemory 清理**未动**（报告另一确证缺陷，不在本案）；
- DV/HDR/标题逻辑**未动**（item 162 在途；MpvPlayer 只碰缓冲区域 :303-308 附近、
  load() 一行复位、pollLoop 一行调用；PlaybackSession 只碰缓冲路径，避开 init 的
  DV/HDR 判定）；选集列表**未动**（item 163 在途）；
- 桌面端（apps/macos、apps/windows）**未动**；
- `docs/UI-DESIGN.md` 仅更新「播放缓冲（手机设置）」段落（跨端文档中该段明确是手机设置）。

## 5. 真机验证方案（备用）

手机真机 `QS4832022001677`（或 TV 盒 192.168.0.217，注意 TV 包未接此设置）：

1. **小片渐进预读**：本地库放一部几百兆、时长 ≥ 30 分钟的影片；设置「缓存时长 10 分钟」；
   播放并 `adb logcat -s DvMpv:D` 观察「缓存预算精化」日志——元数据有大小+时长时
   起播预算即真实码率×10min（精化应无变化或微调）；两者皆缺时从 150MB 初值落到真实值。
   每 10s 采 `dumpsys meminfo com.dvplayer.app` 与 `mpv demuxer-cache-duration`
   （可经播放页调试行/日志），缓存领先秒数应稳定在 ~10 分钟对应的字节预算内、
   不再逼近整文件。
2. **大片取小逻辑**：放一部 4K 原盘级码率片（≥20Mbps），10 分钟档预算应被 512MB
   上限兜住（精化日志显示预算=上限值），行为与旧版一致；把「播放缓冲」调到 1GB
   复验上限跟随。
3. **无限制档回归**：切「无限制」，确认预算=MB 上限、日志无精化变化（旧行为）。
4. **设置持久化**：改档位 → 杀进程重进 → 设置页显示与播放日志预算一致。
5. **对照**：同一片在旧包（5585fad）上的 `demuxer-cache-time` 增长曲线作对比。

## 6. 报回摘要（给协调者）

- 数据源：`video.bitRate`（有则用）→ `sizeBytes ÷ 时长`（sizeBytes 绑定已按裁决选项 A
  补上：Kotlin `MediaInfo` 一行 + 调用侧一实参，Rust 未动）→ 默认 2Mbps → mpv
  `file-size/duration` 运行时精化；
- 档位 {2,5,10,30,无限制} 默认 10 分钟；MB 设置保留为硬上限（文案已澄清）；
- back-bytes = max(64MiB, 预算/2)，比例语义不变；
- 新增单测 17 个全过（绑定落地后复跑）；gradle 全量 `testDebugUnitTest` BUILD
  SUCCESSFUL：373 测试 / 0 失败 / 0 错误 / 2 跳过；模拟器停摆以宿主 mpv 0.42 实证替代。
