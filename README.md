<div align="center">

<img src="assets/branding/DvPlayer-256.png" alt="DVPlayer Logo" width="96" height="96" />

<h1>DVPlayer</h1>

<p><b>跨平台原生影音播放器</b></p>

<p>支持 macOS、Windows、Android 与 Android TV——把你的媒体服务器、网盘和本地片库装进同一个界面。</p>

<p>
  <a href="https://github.com/wurxxx/dvplayer/releases/latest"><img src="https://img.shields.io/github/v/release/wurxxx/dvplayer?style=for-the-badge&label=Release&labelColor=1F1F27&color=FFB020" alt="Latest Release" /></a>
  <a href="https://github.com/wurxxx/dvplayer/releases"><img src="https://img.shields.io/github/downloads/wurxxx/dvplayer/total?style=for-the-badge&label=Downloads&labelColor=1F1F27&color=2B2B35" alt="Downloads" /></a>
  <a href="https://github.com/wurxxx/dvplayer/stargazers"><img src="https://img.shields.io/github/stars/wurxxx/dvplayer?style=for-the-badge&label=Stars&labelColor=1F1F27&color=2B2B35" alt="Stars" /></a>
</p>

<p>
  <img src="https://img.shields.io/badge/macOS-13%2B-1F1F27?style=flat-square&logo=apple&logoColor=F5F5F8" alt="macOS 13+" />
  <img src="https://img.shields.io/badge/Windows-10%20%2F%2011-1F1F27?style=flat-square&logo=windows&logoColor=F5F5F8" alt="Windows 10/11" />
  <img src="https://img.shields.io/badge/Android-8.0%2B-1F1F27?style=flat-square&logo=android&logoColor=4ADE80" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Android%20TV-6.0%2B-1F1F27?style=flat-square&logo=androidtv&logoColor=4ADE80" alt="Android TV 6.0+" />
</p>

<p>
  <a href="#主要特性">主要特性</a> &nbsp;&middot;&nbsp;
  <a href="#界面预览">界面预览</a> &nbsp;&middot;&nbsp;
  <a href="#支持的媒体源">媒体源</a> &nbsp;&middot;&nbsp;
  <a href="#下载与安装">下载安装</a> &nbsp;&middot;&nbsp;
  <a href="#架构与开发">架构与构建</a> &nbsp;&middot;&nbsp;
  <a href="#文档">文档</a>
</p>

<br />

<img src="docs/images/home.jpg" alt="DVPlayer 首页" width="100%" />

<sub>首页 · 轮播推荐、媒体库拼贴封面与影库浏览</sub>

</div>

---

## 主要特性

<table>
  <tr>
    <td width="50%" valign="top">
      <h3>直出高规格画质</h3>
      支持 HEVC、AV1、HDR10 / HDR10+ / HLG、杜比视界（桌面端支持 P7 FEL 双层重建）、蓝光原盘、音频直通以及 PGS / ASS 字幕。设备播不了的明确降级，不黑屏，也不装支持。
    </td>
    <td width="50%" valign="top">
      <h3>四端原生界面</h3>
      没有 Electron 或网页套壳。macOS、Windows、Android 手机与 TV 各自采用系统原生界面，共用一套 Rust 媒体核心，启动轻量，交互贴合各平台习惯。
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <h3>多源统一管理</h3>
      飞牛影视、Emby、Jellyfin、Plex、本地与 STRM 目录、SMB / NFS / WebDAV、115 / 夸克网盘、IPTV 直播和自定义源都能一起接进来，不用来回切应用。
    </td>
    <td width="50%" valign="top">
      <h3>一次搜索，跨源续播</h3>
      搜索同时覆盖所有已接入的源并自动合并重复影片，详情页可直接切换片源或线路。观看进度回写对应服务器，同一部片在其他源或 Trakt 有更远进度时按较长的续播。
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <h3>顺手的播放体验</h3>
      支持弹弹play 弹幕（高刷屏平滑显示）、跳过片头片尾、片尾前提前预加载下一集、在线字幕搜索、画面比例与定时关闭、Trakt 同步；手机端另支持画中画与 DLNA 投屏。
    </td>
    <td width="50%" valign="top">
      <h3>每日推荐与个性外观</h3>
      内置豆瓣 / TMDB 热门榜单，片库里有的直接点开看，没有的一键订阅到 MoviePilot；支持浅色 / 深色与 7 种预设主题色，配置和进度可通过 WebDAV 加密同步。
    </td>
  </tr>
</table>

---

## 界面预览

<div align="center">
  <table>
    <tr>
      <td width="50%" align="center" valign="top">
        <img src="docs/images/detail.jpg" alt="影视详情" width="100%" />
        <sub><b>影视详情</b> · 海报背景、音轨与字幕预选、切换片源和演职人员</sub>
      </td>
      <td width="50%" align="center" valign="top">
        <img src="docs/images/search.jpg" alt="聚合搜索" width="100%" />
        <sub><b>聚合搜索</b> · 一次搜完所有媒体库，支持按源筛选</sub>
      </td>
    </tr>
    <tr>
      <td width="50%" align="center" valign="top">
        <img src="docs/images/daily.jpg" alt="每日推荐" width="100%" />
        <sub><b>每日推荐</b> · 豆瓣与 TMDB 热门，片库已有自动标「在库」</sub>
      </td>
      <td width="50%" align="center" valign="top">
        <img src="docs/images/settings.jpg" alt="外观与同步" width="100%" />
        <sub><b>外观与同步</b> · 浅色 / 深色、主题色选择与 WebDAV 加密同步</sub>
      </td>
    </tr>
  </table>
</div>

---

## 支持的媒体源

<p align="center">
  <img src="assets/sources/feiniu.png" alt="飞牛影视" height="36" />&nbsp;&nbsp;
  <img src="assets/sources/emby.png" alt="Emby" height="36" />&nbsp;&nbsp;
  <img src="assets/sources/jellyfin.png" alt="Jellyfin" height="36" />&nbsp;&nbsp;
  <img src="assets/sources/plex.png" alt="Plex" height="36" />&nbsp;&nbsp;
  <img src="assets/sources/smb.png" alt="SMB" height="36" />&nbsp;&nbsp;
  <img src="assets/sources/nfs.png" alt="NFS" height="36" />&nbsp;&nbsp;
  <img src="assets/sources/webdav.png" alt="WebDAV" height="36" />&nbsp;&nbsp;
  <img src="assets/sources/local.png" alt="本地与 STRM" height="36" />&nbsp;&nbsp;
  <img src="assets/sources/p115.png" alt="115 网盘" height="36" />&nbsp;&nbsp;
  <img src="assets/sources/quark.png" alt="夸克网盘" height="36" />
</p>

| 类型 | 支持来源 | 说明 |
| --- | --- | --- |
| **媒体服务器** | **飞牛影视 (fnOS)** | 支持登录、媒体库、剧集季/集、未刮削目录、详情与海报 |
| | **Emby** | 支持登录、媒体库、播放直链、多线路切换与进度回写 |
| | **Jellyfin** | 独立适配，支持 10.x 浏览与播放（12.x 真机仍在跟进） |
| | **Plex** | 支持官方 PIN 登录与令牌接入，可浏览与播放（合集等模块待补齐） |
| **本地与文件协议** | **本地目录 · STRM · SMB · NFS · WebDAV** | 支持本地与挂载目录扫描、STRM 刮削与批量同步，支持未加密蓝光 ISO / BDMV |
| **网盘与扩展** | **115 网盘 · 夸克网盘 · IPTV · 自定义源** | 网盘支持扫码 / Cookie 登录与刮削；IPTV 支持订阅与 EPG；支持导入自定义媒体源清单 |

---

## 下载与安装

前往 [GitHub Releases](https://github.com/wurxxx/dvplayer/releases/latest) 下载对应平台的安装包：

| 平台 | 系统要求 | 安装包 | 说明 |
| --- | --- | --- | --- |
| **macOS** | macOS 13.0+（Apple Silicon / Intel） | `.dmg` 安装镜像 / 便携 `.zip` | 拖进「应用程序」即可，支持应用内更新 |
| **Windows** | Windows 10 / 11（x64） | 安装包 `.exe` / 绿色 `.zip` | 内置 mpv 与运行依赖，绿色版解压即用 |
| **Android 手机** | Android 8.0+ | 分架构 `.apk` | 侧载安装，支持应用内检查更新 |
| **Android TV** | Android 6.0+ | TV 专用 `.apk` | 适配电视遥控器焦点操作（真机盒子持续验证中） |

首次打开后，在「服务器」页添加你的媒体源即可使用。

> [!IMPORTANT]
> ### macOS 首次打开指引（Releases 下载的包）
>
> Releases 的包未经 Apple 开发者证书签名公证，首次打开时系统会提示「Apple 无法验证“DV Player”……」——属正常现象。点**「完成」**（**不要**点「移到废纸篓」），然后：
>
> 1. 打开 **系统设置 → 隐私与安全性**；
> 2. 滚到底部，在「安全性」区找到 DV Player 被阻止使用的提示，点 **仍要打开**；
> 3. 输入密码确认，之后即可正常打开。
>
> 习惯终端的话也可以一行完成（移除下载隔离标记）：
>
> ```bash
> xattr -dr com.apple.quarantine "/Applications/DV Player.app"
> ```

> [!NOTE]
> **各端解码边界**：桌面端走 mpv 渲染链路，Windows 已实测 4K120 / 8K60 硬解、HDR10 / HDR10+ / HLG 与杜比视界 P7 FEL 双层重建，macOS 走同一套整形路径；Android 端采用 Media3 / libmpv 双内核按设备自动路由，杜比视界统一软解（P7 仅播基础层），原盘仅支持未加密 ISO / BDMV。详见 [docs/DECODE.md](docs/DECODE.md) 与 [docs/PLAN.md](docs/PLAN.md)。

---

## 架构与开发

媒体库适配、多源聚合与续播逻辑统一写在 Rust 核心（`core/media`），通过 C ABI 和 JNI 提供给四端原生界面调用。桌面端不维护 mpv 私有 fork，依赖版本锁定在 [deps/pins.env](deps/pins.env)。

```mermaid
flowchart TB
    subgraph UI["四端原生壳"]
        MAC["macOS · SwiftUI + AppKit"]
        WIN["Windows · .NET 10 + WPF"]
        APH["Android 手机 · Kotlin + Compose"]
        ATV["Android TV · Compose for TV"]
    end

    subgraph PLAY["播放层"]
        PMAC["libmpv render API"]
        PWIN["mpv 子进程 + IPC"]
        PAND["libmpv JNI / Media3"]
    end

    subgraph CORE["共享核心 · core/media (Rust)"]
        HUB["MediaHub · 搜索 · 去重 · 续播 · 同步"]
        SRC["MediaSource · 服务器 / 网盘 / 本地 / IPTV / 自定义源"]
    end

    MAC --> PMAC
    WIN --> PWIN
    APH & ATV --> PAND

    MAC & WIN -->|"C ABI"| HUB
    APH & ATV -->|"JNI"| HUB
    HUB --> SRC
```

<details>
<summary><b>仓库目录</b></summary>

```text
docs/                            架构、解码实测、ADR、各端实现与构建文档
deps/                            依赖钉版本（mpv / FFmpeg / libplacebo / libass）
scripts/                         三端构建、依赖编译、APK 校验与 DV/FEL 验证脚本
core/media/                      共享媒体库核心（Rust，C ABI）
core/media-jni/                  共享核心的 Android JNI 入口
core/dovi/                       libdovi 封装占位（RPU / EL 类型）
core/mpv/                        已归档结论 README（见 ADR-0009 / 0011）
apps/macos/DvPlayer/             macOS 正式客户端
apps/windows/DvPlayer/           Windows 正式客户端
apps/android/                    Android 手机 / TV 双壳与共享模块
```

</details>

<details>
<summary><b>从源码构建（Windows / macOS / Android）与验证脚本</b></summary>

### Windows

详见 [docs/BUILD-WINDOWS.md](docs/BUILD-WINDOWS.md)：

```powershell
scripts\windows\build-core.ps1                       # Rust 核心 → dvplayer_media.dll
dotnet build apps\windows\DvPlayer -c Release        # WPF 客户端
```

### macOS

```bash
cd core && ~/.cargo/bin/cargo build -p dvplayer-media --release && cd ..

./scripts/build-deps-macos.sh                        # 首次：编 FFmpeg / libass / libplacebo / mpv 到 prefix/

cd apps/macos/DvPlayer && ./build.sh && open "build/DV Player.app"
```

`build.sh` 会把 mpv、libplacebo、共享核心和所需运行库一起打进 `.app/Contents/Frameworks`，换台机器也能直接跑（不用装 Homebrew）。详见 [docs/M2-MACOS.md](docs/M2-MACOS.md)。

弹幕（弹弹play）和 Trakt 的应用凭据不进仓库，打包时从 `~/.config/dvplayer/danmaku.env` / `trakt.env` 注入，详见 [docs/SECRETS.md](docs/SECRETS.md)。

### Android 手机 / TV

```bash
source scripts/android/env.sh                        # JDK 17 / Android SDK / NDK
scripts/android/build-mpv.sh --stage                 # 首次：编 libmpv，必须在 Gradle 之前
scripts/android/build-native.sh                      # 共享核心 → jniLibs
cd apps/android
./gradlew :app-phone:assembleDebug :app-tv:assembleDebug
```

APK 按 ABI 拆包，产物可用 `scripts/android/check-apk.sh` 校验。详见 [docs/M2-ANDROID.md](docs/M2-ANDROID.md)。

### DV / FEL 验证脚本

走产品同一套 mpv + render API：

```bash
./scripts/split-el.sh /path/to/p7-fel.mkv
./scripts/fel-ab.sh /path/to/p7-fel.mkv 60
```

</details>

---

## 文档

| 主题 | 文档 |
| --- | --- |
| 架构与决策记录 | [ARCHITECTURE.md](docs/ARCHITECTURE.md) · [ADR](docs/adr/) |
| 解码、HDR/DV 与蓝光原盘 | [DECODE.md](docs/DECODE.md) · [BLU-RAY.md](docs/BLU-RAY.md) · [M0.md](docs/M0.md) |
| 界面规范与每日推荐 | [UI-DESIGN.md](docs/UI-DESIGN.md) · [DAILY.md](docs/DAILY.md) |
| 各端实现与构建 | [BUILD-WINDOWS.md](docs/BUILD-WINDOWS.md) · [M2-WINDOWS.md](docs/M2-WINDOWS.md) · [M2-MACOS.md](docs/M2-MACOS.md) · [M2-ANDROID.md](docs/M2-ANDROID.md) |
| 协议适配与凭据注入 | [FNOS-API.md](docs/FNOS-API.md) · [EMBY-API.md](docs/EMBY-API.md) · [JELLYFIN-API.md](docs/JELLYFIN-API.md) · [LOCAL-SOURCE.md](docs/LOCAL-SOURCE.md) · [SECRETS.md](docs/SECRETS.md) |
| 计划与进度注记 | [PLAN.md](docs/PLAN.md) |

---

## 致谢

感谢以下开源项目：

- **[mpv](https://mpv.io/)** · **[FFmpeg](https://ffmpeg.org/)** · **[libplacebo](https://code.videolan.org/videolan/libplacebo)** · **[libass](https://github.com/libass/libass)** · **[AndroidX Media3](https://developer.android.com/media/media3)** — 音视频解码、渲染与字幕核心
- **[CoverMaker](https://github.com/jeffersoncgo/CoverMaker)** — 媒体库拼贴封面布局参考
- **[得意黑 Smiley Sans](https://github.com/atelier-anchor/smiley-sans)** — 媒体库封面标题字体
- **[wpf-liquid-glass](https://github.com/Ack-Hunter-Lee/wpf-liquid-glass)** — Windows 端液态玻璃控件

第三方组件许可证全文见 [THIRD-PARTY-NOTICES.txt](THIRD-PARTY-NOTICES.txt)。

---

<div align="center">
  <sub>DVPlayer 仅用于播放本地或自建媒体源中的内容，不提供任何影视资源。</sub>
</div>
