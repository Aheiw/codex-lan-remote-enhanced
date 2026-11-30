# Codex LAN 增强版 0.5.0-render.2

基于 [原项目 v0.5.0](https://github.com/fabulouszcc/codex-lan-remote/tree/v0.5.0) 的非官方增强版。

## 下载后怎么用

1. Android 手机安装 `Codex-LAN-Enhanced-0.5.0-render.2-arm64.apk`。
2. Windows 电脑下载 `codex-lan-desktop-0.5.0-render.2.zip`，完整解压后运行 `install-desktop-plugin.ps1`。
3. 新版 Codex 需自行安装并启用 Codex++，兼容桥已附在 Windows 包中；重新启动 Codex 后生效。
4. 打开电脑「手机连接设置」，自行选择 LAN 或虚拟组网网卡、聊天权限和免扫码选项，保存并启动。
5. 真实 LAN 可搜索；皎月等虚拟网络可直接输入自己的电脑组网 IP:9443。

完整步骤、配置字段、故障排查及自行编译见仓库 README 和 `docs/CONFIGURATION.md`、`docs/BUILD.md`。包内的 `README.md` 也包含配置说明。不包含任何预设个人 IP、组网密钥或配对凭据。

## 增强功能

- 输入框左侧「＋」选择图片和任意格式文件；多选、进度、移除、重试和草稿保存。
- 每条最多 8 个附件、单个最多 32 MB；支持随消息发送、插话和排队。图片以原生图片输入传递，其他格式提供电脑文件路径。
- 离线 Markdown / GFM、KaTeX 行内和块级 LaTeX、矩阵、代码高亮和复制、深浅色主题。
- 局域网发现、输入 IP 免扫码，主虚拟组网地址可单独允许免扫码；默认关闭，用户自行启用。
- Codex++ 独立实时聊天兼容桥与自动协议选择；保留原版能力。

## 安装与兼容

Android 9+、ARM64；Windows x64。增强版包名 `dev.codexlan.remote.render`，可与原版共存，`render.1` 可覆盖升级并保留配对。自行签名的 APK 不保证覆盖发行 APK。增强版不会提醒安装原版渠道更新。

免扫码启用后，所选同一子网的设备可取得当前聊天范围的访问凭据；请在可信网络使用。首次免扫码采用首次信任并记住电脑证书。任意格式上传不代表模型可直接理解任意格式。电脑需在线、Codex 打开且会话已授权。

## 验证

发布准备阶段的测试结果见 README。已验证真实文件上传字节一致性、PNG 分类、上传重试去重、会话隔离和电脑端实时状态。无新版 Android 真机 UI 验证记录；没有为了测试附件而向真实模型发送消息。

SHA256 校验值见 `SHA256SUMS.txt`。源码不附签名私钥。APK 为已签名 debug 构建；插件及第三方运行库的来源见仓库 `NOTICE.md` 和包内 `licenses/`。
