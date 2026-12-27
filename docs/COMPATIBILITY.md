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
| 验证配对 | `GET /v1/session` 验证 `authenticated`；`.60` 前桌面仅支持该路径的 DELETE | [仅 404 回退到 GET /v1/threads](../android/app/src/main/java/dev/codexlan/remote/DirectConnection.java)，不能把 401、403 或证书错误当作旧版。 |
| 状态同步 | `.46` 起支持 `delta=1&stream=1`；`application/x-codex-state-v1` 为 4 字节大端长度和独立 gzip JSON，零长为心跳，默认间隔 10 秒，解压后最多 8 MiB | 旧端返回 JSON 时继续轮询，5 分钟后再尝试协商；新端可用上次合并版本续流，窗口缺失则全量。符合条件的流故障回退轮询，30 秒后再试。 |
| 回复增量 | `timelineReplies`、`replyPrefixes`、`replyAppend` 分别协商，旧端可发送完整回复 | 增量必须匹配基线；不能合并时请求快照，不猜测或拼接缺失正文。 |
| 工作区目录与新建会话 | `.78` 网关在获准且已配对时返回工作区 ID/名称及 `canCreateThreads`；手机只回传目录中的 `workspaceId`，旧端仍可使用已有会话目录 | 创建请求只能包含一个 `workspaceId` 或旧式 `baseThreadId`，不能传电脑路径、显示名称或任意线程 ID；目录刷新、项目移除和撤权必须失败，不把缓存目录当作新授权。 |
| 上传 | `GET /v1/upload/chunk` 返回 `batchBytes` 后才按能力发送 `Upload-Batch: 1`，单批最多 32 MiB | 旧端或乱序缺口使用 1 MiB 分片；仅首次断点查询 404 回退整文件。409 仅 `UPLOAD_OFFSET_CHANGED` 可按偏移变化处理。 |
| 命令回执 | `GET /v1/command/receipt` 按原请求标识查结果 | 旧端 404 停止查询；结果未知不代表执行失败，不盲目重发。 |

实现与回归：[手机 API](../android/app/src/main/java/dev/codexlan/remote/RemoteApi.java)、[同步循环](../android/app/src/main/java/dev/codexlan/remote/SessionService.java)、[网关测试](../tests/gateway.test.mjs)、[传输集成测试](../android/app/src/test/java/dev/codexlan/remote/RemoteApiUploadIntegrationTest.java)。

## 升级

- 公开轻量 APK 面向 Android 9+ ARM64，默认包名 `dev.codexlan.remote.render`。公开 `.77` 与 `.25`、`.46` 同包名但签名不同，不能直接覆盖。升级前核对目标包名、版本码、已装包与候选 APK 的签名；不一致就停，不自动卸载或重新签名。
- [增强版更新逻辑](../android/app/src/main/java/dev/codexlan/remote/AppUpdates.java)禁用原版渠道。使用增强版公开清单核对轻量 APK 和 Windows x64 插件，不混用私人完整版、CI 测试包或同名本地校验文件。
- 更新桌面前保留配对、证书、连接配置及笔记监听；安装目录版本不保证活动后台已切换。只读检查不要调用 `ensureManager()`，它可能触发后台切换。
