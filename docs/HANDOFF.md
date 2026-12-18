# 版本与接手说明

权威公开仓库：[Aheiw/codex-lan-remote-enhanced](https://github.com/Aheiw/codex-lan-remote-enhanced)。记录时 `main` 为 `f4c3b40568021cda63b8990d955aa05e266929f1`；`fix/anr-main-thread` 已包含侧栏遮罩与通知设置批次，其 Android APK 仍是功能分支测试包，不是主线发布版；分支最新 SHA 和 CI 状态以 GitHub 为准。

## 版本对账

| 产品 | 版本 | 身份与来源 |
| --- | --- | --- |
| Codex 桌面插件 | `0.5.0-render.40` | manifest 名 `codex-lan-desktop`。已安装包的 45 个运行时源码文件与对账前本地工作树相符，但包内没有源码 SHA，因此不能归到旧提交 `339440c`；本分支保留其可审阅源码。 |
| Android 测试版 | `0.5.0-render.38` | 包名 `dev.codexlan.remote.render`，versionCode `70`。本分支当前 APK 对应源码 `f7d1d016a13e9ae4f8c0496be0989b921ce59dc2`，Actions artifact 内含 APK SHA-256。 |
| 先前公开 Android 版 | `0.5.0-render.25` | 同包名，versionCode `57`；基线提交 `4de011f7a0b086e163a7ba2774348dee55d70201`，APK SHA-256 `4e097307b5d5fd46187e12e891077af2f6077a6387e673e3d318a4e448b2ee3a`。 |

插件与 APK 是两条独立版本线，数字不可互比。公开 `.25` APK 不是 `.40` 插件，也不含当前 `.38` Android 改动。

## 当前修复与验证

已合入排查分支的相关修复：

- `428fa8e` 缓存已验证的安全配置解密。
- `b44e728` 将新建会话后的 Service 状态合并、历史快照保存移出主线程。
- `bfdd86b` 在创建 API 成功回调后用新会话占位状态立即刷新界面，避免旧快照暂时覆盖新聊天。
- `f7d1d01` 持久恢复脱敏的最近事件和 ANR 上下文；按系统退出时间过滤事件；限制渲染阶段采样，避免日志导出 I/O 阻塞事件记录；同步等待计时按聊天和刷新周期隔离，并在切换/断线后重置。
- `ffb5eb6` 只对会话抽屉清除透明全屏 Dialog 的默认 dim，保留应用自己的右侧 scrim，避免两层遮罩叠加成纯黑；尚无设备视觉回归。
- `8f2eb25` 修正通知对话框的 Android `AlertDialog` 组合问题：总状态与类别列表现在同时可见；每个类别均可直达系统设置。该批本地定向测试和 `emulator-5554` 设置页烟测通过，未做聊天真机回归。
- `606c110` 将已配对后的连接切换弹层改为局域网、EasyTier、皎月连三个互斥模式；皎月连选择时隐藏局域网地址与扫描控件，直接进入独立登录/授权页。后续 `ConnectionModeSelection` 抽出并覆盖三条模式的恢复、选中、专属控件映射；`ConnectionModeSelectionTest` **4/4**、`ConnectionRecoveryTest` **19/19**、`NotificationPresentationTest` **3/3**、`MobileStateTest` **108/108** 本地通过。`CodexLanRemote_API35` (`emulator-5554`) 已实测首次连接页的局域网直连、EasyTier 模式及专属配置页、皎月连独立登录卡片和扫码配对入口；未保存/登录/配对。已配对后的线路切换弹层尚未设备验证。

`8f2eb2539a259f92439077594d9a2e8e05cc1bdc` 的云端 Actions [50373784968](https://github.com/Aheiw/codex-lan-remote-enhanced/actions/runs/50373784968) 已成功：Node 与 Android/APK 校验均通过，artifact `17261641520`（16,808,660 bytes）对应包名 `dev.codexlan.remote.render`、版本 `0.5.0-render.38` / versionCode `70`，APK SHA-256 `a795020b157b5821def1b635e1ce621130eba7d2a9015bf44a2e952f303936b5`。该包已安装到专用 `emulator-5554` 并启动；通知类别列表和应用通知设置入口已现场确认，`emulator-5556` 未操作。

`f7d1d016a13e9ae4f8c0496be0989b921ce59dc2` 的 GitHub Actions [50338216726](https://github.com/Aheiw/codex-lan-remote-enhanced/actions/runs/50338216726) 已成功：Node **201/201**；Android `testDebugUnitTest`、`assembleDebug`、APK 身份检查与上传均成功。Artifact `codex-lan-remote-enhanced-android-f7d1d016a13e9ae4f8c0496be0989b921ce59dc2`（16,806,611 bytes，artifact ID `17244644753`，截至 `2026-12-19T16:28:51Z` 可下载）。包名 `dev.codexlan.remote.render`，versionCode `70`，versionName `0.5.0-render.38`，APK SHA-256 `1baa17e6af60984a4ae6a7b90c84c3a7736f1d4ed6c6edce8d948f5f76e817df`。这是 CI debug 测试包，不是发行签名。

该基线本地只跑了定向 JUnit，没有构建 APK：`DiagnosticLogStoreTest` 10/10、`DiagnosticPhaseSamplerTest` 1/1、`SyncWaitTrackerTest` 3/3、`MobileStateTest` 103/103，共 **117/117**，零失败。

后续已验证批次新增两项回归保护：日志导出改为锁内读取有界快照、锁外写入 SAF 输出流，慢导出期间仍可落盘 watchdog 事件；旧 chat/epoch 的迟到 ready 不再清空新等待。该批次提交 `3407eedcac882b1b22a1b9d0e2b3ba86f3547ec0` 已推送到 `fix/anr-main-thread`；GitHub Actions run [50348087222](https://github.com/Aheiw/codex-lan-remote-enhanced/actions/runs/50348087222) 的 Android 与 Node jobs 均成功，产出包名 `dev.codexlan.remote.render` 的测试 APK。定向 JUnit **118/118**（日志 10、阶段采样 1、同步等待 4、MobileState 103）和相关 Node 同步/流式测试 **44/44** 通过；未本地构建 APK。

摘要修订呈现修复已在 `4ec10e2b75e65d7396548e1f42c591c00ab402b6`：同一思考摘要被非前缀改写/缩短时，只保留新旧已渲染文本共同且已显示的码点前缀，再渐进揭示其余内容；结束态仍立即显示完整摘要，折叠期间也更新揭示进度。新增修订、缩短、追加及 emoji 代理对回归。GitHub Actions run [50351043381](https://github.com/Aheiw/codex-lan-remote-enhanced/actions/runs/50351043381) 的 Android 与 Node jobs 均成功；APK 包名 `dev.codexlan.remote.render`、版本 `0.5.0-render.38` / versionCode `70`，SHA-256 `87de7160e7aa8235512c3a092a82a620dccd8c0b7fb8d997f00edee17535c455`；artifact `17250988571`（16,806,803 bytes，保留 1 天）。

紧随其后的同步状态修复统一要求 `ready` 与 `historyReady` 均确认后，才显示缓存的暂停/失败终态或发送完成通知；实时运行、审批和提问状态仍可照常显示。兼容没有 `historyReady` 字段的旧数据。提交 `a3f1dc7c028bbef1a9ad3497604e5b9ed192e9e6` 的定向 `MobileStateTest` **104/104**、`node --test tests/desktop-bridge.test.mjs tests/thread-state.test.mjs` **46/46** 均通过。GitHub Actions run [50354402916](https://github.com/Aheiw/codex-lan-remote-enhanced/actions/runs/50354402916) 的 Node 与 Android jobs 均成功；APK 包名 `dev.codexlan.remote.render`、版本 `0.5.0-render.38` / versionCode `70`，artifact `17251848177`（16,806,736 bytes，保留 1 天）。尚无该同步批次的设备 UI 回归；ANR 仍未证实已修复，不能用 CI 或单测代替。

后续渲染保护为 A→B→A 会话切换和 Activity 停止/恢复加入选择代际校验，避免旧的异步行列表短暂覆盖当前快照；本地定向 `MobileStateTest` **105/105** 通过。`applyRows` 使用替换而非追加；目前证据指向陈旧帧窗口，不等于已复现正文重复。此批设备 UI 回归仍待完成。

云端 APK 已核验 SHA 并安装到专用 `CodexLanRemote_API35` (`emulator-5554`)；为安装不同签名的 CI APK，只卸载了该设备上的旧测试包，测试应用数据已重置。`HanJmHub_API35` (`emulator-5556`) 未操作。安装成功不等于 UI 回归：当前尚未重新配对桌面网关，也未完成新建聊天/后台返回验证。

**ANR 仍未证实已修复。** 现有日志没有 `SYSTEM_ANR_TRACE` 或系统 ANR 栈；旧测试中出现过 HTTP 502，不能据此断言 ANR 根因。`MAIN_THREAD_STALL` 是应用 watchdog 样本，不等同 Android ANR。创建聊天需要 `currentState.online=true`；配对后再确认只创建一次、自动选中、返回前台不重复，并导出诊断日志。只有出现系统 ANR trace 才算 ANR 证据。

消息重复/思考动态呈现已有源码和 Node 测试，但还没有本轮设备回归；侧栏黑屏已有代码修复，通知设置已有状态展示代码与 JVM 单测，侧栏亮度和通知系统页仍未做设备专项验收，不能写成设备问题已修复。

## 接手步骤

1. 新改动先做快速定向测试，相关批次验证通过后再提交推送；Android 构建与全量 CI 以公开 Actions 为准。
2. 重新配对 `emulator-5554` 上的测试 app，并回归新建聊天、自动选中、切后台返回；验证侧栏及流式思考/正文表现。
3. 复现无响应时导出诊断日志并抓 Android `lastanr`/系统 ANR trace；桌面侧记录 `initialize`、`thread/start`、`thread/name/set` 阶段耗时。不要把 502、跳帧或构建通过写成 ANR 根因。
4. 在 `emulator-5554` 上验收侧栏遮罩亮度、通知类别状态和连接方式入口；完成设置/连接/通知的专项验收前，不进入仓库或 UI 美化阶段。
