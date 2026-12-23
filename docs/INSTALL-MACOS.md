# macOS 安装与首次打开

DVPlayer 的 macOS 分发包（DMG / zip）使用 ad-hoc 签名，暂未做 Apple 公证。
从网络下载后，macOS 首次打开会拦截并提示“无法验证开发者”“Apple 无法检查”
或“因为出现问题而无法打开”。这是系统对未公证应用的预期提示，不是安装包损坏，
按下面的步骤放行一次即可。

最低支持 macOS 13；后续打开不需要重复设置，替换/升级 App 后可能需要重新放行。

## 1. 选择架构并安装

终端运行 `uname -m` 查看本机架构：

- `arm64`：Apple 芯片（M1 / M2 / M3 / M4 等），下载 `macos-arm64` 包。
- `x86_64`：Intel Mac，下载 `macos-x86_64` 包。

DMG：打开镜像，把 `DV Player.app` 拖进“应用程序”（Applications），再推出镜像。
zip：解压后把 `DV Player.app` 移到“应用程序”。

不要直接从只读挂载的 DMG 或下载目录长期运行；先移到“应用程序”，否则放行命令
不能持久生效。

## 2. 图形界面放行

先双击 `DV Player` 触发一次系统拦截，再按系统版本操作。

### macOS 13 Ventura / macOS 14 Sonoma

1. 在“访达”里对 `DV Player` 按住 Control 点按（或右键）→ **打开**；
2. 在确认框中点 **打开**。

如果没有“打开”选项：系统设置 → **隐私与安全性** → 安全性 → 点 **仍要打开**
（Open Anyway）。这个按钮通常要在第一次尝试打开被拦后才会出现。

### macOS 15 Sequoia / macOS 26 Tahoe

macOS 15 起，Control 点按 → 打开的快捷方式不再能绕过 Gatekeeper：

1. 双击 `DV Player`，看到拦截提示后点 **完成**（Done）；
2. 打开系统设置 → **隐私与安全性**，向下滚动到“安全性”；
3. 点 **仍要打开**（Open Anyway），再在确认框中点 **打开**。

之后就可以正常双击启动。受公司/学校 MDM 管理的 Mac 可能由管理员禁用该按钮。

## 3. 终端命令放行（通用，所有版本）

只对确认来源可信的安装包这样做。把 App 移到“应用程序”后执行：

```bash
xattr -dr com.apple.quarantine "/Applications/DV Player.app"
open "/Applications/DV Player.app"
```

如果 App 还在下载目录，把路径换成实际位置，例如：

```bash
xattr -dr com.apple.quarantine "$HOME/Downloads/DV Player.app"
```

确认 quarantine 已清除：

```bash
xattr -l "/Applications/DV Player.app" | grep -i quarantine || echo "已清除 quarantine"
```

## 4. 排查

- 提示“已损坏，无法打开”或原图中的“因为出现问题而无法打开”：优先执行上面的
  `xattr` 命令；如果仍然失败，核对包是否为修复后的版本：

  ```bash
  codesign -dv --verbose=2 "/Applications/DV Player.app" 2>&1 | grep CodeDirectory
  ```

  正确的 ad-hoc 签名应显示 `flags=0x2(adhoc)`。如果看到
  `flags=0x10002(adhoc,runtime)`，这是旧版错误签名，重新下载修复后的包。

- 系统设置里的“仍要打开”按钮不出现：先双击 App 触发拦截，再回系统设置查看。
- 升级后再次被拦截：对新替换的 `DV Player.app` 重新执行一次上述放行步骤。
