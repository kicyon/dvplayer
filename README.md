# DVPlayer

跨平台原生播放器（macOS / Windows / Android / Android TV）。三个目标：

1. **格式覆盖**：主流编码与 HDR 格式都能解、能正确呈现——HEVC / H.264 / AV1 / VP9、
   Dolby Vision（P5 / P7 / P8，其中 P7 双层 BL+EL+RPU 完整重建）、HDR10 / HDR10+ / HLG、
   DTS-HD / TrueHD / Atmos 直通、PGS / ASS 字幕；设备做不到的明确降级，不装支持。
2. **资源库整合**：飞牛、Emby、Jellyfin、Plex，以及本地文件夹与 STRM 目录、
   SMB / NFS / WebDAV、115 / 夸克网盘，统一接入、统一浏览、统一播放；IPTV 直播也是一种源。
3. **聚合搜索**：一次搜索覆盖所有已接入的源，播放记录与续播点合并展示；最近搜索可点回、可清空，
   搜索页只有这一条媒体搜索（Windows / macOS 一致，没有单独的「记录」范围）。

当前阶段：**M2 — 桌面端持续迭代，Android 跟进**：

- **桌面（macOS / Windows）已发布 0.1.17**（CI 出 dmg / 绿色版 zip / Inno 安装包）：浏览、播放、
  每日推荐、Trakt、更新检查都已可用，外观支持浅色 / 深色 / 主题色；主线另加了弹幕显示帧率
  插值覆盖层（双端），以及 Windows 的进度条悬停显示时间、控制条玻璃统一与焦点修复。
- **Android 手机已出侧载版 0.1.7**：媒体库 / 详情 / 搜索 / 观看 / 设置 / 播放全部接通真实数据，
  多源、聚合搜索、续播、弹幕、PiP、DLNA 投屏、应用内更新都可用；近期加了首页首屏源连接
  延迟与最后播放、genre 行、弹幕插值、首页缓存快显、设置页分组重排。
- **Android TV 0.1.0（未发版）**：观看 / 发现 / 搜索 / 设置四屏、源管理与播放页已落地，
  焦点环 2dp 主色、永不隐藏；最低装机线 Android 6.0，目前在模拟器与低配手机模拟
  电视横屏上验证。
- 剩：Jellyfin 12.x 真机、Plex 真服务器全链路验收，以及需要 HDR 屏 / AVR /
  DV 真机的目视与听感验收；TV 还缺真盒子，另有已知的特定样片起播停驻问题。
  进度见 [docs/PLAN.md](docs/PLAN.md)，各端实现记录见 [docs/M2-ANDROID.md](docs/M2-ANDROID.md)、
  [docs/M2-MACOS.md](docs/M2-MACOS.md)、[docs/M2-WINDOWS.md](docs/M2-WINDOWS.md)。

## 能力现状

- 格式：Windows 上已验 4K120 / 8K60 硬解、HDR10 / HDR10+ / HLG 元数据、
  DV P7 FEL 完整重建；矩阵与边界见 [docs/DECODE.md](docs/DECODE.md) 和 [docs/M0.md](docs/M0.md)
- 媒体库源：
  - 飞牛：已打通——登录、媒体库、剧集 / 季 / 集、未刮削目录、详情页、海报（fnOS 0.9.8 /
    mediasrv 0.8.45 实测）
  - Emby：已跑通——4.10 https 实例验证登录 / 库 / 层级 / 详情 / 图片；4.9.3 实例实测播放
    直链与进度回写
  - Jellyfin：独立适配器——10.8.12 全链路实测（macOS / Windows 真机各跑一遍）；
    12.x 实例还没碰到
  - Plex：适配器已实现——官方 PIN 登录与手填令牌两条路，三端接通库 / 详情 / 播放，带假
    PMS 服务器单测与超时回归；真服务器全链路验收未做，合集 / 播放列表等 v2 模块未接线
  - 本地文件夹与 SMB / NFS / WebDAV 目录已接（系统挂载后复用本地扫描）；115 / 夸克网盘与
    STRM 文件夹已接（扫码 / Cookie 登录，目录刮削与批量同步）；IPTV 直播（订阅、EPG、播放）
- 聚合：`MediaHub` 已落地——多个源同时连、条目 id 统一成 `<sourceId>:<itemId>`、
  媒体库与播放记录合并展示；搜索各源并发、跨源去重，选源在详情页「资源」里做，
  设计见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) §1.2
- 适配器文档：[docs/FNOS-API.md](docs/FNOS-API.md)、[docs/EMBY-API.md](docs/EMBY-API.md)、
  [docs/JELLYFIN-API.md](docs/JELLYFIN-API.md)
- 播放：Windows 用 mpv 子进程挂 `wid`，`gpu-next` + `d3d11va`，DV P7 FEL 走官方构建；
  macOS 用进程内 libmpv + render API（`gpu-next` + OpenGL）画进自己的窗口，控制浮层
  叠在同一窗口里，DV 走同一条整形路径（[ADR-0011](docs/adr/0011-macos-libmpv-inprocess.md)）；
  Android 双内核（Media3 / libmpv JNI）按设备能力自动路由，DV 一律软解（P7 只播 BL），
  原盘只支持未加密 ISO / BDMV
- 桌面通用功能：断点续播、自动接下一集、预加载下一集（快播完时提前取地址 + 预热连接，
  设了片尾开始按片尾时间提前，设置可关）、蓝光原盘、进度条三层 + 缓冲大小、
  弹幕 / 片头片尾 / 定时关闭 / 画面比例 / 字幕搜索、窄窗单行控制条、Trakt 观看记录
  （评分 / 收藏 / 待看）、启动检查更新、启动页可选
- 手机端功能：多源媒体库与聚合搜索、续播、genre 行、弹幕（显示帧率插值）、跳过片头片尾、
  外观（深浅三档 + 主题色）、PiP 小窗、DLNA 投屏、应用内更新（检查 → 下载 → 系统安装器）
- TV：首页跨源聚合 + Hero 轮播、源管理（列表、添加 / 编辑表单、目录浏览器、重连 / 删除）、播放页（选集抽屉、
  轨道 / 字幕面板、信息层）
- 续播：进度回写到服务器，详情页「继续观看 第 N 集」；电影在别的源或 Trakt 上
  进度更远时，按较长的那条续播
- 每日推荐：桌面侧栏「每日推荐」抓 TMDB / 豆瓣热门；电影 / 剧集两个 tab，命中本地源直接进
  详情，没有的资料页一键订阅 MoviePilot；手机「发现」同源，命中进详情、未命中进外部资料页
- 外观：浅色 / 深色 / 跟随系统，7 个预设主题色 + 自定义取色（桌面与 Android）
- 共享核心：`core/media`（Rust + C ABI），媒体库逻辑只写一次，四端复用

## 目录

```
docs/            计划、架构、ADR、各里程碑记录
deps/            依赖钉版本
scripts/         preflight / FEL A-B / 三端构建与校验
core/media/      共享媒体库核心（Rust，C ABI）
core/media-jni/  共享核心的 Android JNI 入口
core/mpv/        已放弃，只留结论 README（见 ADR-0009 / 0011）
core/dovi/       libdovi 封装（占位）：RPU / EL 类型
apps/windows/DvPlayer/         正式壳：媒体库客户端（.NET 10 + WPF-UI）
apps/windows/DvPlayer.Windows/ M0 验证壳：HwndHost / IPC / DV 徽标（保留参考）
apps/macos/      SwiftUI + AppKit：正式客户端 DvPlayer + M0 验证程序 m0-render（留档）
apps/android/    Kotlin + Compose（手机 / TV 双壳），双内核（Media3 / libmpv）、数据层共用；
                 手机可用、TV 四屏已落地
samples/         测试片源（不入库）
out/             运行产物（不入库）
```

## 快速开始

### Windows 客户端

见 [docs/BUILD-WINDOWS.md](docs/BUILD-WINDOWS.md)：

```powershell
scripts\windows\build-core.ps1                       # Rust 核心 → dvplayer_media.dll
dotnet build apps\windows\DvPlayer -c Release        # WPF 壳
```

首次启动在「设置」里填服务器地址、用户名、密码，之后自动登录。

### macOS 客户端

```bash
cd core && ~/.cargo/bin/cargo build -p dvplayer-media --release && cd ..

./scripts/build-deps-macos.sh   # 首次：FFmpeg / libass / libplacebo / mpv 到 prefix/

cd apps/macos/DvPlayer && ./build.sh && open "build/DV Player.app"
```

`build.sh` 会把 mpv、libplacebo、共享核心和它们的 Homebrew 依赖一起打进
`.app/Contents/Frameworks`，换台机器也能直接跑（不用装 Homebrew）。
详见 [docs/M2-MACOS.md](docs/M2-MACOS.md)。

#### 首次打开指引（Releases 下载的包）

Releases 的包未经 Apple 开发者证书签名公证，首次打开时系统会提示
「Apple 无法验证“DV Player”……」——属正常现象。点「完成」（**不要**点
「移到废纸篓」），然后：

1. 打开**系统设置 → 隐私与安全性**；
2. 滚到底部，在「安全性」区找到 DV Player 被阻止使用的提示
   → 点**仍要打开**；
3. 输入密码确认，之后即可正常打开。

习惯终端的话也可以一行完成（移除下载隔离标记）：

```bash
xattr -dr com.apple.quarantine "/Applications/DV Player.app"
```

弹幕（弹弹play）的 AppId / AppSecret 不打进仓库，也不在设置里填：打包时从
`~/.config/dvplayer/danmaku.env` 注入产物，详见 [docs/SECRETS.md](docs/SECRETS.md)。

### Android 手机 / TV

```bash
source scripts/android/env.sh          # JDK 17 / Android SDK / NDK
scripts/android/build-mpv.sh --stage   # 首次：编 libmpv，必须在 gradle 之前
scripts/android/build-native.sh        # 共享核心 → jniLibs
cd apps/android
./gradlew :app-phone:assembleDebug :app-tv:assembleDebug
```

APK 按 ABI 拆包，产物用 `scripts/android/check-apk.sh` 校验。设备要求、首次构建与
TV 注意事项详见 [docs/M2-ANDROID.md](docs/M2-ANDROID.md)。

### DV / FEL 验证脚本

走产品同一份 mpv + render API：

```bash
./scripts/split-el.sh /path/to/p7-fel.mkv
./scripts/fel-ab.sh /path/to/p7-fel.mkv 60
```