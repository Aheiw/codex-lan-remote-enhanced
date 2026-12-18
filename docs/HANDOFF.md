# 版本与接手说明

权威公开仓库：[Aheiw/codex-lan-remote-enhanced](https://github.com/Aheiw/codex-lan-remote-enhanced)，唯一发布基线为 `main`。功能分支 `feature/render40-reconcile` 基于 `main` 的 `4de011f7a0b086e163a7ba2774348dee55d70201`；截至 2026-12-18，本轮功能提交为 `77bed9144817829f6a3ccfa4888c79d4be967293`，PR #4 指向自有 `main`，仍未合并。后续如有文档提交，以远端分支最新 SHA 和其 Actions 为准。

## 版本对账

| 产品 | 版本 | 身份与来源 |
| --- | --- | --- |
| Codex 桌面插件 | `0.5.0-render.40` | manifest 名 `codex-lan-desktop`。已安装包的 45 个运行时源码文件与对账前本地工作树相符，但包内没有源码 SHA，因此不能归到旧提交 `339440c`；本分支保留其可审阅源码。 |
| Android 测试版 | `0.5.0-render.38` | 包名 `dev.codexlan.remote.render`，versionCode `70`。Actions artifact 带精确源码 SHA 和 APK SHA-256。 |
| 先前公开 Android 版 | `0.5.0-render.25` | 同包名，versionCode `57`；基线提交 `4de011f7a0b086e163a7ba2774348dee55d70201`，APK SHA-256 `4e097307b5d5fd46187e12e891077af2f6077a6387e673e3d318a4e448b2ee3a`。 |

插件与 APK 是两条独立版本线，数字不可互比。公开 `.25` APK 不是 `.40` 插件，也不含当前 `.38` Android 改动。

## 本轮内容与验证

桌面端增加实时桥就绪阶段/重试诊断、过期操作防护、网络恢复、按版本切换后台和逐会话状态。Android 增加同步/工作/未读/模型显示、原图上传诊断与重试、文件夹附件、连接恢复和富文本节流。图片仍按原字节传输；主线已验证的有界上传队列与同 key 重试保持未改。

本地 Windows + JDK 17 环境 `npm test` 已通过 **199/199**。功能 SHA `77bed9144817829f6a3ccfa4888c79d4be967293` 的 push run [50249821030](https://github.com/Aheiw/codex-lan-remote-enhanced/actions/runs/50249821030) 与 PR run [50249881633](https://github.com/Aheiw/codex-lan-remote-enhanced/actions/runs/50249881633) 的 Node 和 Android jobs 均成功。push run 的 `build-info.txt` 核对 package `dev.codexlan.remote.render`、versionCode `70`、versionName `0.5.0-render.38`，APK SHA-256 为 `a28a74a2af072c172b9c857081bd669dadbbf4ea3eeb3ac67ea8eb22ecd0f005`。其 artifact `codex-lan-remote-enhanced-android-77bed9144817829f6a3ccfa4888c79d4be967293`（ID `17206475467`，16,790,641 bytes）有效至 `2026-12-19 07:39:33 UTC`。这不是旧 `.25` run。

没有在真实手机上验证聊天就绪或原图上传，也没有声称完成新 APK 安装烟测；这些仍是待办。

## 接手步骤

1. PR #4 仍开在自有仓库；审阅后再决定合并。若分支有后续提交，确认该最新 SHA 的 `Verify enhanced source` 全绿。
2. 在 Actions **Artifacts** 下载 `codex-lan-remote-enhanced-android-<commit-sha>`；包内有 `app-debug.apk` 与 `build-info.txt`，保留 1 天。APK 为 debug 签名测试包，不是发行签名。
3. 安装/真机回归只用独立测试设备/AVD；签名不同时不要卸载现有应用。验证桌面聊天就绪和原图上传闭环后，才能宣称端到端通过。
