---
name: codex-lan-dev
description: "接手或修改 Codex LAN Enhanced 的 Android、网关、桌面插件和兼容桥源码，选择回归测试并更新交接。不是打开手机连接设置。"
---

# Codex LAN 开发

按 [接手入口](../../../docs/HANDOFF.md) 确认目标树和任务。若标签领先 HEAD，同时核对未跟踪源码与标签中的同名 blob；不要凭 `git diff <tag>` 的删除列表恢复文件。

- 从 [架构](../../../docs/ARCHITECTURE.md) 选最小职责。恢复策略优先在 `SessionRecovery`、`LanRecovery` 等纯逻辑中测试；处理界面与 Service 回调时验证过期代际。网关协议改动同时核对 `RemoteApi` 和旧端回退，不能重放未知结果的写请求。
- 在获准的开发范围内可直接修改、补合成用例并用 PowerShell 7 在仓库根运行 `./scripts/verify-project.ps1 -Mode Quick`。按 [构建说明](../../../docs/BUILD.md) 做定向及 Standard 验证；跨端再跑 Compatibility。记录失败阶段，不把依赖解析失败写成用例失败。
- 按 [项目规则](../../../AGENTS.md) 更新受影响文档。暂存、提交、切换工作树、推送、安装、访问真实会话或中断服务不属于默认开发权限，先确认目标和影响。
