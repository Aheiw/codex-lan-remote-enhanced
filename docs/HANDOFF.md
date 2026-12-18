# 版本与接手说明

权威公开仓库：[Aheiw/codex-lan-remote-enhanced](https://github.com/Aheiw/codex-lan-remote-enhanced)。截至 2026-12-18，`main` 为 `f4c3b40568021cda63b8990d955aa05e266929f1`；ANR/新建聊天排查分支 `fix/anr-main-thread` 为 `bfdd86b3502106a637377cbde446d8c3dbc760e9`，领先 `main` 3 个提交，尚无 PR。不要把功能分支的 APK 说成已发布到 `main`。

## 版本对账

| 产品 | 版本 | 身份与来源 |
| --- | --- | --- |
| Codex 桌面插件 | `0.5.0-render.40` | manifest 名 `codex-lan-desktop`。已安装包的 45 个运行时源码文件与对账前本地工作树相符，但包内没有源码 SHA，因此不能归到旧提交 `339440c`；本分支保留其可审阅源码。 |
| Android 测试版 | `0.5.0-render.38` | 包名 `dev.codexlan.remote.render`，versionCode `70`。Actions artifact 带精确源码 SHA 和 APK SHA-256。 |
| 先前公开 Android 版 | `0.5.0-render.25` | 同包名，versionCode `57`；基线提交 `4de011f7a0b086e163a7ba2774348dee55d70201`，APK SHA-256 `4e097307b5d5fd46187e12e891077af2f6077a6387e673e3d318a4e448b2ee3a`。 |

插件与 APK 是两条独立版本线，数字不可互比。公开 `.25` APK 不是 `.40` 插件，也不含当前 `.38` Android 改动。

## 当前修复与验证

`428fa8e` 缓存已验证的安全配置解密；`b44e728` 将新建会话后的 Service 状态合并、历史快照保存移出主线程；`bfdd86b` 在创建 API 成功回调后立即用新会话占位状态刷新界面，避免旧快照暂时盖回去。图片仍按原始字节传输。

`bfdd86b3502106a637377cbde446d8c3dbc760e9` 同 SHA Actions [50311399719](https://github.com/Aheiw/codex-lan-remote-enhanced/actions/runs/50311399719) 已成功：Node **199/199**、Android 单测、APK 身份校验和 artifact 上传均通过。Artifact `codex-lan-remote-enhanced-android-bfdd86b3502106a637377cbde446d8c3dbc760e9`（16,792,848 bytes，保留 1 天）；包名 `dev.codexlan.remote.render`，versionCode `70`，versionName `0.5.0-render.38`，APK SHA-256 `0e93949b5f11256828fe900699877779b41a4c930a8b855af6bb9174b4977427`。这只是功能分支的 debug 测试 APK，不是发行签名。

**ANR 仍未证实已修复。** `emulator-5554` 上 `dumpsys activity lastanr` 报告本次启动后没有 ANR；logcat 里有 34–176 帧跳帧记录，但没有 `ANR in`、InputDispatcher 超时或主线程 ANR trace，跳帧不能当作 ANR 证据。当前模拟器画面显示 HTTP 502，创建 API 不可达，尚未完成新建聊天回归。`127.0.0.1:57321` 是 Codex++ 的可选 `/proxy-status` 查询端口，不是手机连接管理器；本机管理器在 `19547`，不带本地令牌时 `/api/status` 返回 401 属预期保护。

调用链检查显示 Android 在 worker 线程请求 `/v1/threads/new`，桌面依次等待 `app-server` 的 `initialize`、`thread/start`、`thread/name/set` 回执（每步 20 秒超时），成功后才异步 hydrate。它可能造成长等待，但目前没有对应阶段耗时或 ANR 栈，不能断言其为根因。

## 接手步骤

1. 从上述 run 的 **Artifacts** 下载与确切 SHA 同名的 `codex-lan-remote-enhanced-android-<commit-sha>`；包内有 `app-debug.apk` 与 `build-info.txt`，保留 1 天。
2. 复现时先确保测试手机能到达已配对桌面网关，再分别记录 Android `lastanr`/ANR trace 和桌面 `initialize`、`thread/start`、`thread/name/set` 阶段耗时；不要把 502、跳帧或构建通过写成 ANR 根因。
3. 新建聊天回归使用可丢弃的测试项目/会话；设备安装与真实 Codex 桌面端交互仍未验证。签名不同时不要卸载用户现有应用。
