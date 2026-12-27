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
| 当前 Android | [构建清单](../android/app/build.gradle) | `0.5.0-render.78` / `109`，局域网恢复候选源码；未构建或签名 APK |
| 当前桌面 | [插件清单](../plugins/codex-lan-desktop/.codex-plugin/plugin.json) | `0.5.0-render.78`，有线跟随源码 `42ecc2d`，未发布 |
| 扩展 | [Codex++](../integrations/codexpp-live-bridge/codexpp.json) / [Note Guard](../integrations/obsidian-note-guard/manifest.json) | `0.3.0` / `0.2.0`，不随两端强制递增 |

## `.78` 候选（未发布）

- **公开版本**：GitHub 最新公开预发布仍是 `.77`（2026-12-27 01:15:10 UTC）。本地 `public-render77` 中轻量 APK、桌面 ZIP 及清单的 SHA-256 均与该次发布的资产摘要一致。公开轻量和本地私人完整版 `.77` 均为 `dev.codexlan.remote.render` / `108`、ARM64，同签且验签通过。这不是用户手机已装包的签名证据。
- **本机桌面**：插件来源清单、安装缓存和 `background.mjs` 进程路径均为 `.78`。仅将本地来源和安装缓存的 `skills/phone-settings/agents/openai.yaml` 从 GBK 同步为 UTF-8，文本不变，原件已备份。未重装、重启或修改连接、配对、证书及笔记配置。未测试设置面板刷新或实际网络换址。
- **候选范围**：见[发布说明草稿](#发布说明草稿)。在隔离分支 `release/render.78` 从 `.77` 依次恢复桌面 `42ecc2d` 和手机 `c2241c7`。两批共 17 项暂存对象与维护前快照一致，定向 Node 69/69、Android 53/53。随后分开核对性能工具、构建保护、文档及工作流；版本递增与搜索窗口的四种组合单列。原开发树未随发布树提交。
- **未放行**：尚缺原升级签名文件、目标手机已装版本和签名证据、[独立构建留证](BUILD.md#独立构建留证)及真实 ReleaseCheck。不得自动创建替代密钥或卸载旧应用。私人完整版与公开轻量版需分别构建，前者不得进入发布目录。[短回复尾延迟](KNOWN-ISSUES.md#待复测的性能证据)另行复核。

### 隔离树验证

2026-12-27 UTC，`release/render.78`，干净提交 `a2fc9e937eacbf48b72237546c7bd509932d7e12`。离线串行，Node 24.14.0 x64、JDK 17、SDK 36、Gradle 9.5.0。原开发树、旧产物和维护前快照保留。

| 检查 | 结果 |
| --- | --- |
| 来源 | `8b38a06` 对照开发树 415 条源码路径，规范化对象仅状态与计划页不同。其后 `a2fc9e9` 只改合成计时、测试及口径。相对 `.77` 的 `git diff --check` 及本地快照回归 9/9 通过。工作流本地解析确认只读权限、两次检出均不保留凭据、Windows 先于 Android；未执行远端 CI。 |
| Quick / 定向 | 40/40，两个 PowerShell 版本各解析 27 脚本，202 个本地链接有效；有线、设置页及网关 69/69。性能工具 22 项及旧六批统计复算通过。 |
| Standard / Compatibility | 全量 Node 337、Android 401（其中 `LanRecoveryTest` 7 项），入口及离线 30、模拟交付 25；兼容 Node 148、Android 223。均通过，零跳过，重叠项不累加。 |
| Package | 离线验证 ZIP SHA-256 `156885de1eb9bced96ad71dc114bf6e42a1034d154cf670100f9a47ad9893de2`，82 项文件、9 脚本、4 组件及 26 个反例通过。插件目录 67 项对照安装缓存，66 项逐字节一致，`server/thread-tasks.mjs` 只有换行差异。后台路径仍为 `.78`，未切换或安装。此 ZIP 不作为正式构建记录。 |
| Performance | [一批同源码与两批版本对照](LIVE-BENCHMARK.md#快速与普通发帧复核)各 12 条、384 段。均为 `review`，慢段主要额外等待在快速回调之前；初始帧、首段及长回复字节待查。 |
| 交付状态 | 未识别到连接的手机，未取得已装签名，未找到经核实的原升级签名文件。未生成新版 APK、未执行真实 ReleaseCheck、未推送或发布。不将模拟检查或旧版同签当作覆盖安装依据。 |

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
