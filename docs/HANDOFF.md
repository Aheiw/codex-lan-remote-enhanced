# 版本与接手说明

权威公开仓库：[Aheiw/codex-lan-remote-enhanced](https://github.com/Aheiw/codex-lan-remote-enhanced)，目标主分支 `main`。本次功能分支为 `feature/render40-reconcile`，基于公开 `main` 的 `4de011f7a0b086e163a7ba2774348dee55d70201`；推送后的精确源码 SHA 以该分支和 Actions `build-info.txt` 为准。

## 版本对账

| 产品 | 版本 | 身份与来源 |
| --- | --- | --- |
| Codex 桌面插件 | `0.5.0-render.40` | manifest 名 `codex-lan-desktop`。已安装包的 45 个运行时源码文件与对账前本地工作树相符，但包内没有源码 SHA，因此不能归到旧提交 `339440c`；本分支保留其可审阅源码。 |
| Android 测试版 | `0.5.0-render.38` | 包名 `dev.codexlan.remote.render`，versionCode `70`。Actions artifact 带精确源码 SHA 和 APK SHA-256。 |
| 先前公开 Android 版 | `0.5.0-render.25` | 同包名，versionCode `57`；基线提交 `4de011f7a0b086e163a7ba2774348dee55d70201`，APK SHA-256 `4e097307b5d5fd46187e12e891077af2f6077a6387e673e3d318a4e448b2ee3a`。 |

插件与 APK 是两条独立版本线，数字不可互比。公开 `.25` APK 不是 `.40` 插件，也不含当前 `.38` Android 改动。

## 本轮内容与验证

桌面端增加实时桥就绪阶段/重试诊断、过期操作防护、网络恢复、按版本切换后台和逐会话状态。Android 增加同步/工作/未读/模型显示、原图上传诊断与重试、文件夹附件、连接恢复和富文本节流。图片仍按原字节传输；主线已验证的有界上传队列与同 key 重试保持未改。

本地 Windows + JDK 17 环境 `npm test` 已通过 **199/199**。云端 Android 单测/APK 必须以待合并分支的精确 SHA 核验；不得把旧 `.25` run 当作本轮验证。尚未声称完成真实手机上传或新 APK 安装烟测。

## 接手步骤

1. 审阅并合并 `feature/render40-reconcile` 到 `main`；以目标 SHA 的 `Verify enhanced source` Actions 为准。
2. 在该 Actions run 的 **Artifacts** 下载 `codex-lan-remote-enhanced-android-<commit-sha>`，包内有 `app-debug.apk` 与 `build-info.txt`，保留 1 天。APK 为 debug 签名测试包，不是发行签名。
3. 如需安装验证，只用独立测试设备/AVD；签名不同时不要自动卸载现有应用，以免丢失其数据。剩余事项是真实手机上的聊天就绪和原图上传回归。
