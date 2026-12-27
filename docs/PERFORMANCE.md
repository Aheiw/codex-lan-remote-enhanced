# 性能验收与复现

先确定要解决的用户体验问题，再选同负载对照。**四倍是指定场景、指定指标的目标**，倍速 = 对照耗时 / 当前耗时。不要合并不同场景、批次或端点的倍率；低于 1 的结果也要保留。

| 关注点 | 入口与计时边界 |
| --- | --- |
| 同步、历史窗口和长聊天 | [同步计算](SYNC-BENCHMARK.md)：桌面快照到 Java 解码、合并、可见行和管道应答；含预热、尾延迟和分段微基准。 |
| 回复实时性、操作记录和缓存 | [实时性与连接](LIVE-BENCHMARK.md)：合成增量到网关写帧；JVM 回放、分组、可见行各自计时，不是手机上屏时间。 |
| 上传、续传、首次下载和恢复 | [生产传输对照](TRANSFER-BENCHMARK.md)：回环 HTTPS、模拟断流与丢回执。附加的 80 ms 是上传回执延迟，不是网络 RTT。 |
| 传输方案取舍 | [独立实验](TRANSFER-EXPERIMENT.md)：仅作选型证据，不与生产链路合并统计。 |

## 本轮实测

[会话抽屉重复刷新](LIVE-BENCHMARK.md#会话抽屉重复刷新)直接测 `ChatFolders.rebuild(false)`。同一份 1,200 项混合目录不变时，线程分配 P50 `1,067,064 → 8,048 B`，计算 P50 / P95 `259.220 → 111.540` / `832.420 → 160.360` 微秒。工作、未读、归档变化分别测量。12 项工作切换的首批 P95 回退 28.48%，长预热复核未复现。不能将临时分配降幅当作常驻内存或真机提速。

随后完成[会话抽屉分组复用三轮复核](LIVE-BENCHMARK.md#会话抽屉分组复用三轮复核)。在 1,200 项负载下，工作、未读和强制刷新分配 P50 均为 `66,080 → 20,048 B`，搜索为 `252,160 → 9,536 B`；对应计算 P50 分别下降约 `12.9%`、`13.7%`、`13.8%` 和 `42.7%`。A 复用已有分组头，仍重建可见行和重读未读值；归档互换保持完整失效，P50 `130.980 → 132.960 µs`，P95 `162.420 → 203.380 µs`，暂不视为收益。六轮语义清单一致，未覆盖 ART、常驻堆、绘制、真实偏好存储或设备首字时延。

[侧栏分批查询](LIVE-BENCHMARK.md#侧栏分批查询)复用目录快照，消除每批的整表扫描与集合重建。1,200 项普通目录一轮的 JVM 计算 P50 从 3.1120 降到 0.1277 ms；混合目录从 2.8554 降到 0.4105 ms。请求批数与间隔未变，不据此推断实际网络耗时。

本轮继续优化[侧栏重复快照应用](LIVE-BENCHMARK.md#侧栏重复快照应用)：`SidebarStatus.applySnapshot` 在行对象与 ID 仍完全一致时复用已有目录集合，但仍逐行观察实时状态，并在检测到迟到目录外状态时清理失效 ID。三轮独立 JVM 对照中，1,200 项普通目录线程分配 P50 为 `64,536→32 B`，混合目录为 `72,568→8,000 B`；普通目录 P95 耗时存在尾部波动，未宣称端到端提速。Android 离线全量单测 `415/415` 通过；该证据不代表 ART 峰值内存、首字绘制或真机体验。

2026-12-27 UTC，手机会话抽屉新增 `ChatCatalog.Cache`：当 `catalog/threads` 源数组身份和权威性标志不变时复用已排序行投影，只有源数组替换才重建。Android 离线兼容定向回归 `228/228`（7 个报告，零失败、零跳过）覆盖缓存复用与失效边界；这是编译和状态语义证据，不是 ART/真机性能测量，因此不宣称帧时延或内存收益。

本轮新增[networkPathProvider 成本隔离复核](LIVE-BENCHMARK.md#networkpathprovider-成本隔离复核)：Node `v26.13.1`，provider 旧实现与单次状态读取实现分别为 `943.2` 与 `922.2 ms/百万次`，状态读取次数减半；路径快照构造为 `908.7 ms`，生产路径语义比较为 `1,214.7 ms`，地址比较为 `91.9 ms`。只消除同一 provider 调用内重复的 `easytier.status()`，没有用事件修订号削弱直接变化检测。随后将 `sameShallowFields` 改为无忽略字段时的键数校验、带忽略字段时的双向存在性校验；同一 `100,000 × 5` 微基准中，地址比较 `9.9355 → 7.0223 ms`（约 `-29.3%`），路径比较 `123.7721 → 114.0795 ms`（约 `-7.8%`）。该收益仅为局部合成微基准，不能替代真实网络或手机证据。

2026-12-27 UTC，当前未提交工作树 `release/render.78` 以 `4e8a3ba33904d0e06a3ed2f56c7b562820e798b3` 为 B 完成一批新的小帧 gzip 对照：[`live-02VqAv`](LIVE-BENCHMARK.md#小帧-gzip-复测)，12 个样本、384 段，状态 `review`。短 P50/P95 为 `47.466→46.600` / `108.486→93.852 ms`，长为 `48.437→32.401` / `108.311→93.525 ms`；更新线缆字节分别为 `5346→5148` 和 `4819→4619`。报告保留 29 个告警、9 个负收益，长 `requestMs` 与 `encodeMs` 分别回退 16.36% 与 10.96%，不宣称稳定达标。

随后用同一 Node 24.14.0 驱动对共享大帧 gzip 配置做三轮独立复核，完整记录见[共享大帧 gzip 配置三轮复核](LIVE-BENCHMARK.md#共享大帧-gzip-配置三轮复核)。内容哈希、帧哈希、32 帧顺序、长度头、8 MiB 上限和异常均一致；但短/长 P50 方向不稳定，长 P95 首轮回退 2.46%，长帧 RSS 三轮均增加。该候选已关闭，未改生产代码。

同日完成[封帧分配 A/B 复核](LIVE-BENCHMARK.md#封帧分配-ab-复核)：Node 24.14.0，短/长各三轮独立进程。单次分配在短帧 P50/P95 中位数快 5.9%/17.4%，但长帧仅快 1.5% 且 P95 慢 1.5%，两种场景 RSS 峰值均增加约 0.9%/1.6%；原始与完整帧哈希、顺序、上限和异常均一致。收益不跨场景稳定，生产代码保留 `Buffer.alloc(4)` + `Buffer.concat`。

当前未提交工作树 `release/render.78` 的[到期合帧复测](LIVE-BENCHMARK.md#到期合帧复测)先用 `control-F4fgD3` 定位等待，再与 `4e8a3ba33904d0e06a3ed2f56c7b562820e798b3` 做两批独立对照。`live-ZdEVIT` / `live-hCVJm7` 各 12 条、384 段，超过 100 ms 的段分别 8 → 1 / 12 → 0。短、长 P95 均下降，但同源码也有波动，且保留了 +480.746 ms 注入异常和长初始帧 +11.82% / +41.54% 回退。三批均为 `review`，不放行性能目标。

此前[只对零剩余时间使用立即调度](LIVE-BENCHMARK.md#最终保持引用的调度方案复测)的 `live-xbNKvK` 与 `live-H3lV2B` 各 12 条、384 段，均为 `review`。短 P95 分别为 `94.323 → 95.458 ms`（+1.20%）和 `95.099 → 96.123 ms`（+1.08%）；两批超过 100 ms 的段分别为 14 和 8，全部是快速回调，计划至回调晚约 11.917–15.001 ms，回调至写出约 0.228–0.473 ms。

2026-12-27 UTC，[`.77` 对工作树网关](LIVE-BENCHMARK.md#桌面网关复核)五批和[同源码 A/A 一批](LIVE-BENCHMARK.md#同源码对照与尾延迟)均完整且为 `review`。原始首批与计时二的短回复 P95 分别增加 13.54% 和 14.08%，其余三批版本对照变化不足 1%。同源码短 P95 单轮也会从约 95 到 109 ms，但不能据此排除版本回退。[计时复核](LIVE-BENCHMARK.md#分段计时复测)和写帧顺序能区分注入晚到与等帧，不能确定根因。按[已知问题](KNOWN-ISSUES.md#待复测的性能证据)继续跟踪。当前 JVM 仅验证回放兼容性；历史跨端构建与源码未建立可信对应，四组合下载未跑。

## 本轮优先级

以下是从既有报告和源码确定的**排查顺序，不是本轮实测**。先验证内容、权限、顺序、回执和恢复，再考虑降时。发现重复发送、串聊天、未授权返回或摘要错误，直接判失败，不能用性能收益抵消。

| 优先级 | 历史事实或当前代码 | 假设与下一项可证伪的检查 |
| --- | --- | --- |
| 1 首次下载 | [传输复测](TRANSFER-BENCHMARK.md)中，上传后首次下载 R/A 仅 0.63、0.62；[另一批](LIVE-BENCHMARK.md)为 1.09、0.83。独立首次下载不是同一负载。 | JVM 预热、前序落盘、网关取文件、客户端写盘均可能影响。先跑 `all`，再跑 `download` 四组合。逐轮对照网关响应头、结束、客户端总时长和摘要；不把不同进程的时间相减当网络耗时。 |
| 2 实时回复与双端一致性 | [历史实时对照](LIVE-BENCHMARK.md)短/长 P50 倍率 6.31/6.29，P95 仅 3.55/3.61，更新更频繁，Java 整段回放成本增加。`ModernDesktopClient.poll` 活跃时约 60 ms 后再轮询；网关快速调度参考 95 ms、普通批次 250 ms；`MainActivity.render` 对正文变化可立即安排准备行，其他更新可能延后 100 ms。 | 这些间隔不是固定串行延迟。先查网关首帧、首段、P95、帧数与回放分配，再单测桌面事件、手机合并、可见行和首次实际绘制。双端核对末轮正文、思考/工具顺序、队列、审批和完成态；手机只读历史不能冒充可写。 |
| 3 长聊天、历史与分配 | [同步对照](SYNC-BENCHMARK.md)中 `rich` 和 `long` 对特定 R 的中位数改善，但 `single` 曾有 P95 回退；[行列表容量对照](LIVE-BENCHMARK.md)里 50 轮未缓存每次多分配 7,984 B。`loadOlder` 每页请求 15 轮，可能与新回复重叠，管道回放不含此分页请求。 | 对比 `single` 早/晚窗口、50 轮有序/重排/同 ID 新对象、24 聊天和 5,000 行。再测加载旧页同时收到新轮、滚动锚点和展开状态；拆开历史 I/O、锁等待、`prepareRows` 与 UI 投影。JDK 内联只是线索，不据此改 ART 参数。 |
| 4 上传、续传与换址 | [回环验证](TRANSFER-BENCHMARK.md)曾在 1.25 MiB 断开后从 1 MiB 恢复，批量减少请求；[并发操作](LIVE-BENCHMARK.md)只有停止变快。当前存在 [U1](KNOWN-ISSUES.md) 诊断缺口。 | 分开测试队满、丢回执、断流、撤权和上传时控制。`cut` 从重连请求起计，不包括失联发现和退避；`recovery` 只测 A 的两条请求路径。真实 DHCP 与 VPN 切换另验，不从广播推断授权。 |
| 5 后台成本 | `SessionService.poll` 管读流、目录和用量刷新，心跳也可唤起后两项；`MainActivity` 有行历史及富内容缓存。暂无当前真机稳态数据。 | 获准后固定同一设备、网络、亮度和负载，分别记录前台静置、持续回复、退后台与恢复各 10 分钟的 CPU 时间、唤醒次数、RSS/堆峰值、传输量和丢帧；对照单聊天与多聊天，记录缺样及网络切换，不用 JVM 分配代替。 |

## 桌面记录器

由主会话在[执行表](ROADMAP.md)规定的串行窗口运行。先确认所有编辑、构建和其他采样已停止，使用 PowerShell 7 和可信 Node 24（`$node24` 为已核实的可执行文件）。只用合成数据。下例固定本地 `.77` 的完整提交；执行前需审阅基线代码，不能仅信任标签名称。

```powershell
$baseline = '5e4f643064a4124394c0dbabd67ec73fbd7f2970'
$tagCommit = git rev-parse --verify 'refs/tags/v0.5.0-render.77^{commit}'
if ($LASTEXITCODE -or $tagCommit -ne $baseline) { throw 'Review baseline identity' }
& $node24 --test --test-concurrency=1 tests/benchmark-record.test.mjs tests/benchmark-compare.test.mjs
if ($LASTEXITCODE) { throw 'Recorder tests failed' }
# 在主会话其余串行检查结束后独立执行
./scripts/verify-project.ps1 -Mode Performance -NodePath $node24 -Baseline $baseline
```

统一入口只调用[桌面记录器](../scripts/benchmark-record.mjs)，等价于 `& $node24 scripts/benchmark-record.mjs $baseline`，不要两条连跑。B 仅接受已审阅的本地标签或唯一的 7 至 40 位提交 ID，禁止 HEAD、分支和修订表达式，不拉远端。A 取工作树 `server/*.mjs` 的实际字节，包括未忽略的未跟踪模块，排除已删除文件。`worktreeHead` 只描述祖先；`2366a32` 不代表桌面 `.78` 或 Android 局域网改动。此实验只比较网关路径，不覆盖插件管理器和手机源码。

每次创建 `.local/performance/live-*/`，保留 A/B 两套 server 模块、共同驱动与统计源码、`plan.json`、逐进程 `round-*.json`、`report.json`。清单逐文件 SHA-256，集合摘要按相对文件名排序后对 `[路径, 摘要]` 数组的 JSON 求 SHA-256，换行差异也会改变摘要。保存 Node 版本、可执行文件摘要、V8、zlib、平台和 Git 版本。摘要识别输入，不证明来源可信。原始目录留在本地，不能分发或提交。无最终报告的目录不是完整实验。

- `schemaVersion: 2`：固定 `B A A B B A` 六个独立进程，每进程短、长各一条计分记录。每种场景先完整预热一次，再用新会话测一次；0/190 行种子、32 个确定性增量、目标间隔 60 ms，最后等待 550 ms。与旧版无显式预热的批次分开。`samples` 应有 12 项、共 384 个 `waitsMs`，不计预热。`injectedMs` 为相对注入时刻，逐帧 `frameBytes` 之和必须等于 `wire`。
- `firstFrameMs` 是内存请求发起至初始 `write()`；`first` 是首个增量注入至包含它的写帧。`initialBytes` 单列，`wire` 仅更新帧，均含 4 字节长度头。不含真实轮询等待、模型、TLS、手机传输与上屏。P50、P95 用近秩法，32 个等待值排序后取第 16、31 个，再按场景对三轮取中位数，不混池。
- `cpuMs` 是 Node 进程在增量开始至排空期间的用户态加内核态时间；`heapUsedBytes` 是结束点 V8 已用堆，不是峰值；`maxRssKiB` 为进程至取样点驻留集峰值，包含预热及此前场景。都不是 Java 或手机指标。

### 注入计时

桌面 `workload.injectionTrace` 或跨端实时 `workload.desktop.injectionTrace` 为 `timer-v1` 时，[驱动](../scripts/benchmark-live.mjs)记录等待前、`await` 恢复后及实际注入的相对时刻。首段直接注入，没有定时等待。其余 31 段必须满足 `injectedMs[i] <= timerStartedMs[i] <= timerResumedMs[i] <= injectedMs[i+1]`，缺样、非有限值或乱序即无效。下标从 0 开始，`injectedMs[i+1]` 的目标为 `(i+1) × 60 ms`，不按上一段重新起算。

[统计器](../scripts/benchmark-stats.mjs)仍按单条最大绝对偏差严格超过 12 ms 报一次 `injection-drift`。`counts` 对每个超线段只计一次：提前为 `early`，晚到则按首次观测到超线的位置分为等待前 `beforeWait`、恢复时 `onResume`、注入时 `preparation`（含无定时等待的首段）。它们定位时间区间，不判定根因。不可删除告警段、放宽阈值或从 `waitsMs` 扣除偏差。

复算既有桌面报告时向 `summarize(report.samples, report.workload)` 传原计划。无 `injectionTrace` 的原始 `schemaVersion: 2` 计划只能配无定时数组的旧数据，保留当时的告警结构。以下命令只读取指定报告，不执行归档代码或重新采样；另需核对逐轮文件和输入摘要。

```powershell
& $node24 --input-type=module -e @'
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { summarize } from './scripts/benchmark-stats.mjs';
const r = JSON.parse(readFileSync(process.argv[1], 'utf8'));
const result = summarize(r.samples, r.workload);
for (const key of ['summary', 'alerts', 'losses']) assert.deepEqual(result[key], r[key]);
assert.equal(r.status, result.alerts.length ? 'review' : 'complete');
console.log(r.status, r.samples.length, r.alerts.length, r.losses.length);
'@ $reportPath
```

### 尾段复核

独立的同源码对照用于估计相同输入下的波动，**不是版本基线**。先核对可信报告的 `sources.A.sha256` 与当前源码，下例仅适用于本轮已审阅的 A。环境与桌面记录器相同，单独串行执行；不要把 `--control` 或集合摘要当作 `-Baseline`。

```powershell
$reviewedA = '242d9fcd37bad096baedf5fa15017db13f9b95b3066749e536861ed44ba7a227'
& $node24 scripts/benchmark-record.mjs --control $reviewedA
if ($LASTEXITCODE) { throw 'Control recording failed' }
```

`control-*` 下的计划和报告均有 `control.kind = same-worktree`。两份实际工作树模块清单必须完全一致并匹配 `control.expectedSha256`，否则不启动采样。BAABBA 仅表示分组和顺序；所有差异、告警仍保留。之后按[桌面记录器](#桌面记录器)用同一驱动单独做版本对照，不能用 A/A 代替或校正版本结果。

新版[父进程](../scripts/benchmark-record.mjs)在采样结束后生成 `report.tails`，顺序与 `samples` 相同。按等待升序取第 31 项，并列保留注入顺序；`segment` 从 1 起，`over100Ms` 为整条记录中严格超过 100 ms 的段数。相对写帧时刻 = `injectedMs[i] + waitsMs[i]`，相邻同帧仅容许 0.000001 ms 的浮点误差。乱序或还原帧数与 `frames` 不符时拒绝。`previousWriteMs` 是前一个不同的更新帧，无前帧时为 `null`；`resumeDriftMs` 与 `injectionDriftMs` 相对同一计划时刻，无定时等待或旧版未记录时，恢复偏差为 `null`。

只读复核可在上方 Node 片段中加入 `import { tailEvidence } from './scripts/benchmark-record.mjs';`，用 `const tails = r.samples.map(row => tailEvidence(row, r.workload));` 计算。新批次须 `assert.deepEqual(tails, r.tails)`，旧批次未保存此字段，只在内存中复算，不改写原报告。

### 发帧计时

旧桌面计划标记 `publishTrace: gateway-timer-v1`，新计划使用 `gateway-timer-v2`。仅在 `--samples` 独立进程的增量回放期观察 `publish` 和 `queueReply`，保留原定时器的延迟、参数、取消和 `unref()` 行为。两组均使用相同探针；不修改系统计时设置或跨端 JVM 回放。探针也有成本，不与旧批次混合统计。

`publishes` 按创建顺序记录 `fast`（快速回复）、`regular`（250 ms 普通批次）和 `urgent`（紧急）。所有时刻相对首段前的同一起点。计划到期 = `scheduledMs + delayMs`，是请求值，不是系统承诺；`callbackMs` 为回调入口，`writeMs` 为内存响应写出，可能早于或晚于计划。取消记录只含 `cancelledMs` 而没有回调或写出；已触发但未写出的批次也保留。`publishWrites(row)` 按回调顺序逐帧核对每段注入和等待时间。缺帧、重复、时间矛盾或与计划不符均拒绝。

`tails[].publish` 另列计划到期 `dueMs`、回调偏差 `callbackDriftMs` 和回调至写出 `callbackToWriteMs`。同一帧可含多段，等待 = 计划到期减去注入时刻 + 回调偏差 + 回调至写出。保留负的偏差，不据此调整原始等待。区分普通批次抢先、快速回调晚到和写帧本身耗时，不能由此定位操作系统原因或推断真机上屏。

v2 将正延迟定时器与其排入的立即任务作为同一次调度：`readyMs` 为定时器回调入口，`callbackMs` 仍为实际 `publish` 入口。未分两步时没有 `readyMs`。原计划不重置，`callbackDriftMs` 可拆为 `readyMs - dueMs` 与 `callbackMs - readyMs`。若第二阶段被取消，保留 `readyMs` 和 `cancelledMs`，不记写出。`immediate: true` 只表示直接排入的零延迟任务。

`idleMs`、`activeMs` 来自调度到首个回调入口的 `performance.eventLoopUtilization()` 差值，首个回调前已取消则二者均缺省。它们是整个事件循环的观测，包含该区间内其他任务；不同定时器会重叠，不能相加或当作线程 CPU 时间。验证器按计划拒绝缺项、次序矛盾或总时长超过观测区间的记录；旧报告按原计划复算。

## 跨端复测

仅在已有可信的独立基线、当前编译类、插件和本地依赖时运行。`$tools` 含 `JavaPath`、`SdkPath`、`GradleUserHome`，使用 JDK 17、SDK 36、唯一的缓存 `android-json` 和 `$release/runtime/node.exe`（Node 24）。构建根都要包含 `app/intermediates/javac/debug/compileDebugJavaWithJavac/classes`。`$mock` 是 Gradle 转换的测试 JAR。各实验的 `BeforeRoot` 不一定相同，必须按[同步](SYNC-BENCHMARK.md)、[实时](LIVE-BENCHMARK.md)和[传输](TRANSFER-BENCHMARK.md)各自的版本关系准备，不能用当前构建补造旧样本。

```powershell
# 逐项选用；每条结束、检查报告后再继续。$syncBefore/before/server 为对应 B 源码。
$sync = @{ BeforeRoot=$syncBefore; BuildRoot=$current; ReleaseRoot=$syncRelease }
./scripts/benchmark-compare.ps1 @tools @sync
./scripts/benchmark-compare.ps1 @tools @sync -Tail
./scripts/benchmark-compare.ps1 @tools @sync -Micro
$live = @{ BeforeRoot=$liveBefore; BuildRoot=$current; ReleaseRoot=$release; LiveSource=$liveSource }
./scripts/benchmark-compare.ps1 @tools @live
./scripts/benchmark-compare.ps1 @tools @live -TransferAndroidJar $mock -TransferMode concurrent
$transfer = @{ BeforeRoot=$releaseBuild; BuildRoot=$current; ReleaseRoot=$release; TransferAndroidJar=$mock }
./scripts/benchmark-compare.ps1 @tools @transfer -TransferMode all
./scripts/benchmark-compare.ps1 @tools @transfer -TransferMode download
./scripts/benchmark-compare.ps1 @tools @transfer -TransferMode cut
./scripts/benchmark-compare.ps1 @tools @transfer -TransferMode recovery
```

[PowerShell 入口](../scripts/benchmark-compare.ps1)将本地路径传给[跨端记录器](../scripts/benchmark-compare.mjs)。每批单独在 `.local/performance/<模式>-*/bench` 编译一次基准类，不写入任一应用构建目录。子进程不继承额外 JVM/Node 启动选项；按模式固定堆和 GC 参数。前后核对实际使用的 server 模块、应用类、JAR、基准类和脚本摘要。报告不复制外部构建或源码，须另外保管与编译类匹配的源码、构建参数和产物；类摘要不能证明源码来源。

| 模式 | 次序及统计边界 |
| --- | --- |
| 默认 / `-Tail` | `RBA BAR ARB`，R/B 共用旧应用类。种子帧单列，`firstFrameMs` 到 JVM 应答，可能包含启动等待，不同于桌面写帧。每窗口 300 帧，`total` 为 P50，`p95` 为尾延迟。尾部模式两个窗口共享初始帧；分段是最慢 15 帧均值，`residual` 非纯网络。 |
| `-Micro` | `BAABBA`；每组依次启动 `--costs`、`--rows`、`--rows-steady`。预热 4 批、测 7 批，保留各批单次均值 ns/op 和 B/op，计时汇总换算为 ms/op，P95 是 7 个批均值中的最大值。 |
| `-LiveSource` | B/A 同桌面顺序，另在 JVM 回放，预热 10 次、测 15 次。`javaMs`、`javaP95Ms` 为整段回放，不能与逐段等待相加。 |
| `all` / `download` | 前者每个 ACK 档 `RAARRA`，后者 12 进程交叉，详见[下载对照](TRANSFER-BENCHMARK.md)。32 MiB，首个下载与第二个分别统计。每组只有 3 个独立首次值，报告逐次值和中位数，不把最大值当稳定尾延迟。 |
| `cut` / `recovery` / `concurrent` | 分别 `RAARRA`、`AAA`、`BAABBA`。前两者每进程 12 轮，前 3 轮不计时，P95 是后 9 次中的最大值；发现耗时单列。并发模式要求三个控制操作全部重叠。 |

跨端的 `cpuMs` 仅计 Node 侧：同步窗口内或启动传输 JVM 至其返回，不含子 JVM CPU。`maxRssKiB` 仍为所在 Node 进程累计峰值。`verifiedUploadBytes` / `verifiedDownloadBytes` 是验证通过的文件逻辑字节，不含重传和 TLS。探针 `benchmark-sync.mjs` 仅作桌面局部定位，`benchmark-source.mjs` 仅作规范化行数比较，均不能代替上述报告。

## 判定与复测

1. **无效**：缺基线、进程失败、输入变动、顺序错误、缺样、非法数值或内容断言失败，非零退出。已进入记录阶段的失败保留已有轮次与 `invalid` 报告或未完成目录。不得拼接不同目录补样。
2. **需复核**：看 `alerts` 与 `losses`，不要只看退出码。组内极差大于中位数绝对值的 20%、有方向指标劣化至少 10%、实时注入偏离目标超过 12 ms，均标 `review`。时间、内存、字节越低越好；确认数、增量恢复次数及重叠数相反；帧数与余量不直接定收益。零分母记 `null`。`complete` 表示记录完整且未触发阈值，仍须查小幅负收益。
3. 独立重跑整批，保留每轮、异常位置和不利结果；重复出现的关键回退未解释前不宣布达标，更新[已知问题](KNOWN-ISSUES.md)。同一目标必须使用相同输入和计时口径，不能跨批抵消。
4. 每次记录：日期、模式、对照身份及摘要、工具与负载、样本数、正确性、各项中位数和尾延迟、异常轮次、负收益、复测决定、剩余边界。模拟器和真机分开；接入设备、真实桌面、网络切换或重启须另行获准。长期复查见[巡检清单](MAINTENANCE.md)。
