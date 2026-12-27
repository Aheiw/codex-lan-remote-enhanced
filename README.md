# Codex LAN 增强版

在 Android 手机继续操作电脑里的 Codex，增加 **图片与任意文件上传、离线 Markdown / LaTeX / 代码高亮、局域网免扫码，以及应用内皎月连登录和组网**。

基于 [fabulouszcc/codex-lan-remote v0.5.0](https://github.com/fabulouszcc/codex-lan-remote) 的非官方增强版本，保留原项目出处与历史。Android 与 Windows 必须配套使用本增强版；新版桌面还需要 Codex++ 实时聊天兼容桥。

**[公开预发布版 render.77](https://github.com/Aheiw/codex-lan-remote-enhanced/releases/tag/v0.5.0-render.77)** · [完整安装与配置](docs/CONFIGURATION.md) · [自行编译](docs/BUILD.md) · [版本与接手说明](docs/HANDOFF.md) · [来源与组件声明](NOTICE.md)

> 桌面插件和 Android 测试版均为 `0.5.0-render.77`。手机端新增智能线路和连接质量面板，优化断线恢复、长回复显示与操作记录分组。两端升级后支持 HTTPS 批量上传，仍兼容旧端。见[回复与界面基准](docs/LIVE-BENCHMARK.md)、[附件传输基准](docs/TRANSFER-BENCHMARK.md)和[接手说明](docs/HANDOFF.md)。

在聊天顶部点线路名称直接连接，点右侧箭头进入设置。两端通过原有 HTTPS 连接持续推送会话增量，断流后自动补读。侧栏工作状态查询需要桌面端至少为 render.42。蓝色脉冲圆点表示工作中，绿色静态圆点表示有未读回复。

## 下载什么

| 文件 | 安装位置与用途 |
| --- | --- |
| `Codex-LAN-Enhanced-0.5.0-render.77-arm64.apk` | Android 9+ ARM64 测试版；公开轻量包首次使用皎月连时从官网下载内核 |
| `codex-lan-desktop-0.5.0-render.77.zip` | Windows x64，内含手机连接插件、Node / EasyTier 运行组件、安装器、实时聊天兼容桥和中文指南 |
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
5. 安装 render.77 后，点击聊天左上角连接状态，选择局域网直连、皎月连网络或 EasyTier 网络。EasyTier 支持扫码导入，也可填写网络名称和密钥后一键连接。电脑可同时监听三条线路，免扫码与节点配置见[增强版配置指南](docs/CONFIGURATION.md)。

也可在手机连接引导或「设置 → 连接 → 皎月连」（旧版为「设置 → 皎月连」）中直接登录皎月连账号、选择电脑并点击「一键连接并进入聊天」。电脑端仍需运行皎月连、开启虚拟组网，并让插件监听电脑虚拟 IP。完整步骤见 [应用内皎月连](docs/NATPIERCE.md)。

测试版在「设置 → 通知与后台运行」中分别控制任务完成、任务失败、审批和连接成功提醒。声音和常驻运行提示由 Android 系统通知类别控制。

出现无响应或闪退后，重新打开应用，在「设置 → 分享诊断日志」复制摘要、分享或保存文本。电脑端可在「手机连接 → 运行记录」导出诊断日志。详见[诊断、传输和 Obsidian 同步指南](docs/CONFIGURATION.md)。`MAIN_THREAD_STALL` 表示应用采到主线程卡顿，`SYSTEM_ANR_TRACE` 或 `SYSTEM_ANR_EXIT` 表示 Android 记录了无响应退出。后两项依赖 Android 11 及以上的系统记录，设备可能不提供堆栈。

虚拟网络可能不转发搜索广播，搜不到时使用手动地址。需要显式核对身份时保留原版扫码配对。详细网络配置、字段含义、首次安装依赖和排错请看 [配置指南](docs/CONFIGURATION.md)。

## 增强内容

| 功能 | 具体行为 |
| --- | --- |
| 「＋」附件入口 | 输入框最左侧选择图片或任意类型文件；多选、文件信息、图片缩略图、移除、上传进度与重试 |
| 附件发送 | 不设附件数量、单文件大小和累计上传空间的固定上限；支持只发附件、随文字发送、插话和排队，草稿按电脑与会话保存 |
| 原图上传与恢复 | 图片按原始字节发送；显示连接、发送、回执阶段与耗时，失败可重试；连接恢复不清除待发送文件 |
| 聊天状态 | 会话列表显示工作中的动态状态、已完成未读标记和当前模型；桌面桥展示就绪阶段与重试状态 |
| 文件夹附件 | 可选择文件夹并保留相对路径；电脑端按授权路径接收，不覆盖来源文件 |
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
- Android 包名 `dev.codexlan.remote.render`，可与原版同时安装。**本版与 GitHub 上 render.25、render.46 的同包名 APK 签名不同，不能直接覆盖。** 卸载会清除手机端应用数据，请先备份必要文件并确认能够重新配对。
- 这是已签名的 debug 测试包。render.77 已通过 399 项 Android 单元测试和 301 项电脑端测试，未做本版模拟器或真机安装验证。
- 与 OpenAI 官方无隶属关系，私有桌面接口变化可能需要更新兼容桥。第三方依赖与上游授权说明见 [NOTICE](NOTICE.md)。

## 开发

Node 24；本地 Android 构建使用已有 JDK、SDK 和 Gradle，不自动下载安装编译工具。构建、签名和 Windows 打包命令见 [BUILD.md](docs/BUILD.md)。

干净检出后运行 Node 测试：

```powershell
npm ci
$env:CODEX_LAN_TEST_KEYTOOL = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
npm test
```

推送分支、创建 PR 或在 Actions 手动运行 `Verify enhanced source`，会执行 Node 与 Android 单元测试，并在 Ubuntu 24.04 构建、核验 Android 测试 APK。到该 run 的 **Artifacts** 下载 `codex-lan-remote-enhanced-android-<commit-sha>`，内含 APK 和 `build-info.txt`（源码 SHA、包名、版本与 APK SHA-256），保留 1 天。它不会自动覆盖 Release；版本对照与待办见 [HANDOFF](docs/HANDOFF.md)。
