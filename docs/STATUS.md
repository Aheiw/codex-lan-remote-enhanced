# 当前状态

核对日期：2026-12-27（UTC）。以下分支指向本地引用，远程跟踪引用不等于实时 GitHub。公开资产另经 GitHub Releases API 只读复核，本轮未更新远端。切换工作树后按 [接手入口](HANDOFF.md) 复核。

## 版本与分支

| 对象 | 依据 | 含义 |
| --- | --- | --- |
| `main`、`optimize/reliability-performance-2026-12-17` | `339440c` | 本地主线仍在 `.25`；后者为 `render-enhanced` |
| `feature/render40-reconcile` → `origin/main` | `7f0467f` → `f4c3b40` | PR #4 合并点，不是当前开发基线 |
| `fix/upload-capacity-diagnostics` | `cedb14e` | `render-40-reconcile`，PR #5 独立方案，不直接合并 |
| `fix/upload-connections-resumable` 与同名 `origin/…` | `2366a32` | 当前 `render-46-upload-fix` 的 HEAD，`.76`，领先本地 `origin/main` 64 个提交 |
| [公开预发布 v0.5.0-render.77](https://github.com/Aheiw/codex-lan-remote-enhanced/releases/tag/v0.5.0-render.77) | `5e4f643`，父提交 `2366a32` | 双端 `.77`；公开轻量 ARM64 APK、Windows x64 ZIP、`SHA256SUMS.txt` |
| 当前 Android | [构建清单](../android/app/build.gradle) | `0.5.0-render.78` / `109`，局域网恢复候选源码；已生成个人 ARM64 APK，未公开发布 |
| 当前桌面 | [插件清单](../plugins/codex-lan-desktop/.codex-plugin/plugin.json) | `0.5.0-render.78`，有线跟随源码 `42ecc2d`，已更新本机插件，未公开发布 |
| 扩展 | [Codex++](../integrations/codexpp-live-bridge/codexpp.json) / [Note Guard](../integrations/obsidian-note-guard/manifest.json) | `0.3.0` / `0.2.0`，不随两端强制递增 |

## `.78` 候选（未发布）

- **公开版本**：GitHub 最新公开预发布仍是 `.77`（2026-12-27 01:15:10 UTC）。本地 `public-render77` 中轻量 APK、桌面 ZIP 及清单的 SHA-256 均与该次发布的资产摘要一致。公开轻量和本地私人完整版 `.77` 均为 `dev.codexlan.remote.render` / `108`、ARM64，同签且验签通过。这不是用户手机已装包的签名证据。
- **本机桌面**：插件来源清单、安装缓存和 `background.mjs` 进程路径均为 `.78`。仅将本地来源和安装缓存的 `skills/phone-settings/agents/openai.yaml` 从 GBK 同步为 UTF-8，文本不变，原件已备份。未重装、重启或修改连接、配对、证书及笔记配置。未测试设置面板刷新或实际网络换址。
- **候选范围**：见[发布说明草稿](#发布说明草稿)。在隔离分支 `release/render.78` 从 `.77` 依次恢复桌面 `42ecc2d` 和手机 `c2241c7`。两批共 17 项暂存对象与维护前快照一致，定向 Node 69/69、Android 53/53。随后分开核对性能工具、构建保护、文档及工作流；版本递增与搜索窗口的四种组合单列。原开发树未随发布树提交。
- **未放行**：公开发布、真实 ReleaseCheck、目标手机安装和升级兼容性仍未执行。个人 APK 使用新建的本地 debug 签名，不能据此覆盖旧 `.77` 安装；私人包不进入公开发布流程。最终网关复测仍为 `review`，不能替代手机首字上屏或真机稳定性验收。

### 个人构建收尾

2026-12-27 UTC，在保留未提交工作树的前提下完成个人构建和本机插件更新；未连接手机、未访问真实聊天、未重启 Codex。

| 项目 | 结果 |
| --- | --- |
| Android APK | `.local/releases/android-0ba153aaa8194e8d956b1600dc57b2b8/Codex-LAN-Enhanced-0.5.0-render.78-arm64.apk`；SHA-256 `f03ada8200823a0b381b7394240b14e4bd9d1cb7adf9ffbdbe058d24cf4cb106` |
| APK 签名 | 新本地 debug 签名；证书 SHA-256 `e57e4b2256e1de67d33c23557d5cc3bc13a2ea240d319cd0ce15ecf5e08aeb0a`，`apksigner` v2 验证通过 |
| 桌面 ZIP | `.local/releases/desktop-df6ed4f7f7de4f2d947c6dc880b35937/codex-lan-desktop-0.5.0-render.78.zip`；SHA-256 `df0522b54a3b3b0478f690ed0881458c14ffe8f76556080d01fbad2e3f5aebca` |
| 回归 | `npm test` 359/359；Standard Node 359/359、Android 405/405；Compatibility Node 162/162、Android 227/227；入口/离线 30 项、合成交付 25 项、桌面包 82 文件及 26 个负例均通过 |
| 本机更新 | Codex 本地插件 `codex-lan-desktop@codex-lan-local` 已启用，版本 `0.5.0-render.78`；安装器保留现有配置、证书和设备授权 |
| 未执行 | 真实 ReleaseCheck（工作树有意保持未提交且没有独立 `build-info.txt`）、手机安装、真实网络/聊天验收、公开发布 |

### 隔离树验证

2026-12-27 UTC，`release/render.78`，干净提交 `a2fc9e937eacbf48b72237546c7bd509932d7e12`。离线串行，Node 24.14.0 x64、JDK 17、SDK 36、Gradle 9.5.0。原开发树、旧产物和维护前快照保留。

| 检查 | 结果 |
| --- | --- |
| 来源 | `8b38a06` 对照开发树 415 条源码路径，规范化对象仅状态与计划页不同。其后 `a2fc9e9` 只改合成计时、测试及口径。相对 `.77` 的 `git diff --check` 及本地快照回归 9/9 通过。工作流本地解析确认只读权限、两次检出均不保留凭据、Windows 先于 Android；未执行远端 CI。 |
| Quick / 定向 | 40/40，两个 PowerShell 版本各解析 27 脚本，202 个本地链接有效；有线、设置页及网关 69/69。性能工具 22 项及旧六批统计复算通过。 |
| Standard / Compatibility | 全量 Node 337、Android 401（其中 `LanRecoveryTest` 7 项），入口及离线 30、模拟交付 25；兼容 Node 148、Android 223。均通过，零跳过，重叠项不累加。 |
| Package | 离线验证 ZIP SHA-256 `156885de1eb9bced96ad71dc114bf6e42a1034d154cf670100f9a47ad9893de2`，82 项文件、9 脚本、4 组件及 26 个反例通过。插件目录 67 项对照安装缓存，66 项逐字节一致，`server/thread-tasks.mjs` 只有换行差异。后台路径仍为 `.78`，未切换或安装。此 ZIP 不作为正式构建记录。 |
| 交付状态 | 未识别到连接的手机，未取得已装签名，未找到经核实的原升级签名文件。未生成新版 APK、未执行真实 ReleaseCheck、未推送或发布。不将模拟检查或旧版同签当作覆盖安装依据。 |

### 当前工作树到期合帧

2026-12-27 UTC，`release/render.78`，祖先 `4e8a3ba33904d0e06a3ed2f56c7b562820e798b3`。20 个已跟踪文件改动，另有未跟踪的 `WorkspaceCatalog.java`、`WorkspacePicker.java`；未暂存、未提交。手机可搜索和选择桌面授权的工作区，包括空项目，新会话创建仍需校验项目归属和设备授权。

- 网关 95 ms 窗口到期后通过 `queueReply()` 合并同轮增量。计时工具定向 19/19，网关定向 7/7，覆盖普通批次、紧急更新和关闭取消，以及旧端和慢读端。
- 离线串行验证：Quick 43/43，PowerShell 7.7 和 5.1 各解析 27 个脚本，209 个本地链接有效。Standard：Node 348/348、Android 405/405，入口和离线检查 30 项、模拟交付 25 项。Compatibility：Node 156/156、Android 227/227。均零跳过，重叠项不累加。Gradle 仍有统计设置不可写和弃用警告。
- [合成网关复测](LIVE-BENCHMARK.md#到期合帧复测)：改动前同源码对照 `control-F4fgD3`、独立版本对照 `live-ZdEVIT` / `live-hCVJm7` 均为 `review`。超过 100 ms 的段分别 8 → 1 / 12 → 0，但长初始帧慢 11.82% / 41.54%，保留全部负收益和注入异常。连同前两批共五批数据已按原计划复算。
- 未连接设备、未访问真实聊天、未签名、未安装、未运行真实 ReleaseCheck 或发布。本轮未重新打包，此前隔离 ZIP 不含此次合帧改动。

### 当前工作树小帧 gzip 对照

2026-12-27 UTC，继续在 `release/render.78` 以祖先 `4e8a3ba33904d0e06a3ed2f56c7b562820e798b3` 为 B，当前未提交工作树为 A。仅使用本地 Node 24.14.0 和合成输入；没有切换工作树、连接设备或访问真实聊天。

| 检查 | 结果 |
| --- | --- |
| Standard | Node `350/350`、Android `405/405`，入口与离线检查 30 项、模拟交付 25 项通过，零跳过。 |
| Compatibility | Node `157/157`、Android `227/227`，零跳过。 |
| Package | 离线 ZIP `desktop-d743249ea78f460281d0e61593ea173d`，82 个文件、9 个脚本、4 个运行组件摘要及 26 个负例通过；ZIP SHA-256 `89e8d080af757a5befbaa69820f6d031344353bd6a56c030649c36361b0346f4`。仅为隔离验证包。 |
| Performance | 报告 [`live-02VqAv`](LIVE-BENCHMARK.md#小帧-gzip-复测) 含 12 个样本，状态 `review`，29 个告警、9 个负收益。短 P50/P95 为 `47.466→46.600` / `108.486→93.852 ms`；长为 `48.437→32.401` / `108.311→93.525 ms`。更新线缆字节短 `5346→5148`、长 `4819→4619`，但长 `requestMs` 和 `encodeMs` 分别回退 16.36% 与 10.96%。 |
| 交付边界 | 未构建或签名 APK，未执行真实 ReleaseCheck，未取得手机已装签名，未安装、未发布。性能报告不能替代真机首字上屏、资源峰值和长期运行验收。 |

本轮另完成[封帧分配 A/B 复核](LIVE-BENCHMARK.md#封帧分配-ab-复核)，三轮 Node 24 独立进程均校验哈希、顺序、字节上限和异常；定向网关与性能记录回归 `79/79` 通过。短帧候选方案的 P50/P95 改善未在长帧 P95 重现，RSS 峰值均上升，未改生产代码。

### 会话抽屉重复刷新

2026-12-27，`release/render.78` 未提交工作树。[两批 JVM 对照](LIVE-BENCHMARK.md#会话抽屉重复刷新)的 12 份语义清单一致；1,200 项无变化时线程分配 P50 下降 99.25%。12 项工作切换首批 P95 回退，长预热未复现。定向脚本补齐本机缓存的 ZXing 类路径后，6 个套件 `165/165`；`build-android.ps1 -TestOnly -Offline` 全量 36 个套件 `420/420`，零失败、零错误、零跳过，重叠项不累加。Gradle 仍有统计设置不可写和弃用提示。未测设备、真实聊天或网络，未构建、签名、安装 APK 或发布。

Quick 首次因查到多个 Node 路径停在入口检查，显式指定 `-NodePath`（Node 26.13.1）后 `verify-project.ps1 -Mode Quick -Offline` 通过 `45/45`，233 个本地链接有效，PowerShell 7.7 与 5.1 各解析 27 个脚本。`git diff --check` 通过，仅有既有换行提示。

### 会话抽屉分组复用最终收尾

2026-12-27 UTC，最终源码在 `release/render.78` 完成 `B1、A1、A2、B2、B3、A3` 六组串行 JVM 对照。六份语义清单 SHA-256 均为 `D34D2494466506F4900E3D07A587BD7A15EA0DC7231065FC75F54EA8DCF7BD2D`。1,200 项工作、未读和强制刷新分配 P50 均为 `66,080 → 20,048 B`，搜索为 `252,160 → 9,536 B`；归档互换保持完整重建，P50 `130.980 → 132.960 µs`，P95 `162.420 → 203.380 µs`，列为 `PERF8 review`。定向 `FolderSnapshotTest` 等 6 个套件 `168/168` 通过。

| 收尾检查 | 实际结果 |
| --- | --- |
| Android 离线全量 | `scripts/build-android.ps1 -TestOnly -Offline`：36 个套件，`423/423`，零失败、零错误、零跳过 |
| Quick | `scripts/verify-project.ps1 -Mode Quick -Offline -NodePath "C:\Program Files\nodejs\node.exe"`：`45/45`，234 个本地链接有效；PowerShell 7.7 和 5.1 各解析 27 个脚本 |
| 差异检查 | `git diff --check` 通过；仅有既有 LF/CRLF 提示 |
| 个人 APK | `.local/releases/android-9f0681349d734633902f667cd1543acc/Codex-LAN-Enhanced-0.5.0-render.78-arm64.apk`；SHA-256 `98f3a7ee9d1ec51cf855b9fc56604352c4d9646f5e2870701ba1008a939307ec` |
| APK 身份 | `dev.codexlan.remote.render` / `0.5.0-render.78` / `109` / ARM64；`apksigner` v2 通过；个人 debug 证书 SHA-256 `DC:FB:FC:CA:EC:E6:98:7F:3A:97:36:E9:A0:17:8E:89:07:EB:7B:46:03:CB:D0:81:7A:38:CE:11:D7:3B:C8:9D` |
| 设备边界 | 未安装、未连接手机或模拟器，未访问真实聊天或网络；个人 debug APK 不保证覆盖旧签名安装 |

### 侧栏分批查询

2026-12-27，`release/render.78` 未提交工作树。[侧栏分批查询对照](LIVE-BENCHMARK.md#侧栏分批查询)四种负载的 ID、顺序、批次边界一致。`SidebarStatusTest` 定向 11/11，含批次间归档与恢复、无关归档、实时状态变化、目录重排和电脑切换。`build-android.ps1 -TestOnly -Offline` 全量 35 个套件 414/414，零失败、零错误、零跳过。未构建 APK，未连接设备。

### 侧栏重复快照应用

2026-12-27，继续在未提交的 `release/render.78` 工作树中优化 `SidebarStatus.applySnapshot` 的重复目录路径。行对象与 ID 快照完全一致时复用已有目录集合，仍逐行观察实时状态；若广播带来目录外迟到状态，显式清理 `working` 和 `falseSince`。三轮独立 JVM 对照中，1,200 项普通目录分配 P50 `64,536→32 B`，混合 1,200 项目录 `72,568→8,000 B`；普通目录 P95 有 JVM 尾部波动，未宣称端到端耗时收益。新增回归覆盖实时状态变化与失效 ID 清理。

| 检查 | 结果 |
| --- | --- |
| Android 离线全量 | `build-android.ps1 -TestOnly -Offline`：35 个套件，`415/415`，零失败、零错误、零跳过。 |
| Quick | `verify-project.ps1 -Mode Quick -Offline`：45/45，226 个本地链接有效，PowerShell 7.7 和 5.1 各解析 27 个脚本。 |
| 差异检查 | `git diff --check` 通过；仅保留既有 LF/CRLF 提示。 |
| 设备边界 | 未构建、签名或安装 APK，未连接模拟器或手机，未访问真实聊天或网络。 |

### 手机发送与侧栏状态

2026-12-27，`release/render.78` 未提交工作树，JDK 17、Android SDK 36、Gradle 9.5.0 离线串行验证。首轮 408 项中 1 项失败：测试把仍在等待正文的第一条已确认回显当成了第二条待确认消息。修正用例并补充回归后，按本轮 XML 报告核对如下，各组有重叠，不累加。

| 检查 | 结果 |
| --- | --- |
| 状态定向 | `MobileStateTest` 138/138、`SidebarStatusTest` 8/8。覆盖多条回显独立更新、正文早于回执、历史同文、空目录迟到响应和分批复查缺项。 |
| Android 兼容与全量 | `build-android.ps1 -TestOnly -Compatibility -Offline` 7 个套件 231/231；`-TestOnly -Offline` 35 个套件 411/411，均零失败、零错误、零跳过。 |
| 验证边界 | 未构建、签名或安装 APK，未连接模拟器或手机。回显提前调度不代表电脑确认变快；按钮外观、首字绘制、ART 峰值内存、长期运行和真实网络仍未实测。 |

### 会话列表缓存与默认构建路径

2026-12-27 UTC，继续在未提交的 `release/render.78` 工作树中完成两项低风险收尾。`ChatCatalog.Cache` 在 `catalog/threads` 源数组保持不变时复用已排序的行投影，源数组替换或权威性变化时完整重建；`ChatFolders` 仅在会话抽屉内持有该缓存，不改变协议、权限或行顺序。`scripts/build-android.ps1` 未显式传 `-BuildRoot` 时直接使用已确认的用户级 `GRADLE_USER_HOME=D:\DevCache\Gradle` 下的 `codex-lan-builds`，不再重复探测该路径；无该配置时才探测仓库 `.local` 回退。

| 检查 | 结果 |
| --- | --- |
| Android 兼容定向 | `build-android.ps1 -TestOnly -Compatibility -Offline` 默认路径运行成功；`7` 个报告、`228/228` tests、`0` failures、`0` skipped。 |
| 默认临时根 | 实际使用 `D:\DevCache\Gradle\codex-lan-builds\android-e349903a5fbd45f5a5a1a1d8840465ce`；未读取签名密钥，未构建 APK。 |
| 限制 | 这证明离线编译与缓存失效边界，不证明 Android ART 帧时延、峰值内存、真机首字上屏或长期运行收益。 |

### 网关快速回复元数据缓存复核

2026-12-27 UTC，Node `v24.14.0` x64 的隔离探针、三轮控制/候选 A/B 及三轮生产报告均通过。候选只省略快速 `replyAppend` 中未变化的元数据，忽略纯 `updatedAt` 变化，地址、路由及路径字段（含延迟和丢包）变化仍会刷新。元数据帧由每轮 `33` 减至 `1`，完整帧字节 `12,046 → 7,237`（约 `-39.9%`）；版本顺序、异常、重连、撤权和背压断言均通过。

该结果的等待 P50/P95 方向混合，RSS、堆和 CPU 无稳定下降，状态保持 `review`。它只证明合成网关的重复元数据减少，不能替代真实网络、手机首字上屏、资源峰值或长期运行验收；下一步先隔离 `networkPathProvider()` 与语义比较本身的每帧成本。

本轮已完成语义比较隔离优化：去掉每帧字段排序，改为按字段集合和值直接比较；路径比较局部基准约降 `58.4%`，地址比较约降 `56.3%`。网关定向回归和三轮 Node 24 生产微基准均保持元数据帧 `1`、总字节 `7,237`、异常 `0`，未改变路径字段变化触发重发的协议语义。真实设备和网络证据仍未覆盖。

2026-12-27 UTC，继续收紧 `sameShallowFields` 的比较循环：无忽略字段时先校验键数，再单向核对；有忽略字段时改为双向存在性核对，保留字段增删、值变化和 `updatedAt` 忽略语义。Node `v26.13.1`、`100,000 × 5` 局部基准中，地址比较中位数 `9.9355 → 7.0223 ms`（约 `-29.3%`），网络路径比较 `123.7721 → 114.0795 ms`（约 `-7.8%`）。`tests/gateway.test.mjs` 定向回归 `61/61` 通过；未改变元数据帧数量、字节或真实网络/设备边界。

### 共享大帧 gzip 配置三轮复核

同日使用发行包内 Node `v24.14.0` 和同一驱动，在 `.local/performance/gzip-config-ab-repeats-20261227/repeat-1/` 至 `repeat-3/` 连续完成三轮独立进程复核。短/长原始内容与完整帧哈希、32 帧顺序、长度头、8 MiB 上限均一致；每轮基线与候选异常均为 `0/0`。短 P50 变化为 `+2.08%`、`+1.03%`、`-2.02%`，长 P50 为 `-1.93%`、`+1.96%`、`-1.15%`；长 P95 首轮 `+2.46%`，后两轮仅 `-0.35%` / `-0.69%`。长帧 RSS 三轮均增加，短帧方向混合；完整 P50/P95、RSS、堆、最小/最大值和哈希保存在各 `report.json`。因此关闭共享大帧配置候选，未修改生产代码。

### 到期合帧前的工作树验证

2026-12-27 UTC，`release/render.78`，Node 24.14.0 x64、JDK 17、SDK 36、Gradle 9.5.0，所有检查串行执行。此前包和历史快照均保留，未安装、未连接设备、未发布。

| 检查 | 结果 |
| --- | --- |
| 工作树与调度 | 基线与工作树祖先均为 `4e8a3ba33904d0e06a3ed2f56c7b562820e798b3`；零剩余时间的 `setImmediate` 保持引用，`cancelReply()` 同时取消 timeout/immediate。 |
| Quick | `42/42`，双版 PowerShell 各解析 27 个脚本，交接时复核 204 个本地链接有效。 |
| Standard | Node `343/343`、Android `405/405`，另有 30 项入口/离线检查和 25 项模拟交付检查通过，零跳过。 |
| Compatibility | Node `152/152`、Android `227/227`，零跳过。 |
| Package | 离线包 `desktop-1e25130567684229aa75996808c391f5`：82 个文件、9 个脚本、4 个运行组件哈希和 26 个反例通过；ZIP SHA-256 `ce5516b9a7ebd9dc3cb65218dd54a601b0358f61585e976f71635523378ec6d0`。仅作隔离验证，不是正式候选包。 |
| Performance | `live-xbNKvK`、`live-H3lV2B` 均固定 B 为基线模块摘要 `8ca19f2c0ecc974428d8717e1dbc4d94af7687f88235bfdfcbf3d5332bdae383`，A 为当时源码摘要 `1937c42d7297ea8d47868739d5ab7df052625374b46c423583d8a500180a533d`，驱动摘要 `257a26072b03fc58f619e777a9c4a6567ea27caec1e51a3f2e4a54df45533553`。报告、逐轮文件和尾段均以脚本复算一致；两批状态均为 `review`。 |
| 交付边界 | 未构建或签名 APK，未执行真实 ReleaseCheck，未取得手机已装签名，未连接模拟器/真机，未访问真实聊天或发布资产。 |

### 原开发工作树验证

2026-12-27 UTC，使用 Node 24.14.0 x64 和离线 Android 工具链串行验证。结果仅适用于当前工作树，不代替后续独立发布提交的验收。

| 检查 | 结果 |
| --- | --- |
| 源码与快照 | `git diff --check` 通过，仍有换行提示。维护前快照 81 项中 64 项与标签相同、17 项有差异。快照后编辑增至 13 项，与 17 项相交的是 `docs/CONFIGURATION.md` 和 `LanRecoveryTest.java`。 |
| Quick 与连接定向 | Quick 37/37，PowerShell 7.7 和 5.1 各解析 27 个脚本。`wired-lan`、`desktop-web-status`、`gateway` 共 69/69。 |
| Standard | Node 334/334、Android 401/401（含 `LanRecoveryTest` 7 项），入口与离线 30 项、合成交付 25 项通过。 |
| Compatibility | Node 148/148、Android 223/223。以上测试零跳过，重复项不累加。Gradle 仍提示统计设置不可写及弃用警告，未影响单测。 |
| Package | 新隔离目录 `desktop-60e217bf0ab841baa2a45dbb20fc63e5`，ZIP SHA-256 `7177efa110abe743b8dd3cb904314e5cf621dd3ce4c92413f55b70f3cc8f9098`，82 项、9 脚本、4 组件及 26 个反例通过。仅作离线验证。 |
| 安装对照 | ZIP 内插件子目录 67 项分别比对本地来源及安装缓存：两处均 66 项字节相同，`dependency-hashes.json` 四个键值相同。旧 ZIP 和原 YAML 备份摘要已复核。未安装候选包、连接设备或重复性能采样。 |

### 发布说明草稿

路由器给电脑分配新地址后，桌面插件可跟随原有线网卡在同一专用网络和子网内的地址变化。此选项需手动开启，网络身份不明或网段重叠时暂停有线直连。手机断线后如果还没找到原电脑，会在约 4.5 秒时再找一次，最多搜索 5 秒；普通搜索仍为 3.5 秒。恢复总预算仍为 6 秒，连接前照常验证原电脑证书和授权。另修正了「打开手机连接设置」入口的中文编码。

## 维护前快照

本机工作区外层 `maintenance-snapshots/20261227-105128/` 留存三个独立 ZIP、JSON 清单和恢复步骤，不进仓库。按修改/未跟踪计：`render-enhanced` 52/13，`render-40-reconcile` 0/1，`render-46-upload-fix` 54/27，均无暂存。两旧树均有 12 月 17 日决策笔记；最早树有 10 份内容在可达历史中没有相同 blob。先对照语义再处理。

开发树 81 项按 Git 规范化内容与 `.77` 比较，**64 相同、13 改动、4 新增**。原报告的 14 项之外另有 3 个 Android 文件。普通 `git diff <tag>` 看不到未跟踪文件，不能把输出中的删除当成真实丢失。

| 分组 | 相对 `.77` 的路径（本轮维护之前） |
| --- | --- |
| 桌面改动 10 | `desktop/{config,live-sync,runtime}.mjs`、`desktop/web/{app.js,index.html}`、`docs/CONFIGURATION.md`、`plugins/codex-lan-desktop/.codex-plugin/plugin.json`、`server/gateway.mjs`、`tests/{desktop-web-status,gateway}.test.mjs` |
| 新增 4 | `desktop/listeners.mjs`、`desktop/wired-lan.mjs`、`desktop/wired-lan.ps1`、`tests/wired-lan.test.mjs` |
| Android 改动 3 | `android/app/src/main/java/dev/codexlan/remote/{LanDiscovery,LanRecovery}.java` 及 `android/app/src/test/java/dev/codexlan/remote/LanRecoveryTest.java` |

[只读恢复核对](../scripts/audit-snapshot.ps1)固定 `.77` 及其唯一父提交，复算开发树 ZIP 内 81 项原始摘要和 Git 文本对象，在内存中叠加父树后逐路径核对整棵树。`.76` → `.77` 共 70 项（47 改、23 增），与上述 17 项重叠 **6 项**：插件清单、`server/gateway.mjs`、`tests/gateway.test.mjs` 及表中全部 3 个 Android 文件。`LanRecovery.java` 和 `LanRecoveryTest.java` 在当前分支未跟踪，但在 `.77` 已存在。即 81 = 64 项与标签相同 + 6 项继续修改 + 11 项标签未动的差异。

[本地恢复回归](../tests/audit-snapshot.ps1)实跑 **9/9 通过**：正确恢复清单及 8 个拒绝案例（错误父基线、ZIP 摘要不符、缺项、重复路径、文件摘要错误、Git 对象错误、对照分类错误、等数量换路径）。正例逐条核对 6 项重叠标记及 17 组对象编号，`git rev-parse` 独立核对 13 个标签对象，4 个新增项无标签对象。反例只修改临时副本，未覆盖原始快照。复跑方法见[接手入口](HANDOFF.md)。

首次复核时 81 项中有 4 项在快照后又改过，仅 `docs/CONFIGURATION.md` 与原 17 项相交。该文件后加了 `.78` 功能边界及安装来源、校验和升级提醒；`README.md` 区分公开下载与工作区；`docs/HANDOFF.md` 改为入口，原标题后 95 行与历史存档逐行相同；`scripts/benchmark-live.mjs` 增加性能采样。协作中再核对时增至 8 项（另有 `scripts/benchmark-compare.ps1`、`scripts/benchmark-transfer.mjs`、`tests/android/{SyncBenchmark,TransferBenchmark}.java`），与原 17 项的交集未变。停笔后按[分批恢复](ROADMAP.md#分批恢复)重查，快照外的改动另计。

## 本地旧产物对照

- `.local/releases/public-render77/SHA256SUMS.txt` 的两项与该目录的轻量 APK、桌面 ZIP 匹配，文件也与上层同名副本一致。上层 `SHA256SUMS-0.5.0-render.77.txt` 匹配的是 **full-livesync 完整版**与桌面 ZIP，不能用于公开轻量版。未据此推断远端内容或升级签名。
- 桌面 14 项中 3 项为测试。其余 11 项只读对照上层旧 ZIP：`.77` 的 8 项匹配标签，3 个新增运行文件不存在；`.78` 的 11 项匹配维护前快照。按 Git 文本规则比较，插件清单单独比较 JSON 结构，`wired-lan.ps1` 去掉打包时添加的 UTF-8 BOM 后文本一致。这不是整包验收。
- 集成前记录 10 份旧文件：上层 5 份、`public-render77` 3 份及 `desktop-29c3942079094b208f82a5dbb4d61207`、`desktop-80e8730df2a94fa1a6f0eeef431f3412` 中各 1 份 `.partial` / ZIP。逐行取大写 SHA-256、两个空格、相对 `.local/releases/` 的路径（`/`），按整行 Ordinal 升序，以 LF 连接、不加尾换行，UTF-8 无 BOM 的 SHA-256 为 `82EFC40596725350A4BCDCDADC428E15D3A623D24020D81811BEB60C54635600`。离线打包后仅复核同一组旧文件，新目录另验。

## 验证与阻塞

两组已停笔，主会话在当前工作树串行复验。快照回归 9/9，停笔后 `editedSince` 共 11 项（较上次增加同步、实时、传输三份历史基准文档），与原 17 项仍仅配置指南重叠。`git diff --check` 通过，有换行提示。

| 集成验收 | 实际结果（Node 24.14.0 x64） |
| --- | --- |
| 分段计时改动前的 Quick / 定向 | 31 项 Node 通过，双版 PowerShell 各解析 27 个脚本，检查 178 个本地链接。入口与离线 30 项、合成交付 25 项、性能工具 13 项通过。SnakeYAML 本地解析工作流并核对权限、checkout 与任务依赖；未运行远端 CI。 |
| 分段计时改动前的 Standard / Compatibility | 全量 Node 328、Android 400；兼容 Node 148、Android 222；均无跳过。全量另复跑入口和交付夹具，重叠项不累加。未构建 APK。 |
| 离线 Package | `desktop-8fb0c75de65e4eeabd885a2d450bae5e` 下新 ZIP 通过 82 项文件、9 个脚本、4 个组件摘要及 26 个反例；打包前后 10 份旧文件摘要一致。未安装，未做真实 ReleaseCheck。 |
| Performance 前四批 | [`.77` 对当前网关](LIVE-BENCHMARK.md#桌面网关复核)，原始 `live-aCufGF`、`live-aYjLFc` 与分段计时 `live-YnJyxe`、`live-bf1kDF` 各 12 条、384 段。逐轮、摘要、汇总及告警复算通过，均为 `review`。短 P95 两批增加 13.54% / 14.08%，另两批变化不足 1%。[分段计时](LIVE-BENCHMARK.md#分段计时复测)将大多数超线定位到等待恢复时或之前，未证明根因或稳定提速。 |
| 尾延迟复核 | [同源码 `control-Bk41Hz` 与版本 `live-zcV7cg`](LIVE-BENCHMARK.md#同源码对照与尾延迟)各 12 条、384 段，均为 `review`。逐轮、摘要、统计和 P95 时间线复核通过。相同代码短 P95 单轮 95.42–109.34 ms；版本对照短 P95 中位数 108.66 → 108.24 ms，初始帧 0.468 → 0.616 ms。不能排除回退，未测手机上屏。 |
| 收尾回归 | 分段计时版性能工具 16/16、独立全量 Node 331/331、Quick 34/34。增加同源码对照与尾段记录后分别为 19/19、334/334、37/37，均零跳过。PowerShell 7.7 和 5.1 各解析 27 个脚本。只改基准、测试与维护文档，未重复 Android 全量和打包。 |
| 当前 JVM | JDK 17 编译两份基准类成功；原驱动短、长各验证 22 帧，新驱动短 21 帧、长 22 帧（含初始帧）。每条 15 个 JVM 样本、32 段增量，新驱动另核对 31 次定时等待。仅兼容冒烟；未核实历史编译类与源码的对应关系，未做跨版本 JVM 或四组合下载对照。 |

### 协作前记录

三个快照共 147 项已逐项解压读取并核对 SHA-256，已在对应 Git 基线副本完成恢复演练。下表仅为协作前历史结果，不代替以上集成验收。命令及参数见 [构建说明](BUILD.md)。

| `verify-project.ps1 -Mode` | 本地结果 |
| --- | --- |
| `Quick` | 21 项 Node 测试通过，未跳过。PowerShell 7.7 与 Windows PowerShell 5.1 均能解析当时的 21 个脚本。`verify-source.mjs` 核对版本、技能和 131 个本地链接。 |
| `Standard` | Node 24.14.0 全量 318 项、Android 400 项通过，均未跳过；11 项合成交付检查通过。 |
| `Compatibility` | Node 148 项、Android 222 项通过，均未跳过。为定向回归，与 Standard 有重叠，不累加。 |
| `Package` | 旧 `.partial` 的随包技能元数据是 GBK；仅转换为 UTF-8 后复用本机可信 `.78` 依赖副本，隔离生成 `desktop-80e8730df2a94fa1a6f0eeef431f3412` 下的新 ZIP。82 个条目、9 个脚本和 4 个运行组件摘要通过；缺失二维码依赖时独立构建会失败。未安装。 |
| `ReleaseCheck` | 无独立证书摘要或源码不干净均拒绝。夹具用真实 `aapt2`，模拟签名匹配和不匹配，用真实 `apksigner` 拒绝未签名样包；未用真实升级签名或正式候选验收。 |
| `Performance` | 协作前只验证缺少基线时拒绝及记录器单测；后续五批版本对照和一批同源码对照见上表。 |

本机 `aapt2` 在工作树内写资源包曾报错 13，Gradle 创建项目缓存也曾失败。改用 `-WorkRoot` 指向已有可写构建缓存父目录后，JDK 17、SDK 36、Gradle 9.5.0 离线单测通过。未构建签名 APK；Gradle 仍提示统计设置不可写及弃用警告。工作流已编辑，尚无远端 CI 结果。

上述集成记录属于原开发工作树。隔离分支的验收与交付边界见 [执行表](ROADMAP.md)、[已知问题](KNOWN-ISSUES.md) 和 [兼容性](COMPATIBILITY.md)。
