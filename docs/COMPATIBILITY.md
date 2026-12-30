# 兼容矩阵与升级边界

以下区分发布快照、源码支持和实际验收。分支、对应提交和本轮验证范围见[状态](STATUS.md)。版本以 [Android 构建清单](../android/app/build.gradle)、[桌面插件清单](../plugins/codex-lan-desktop/.codex-plugin/plugin.json)和[桥清单](../integrations/codexpp-live-bridge/codexpp.json)为准，不要求数字相等。

## 版本组合

| 手机 / 桌面插件 | 桌面接入 | 能说明什么 |
| --- | --- | --- |
| `render.77` / `render.77`，标签 `v0.5.0-render.77` | 旧 IPC 或 Codex++ 桥 `0.3.0` | 公开预发布配套版本，支持协商批量上传。发布记录不等于真机验收。 |
| 公开 `.77` 手机 / 工作树 `.78` 桌面 | 同上 | 桌面可选跟随可信有线网络；公开手机不含工作树延长发现窗口的改动，不能假设它一定能及时找到新地址。 |
| 候选 `.78` 手机 / `.78` 桌面 | 同上 | 手机源码 `versionCode 109`（公开 `.77` 为 `108`）。[搜索](../android/app/src/main/java/dev/codexlan/remote/LanDiscovery.java)仅在断线恢复且未找到目标时延长至 5 秒；[恢复](../android/app/src/main/java/dev/codexlan/remote/LanRecovery.java)仍需验证原电脑和授权。现有[时序测试](../android/app/src/test/java/dev/codexlan/remote/LanRecoveryTest.java)不代表真机换址或覆盖安装验收。 |
| 候选 `.78` 手机 / 公开 `.77` 桌面 | 同上 | 仍可尝试已保存的地址和现有发现协议；手机多一次搜索不能让旧插件自动跟随有线地址。未做该组合的真机验证。 |
| 新手机 / 旧增强版桌面，或反向组合 | 按实际能力协商 | 验证下表各项回退；侧栏工作状态要求桌面至少 `.42`。不承诺与上游原版互通。 |

有旧管道时[桌面适配器](../server/modern-desktop.mjs)使用旧 IPC；无管道时需要单独启用 Codex++ 和本项目的[回环兼容桥](../integrations/codexpp-live-bridge/README.md)。现代桥通过 `/health` 声明可用方法，不能只看版本号推断归档、队列恢复、编辑历史等能力。桌面更新后分别检查历史、实时事件和获准的控制操作；npm CLI 不能代替安装的桌面程序。

可选 [Note Guard 0.2.0](../integrations/obsidian-note-guard/manifest.json) 仅适用于桌面 Obsidian 1.6.0 及以上，当前[适配代码](../integrations/obsidian-note-guard/main.js)要求 Self-hosted LiveSync `1.0.53`。它不是聊天同步的前置条件。

## 协商与回退

| 场景 | 当前行为 | 必须保留的边界 |
| --- | --- | --- |
| 手动重载会话 | `GET /v1/threads?reload=one&threadId=…` 或 `?reload=all` 强制刷新目录，在现有订阅上最多并行读取两个会话。`reload.failed` 列出未完整加载的会话。手机单路更新后台缓存，当前会话重新请求完整状态帧。 | 旧网关忽略查询参数，响应缺少 `reload` 时沿用普通目录、历史与状态读取。仅对空闲且无待处理请求的当前会话重新选择。授权失败时停止读取，切换电脑或会话后丢弃旧响应。 |
| 桌面窗口隐藏 | 渲染端在 `exchange` 中发送 `background:true`。后端返回 `paced:true` 时，页面收到响应即可发起下一次交换。空闲时后端等 150 ms 再应答，有命令或重载请求时立即应答。 | 旧端缺少任一标记时沿用页面计时器。前后台切换共用一个在途交换。 |
| 后台连续交换失败 | 首次失败立即重试一次。此后通过 `waitForRetry` 依次等待 150、300、600、1200 ms，后续保持 1200 ms。成功或切换前后台后重置，切换或销毁时旧唤醒失效。 | 延时调用只负责唤醒，心跳仍在 5 秒后过期，命令只由 `exchange` 派发。延时方法缺失或调用失败时优先用 `AbortSignal.timeout`，旧环境再回退到页面计时器。 |
| 事件回包丢失 | 渲染端重发待确认批次时复用 `eventBatchId`，新通知另组批次。后端在当前实例内保留最近 2048 个批次标识。相同正文的独立增量各自计入游标。 | 只对带标识的事件列表去重。旧后端或缺少标识时沿用旧行为。桌面命令的派发标志、结果回执和队列分段独立处理。 |
| 长消息与粘贴（U-019 / U-021） | 手机粘贴转附件沿用原上传协议；`start`、`steer`、`queue`、`queue-edit`、`history-edit` 沿用原 `text` 字段，不按 16,000 字符校验。网关默认命令体 16 MiB，现代桥回环请求 8 MiB，均按 JSON 字节计算。 | 旧手机可能拦编辑，旧网关会拒绝长文字，旧桌面桥可能截短队列，旧兼容桥可能拒绝历史编辑。不同步部署不能假定限制已解除；不自动改成另一条写请求。问题回答、目标、计划另有规则。 |
| 兼容桥大队列回读 | 仅当后端交换声明 `queueParts:true` 时，渲染端将大于单批预算（384 × 1024 个 JSON UTF-16 单元）的 `thread/queue/list` 结果分段。每段最多 128 × 1024 单元，最多 64 段，重组后最多 8 MiB UTF-8。只按原请求 ID 收集，按序去重，收齐后再核对跟随与授权。 | 缺段、冲突、撤权不发布部分队列；旧端保留原单批限制。已确认排队或编辑后读取失败时可选回执 `queueRefreshPending:true`，旧手机可忽略。状态流仍有整帧上限，多条大消息相加可能超过传输预算。 |
| 验证配对 | `GET /v1/session` 验证 `authenticated`；`.60` 前桌面仅支持该路径的 DELETE | [仅 404 回退到 GET /v1/threads](../android/app/src/main/java/dev/codexlan/remote/DirectConnection.java)，不能把 401、403 或证书错误当作旧版。 |
| 状态同步 | `.46` 起支持 `delta=1&stream=1`；`application/x-codex-state-v1` 为 4 字节大端长度和独立 gzip JSON，零长为心跳，默认间隔 10 秒，解压后最多 8 MiB | 旧端返回 JSON 时继续轮询，5 分钟后再尝试协商；新端可用上次合并版本续流，窗口缺失则全量。符合条件的流故障回退轮询，30 秒后再试。 |
| 回复增量 | `timelineReplies`、`replyPrefixes`、`replyAppend` 分别协商，旧端可发送完整回复 | 增量必须匹配基线；不能合并时请求快照，不猜测或拼接缺失正文。 |
| 重连中的回复 | 现代桥在明确撤回或编辑后通过可选的 `historyRevision` 标识历史修订。旧手机可忽略该字段。 | 手机仅在同一电脑、聊天、活动轮次和兼容尝试中保留正在阅读的末条回复，协议基线仍按收到的正文校验。旧端缺少修订标识时，同消息的短前缀可能显示到追平或任务结束。新尝试、修订变化和结束状态直接生效。 |
| 同 ID 的不同尝试 | 桌面事件与历史优先使用 `turnStartedAtMs`，缺少时从 `startedAt` 秒数换算。手机轮次与后台摘要的 `startedAtMs` 若为本地估时，另带可选的 `startEstimated:true`。 | 只有两边均有已知且不相等的开始时间才判为不同尝试。旧手机可忽略新标记；旧网关无法标明估时，不能假定旧版也有相同保护。 |
| 压缩记录 | `tasks.compaction.completedAtMs` 是可选的桌面完成时间（Unix 毫秒），纳入任务版本；旧手机可忽略 | 只有匹配轮次的已完成 `contextCompaction` 条目提供有效时间时才下发。只有 `thread/compacted` 通知或旧插件缺时间时只显示状态；不新增写接口。 |
| 工作区目录与新建会话 | `.78` 网关在获准且已配对时返回工作区 ID/名称及 `canCreateThreads`；手机只回传目录中的 `workspaceId`，旧端仍可使用已有会话目录 | 创建请求只能包含一个 `workspaceId` 或旧式 `baseThreadId`，不能传电脑路径、显示名称或任意线程 ID；目录刷新、项目移除和撤权必须失败，不把缓存目录当作新授权。 |
| 新建工作区（U-011，未发布） | 只有 `GET /v1/threads` 明确返回 `canCreateWorkspaces:true` 和单个 `workspaceRoots:[{id,name}]` 才显示入口。`POST /v1/workspaces/new` 只接受 `rootId`、`name` 和请求头 `Idempotency-Key`。 | 与 `canCreateThreads` 独立。按设备和本次授权保留最多 64 个操作编号，达到上限需在电脑重新授权。丢响应只读 `GET /v1/workspaces/receipt`，不回退到创建会话。分别核对 `directoryCreated`、`projectRegistered` 和 `sidebarVisible`；未确认不推断失败。 |
| 上传 | `GET /v1/upload/chunk` 返回 `batchBytes` 后才按能力发送 `Upload-Batch: 1`，单批最多 32 MiB | 旧端或乱序缺口使用 1 MiB 分片；仅首次断点查询 404 回退整文件。409 仅 `UPLOAD_OFFSET_CHANGED` 可按偏移变化处理。 |
| 上传队满（U1） | 普通、分片、批量上传的 POST 只有在无法入队时返回 429 和 `reason:UPLOAD_CAPACITY`。`activeUploads` 只含同配对、同聊天的活动请求，字段限 `idleMs`、`receivedBytes`；空数组不代表全局空闲。 | 保留原 `error` 文案。旧网关缺原因码或其他 429 不推断活动数。字节只计当前请求体已读部分，不含续传前缀，不代表持久化、完成或发送回执。 |
| 命令回执 | `GET /v1/command/receipt` 按原请求标识查结果 | 旧端 404 停止查询；结果未知不代表执行失败，不盲目重发。 |
| 新建会话与模型切换（U-023） | 手机在这两类 POST 上发送 `Prefer: respond-async`。网关正常完成时直接返回结果，1.2 秒后仍在执行时可返回 HTTP 202 和 `state:pending`、原操作 `id`。之后携原 `Idempotency-Key` 查询，`Prefer: wait=3` 允许等候最多 3 秒，完成即返回。 | 创建回执 `GET /v1/threads/new/receipt` 需原 `workspaceId` 或 `baseThreadId`，模型命令回执需原 `threadId`。按设备、类型、目标隔离，完整结果须匹配原编号。`OUTCOME_UNCONFIRMED` 表示仍需核对。旧手机继续接收同步结果，旧网关缺少回执接口时创建刷新列表，模型可只读核对一次当前设置。 |

实现与回归：[手机 API](../android/app/src/main/java/dev/codexlan/remote/RemoteApi.java)、[同步循环](../android/app/src/main/java/dev/codexlan/remote/SessionService.java)、[网关测试](../tests/gateway.test.mjs)、[传输集成测试](../android/app/src/test/java/dev/codexlan/remote/RemoteApiUploadIntegrationTest.java)。

## 升级

- 公开轻量 APK 面向 Android 9+ ARM64，默认包名 `dev.codexlan.remote.render`。公开 `.77` 与 `.25`、`.46` 同包名但签名不同，不能直接覆盖。升级前核对目标包名、版本码、已装包与候选 APK 的签名；不一致就停，不自动卸载或重新签名。
- [增强版更新逻辑](../android/app/src/main/java/dev/codexlan/remote/AppUpdates.java)禁用原版渠道。使用增强版公开清单核对轻量 APK 和 Windows x64 插件，不混用私人完整版、CI 测试包或同名本地校验文件。
- 更新桌面前保留配对、证书、连接配置及笔记监听；安装目录版本不保证活动后台已切换。只读检查不要调用 `ensureManager()`，它可能触发后台切换。
