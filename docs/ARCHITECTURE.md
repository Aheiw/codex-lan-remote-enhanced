# 架构与数据流

这里说明各模块负责什么、状态归谁管理。版本和协商规则见[兼容矩阵](COMPATIBILITY.md)，方案取舍见[决策记录](DECISIONS.md)。

## 从电脑启动到手机显示

```text
手机 MainActivity / ConnectionController
  ↕ SessionService / RemoteApi（固定证书的 HTTPS）
电脑 GatewayRuntime → gateway.mjs
  ├─ DesktopBridge
  │   ├─ 历史读取：HistoryReader
  │   └─ 实时订阅与控制：旧桌面 IPC 或 Codex++ 兼容桥 → 当前桌面实例
  └─ UploadStore：存储附件，提交命令时解析授权引用
```

1. [桌面管理器](../desktop/manager.mjs)协调配置、自动恢复和网卡变化。[GatewayRuntime](../desktop/runtime.mjs)准备身份、读取设备授权、组装网关并先绑定主地址，然后启动可选监听和异步实时桥。**网关已监听不代表聊天已就绪**。同端口切换配置失败时尝试恢复旧配置；停止时关闭桥、发现、笔记同步及监听。
2. [网关](../server/gateway.mjs)处理配对、设备授权、会话选择、状态、命令与文件。多个监听共享授权；撤销设备需终止对应的状态流。手机连接到网关，不直接连接桌面私有接口。
3. [DesktopBridge](../server/desktop-bridge.mjs)负责会话状态与代际校验。`hydrate()` 并行拉取[历史](../server/history-reader.mjs)和实时状态；实时侧经 `bridge → owner → follow → snapshot` 连接、定位、订阅和取得快照。分别记录 `historyReady`、`ready` 和 `writable`；能看历史不等于实时订阅成功，订阅成功也不自动获得写权限。
   - 桌面窗口隐藏时，[兼容桥](COMPATIBILITY.md#协商与回退)由本机后端安排下一次交换。连续失败时独立延时唤醒渲染端。只有页面实际发来就绪消息才更新心跳，5 秒未续期即过期。渲染端保留待确认的事件批次，后到的通知另行排队。后端按批次标识去重，命令和结果沿用各自的回执。
   - 现代桥对事件和心跳的只读请求先等最多 3 秒。连接异常、成功响应体损坏、HTTP 5xx 或无明确原因的心跳过期时，400 ms 后按原游标复核一次，复核最多 2 秒。明确拒绝、明确离线和复核失败进入断线流程。断线立即作废旧代际，3 秒后重连。写请求沿用原有回执规则。
   - 收到有效事件页后，按聊天隔离通知处理异常。同页内每个出错的聊天只请求一次订阅修复，其他聊天继续接收更新。初次读取期间缓冲的通知损坏或溢出时，先修复该聊天，再恢复就绪。
   - 新连接先读取当前事件游标，再订阅聊天。恢复时复制同一聊天的时间线，操作权限和待处理请求来自当前连接。读取桌面窗口期间可继续预览新文字，合并前先消费与历史同批到达的事件。窗口缺少末轮、末轮 ID 只对应更早尝试，或整个窗口早于保留的首轮时，保留已读内容并暂时只读，3 秒后补读。补读遇瞬时故障再等 3 秒重试一次，仍失败或收到 HTTP 4xx 时仅修复该聊天的订阅。只有桌面空闲、窗口边界的轮次 ID 及已知开始时间一致且期间没有新活动才确认裁剪。若仍活跃，等待实时进展或转为空闲后复核。
   - 明确撤回或历史替换时，桌面桥暂停该聊天的控制操作并记录修订。若读取期间重新订阅或换连接，以空时间线和待确认修订恢复。手机在连续断线时保留已显示的同轮回复，收到确认窗口后才采用新修订，避免预览帧提前消耗编辑信号。
   - 最新消息保护由 [ModernDesktopClient](../server/modern-desktop.mjs) 持有。实时事件先进入当前时间线；历史回读只有在聊天、时间线代际、编辑代际、轮次身份和正文形状都仍匹配时才可补充。`missingReply()` 保护已显示正文，同一非编辑尝试的已结束回复即使再次普通刷新返回短前缀也继续保留，`replyPending` 表示冷重连或大轮次正文尚未得到可验证的本地副本；普通 `lan/refresh` 不代表历史被替换，明确撤回或 `historyReplaced:true` 才允许裁剪。
   - 只有未指定轮次的错误才回落到末轮。显式 ID 离开窗口后只可结束同 ID 的压缩，不能改写当前回复或重试提示。`hydrateLocalTurn()` 以桌面状态为准，本地历史只能补充相符且未重试的失败；`replyPending` 时桌面桥不再补缓存失败详情。`refresh()` 依据轮次 ID、已知开始时间及编辑代际决定是否沿用结束、重试和停止确认，不以本机估时判断尝试。明确历史替换可立即中断和缩短回复。
   - 同一 ID 的新尝试在原位置创建全新轮次。`turnStart()` 统一历史与实时的时间口径。带有旧轮次开始时间的开始、完成、错误、工具和增量通知不能改写当前尝试。恢复期间，窗口外且已知早于末轮的事件也不能成为新末轮。桌面历史回填、手机预取和预览都不能跨已确认的不同开始时间拼接正文；待确认的旧摘要保留已有轮次，已确认的新尝试则不沿用旧输入、答案和工具。估时只辅助显示，见[兼容边界](COMPATIBILITY.md#协商与回退)。
   - [状态窗口](../server/state-sync.mjs) 对待确认状态不发布权威 `turnOrder`、前缀增量或快速回复；[MobileState](../android/app/src/main/java/dev/codexlan/remote/MobileState.java) 只接受与当前身份、顺序和确认窗口相容的历史，允许实时追加但拒绝迟到旧正文覆盖。该保护不永久保留旧内容，明确历史修订仍可生效。
4. [状态窗口](../server/state-sync.mjs)优先保留选中聊天，按双方已知版本生成全量或增量；[状态流](../server/state-stream.mjs)在网络背压时合并变化，不无限排队。[SessionService](../android/app/src/main/java/dev/codexlan/remote/SessionService.java)管理单个状态读取循环、网络唤醒、缓存和通知；切换连接或聊天后丢弃过期响应。[MobileState](../android/app/src/main/java/dev/codexlan/remote/MobileState.java)校验并合并，不能对齐时要求新快照。
5. [MainActivity](../android/app/src/main/java/dev/codexlan/remote/MainActivity.java)在工作线程准备可见行；`ProcessRows` 处理操作分组与展开，`RenderGate` 校验选择代际，避免快速切换或退出页面后显示旧结果。Service 生命周期和 Activity 可见性分开管理。
6. [WorkspaceCatalog](../android/app/src/main/java/dev/codexlan/remote/WorkspaceCatalog.java)只在当前电脑、在线且获准时维护工作区 ID/名称；[WorkspacePicker](../android/app/src/main/java/dev/codexlan/remote/WorkspacePicker.java)只提交目录中的 opaque ID，不把名称、位置或任意电脑路径当作创建目标。目录刷新和电脑代际变化会清除失效选择。
7. [SidebarStatus](../android/app/src/main/java/dev/codexlan/remote/SidebarStatus.java)优先采纳实时状态。对未订阅但已标记工作的会话，需间隔至少 4 秒的两次明确空闲结果才清除标记；每轮最多追加一轮分批复查。清理失效 ID 依据完整目录，不依据搜索或工作区筛选结果。
8. [ChatCatalog](../android/app/src/main/java/dev/codexlan/remote/ChatCatalog.java)把实时请求投影成侧栏信号，权威目录为空也不回退到旧聊天。任务总览按当前电脑聚合，`/v1/thread-status` 只补工作布尔值。打开时重查目录和归档；审批与回答在原入口复核当前连接、可写状态、请求及轮次，不在总览直接提交。
9. [ReadingPositions](../android/app/src/main/java/dev/codexlan/remote/ReadingPositions.java)在 Activity 内按电脑和会话保留至多 32 个行键、位置、偏移及页数。`PreparedRows` 携带渲染时的快照和页数，行与历史窗口对齐后才恢复。主动滚动或显式跳转取消待定位。[TranscriptSearch](../android/app/src/main/java/dev/codexlan/remote/TranscriptSearch.java)仅扫描已加载的提问、回复及文件名。每个查询独立持有匹配模式和以显示行为弱键的结果表。流式更新合并为一次后续扫描，移位时重算位置，正文或附件替换时重新匹配。切换聊天或改词后按查询对象身份丢弃迟到结果。
10. [UsagePresentation](../android/app/src/main/java/dev/codexlan/remote/UsagePresentation.java)只在打开上下文详情或确认时比较当前快照末两轮的 `usage.contextUsed`，要求轮次相邻、模型与提供方匹配、窗口相同。实时比例和轮次统计分开显示，不累计调用总量。[任务投影](../server/thread-tasks.mjs)仅取匹配的最后一条压缩记录的完成时间。`TaskPanel.CompactTarget` 将确认限定在同电脑、会话、连接与选择代际、末轮和任务版本；提交前对照 Service 最新授权目录与实时状态，仍走原 `compact` 命令。
11. `TaskPanel.history()` 在操作折叠前收集提问和已完成的 `fileChange` 行。[FileChanges](../android/app/src/main/java/dev/codexlan/remote/FileChanges.java)只使用[时间线投影](../server/turn-timeline.mjs)的文件引用，按行键与签名跳过无关回复更新。[FileChangeList](../android/app/src/main/java/dev/codexlan/remote/FileChangeList.java)按轮展示，每次操作单列。详情匹配工具行键、文件序号和展示内容；翻页保留仍匹配的条目，替换、归档、撤权或切换时清理。不解析命令或输入路径，不请求额外详情。
12. `ChatAdapter` 在切换会话时仍释放原预览。仅非流式、无可复用视图的回复使用 [RichTextHints](../android/app/src/main/java/dev/codexlan/remote/RichTextHints.java)：32 个槽，行键含会话、轮次、消息，校验原电脑、完整行键和弱引用正文相等后才复用分类和摘要。碰撞替换，短于 512 的正文或超过 256 的行键跳过。宽度、主题、实际高度和文件绑定仍取当前值；换电脑、失去当前聊天、重建页面和停止 Activity 时清理。
13. [富文本渲染](../android/app/src/main/assets/renderer/rich-message.js)在完成时撤下待合并帧，只对同主题、同文件作用域且上一帧成功渲染的普通聊天正文尝试复用。[渐显器](../android/app/src/main/assets/renderer/stream-reveal.js)核对仍在流式状态且非空全文完全相等后，`complete` 只通知 `Pacer` 收尾，保留待显示部分和已暂停的帧；复制仍先刷新再 `finish`。新版本的图片加载、高度报告照常执行。预览、全屏、恢复请求、减少动态效果或匹配失败走完整渲染。
14. [FolderSnapshot](../android/app/src/main/java/dev/codexlan/remote/FolderSnapshot.java)按当前电脑、工作区和归档条件逐行核对顺序、对象、字段、未读轮次与工作状态。`collectGroups` 在同一轮有序快照上筛选，直接用已读取的工作与未读值按 `ConversationStatus.task` 分组，不缓存下一轮的判断。审批和回答优先于工作标记，失败、未读及普通会话可能因工作变化而进出组。
15. [ChatFolders](../android/app/src/main/java/dev/codexlan/remote/ChatFolders.java)只对有效查询批次的 `merge` 变化尝试 `patchWorking`。普通目录先核对展开偏好与当前分组头位置，再核对全部可见视图绑定的对象。只更新工作数变化的头和执行标记变化的会话；总览分组稳定时只更新摘要及调度。结构、未读轮次、总览分组变化，或布局、动画和回收身份不可靠时保留整表通知。广播、手动刷新及旧端回退仍走原入口。
16. 流式追加仍完整解析和清理 Markdown。`CodexStream.update` 在本轮新 DOM 上按 `Pacer` 的码点进度保留可见前缀，用 UTF-16 偏移记录待显示文字，把块和公式、图表的可见性变化一起按顺序排入 `pending`。`paint` 只推进当前游标，末尾空块在完成时显示。每轮解析重新收集，投影缩短时仍由 `Pacer.receive` 钳制进度；即时显示只计数，不构造队列。
17. `scanMath` 无可能的定界符或围栏时直接返回原文，否则按连续普通文字推进，在换行、反引号、美元符号和反斜杠处保留原判断。`sanitize` 只索引通过过滤的表格、预格式块和本地图片标志，索引仅供本次渲染。无公式 token 不遍历文本；首次遇到图表才查旧图表。同作用域且新树含本地图片才尝试恢复。正文替换后按新树是否含块级公式决定是否检查横向溢出，同文收尾沿用该标志，失败回退清除它；同步、后续帧和迟到高度通知入口不变。

## 线路与所有权

- [桌面配置](../desktop/config.mjs)保存用户选择；[可选监听](../desktop/listeners.mjs)维护实际绑定，不把动态地址覆盖回配置。跟随有线网时以[网卡、网络和子网](../desktop/wired-lan.mjs)共同识别，只有唯一可信匹配且绑定成功时才发布新地址。失去该地址撤下对应监听，保留主网关。
- Android `ConnectionController` 处理连接入口；[SmartRoutePolicy](../android/app/src/main/java/dev/codexlan/remote/SmartRoutePolicy.java)只在前台符合条件时选择局域网或 EasyTier，暂停、配对、发送或传输等状态会阻止自动切换。皎月连仍手动选择。系统已有 EasyTier 和插件内置实例分别管理，不接管其他 VPN。
- [LanRecovery](../android/app/src/main/java/dev/codexlan/remote/LanRecovery.java)在同一恢复预算内竞争已保存和新发现的地址，只读核实原电脑身份与授权，由调用者决定是否采纳。`SessionRecovery` 提供连接证据及退避，不直接选路。

## 写操作与旁路

- [TextDrafts](../android/app/src/main/java/dev/codexlan/remote/TextDrafts.java)按电脑指纹摘要分文件、会话 ID 分项，在 `getNoBackupFilesDir()/drafts` 下以 `AtomicFile` 保存明文 JSON。350 ms 防抖，切换和退后台立即排队；进程内串行 I/O，晚到读取不覆盖本地编辑，读取失败不覆盖原文件。回执仅清理原会话中仍与提交文本相同的草稿。输入框文本不写 Bundle，问题卡片答案不写此文件；历史缓存、配对和传输的加密不变。
- [SentMessages](../android/app/src/main/java/dev/codexlan/remote/SentMessages.java)仅在当前配对的 Activity 内存中保存 `start` / `steer` 回显。按会话和操作 ID 更新回执；确认后保留回显，直到实时记录中出现发送前不存在的同文用户消息。先匹配再拼接历史页，避免旧记录吞掉新消息。切换电脑或清除配对时隔离旧回显。
- [RemoteApi](../android/app/src/main/java/dev/codexlan/remote/RemoteApi.java)把状态读取和命令分开。新建会话和模型切换支持[处理中回执](COMPATIBILITY.md#协商与回退)。网关在原设备的幂等表保留执行结果，命令仍按聊天串行。手机只读追认同一操作，连续四次查无结果或读取异常后停止。仅收到处理中状态才延长核对，创建和切换从首次请求起分别最多 100 秒和 50 秒。未确认时只提示核对。
- [工作区创建会话](../server/desktop-bridge.mjs)单独读取最新侧栏和原生项目目录，与列表展示使用同一套可见性和根目录映射。创建前复核工作区、根目录、原生项目 ID 和设备授权。会话保存并完成必要的项目登记后即可确认，窗口打开和实时加载各自继续。手机收到处理中回执即可继续使用原聊天，切换聊天、编辑草稿或提交命令后，迟到回执只提示查看侧栏。
- 切换模型时先核对可用目录版本、模型、强度和速度，写前再次检查聊天、连接和授权。[现代桌面适配器](../server/modern-desktop.mjs)使用同一订阅下的新设置通知或写后 `thread/read` 确认。请求指定的字段必须在同一份观察结果中匹配，显式空速度表示标准模式。旧 IPC 写后仍向原聊天所有者读取设置。两条路径均保留实时速度核对。
- [新建工作区](../server/workspace-creator.mjs)只接受本机管理器为当前扫码设备批准的父目录。授权和回执只在本次网关内存中，手机历史快照不保存授权。单独的[目录进程](../server/workspace-mkdir.mjs)以批准目录为工作目录，复核身份后只执行一次相对单层创建。写客户端在登记前后复核目录身份和授权，不能把文件系统和 `project/create` 变成原子事务；结果不明时保留目录，不自动补写、回滚或公开路径。只读目录仍按原规则过滤隐藏项目，侧栏确认最多等待 2.5 秒。
- 网关保留快速回复的 95 ms 限频。窗口未到时仅挂一个不保持引用的定时器，到期或无剩余时间时由 `queueReply()` 排一次保持引用的 `setImmediate`，同轮就绪的分段可共用一帧。普通批次、紧急状态和关闭路径由 `cancelReply()` 取消任一阶段；写出时仍复核订阅、背压和授权。合成测试计至网关写出，不代表手机绘制。
- [UploadStore](../server/upload-store.mjs)按设备和聊天管理原始字节、断点及完成回执。上传完成只是形成草稿；命令解析附件后才提交给桌面。[电脑文件](../server/computer-files.mjs)与[聊天文件](../server/chat-files.mjs)各自限定可读范围。
- 普通聊天命令不校验正文长度，按原始请求字节保护资源。队列投影同时供编辑和撤回使用，不能当预览截短。现代桥重建队尾前预检各条 RPC 字节数；仅在全部写入获确认后才能把随后的列表读取失败标为 `queueRefreshPending`。超出单批的队列列表按[兼容矩阵](COMPATIBILITY.md#协商与回退)分段，写请求不重放。
- [ComposerEditText](../android/app/src/main/java/dev/codexlan/remote/ComposerEditText.java)处理系统粘贴、纯文本粘贴和 API 31+ 的 `SOURCE_CLIPBOARD`，原生回退只执行一次。`SOURCE_INPUT_METHOD`、两种 `commitText` 以及 API 34+ 替换当前选区的 `replaceText` 要求焦点有效、未在组词，并核对系统当前单项非敏感文字。只允许将 CRLF 折为 LF。按剪贴板原文计算 2,000 码点门槛并保留原换行。
- [PastedText.ImeRun](../android/app/src/main/java/dev/codexlan/remote/PastedText.java)跟踪同一输入连接中间隔不超过 1 秒、光标连续的提交。空提交沿用原超时。各段先原生写入，前缀吻合后记录剩余长度和提交边界，避免把重复的提示语或上次未贴完的文字算入附件。到齐时重新读取剪贴板并校验全文，匹配成功且接收附件后恢复原文和选区方向。编辑、移动光标、失焦、切换会话或电脑会中断匹配。手动转换仅在保存成功且草稿和会话仍匹配时删除对应文字。
- [ComposeAttachments](../android/app/src/main/java/dev/codexlan/remote/ComposeAttachments.java)先固定电脑、会话和上传 ID，再在附件工作线程分块编码 UTF-8 并计算摘要。文件仍存于 `attachment-drafts`，清单只增加来源标记，不写正文。同一范围内的粘贴附件按完整摘要去重，普通文件仍比较名称与摘要。保存失败可在当次界面重试，保存后沿用原有断点、上传和发送回执。
- [笔记同步](../desktop/live-sync.mjs)与聊天桥独立。能探测到端口、收到数据库响应、推进复制检查点及两端内容一致是四种不同证据，详见[配置指南](CONFIGURATION.md)。

## 渐进拆分顺序

以下是可选拆分方案，不是固定排期或已落地的业务重构。按当前问题选择相关模块，缺少特征测试时先补。每次只抽一个职责，保留原公开入口及旧实现作为对照；避免同时改协议、重试时序和缓存策略。箭头表示调用方向，策略层不反向持有 Activity、Service、HTTP 连接或全局会话。

| 顺序与入口 | 第一项拆分及状态所有者 | 前置回归与放行条件 |
| --- | --- | --- |
| 1 `modern-desktop.mjs` | `poll` → 事件归并与转换 → `applyNativeEvent`；客户端继续持有游标、订阅、定时器和写权限。 | `live-recovery`、`thread-state`、`desktop-bridge`：重复页只追加一次，缺口触发修复，完成态不被晚到事件覆盖。 |
| 2 `desktop-bridge.mjs` | `snapshotEntry` → 只读投影，再分离 `hydrate` 的历史加载与实时订阅；桥持有 entry、generation 和重试资源。 | `desktop-bridge`、`live-recovery`：切换后旧回调无效；慢历史不阻断实时；缓存因编辑、附件或用量变化正确失效。 |
| 3 `gateway.mjs` | `handleRequest` → 状态流调度 → `state-sync` / `state-stream`，再独立分派文件与命令。授权、撤权、设备窗口、幂等表仍由同一网关持有。 | `gateway`、`uploads`：慢读只追赶一次、跨设备无复用、撤权终止所有监听上的关联流；相同操作只执行一次。 |
| 4 `RemoteApi.java` | 先抽回执与错误解析，再抽 `downloadTo` 范围验证和分片传输。共享固定证书连接工厂，取消代际、上传租约不下放给 UI。 | `RemoteApiUploadIntegrationTest`、`UploadDiagnosticsTest`、`DownloadRecordTest`：偏移、ETag、摘要、取消和旧端回退一致，未知写结果不重发。 |
| 5 `ConnectionController.java` | 视图 → 手动选路协调 → `LanRecovery` / `SmartRoutePolicy`；保留宿主最终采纳点，不另开恢复循环。 | `ConnectionModeSelectionTest`、`LanRecoveryTest`、`SmartRoutePolicyTest`：过期请求、后台、配对及发送中不得抢切；原电脑身份验证后才持久化。 |
| 6 `SessionService.java` | 从 `poll` 分离只读的下一步决策，再抽目录/历史保存；单一轮询者持有版本、连接、选择代际和状态锁，锁内不新增 I/O。 | `SessionRecoveryTest`、`SessionRetryBoundaryTest`、`SessionServiceStartActionTest`：断流、前台唤醒和重试竞争仅恢复一次；旧响应不能发布或通知。 |
| 7 `MainActivity.java` | 先抽 `loadOlder` 游标与重定位，再抽 `prepareRows` 调度；Activity 保留生命周期、适配器和 UI 提交，沿用 `RenderGate`。 | `HistoryWindowTest`、`ProcessRowsTest`、`RenderUpdatesTest`、`ReplyAppendTest`：跨聊天丢弃旧结果，同聊天持续流不饿死，滚动锚点及展开选择不丢；实际绘制另验。 |

比较新旧输出、失败路径、资源释放和相关[性能指标](PERFORMANCE.md)。测试名是起点，不表示全部场景已有覆盖。出现权限、内容、顺序、回执差异，或独立复测仍有未解释的主要指标回退，只暂停这项迁移。修复或撤回本次实验的改动并复验，保留他人工作，继续其他[维护](MAINTENANCE.md)。现场回退不属于本地实验。
