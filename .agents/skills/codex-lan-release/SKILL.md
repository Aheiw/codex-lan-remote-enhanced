---
name: codex-lan-release
description: "准备或复核 Codex LAN Enhanced 双端交付、插件 ZIP、公开校验清单、APK 升级签名和回滚条件。"
---

# Codex LAN 交付

1. 从 [当前状态](../../../docs/STATUS.md) 确认目标提交，逐一核对 Android、桌面和桥清单。公开标签、工作副本、已装插件及运行版本分开确认；同版号不证明相同源码。
2. 可自主进行本地只读核验、合成回归与隔离打包。按 [构建说明](../../../docs/BUILD.md) 跑 Standard、Compatibility、Package。公开目录只能选轻量 ARM64 APK、已验 ZIP 及对应清单，不能按文件名猜测哪个 `SHA256SUMS` 可用。CI 临时签名、完整版和个人指纹版均不能交付为公开升级。
3. ReleaseCheck 要求目标已装 APK 的证书摘要 `-ExpectedSignerSha256`、外部可信构建记录摘要 `-ExpectedBuildInfoSha256` 及独立可信 `-NodePath`；不能从候选目录自身代填。缺基准、证书变化、混包、摘要或来源不符即停，禁止自动卸载、换签、改标签或删除资产。看 [兼容矩阵](../../../docs/COMPATIBILITY.md) 核对旧版本限制。
4. 报告证据、安装和回退范围，保留上版目录、配对、证书及监听配置。签名操作、发布、修改 Git、安装或重启分别先获授权；回退也需授权。如已批准交付，事后复核资产摘要和实际后台版本，记录在版本记录及状态页。
