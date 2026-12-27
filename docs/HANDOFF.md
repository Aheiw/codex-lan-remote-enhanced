# 接手入口

1. 先读 [项目规则](../AGENTS.md) 和 [当前状态](STATUS.md)，核实本次任务。目录名、旧交接和 `main` 不能代替实际版本。
2. 在目标仓库根目录执行下列只读命令；未跟踪文件也要纳入比较。引用缺失时记录缺口，不自动切分支或同步远端。

   ```powershell
   git worktree list
   git status --short --branch -uall
   git log -1 --oneline
   git show -s --format="%h %p %s" v0.5.0-render.77
   ```

   若持有可信的维护前快照，用 PowerShell 7.1+ 只读核对这批特殊的 `.76` → `.77` 差异。`$snapshotDir` 指向包含开发树 JSON 和同名 ZIP 的目录。此检查不属于通用 CI，不解压到磁盘、不暂存或覆盖文件。

   ```powershell
   $review = ./scripts/audit-snapshot.ps1 -SnapshotDir $snapshotDir
   $review.changes | Format-Table batch,change,changedIn77,editedSince,path
   $review.changes | Select-Object path,tagBlob,snapshotBlob
   $review.editedSince
   ```

   `changes` 是维护前完整源码树相对标签的差异。`tagBlob` 和 `snapshotBlob` 分别为标签与快照的 Git 文本对象编号（新增文件前者为空，后者在内存中计算，不写入对象库）。`changedIn77` 表示该路径在标签相对父提交时也发生过变化；`editedSince` 比较快照与当前文件原始字节，顶层列表包含原 17 项以外的路径。另用 `git status -uall` 检查快照之外的工作。两份本地文件的摘要一致不等于独立来源证明。

   串行回归：`./tests/audit-snapshot.ps1 -SnapshotDir $snapshotDir`。反例仅使用 `.local/verification/` 下的临时副本。核对[两批恢复顺序](ROADMAP.md#分批恢复)后再决定是否申请恢复，不能把测试通过当作操作授权。

3. 按 [执行表](ROADMAP.md) 选一项，确认 [模块边界](ARCHITECTURE.md)、[历史取舍](DECISIONS.md) 和 [未解问题](KNOWN-ISSUES.md)。先保护已有修改，再做定向测试。
4. 对照 [构建](BUILD.md)、[版本组合](COMPATIBILITY.md) 和 [性能口径](PERFORMANCE.md) 选择验证。交付时区分实测、历史证据和未验收项，按需更新 [版本记录](CHANGELOG.md)。

使用问题见 [配置指南](CONFIGURATION.md)。曾经的设备、构建、ANR 与回滚记录在 [历史存档](HANDOFF-HISTORY-2026-12-27.md)，不作为现在的待办或授权。
