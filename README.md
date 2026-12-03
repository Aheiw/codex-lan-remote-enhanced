# Codex LAN 增强版

在 Android 手机继续操作电脑里的 Codex，增加 **图片与任意文件上传、离线 Markdown / LaTeX / 代码高亮、局域网免扫码，以及应用内皎月连登录和组网**。

基于 [fabulouszcc/codex-lan-remote v0.5.0](https://github.com/fabulouszcc/codex-lan-remote) 的非官方增强版本，保留原项目出处与历史。Android 与 Windows 必须配套使用本增强版；新版桌面还需要 Codex++ 实时聊天兼容桥。

**[下载安装包](https://github.com/Aheiw/codex-lan-remote-enhanced/releases/latest)** · [完整安装与配置](docs/CONFIGURATION.md) · [自行编译](docs/BUILD.md) · [来源与组件声明](NOTICE.md)

> [render.8 测试版](https://github.com/Aheiw/codex-lan-remote-enhanced/releases/tag/v0.5.0-render.8) 修复皎月连连接后仍显示离线、返回页面时连接设置不一致的问题。已在 Android 15 官方模拟器中完成真实账号登录、VPN 连接、会话显示、后台返回及重新启动测试。详见 [更新说明](docs/release-render.8.md)、[皎月连配置](docs/NATPIERCE.md) 与 [Android 测试环境](docs/ANDROID-TESTING.md)。

## 下载什么

| 文件 | 安装位置与用途 |
| --- | --- |
| `Codex-LAN-Enhanced-0.5.0-render.8-arm64.apk` | Android 9+ ARM64 测试版；公开轻量包首次使用皎月连时从官网下载内核 |
| `codex-lan-desktop-0.5.0-render.6.zip` | Windows x64，内含手机连接插件、Node / EasyTier 运行组件、安装器、实时聊天兼容桥和中文指南 |
| `codex-lan-live-bridge-0.5.0-render.3.zip` | 已安装插件的用户可单独获取兼容桥，完整 Windows 包已包含它 |
| `SHA256SUMS.txt` | 下载文件的 SHA256 校验值 |

源码可直接克隆本仓库或下载 GitHub 自动生成的 Source code。包内没有可直接连接某个人电脑的默认参数，需要使用者配置自己的电脑地址和聊天权限。

## 快速开始

1. 安装电脑上的 Codex 桌面端并登录，保持电脑和 Codex 运行。
2. Windows 插件 ZIP **完整解压到固定目录**，在该目录打开 PowerShell，运行：

   ```powershell
   powershell -NoProfile -ExecutionPolicy Bypass -File .\install-desktop-plugin.ps1
   ```

3. 新版 Codex 如果没有旧 IPC，需按 [Codex++ 官方说明](https://github.com/BigPizzaV3/CodexPlusPlus) 单独安装并启用 Codex++。本包安装器会复制独立兼容桥；等待任务结束后完全退出并重开 Codex，使扩展加载。
4. 打开电脑桌面 / 开始菜单的「手机连接设置」。选择本机网卡、默认端口 `9443`，设置允许访问的会话，**保存并启用**。
5. 手机安装 APK。真实局域网可开启「局域网免扫码连接」，手机点击「查找局域网电脑」；皎月等虚拟网络同时开启「允许当前组网地址免扫码」，在手机直接输入自己的电脑虚拟 `IP:9443`。

render.7 也可在手机连接引导或「设置 → 皎月连」中直接登录皎月连账号、选择电脑并点击「一键连接并进入聊天」。电脑端仍需运行皎月连、开启虚拟组网，并让插件监听电脑虚拟 IP。完整步骤见 [应用内皎月连](docs/NATPIERCE.md)。

虚拟网络可能不转发搜索广播，搜不到时使用手动地址。需要显式核对身份时保留原版扫码配对。详细网络配置、字段含义、首次安装依赖和排错请看 [配置指南](docs/CONFIGURATION.md)。

## 增强内容

| 功能 | 具体行为 |
| --- | --- |
| 「＋」附件入口 | 输入框最左侧选择图片或任意类型文件；多选、文件信息、图片缩略图、移除、上传进度与重试 |
| 附件发送 | 不设附件数量、单文件大小和累计上传空间的固定上限；支持只发附件、随文字发送、插话和排队，草稿按电脑与会话保存 |
| 模型接收 | PNG / JPEG / GIF / WebP 作为原生图片输入；其他文件保持原始字节存到电脑，随消息提供明确文件路径 |
| Markdown | 标题、列表、任务列表、引用、表格、链接、粗斜体、删除线，宽表格可横向滚动 |
| LaTeX | 行内与块级公式、矩阵、多行公式、math / latex / tex 围栏；流式半截公式保留原文，完成后渲染 |
| SVG / Mermaid | 默认图形预览，点击才显示源码；支持全屏查看、复制源码和 SVG / PNG 导出 |
| 代码 | 多语言高亮、代码复制、横向滚动；代码和普通美元价格不会误识别为公式 |
| 离线渲染 | KaTeX / Marked / Highlight.js 与字体本地打包，无 CDN；深浅色主题，Markdown 文件同样支持 |
| 免扫码 | 局域网广播发现与手工 IP 连接；主虚拟组网地址可单独开启，记住证书后自动连接 |
| 内置皎月连接入 | 独立登录界面、电脑列表和识别码、记住目标、应用内 VPN；直接读取选中电脑的虚拟 IP，保留已配对证书 |
| 桌面兼容 | 自动选择旧 IPC 或独立 Codex++ 实时聊天桥，保留已有会话和实时回复 |

原版的聊天列表、离线语音、文件预览、后台同步等功能继续保留；不同 Codex 版本的审批等私有接口能力可能不同，兼容模式未支持的操作会提示在电脑处理。

## 效果预览

| 深色 | 浅色 |
| --- | --- |
| ![深色 Markdown、代码和公式预览](docs/images/render-dark.png) | ![浅色 Markdown、代码和公式预览](docs/images/render-light.png) |

![SVG、Mermaid 与中文公式预览](docs/images/visual-render.3.png)

## 使用边界与数据

- 免扫码默认关闭。开启后，所选同一子网的设备可自行取得访问凭据，访问当前授权的会话；只对自己信任的网络启用。
- 电脑配置、证书、授权和上传附件保存在 `%LOCALAPPDATA%\CodexLAN`；不要把该目录放进仓库。自定义数据目录需同步兼容桥设置。
- 不限制上传扩展名、数量或容量；实际传输受手机和电脑可用存储、网络、系统与桌面协议能力影响，模型能否解析取决于模型和电脑可用工具。大文件可下载后交给其他应用打开，内置预览仍按格式控制解析资源。
- Android 包名 `dev.codexlan.remote.render`，与原版同时安装；本发行的 render.1 → render.2 可覆盖升级。第三方自行签名构建不能直接覆盖本发行签名。
- 这是已签名 debug APK，尚未做新版安卓 UI 真机验证。电脑端上传、连接和字节完整性已实际验证，未为了附件测试向真实模型发送消息。
- render.8 已通过 96 项 Android 单元测试，并在 Android 15 官方模拟器验证真实皎月连 VPN、会话显示和重连。不同手机和异地网络仍需继续验证；原电脑端 render.6 已通过 115 项 Node 测试，本次不改电脑协议。
- 与 OpenAI 官方无隶属关系，私有桌面接口变化可能需要更新兼容桥。第三方依赖与上游授权说明见 [NOTICE](NOTICE.md)。

## 开发

Node 24；Android 构建使用已有 JDK、SDK 和 Gradle，不自动下载安装编译工具。构建、离线缓存复用、签名和 Windows 打包命令见 [BUILD.md](docs/BUILD.md)。GitHub Actions 检查源码测试，不会自动覆盖 Release。
