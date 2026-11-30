# ft 文件传输

跨平台（Windows / macOS / Android）的 TCP 文件收发工具，同时提供命令行与原生图形界面。支持断点续传、SHA-256 校验、多连接并发和 zstd 分块压缩。

同一份源码构建三个程序：

| 程序 | 平台 | 说明 |
| --- | --- | --- |
| `ft` / `ft.exe` | Windows / macOS | 命令行工具，脚本友好 |
| `ft-gui` / `ft-gui.exe` / `ft-gui.app` | Windows / macOS | 图形界面，双击运行，不弹出控制台 |
| `ft-*.apk` | Android 8.0+ | 原生客户端，可与桌面端互相收发 |

## 特性

- 发送文件或整个目录（目录递归展开，保留顶层目录名）
- 断点续传：接收端中断后保留 `.ftpart`，重发同一文件时从已收字节继续
- 重复跳过：目标文件大小与 SHA-256 均一致时直接跳过，不重复传输
- 整文件 SHA-256 校验：接收完成后重新计算，失败自动删除损坏分片
- 多连接并发：每个文件一条 TCP 连接，`-j` 控制并发数
- zstd 分块压缩：按 1 MiB 分块独立压缩，适合日志、文本等可压缩数据
- 自动识别 Tailscale / ZeroTier 等虚拟网卡地址，接收端可一键复制分享
- 图形界面显示每个文件的阶段、进度、大小与失败原因，支持随时停止

## 构建

需要较新的 Rust stable 工具链。

### Windows

```powershell
cargo build --release
```

产物：

```
target\release\ft.exe       # 命令行
target\release\ft-gui.exe   # 图形界面（双击不弹控制台）
```

### macOS

macOS 需要 `.app` 应用包才能做到双击纯 GUI，使用仓库内脚本构建：

```bash
bash packaging/macos/package.sh             # 仅当前架构
bash packaging/macos/package.sh --universal # 同时支持 Apple Silicon 与 Intel
bash packaging/macos/package.sh --dmg       # 额外生成 DMG
```

产物：

```
dist/ft-macos/ft          # 命令行工具
dist/ft-macos/ft-gui.app  # 双击运行的图形界面
dist/ft-macos.zip         # 上述两者的压缩包
dist/ft-macos.dmg         # DMG（使用 --dmg 时）
```

脚本会完成 release 构建、`.app` 组装、签名和 zip/DMG 打包。默认使用 ad-hoc 签名；正式分发可指定 Developer ID：

```bash
bash packaging/macos/package.sh --universal --dmg \
  --sign "Developer ID Application: 你的名字 (TEAMID)"
```

也可用环境变量 `CODESIGN_IDENTITY` 指定证书，用 `MACOSX_DEPLOYMENT_TARGET` 指定最低系统版本（默认 11.0）。首次从网络下载后如被 Gatekeeper 拦截，执行：

```bash
xattr -dr com.apple.quarantine dist/ft-macos/ft-gui.app
```

### Android

Android 客户端位于 `android/`，使用 Kotlin + Jetpack Compose，协议与桌面端 v1 互通。需要 JDK 17 与 Android SDK（platforms/android-35）：

```bash
cd android
./gradlew :app:assembleDebug
```

产物：`android/app/build/outputs/apk/debug/app-debug.apk`（最低 Android 8.0 / API 26）。用 `adb install -r` 或直接把 APK 传到手机安装。

## 命令行用法

```bash
# 接收端：监听 9000 端口，保存到 ./inbox
ft recv -l 0.0.0.0:9000 -o ./inbox

# 发送端：发送两个路径（目录会递归展开），并发 8 条连接
ft send ./a.bin ./logs --to 192.168.1.10:9000 -j 8

# 启用 zstd 压缩，级别 6
ft send ./logs --to 192.168.1.10:9000 -c --level 6

# 只处理一个连接后退出（脚本化/一次性传输）
ft recv -l 0.0.0.0:9000 -o ./inbox --once

# 打开图形界面
ft gui
```

不带子命令运行 `ft` 也会打开图形界面；Windows 下建议直接双击 `ft-gui.exe`，不会残留控制台窗口。

### `ft send`

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `<SRC>...` | 必填 | 文件或目录，可指定多个 |
| `--to <ADDR>` | 必填 | 接收端地址，如 `192.168.1.10:9000` |
| `-j, --jobs <N>` | `4` | 并发连接数 |
| `-c, --compress` | 关闭 | 启用 zstd 分块压缩 |
| `--level <1-19>` | `3` | zstd 压缩级别，越大越省带宽但越耗 CPU |

### `ft recv`

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `-l, --listen <ADDR>` | `0.0.0.0:9000` | 监听地址 |
| `-o, --out <DIR>` | `.` | 保存目录，不存在会自动创建 |
| `--once` | 关闭 | 处理完一个连接后退出 |

## 图形界面

- **发送页**：添加文件或目录、填写接收地址、设置并发数与 zstd 级别，点击「开始发送」。
- **接收页**：设置监听地址与保存目录，点击「开始监听」；「本机地址」一行会列出可分享的局域网/虚拟网络地址，点击即可复制。
- 成功操作静默反馈，失败项会在列表中标记，悬停可查看具体原因。
- 传输过程中可点击「停止」立即中断；接收端保留 `.ftpart`，下次可继续。

接收页默认保存目录为 `~/Downloads`（Windows 为 `%USERPROFILE%\Downloads`），文件选择框从用户主目录开始。

## Android 客户端

- **发送页**：通过系统文件选择器添加文件或整个目录，填写桌面端地址（如 `192.168.1.10:9000`），点击「开始发送」。
- **接收页**：设置监听端口并选择保存目录（SAF），点击「开始监听」；页面会列出本机可分享地址，点击复制后发给桌面端。
- 接收时先写入应用私有目录，SHA-256 校验通过后才复制到所选目录，`.ftpart` 用于断点续传。
- 传输期间以前台服务保活，通知栏可停止任务。
- **暂不支持 zstd**：Android 端未引入 zstd 依赖，收到压缩传输会明确拒绝。从桌面端发送到手机时请关闭压缩（不要加 `-c`）。

## 跨网络使用（Tailscale / ZeroTier）

ft 使用 TCP 传输，只要两台设备能互相访问 IP 即可跨网络使用。推荐用免费的虚拟局域网把设备放进同一张网，无需公网服务器或端口映射：

1. 两端安装并登录同一虚拟局域网（如 Tailscale 免费个人版，或 ZeroTier）。
2. 接收端启动监听，程序会列出本机可用地址（不指定 `-l` 时默认监听所有网卡）：

   ```
   监听 0.0.0.0:9000，保存到 ./inbox
   [地址] 100.88.12.34:9000（Tailscale）
   [地址] 192.168.1.20:9000（局域网/虚拟网络）
   ```

3. 把虚拟网络地址发给发送端：

   ```bash
   ft send ./file --to 100.88.12.34:9000
   ```

   图形界面在「接收」页直接点击地址即可复制。

Tailscale 使用 `100.64.0.0/10` 地址段，程序会自动标记为 `Tailscale`；ZeroTier 地址通常显示为「局域网/虚拟网络」。回环地址（`127.x`）、链路本地地址（`169.254.x`）以及仅本机可达的虚拟网卡（WSL/Hyper-V、VMnet、VirtualBox Host-Only）不会出现在列表中。

## 传输机制

- **分块**：固定 1 MiB 明文块；压缩按块独立进行，续传偏移以明文为准。
- **断点续传**：接收端先写入 `<目标>.ftpart`，成功后原子改名。连接中断或程序退出时 `.ftpart` 保留，重发同一文件即从已有长度继续。
- **重复跳过**：目标文件存在、大小相同且 SHA-256 与发送端一致时，接收端返回跳过，不传输数据。
- **完整性校验**：接收完成后对 `.ftpart` 重新计算 SHA-256；不匹配则删除分片并返回失败，发送端同步报错。
- **路径安全**：接收端拒绝绝对路径、盘符和 `..`，只允许相对路径写入保存目录。
- **并发**：每个文件一条连接，接收端每个连接一个线程。

## 线路协议（v1）

4 字节大端长度前缀 + JSON 控制帧；数据块负载紧跟在 `Chunk` 帧之后以裸字节发送。

| 方向 | 消息 | 内容 |
| --- | --- | --- |
| 发送端 → 接收端 | `Hello` | 协议版本、相对路径、大小、SHA-256、是否压缩 |
| 接收端 → 发送端 | `Plan` | 续传偏移、是否跳过 |
| 发送端 → 接收端 | `Chunk` | 偏移、原始长度、负载长度、是否压缩 |
| 发送端 → 接收端 | `Done` | 文件发送完毕 |
| 接收端 → 发送端 | `Ack` | 校验结果与说明 |

控制帧上限 64 KiB。协议版本不匹配时接收端会拒绝连接。

## 安全说明

传输内容**未加密、未做身份认证**，仅保证完整性。请仅在可信网络中使用；跨公网建议通过 SSH 隧道或 VPN：

```bash
ssh -L 9000:127.0.0.1:9000 user@server
```

## 目录结构

```
src/
  main.rs       命令行入口（console 子系统）
  bin/ft-gui.rs 图形界面入口（Windows GUI 子系统）
  lib.rs        共享模块
  gui.rs        egui 界面
  sender.rs     发送端
  receiver.rs   接收端
  proto.rs      线路协议
  events.rs     事件流与命令行进度条适配
  util.rs       分块、SHA-256、路径校验、展示工具
packaging/macos/
  package.sh    macOS 构建与 .app 打包脚本
  Info.plist    应用包元信息
android/
  app/          Kotlin + Compose 客户端（协议实现、前台服务、SAF 读写）
```

## 常见问题

**连接被拒绝（os error 10061）**
接收端未启动、端口不一致，或被防火墙拦截。若接收端监听 `127.0.0.1`，只能本机连接；局域网传输请监听 `0.0.0.0` 并使用本机局域网 IP。

**两台设备在不同网络（如家里和公司）**
参见「跨网络使用（Tailscale / ZeroTier）」：双方加入同一虚拟局域网后，用接收端列出的虚拟 IP 直连，无需公网服务器。

**断点续传没有生效**
续传依赖接收端保存目录中的 `.ftpart`。若中途删除该文件、改变了保存目录，或发送的文件内容已变化，会从头开始。

**macOS 提示无法打开应用**
本地构建的应用为 ad-hoc 签名。若从网络下载，去除隔离属性即可：`xattr -dr com.apple.quarantine <路径>/ft-gui.app`。

**Windows 双击 `ft.exe` 出现控制台**
`ft.exe` 是命令行程序。纯 GUI 请使用 `ft-gui.exe`；在终端里调试时 `ft.exe` 的进度条和退出码更适合脚本。
