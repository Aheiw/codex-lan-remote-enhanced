# 接手入口

按[项目规则](../AGENTS.md)直接接续。首次进入用 `git worktree list`、`git status --short --branch -uall`、`git rev-parse HEAD` 核对现场；同一工作树没有变化时不重复盘点。以实际文件为准，保留已有修改。

按任务关键词或编号查[待办](ROADMAP.md#用户需求待办)、[状态](STATUS.md)和相关代码。已有明确下一步就直接做；持续维护中没有指定项时按[自主选题](MAINTENANCE.md)推进。无需通读历史、重做交接或等用户验收。验证按[影响范围](BUILD.md#统一验证)选择。

按需查[架构](ARCHITECTURE.md)、[决策](DECISIONS.md)、[已知问题](KNOWN-ISSUES.md)、[兼容性](COMPATIBILITY.md)、[性能](PERFORMANCE.md)和[配置](CONFIGURATION.md)。历史现场证据见[存档](HANDOFF-HISTORY-2026-12-27.md)，不是当前指令。

## 仅复查旧快照时

1. `.76` → `.77` 的[分批恢复](ROADMAP.md#分批恢复)已经完成。仅在追溯该批差异且持有可信快照时用 PowerShell 7.1+ 只读核对。`$snapshotDir` 指向包含开发树 JSON 和同名 ZIP 的目录。

   ```powershell
   git show -s --format="%h %p %s" v0.5.0-render.77
   $review = ./scripts/audit-snapshot.ps1 -SnapshotDir $snapshotDir
   $review.changes | Format-Table batch,change,changedIn77,editedSince,path
   $review.changes | Select-Object path,tagBlob,snapshotBlob
   $review.editedSince
   ```

   `changes` 是维护前完整源码树相对标签的差异。`tagBlob` 和 `snapshotBlob` 分别为标签与快照的 Git 文本对象编号（新增文件前者为空，后者在内存中计算，不写入对象库）。`changedIn77` 表示该路径在标签相对父提交时也发生过变化；`editedSince` 比较快照与当前文件原始字节，顶层列表包含原 17 项以外的路径。另用 `git status -uall` 检查快照之外的工作。两份本地文件的摘要一致不等于独立来源证明。

2. 回归：`./tests/audit-snapshot.ps1 -SnapshotDir $snapshotDir`。反例仅使用 `.local/verification/` 下的临时副本。
