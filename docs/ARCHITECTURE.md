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
4. [状态窗口](../server/state-sync.mjs)优先保留选中聊天，按双方已知版本生成全量或增量；[状态流](../server/state-stream.mjs)在网络背压时合并变化，不无限排队。[SessionService](../android/app/src/main/java/dev/codexlan/remote/SessionService.java)管理单个状态读取循环、网络唤醒、缓存和通知；切换连接或聊天后丢弃过期响应。[MobileState](../android/app/src/main/java/dev/codexlan/remote/MobileState.java)校验并合并，不能对齐时要求新快照。
5. [MainActivity](../android/app/src/main/java/dev/codexlan/remote/MainActivity.java)在工作线程准备可见行；`ProcessRows` 处理操作分组与展开，`RenderGate` 校验选择代际，避免快速切换或退出页面后显示旧结果。Service 生命周期和 Activity 可见性分开管理。
6. [WorkspaceCatalog](../android/app/src/main/java/dev/codexlan/remote/WorkspaceCatalog.java)只在当前电脑、在线且获准时维护工作区 ID/名称；[WorkspacePicker](../android/app/src/main/java/dev/codexlan/remote/WorkspacePicker.java)只提交目录中的 opaque ID，不把名称、位置或任意电脑路径当作创建目标。目录刷新和电脑代际变化会清除失效选择。
7. [SidebarStatus](../android/app/src/main/java/dev/codexlan/remote/SidebarStatus.java)优先采纳实时状态。对未订阅但已标记工作的会话，需间隔至少 4 秒的两次明确空闲结果才清除标记；每轮最多追加一轮分批复查。清理失效 ID 依据完整目录，不依据搜索或工作区筛选结果。

## 线路与所有权

- [桌面配置](../desktop/config.mjs)保存用户选择；[可选监听](../desktop/listeners.mjs)维护实际绑定，不把动态地址覆盖回配置。跟随有线网时以[网卡、网络和子网](../desktop/wired-lan.mjs)共同识别，只有唯一可信匹配且绑定成功时才发布新地址。失去该地址撤下对应监听，保留主网关。
- Android `ConnectionController` 处理连接入口；[SmartRoutePolicy](../android/app/src/main/java/dev/codexlan/remote/SmartRoutePolicy.java)只在前台符合条件时选择局域网或 EasyTier，暂停、配对、发送或传输等状态会阻止自动切换。皎月连仍手动选择。系统已有 EasyTier 和插件内置实例分别管理，不接管其他 VPN。
- [LanRecovery](../android/app/src/main/java/dev/codexlan/remote/LanRecovery.java)在同一恢复预算内竞争已保存和新发现的地址，只读核实原电脑身份与授权，由调用者决定是否采纳。`SessionRecovery` 提供连接证据及退避，不直接选路。

## 写操作与旁路

- [SentMessages](../android/app/src/main/java/dev/codexlan/remote/SentMessages.java)仅在当前配对的 Activity 内存中保存 `start` / `steer` 回显。按会话和操作 ID 更新回执；确认后保留回显，直到实时记录中出现发送前不存在的同文用户消息。先匹配再拼接历史页，避免旧记录吞掉新消息。切换电脑或清除配对时隔离旧回显。
- [RemoteApi](../android/app/src/main/java/dev/codexlan/remote/RemoteApi.java)把状态读取和命令分开。命令结果不确定时只读查询同一回执；网关用幂等键防重，断流恢复不重发命令。工作区新建会话必须使用新鲜授权目录，并在桌面桥和网关两侧复核设备授权、根目录和原生项目 ID。实时控制由 [桌面适配器](../server/modern-desktop.mjs)选择旧 IPC 或[兼容桥](../integrations/codexpp-live-bridge/README.md)。
- 网关保留快速回复的 95 ms 限频。窗口未到时仅挂一个不保持引用的定时器，到期或无剩余时间时由 `queueReply()` 排一次保持引用的 `setImmediate`，同轮就绪的分段可共用一帧。普通批次、紧急状态和关闭路径由 `cancelReply()` 取消任一阶段；写出时仍复核订阅、背压和授权。合成测试计至网关写出，不代表手机绘制。
- [UploadStore](../server/upload-store.mjs)按设备和聊天管理原始字节、断点及完成回执。上传完成只是形成草稿；命令解析附件后才提交给桌面。[电脑文件](../server/computer-files.mjs)与[聊天文件](../server/chat-files.mjs)各自限定可读范围。
- [笔记同步](../desktop/live-sync.mjs)与聊天桥独立。能探测到端口、收到数据库响应、推进复制检查点及两端内容一致是四种不同证据，详见[配置指南](CONFIGURATION.md)。

## 渐进拆分顺序

以下是治理方案，不是已落地的业务重构。先补特征测试，固定合成事件、状态序列和可见输出，再逐项迁移。每次只抽一个职责，保留原公开入口及旧实现作为对照；禁止同时改协议、重试时序和缓存策略。箭头表示调用方向，策略层不反向持有 Activity、Service、HTTP 连接或全局会话。

| 顺序与入口 | 第一项拆分及状态所有者 | 前置回归与放行条件 |
| --- | --- | --- |
| 1 `modern-desktop.mjs` | `poll` → 事件归并与转换 → `applyNativeEvent`；客户端继续持有游标、订阅、定时器和写权限。 | `live-recovery`、`thread-state`、`desktop-bridge`：重复页只追加一次，缺口触发修复，完成态不被晚到事件覆盖。 |
| 2 `desktop-bridge.mjs` | `snapshotEntry` → 只读投影，再分离 `hydrate` 的历史加载与实时订阅；桥持有 entry、generation 和重试资源。 | `desktop-bridge`、`live-recovery`：切换后旧回调无效；慢历史不阻断实时；缓存因编辑、附件或用量变化正确失效。 |
| 3 `gateway.mjs` | `handleRequest` → 状态流调度 → `state-sync` / `state-stream`，再独立分派文件与命令。授权、撤权、设备窗口、幂等表仍由同一网关持有。 | `gateway`、`uploads`：慢读只追赶一次、跨设备无复用、撤权终止所有监听上的关联流；相同操作只执行一次。 |
| 4 `RemoteApi.java` | 先抽回执与错误解析，再抽 `downloadTo` 范围验证和分片传输。共享固定证书连接工厂，取消代际、上传租约不下放给 UI。 | `RemoteApiUploadIntegrationTest`、`UploadDiagnosticsTest`、`DownloadRecordTest`：偏移、ETag、摘要、取消和旧端回退一致，未知写结果不重发。 |
| 5 `ConnectionController.java` | 视图 → 手动选路协调 → `LanRecovery` / `SmartRoutePolicy`；保留宿主最终采纳点，不另开恢复循环。 | `ConnectionModeSelectionTest`、`LanRecoveryTest`、`SmartRoutePolicyTest`：过期请求、后台、配对及发送中不得抢切；原电脑身份验证后才持久化。 |
| 6 `SessionService.java` | 从 `poll` 分离只读的下一步决策，再抽目录/历史保存；单一轮询者持有版本、连接、选择代际和状态锁，锁内不新增 I/O。 | `SessionRecoveryTest`、`SessionRetryBoundaryTest`、`SessionServiceStartActionTest`：断流、前台唤醒和重试竞争仅恢复一次；旧响应不能发布或通知。 |
| 7 `MainActivity.java` | 先抽 `loadOlder` 游标与重定位，再抽 `prepareRows` 调度；Activity 保留生命周期、适配器和 UI 提交，沿用 `RenderGate`。 | `HistoryWindowTest`、`ProcessRowsTest`、`RenderUpdatesTest`、`ReplyAppendTest`：跨聊天丢弃旧结果，同聊天持续流不饿死，滚动锚点及展开选择不丢；实际绘制另验。 |

每项先在旧实现跑同一组特征用例，缺覆盖先补；再比较新旧输出、失败路径、资源释放和[性能报告](PERFORMANCE.md)。测试名是起点，不表示全部场景已有覆盖。出现权限、内容、顺序、回执差异，或独立复测仍有未解释的主要指标回退，停止下一步，切回该项原委托并复验，不整体还原脏工作树；已提交或部署的回滚另行审批。参见[巡检](MAINTENANCE.md)。
