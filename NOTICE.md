# 来源与第三方声明

本仓库是 [fabulouszcc/codex-lan-remote](https://github.com/fabulouszcc/codex-lan-remote) 的非官方增强版本，基于上游 v0.5.0，起始提交 `5bebe98`。保留上游 Git 历史、文档和组件声明。项目与 OpenAI、Codex、Codex++、皎月及 EasyTier 官方无隶属关系。

本仓库增加手机离线富文本与公式渲染、附件上传、免扫码直连和新版桌面实时聊天适配。上游代码的权利仍归原作者及贡献者；本次导入的上游快照没有顶层 LICENSE，本仓库不擅自为上游代码授予新的许可证。使用、再分发或商业化应核对原作者许可及各组件条款。

第三方组件保持各自许可证：

- KaTeX 0.16.11：MIT；包含字体和许可证，见 `android/app/src/main/assets/renderer/`。
- Mermaid 11.16.1：MIT，离线完整发行组件；许可证见渲染资源目录。
- Marked：MIT，包含其附带 Markdown 声明；Highlight.js 11.11.1：BSD 3-Clause。许可证均在渲染资源目录。
- Android ZXing、Vosk、JNA 和 EasyTier 原生库沿用上游固定依赖和声明；原生库来源及哈希见 `scripts/prepare-easytier.ps1`。
- Windows 插件运行包包含 Node.js、qrcode-generator、EasyTier、Wintun 的许可证和对应来源说明（`licenses/`）；组件未修改。
- Codex++ 单独由用户从 [BigPizzaV3/CodexPlusPlus](https://github.com/BigPizzaV3/CodexPlusPlus) 安装。本仓库只附加独立兼容桥，能力发现方法参考其扩展运行时；未将 Codex++ 本体打包。
- APK 使用的第三方代码及运行库按其各自条款提供；发布源码不包含个人签名密钥。
- render.7 的皎月连接入代码独立编写，公开源码未包含 Moonlight 合体版或官方皎月连的反编译界面。运行时使用用户获取的官方 v1.06 APK 中的 Go / JNI 组件，固定版本与 SHA256 见 `docs/NATPIERCE.md`。官方公开的 Web 管理前端许可证不等于原生内核的再分发许可；公开 Release 提供首次从官网下载的轻量版。可选完整包构建供用户使用自己获取的 APK，向第三方分发前应核实官方授权。
