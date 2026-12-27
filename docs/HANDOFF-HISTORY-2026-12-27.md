# 历史交接存档（2026-12-27 冻结）

> 以下为维护前记录，保留旧构建、复现步骤与反证，不是当前任务、版本或操作授权。新会话请读 [接手入口](HANDOFF.md) 和 [当前状态](STATUS.md)。

## 原版本与接手说明

权威公开仓库：[Aheiw/codex-lan-remote-enhanced](https://github.com/Aheiw/codex-lan-remote-enhanced)。记录时 `main` 为 `f4c3b40568021cda63b8990d955aa05e266929f1`；`fix/anr-main-thread` 已包含侧栏遮罩与通知设置批次，其 Android APK 仍是功能分支测试包，不是主线发布版；分支最新 SHA 和 CI 状态以 GitHub 为准。

## 版本对账

`v0.5.0-render.77` 公开预发布仅提供 ARM64 轻量 APK、Windows x64 插件 ZIP 和 `SHA256SUMS.txt`。轻量包不内置皎月连 APK 或个人 LiveSync 指纹。本版与 GitHub 现有 render.25、render.46 标准 APK 的签名均不同，不能直接覆盖这两个公开包。历史记录中的校验值不代表当前下载资产。

`fix/upload-connections-resumable` 分支的 Android 与桌面插件均为 `0.5.0-render.77`。Android 包名仍为 `dev.codexlan.remote.render`，versionCode `108`。智能线路优先局域网、备用 EasyTier，皎月连仍为手动。新增连接质量面板，优化断流恢复、增量回复、历史缓存和操作记录分组。HTTPS 批量附件上传保留旧端回退。见[同步基准](SYNC-BENCHMARK.md)、[回复与界面基准](LIVE-BENCHMARK.md)和[附件传输基准](TRANSFER-BENCHMARK.md)。分支推送不发布 GitHub Release，个人完整版不随源码上传。

### 以往版本

| 产品 | 版本 | 身份与来源 |
| --- | --- | --- |
| Codex 桌面插件 | `0.5.0-render.55` | `codex-lan-desktop`。登录时端口临时占用会自动重试，设置页显示下次重试时间。恢复后台时核对 Windows 进程启动时间，避免进程号复用阻塞启动。分开显示桌面笔记库传输和手机复制检查点，支持 Note Guard 0.2.0 本机线路。 |
| Android 测试版 | `0.5.0-render.57` | `dev.codexlan.remote.render`，versionCode `88`。支持后台同步通道恢复、断点传输、HTML 预览、诊断分享和从传输记录打开上传文件。上传测速按本次首次断点后的有效字节和含重试的总耗时计算，直接取回已有回执时不计速。其他应用接管 VPN 后，正在运行的同步服务等待对方断开和网络恢复，再尝试恢复原线路。主动暂停或切换线路会取消这次恢复。下文 `.38` 的构建与设备验证记录仅对应旧版。 |
| 先前公开 Android 版 | `0.5.0-render.25` | 同包名，versionCode `57`；基线提交 `4de011f7a0b086e163a7ba2774348dee55d70201`，APK SHA-256 `4e097307b5d5fd46187e12e891077af2f6077a6387e673e3d318a4e448b2ee3a`。 |

两端 `.46` 使用 `/v1/state?delta=1&stream=1` 协商。旧桥直接返回 JSON。新桥返回 `application/x-codex-state-v1`，每帧以 4 字节大端长度开头，后跟独立 gzip JSON，解压上限 8 MiB。首帧全量，其后按前一帧版本推送增量，每 10 秒发零长度心跳。断流后先用长轮询补读，30 秒后在下一轮尝试恢复推送。诊断事件为 `sync.stream_open` 和 `sync.stream_fallback`。写操作仍独立发送，不随断流重放。传输沿用原网络与证书固定，不接入外部中继。

插件与 APK 是两条独立版本线，数字不可互比。旧版自动重试失败和手动暂停共用标记。升级后若显示已暂停，点一次对话页连接即可恢复自动重连。若提示桌面实时桥未就绪，检查电脑端 Codex++ 扩展是否加载，必要时热重载，手机将继续等待同步。

## 当前修复与验证

Android `.57` 在聊天顶部点线路名称直接连接，右侧箭头打开设置。局域网优先验证已知地址，再尝试发现已配对的电脑。皎月连复用设置页的启动流程。EasyTier 在虚拟网卡就绪时立即唤醒同步并验证电脑。重新打开应用时会尝试恢复上次成功的线路，保留手动暂停，自动恢复时避开其他 VPN。图片预览按横屏宽度的 86% 或竖屏宽度的 94% 布局，高度上限为屏高的 88%。

本地 Android 单测 255 项通过。平板模拟器从 `.56` 覆盖升级，实测横屏预览宽度为 1376/1600 像素。局域网快捷切换及进程重启后读取新会话数据使用隔离 HTTPS 测试服务。EasyTier 验证了虚拟网卡创建、被其他 VPN 接管后恢复、手动暂停和快捷入口启动电脑验证。真机连接耗时、皎月连账号和实际校园网仍需现场验证。

Android `.56` 支持从「传输任务」点按失败下载并确认重试，关闭应用后仍可使用。重试前需连接原电脑。主动取消的任务、旧版失败记录和来源信息超过 32,768 个字符的大批量选择不提供此入口。电脑文件授权过期时，请重新选择文件。

Android `.55` 在首次配对取得新授权后，如果验证失败、用户取消或手机保存失败，会尝试释放本次尚未保存的授权。已保存的配对不会随重连失败而撤销。如果当时网络已经断开，电脑可能仍保留该条记录。设备授权上限为 16，和网关同时连接数 128 分开计算。

Windows 重启验收时，先用 `node -p "new Date().toISOString()"` 记下测试起点。重启登录后，先别手动打开手机连接设置。在仓库根目录运行 `node scripts/verify-recovery.mjs <测试起点>`，把最后一个参数换成记录的时间。该检查只读取现有后台，退出码 `2` 表示仍有待验证项，`1` 表示参数或后台读取失败。手机 Obsidian 完成一次复制后可用同一时间再次检查。

`rebootObserved` 根据系统运行时长判断是否跨越重启，`autoRestoreReady` 检查后台恢复状态。手动触发计划任务也能启动后台，验收期间应避免手动启动。`replicationCheckpoint` 只表示此后台收到了复制检查点。真机双向内容一致性仍需对照两端的测试笔记。

`connectionLimit` 核对运行中的网关上限是否为 128。`noteGuard` 单独列出电脑端笔记保护的监测数量、写入错误数量和本次测试期间是否有传输。没有启用本机线路的笔记库可能不提供这些数据。

在手机上安装 `.54` 或更新版后，记录测试起点，再上传一个有代表性的文件。导出诊断文本后运行 `node scripts/verify-recovery.mjs <测试起点> "codex-lan-diagnostics.txt"`。`phoneUpload` 仅列出测试时段里最近一次有效上传的字节数、耗时、平均速度、重试次数及续传标记。`atLeastOneMBps` 对照每秒 1,000,000 字节，不能据此判断网络类型或长期带宽。测试时请记录手机实际使用的网络。手机与电脑的系统时间应一致。

`fix/upload-connections-resumable` 的 [Obsidian 同步说明](CONFIGURATION.md#obsidian-同步) 区分通道探测、数据库响应和复制检查点。验收时在两端分别修改测试笔记，检查对端实际内容，并在切换线路后重复。匿名探测成功不能证明笔记已复制。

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

## 最新设备回归记录（20f0deb）

本节更新 5554 设备实测状态；旧段落中的“后台返回/侧栏设备回归未做”以本节为准。测试设备为专用 `CodexLanRemote_API35` / `emulator-5554`，安装包信息为 `dev.codexlan.remote.render`、`0.5.0-render.38` / versionCode `70`。设备版本信息不证明安装包与本次 Actions artifact 的 SHA 对应。`emulator-5556` 未操作。

- **已有聊天后台返回：**在打开的聊天按 Home，将应用后台停留 2 秒，再启动同一 `MainActivity` 并等待 5 秒。前后各有 19 个可见文本节点，文本序列一致，重复文本组数保持 1；回到原聊天。此项只验证已有正文没有在这次恢复中重播，不代表在线同步或动态流式呈现已验收。
- **连接前提：**页面仍显示网络错误/任务中断，错误为 HTTP 502，目标 `http://127.0.0.1:57321`。会话抽屉只见搜索和已有会话，未发现新建入口；因此新建聊天、自动选中、在线同步和流式正文/思考均未能验证。
- **ANR/崩溃采样：**`dumpsys activity lastanr` 为 `<no ANR has occurred since boot>`。本轮 app-PID logcat 样本无 ANR、FATAL 或 `Input dispatching timed out`，有 1 条跳帧记录。39 条命中 `historySnapshot`/锁竞争的日志中只有 4 条带可解析耗时，范围 350–648 ms；没有主线程栈，不能据此归因 ANR。
- **侧栏切换：**打开会话抽屉时，右侧采样区（x=930–1079、y=280–2279）的近黑像素（亮度 <8）为 84.6%；选中另一个已有会话后抽屉关闭，文本节点出现，采样区近黑像素为 0%（关闭前基线 0%）；随后已恢复原聊天。近黑只在抽屉 scrim 覆盖期间观察到，本轮没有复现切换后持续纯黑。该结果不替代其他设备/布局验收。
- **远端基线：**`fix/anr-main-thread` 为 `20f0deb0fc85a055de4f32b21a6e137cc41ddde8`；同 SHA Actions `50378175083` 的 Node/Android jobs 成功，artifact `17262607723`（16,809,345 bytes）。这些是构建证据，不是 ANR 修复证据。

本轮未改产品代码，未运行源码单测或重建 APK；ANR 根因仍未证实。下一步先恢复 `online=true` 的测试前提，再回归新建聊天/自动选中和正文、思考流式；若出现无响应，立即保存诊断导出与系统 ANR trace。

## 诊断/API 批次（702c74f，云端已验证）

本批提交 `702c74f` 已将 Android `DiagnosticLogStore`、`Diagnostics`、`RemoteApi` 接入白名单路由、请求阶段、HTTP 状态、结果类别和耗时记录；成功快速轮询不写入，失败或慢请求保留；查询参数、token、正文和响应体不写入。桌面桥对非 2xx、连接失败和无效 JSON 保留安全的 `status`、pathname 路由和阶段，异常消息不转发服务端响应文本。覆盖的 Android 请求路由包含线程、历史、状态、配对、上传/文件、提示词、模型和工具详情等白名单。

本地定向验证（未构建 APK）：`scripts/build-android.ps1 -TestOnly` 的 Android `testDebugUnitTest` **200/200** 通过；`CODEX_LAN_TEST_KEYTOOL=.../keytool.exe node --test tests/live-recovery.test.mjs tests/gateway.test.mjs` **49/49** 通过。首次未设置该既有测试工具路径的执行失败为环境前提错误，重跑已通过。GitHub Actions run [50404816076](https://github.com/Aheiw/codex-lan-remote-enhanced/actions/runs/50404816076) 的 Node 与 Android jobs 均成功；APK artifact `17273273294`（16,812,810 bytes），包名 `dev.codexlan.remote.render`、versionCode `70`、versionName `0.5.0-render.38`，APK SHA-256 `45de39e251afbf8a31fc3673446bfb6030945bb3eee9657b6f39f31866ee0057`。该批次只证明日志/API回归，不证明系统 ANR 已修复；仍需 `emulator-5554` 在线连接后的实际回归。
