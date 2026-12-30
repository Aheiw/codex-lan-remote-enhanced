# 自行构建与测试

## 统一验证

在仓库根目录用 PowerShell 7 运行 `./scripts/verify-project.ps1 -Mode Quick -Offline`。本地验证不安装工具、不签名、不发布；不调用会初始化工作树、下载依赖或写入本机配置的 `prepare-worktree.ps1`。失败只阻断依赖该结果的步骤，先定位原因，再修复复测或继续其他独立工作。

**按影响选择，不是每次都跑全表。** 改动中先跑相关用例；一批相关修改完成后做 `git diff --check` 和 Quick。纯文档、规则修改到此即可。渲染脚本先跑 `renderer`、`stream-reveal` 和 `stream-reveal-visibility`；Android 逻辑用 `./scripts/build-android.ps1 -TestOnly -Offline`。共享行为加 Standard，跨端协议加 Compatibility，桌面包改动加 Package。只在需要量化性能时跑对应对照；公开交付另按下方完整流程。

同批次只在相关源码、测试、依赖、工具和运行条件一致时复用覆盖该范围的成功结果。Standard 已包含 Android 全量单测、`tests/verify-project.ps1` 和 `tests/verify-public-release.ps1`，不额外重复。不同测试模式的覆盖与跳过情况分别记录，不互相冒充。

| 模式 | 检查范围 | 前置条件或额外参数 |
| --- | --- | --- |
| `Quick` | 版本、公开安装入口、本地文档链接、项目技能、未暂存和已暂存 diff、两版 PowerShell 源码解析、精选 Node 回归 | Git、Windows PowerShell 5.1、PowerShell 7、Node 24+ |
| `Standard` | 同样的静态检查、全量 Node 和 Android 单测、入口离线反例和合成交付检查 | 下方 Android 工具与离线缓存，不需要升级密钥 |
| `Compatibility` | 同样的静态检查，定向跑网关、状态流、回执、上传、旧端回退及线路恢复的双端测试 | 同 Standard；模拟旧协议不代表已安装旧版实测 |
| `Package` | Windows 插件隔离构建、白名单、源码、运行组件和 ZIP 变异反例 | Windows PowerShell 5.1、Node 24 x64；默认离线，推荐 `-ReuseInstalledPlugin` 指向已核实的插件副本；可用 `-PackageRoot` 改变打包父目录 |
| `ReleaseCheck` | 仅检查下方独立候选目录与当前干净提交 | `-ReleaseDir`、`-ExpectedSignerSha256`、`-ExpectedBuildInfoSha256`、可信 `-NodePath`、JDK 和 SDK |
| `Performance` | 两组网关合成回放，保存逐轮采样、波动和资源 | Node 24，`-Baseline` 必填，执行指定的可信本地提交，见 [性能口径](PERFORMANCE.md) |

除 Quick 允许更高版本外，使用 Node 24 x64。`-NodePath` 指向可信 `node.exe`，默认查 PATH；Package 复用时默认执行可信副本的 Node，ReleaseCheck 必须显式指定独立运行时。`-JavaPath`、`-SdkPath` 仅供 Standard、Compatibility、ReleaseCheck 使用。前两者还可指定 `-GradlePath`、`-GradleUserHome`；先找唯一的缓存发行版，再查 PATH，检查 `gradle-launcher-9.5.0.jar`，不启动 Wrapper。默认缓存为 `GRADLE_USER_HOME` 或 `.local/gradle-home`，离线需已有 `caches/modules-2` 和完整依赖。缺库时停止，不自动补装。

各模式默认离线，可显式加 `-Offline`。仅 Package 可用 `-AllowDownloads`，不得同时传 `-Offline` 或 `-ReuseInstalledPlugin`。参数冲突、缺件和子命令错误会抛错。用 `pwsh -NoProfile -NonInteractive -File` 执行时失败返回非零。离线约束针对依赖获取，不是第三方代码的网络沙箱。

验证临时目录优先采用 `-WorkRoot`，其次是进程变量 `CODEX_LAN_VERIFY_ROOT`。Package 传入 `-PackageRoot` 且没有这两项配置时，验证临时目录也放在该打包父目录下。其余模式在两者均未设置时，Standard 和 Compatibility 在已配置的 `-GradleUserHome` 或 `GRADLE_USER_HOME` 下使用 `codex-lan-builds/`，其余情况使用 `.local/verification/`。每次新建独立子目录，结束后恢复进程环境和工作目录。电脑文件和工作区测试按文件选择器规则依次检查临时目录、当前工作树。若两处都被过滤，请用 `-WorkRoot` 指向选择器可见且可写的本地目录。

完整双端集成示例。以下变量分别为可信 Node 24、可写缓存父目录、已核实插件目录；Android 工具沿用当前进程的 `JAVA_HOME`、`ANDROID_HOME`、`GRADLE_USER_HOME` 或显式传入。

```powershell
$ErrorActionPreference = 'Stop'
$common = @{ NodePath = $node24; WorkRoot = $workRoot }
./scripts/verify-project.ps1 -Mode Quick @common
./scripts/verify-project.ps1 -Mode Standard @common
./scripts/verify-project.ps1 -Mode Compatibility @common
./scripts/verify-project.ps1 -Mode Package -Offline -ReuseInstalledPlugin $trustedPlugin @common
```

桌面打包默认写入仓库 `.local/releases/`。需要把暂存目录、ZIP 和 Package 验证临时文件放到其他磁盘时，给 Package 同时指定 `-PackageRoot`。脚本会在该父目录创建独立的 `desktop-<唯一编号>/`，不会复用已有目录；显式的 `-WorkRoot` 仍优先于打包父目录。相对路径按调用者执行位置解析，空白、文件路径和不支持模式都会拒绝。

```powershell
./scripts/verify-project.ps1 -Mode Package -Offline `
  -ReuseInstalledPlugin $trustedPlugin `
  -PackageRoot 'C:\Build Cache\codex-lan-packages'
```

性能对照须另选已审阅的本地基线，停止其他构建后执行 `./scripts/verify-project.ps1 -Mode Performance -Baseline v0.5.0-render.77 @common`。真实交付检查不包含在上述回归中。

## Node 测试

Node.js 24，JDK 17 的 keytool（TLS 测试生成临时证书）：

```powershell
$env:CODEX_LAN_TEST_KEYTOOL = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
npm test
```

测试无需真实登录账号，也不会向模型发送消息。GitHub Actions 的 `Verify enhanced source` 先跑 Windows（双 PowerShell、版本、Node 回归、离线及签名反例、插件打包和 ZIP 反例），再跑 Linux（Android 单测和 APK）。权限为 `contents: read`，不保留 checkout 凭据。CI 显式准备依赖，只上传核对过包名、版本、ABI、临时签名和摘要的 debug 测试 APK 及 `channel=ci-debug-only` 构建信息，保留一天，不发布。这不是升级签名或交付凭据。

## Android

复用自己已有的 JDK、SDK 和 Gradle。已验证的组合：JDK 17、Gradle 9.5、Android Gradle Plugin 9.2.1、SDK platform 36 和 build-tools 36.0.0。最低 Android 9，输出 ARM64。仓库不附加或自动下载 JDK / SDK / Gradle。

```powershell
.\scripts\build-android.ps1 `
  -SdkPath 'C:\Android\Sdk' `
  -JavaPath 'C:\Tools\jdk17' `
  -GradlePath 'C:\Tools\gradle-9.5.0\bin\gradle.bat'
```

以上为允许联网的构建示例；自主维护使用下方[本地个人包](#本地个人包)的离线流程。脚本运行单元测试和 `assembleDebug`，输出到新的 `.local/releases/android-<唯一编号>/`。未显式指定 `-BuildRoot` 时，已配置的 `CODEX_LAN_BUILD_ROOT` 或 `$GRADLE_USER_HOME/codex-lan-builds` 直接作为默认父目录；只有没有这些配置时才用唯一嵌套探针选择仓库 `.local` 回退。`-BuildRoot` 仍必须是尚不存在的新目录，即使已有目录为空也拒绝复用。Android 原生库目录 `.local/native/easytier/arm64-v8a/` 只允许两个固定摘要的 EasyTier 库。仅在线构建缺失时获取固定版本，校验临时文件后再写入缓存。共享 Gradle 配置暗中引入的私人构建参数会被拒绝。

只运行单元测试可加 `-TestOnly`；该模式强制离线，缺原生库或 Gradle 缓存直接失败，不访问签名密钥、不构建 APK，默认使用 768 MB 堆、Serial GC 和单 worker。资源紧张时可配合 `-GradleMaxHeap 512m` 调低测试进程堆；正式构建默认值仍为 2048 MB。

可选参数：

| 参数 | 用途 |
| --- | --- |
| `-GradleUserHome` | 使用已有 Gradle 缓存目录 |
| `-BuildRoot` | 指定可写构建目录，包括临时文件和测试输出 |
| `-SigningKey` | 自己持续使用的本地调试签名，脚本使用默认 Android debug alias/password |
| `-ApplicationIdSuffix` | 默认 `.render`；`.render.uploaddiagtest` 标记 `uploaddiagtest`，其他后缀标记 `emutest` |
| `-Abi` | 默认 `arm64-v8a`；`x86_64` 仅供隔离测试，不供公开交付 |
| `-Compatibility` | 仅与 `-TestOnly` 合用，按测试类筛选协议和线路回归 |
| `-LiveSyncCertificate` | 嵌入个人证书指纹，标记 `livesync`，禁止混入公开包 |
| `-MavenRepository` | 复用已有 Maven 格式本地仓库 |
| `-Offline` | 禁止获取 EasyTier、Gradle 网络解析及 SDK、Java 工具链自动下载 |
| `-NatPierceApk` | 提供已下载的、匹配固定 SHA256 的官方 v1.06 APK，构建包含皎月连组件的完整版；不提供则构建首次从官网下载的轻量版 |

默认复用 `.local/secrets/android-debug.keystore` 或显式 `-SigningKey`，缺失即跳过签包。`-CreateLocalDebugKey` 仅供全新独立身份首次初始化，不用于本项目个人包或升级修复。自行编译的 APK 通常不能覆盖已安装的发行 APK。当前提供的发行 APK 是签名的 debug 构建，保留了调试能力，不应视为加固的正式企业发行包。

完整版的组件来源、哈希、使用方式与许可边界见 [皎月连接入](NATPIERCE.md)。两种构建均复用已有编译工具，不会重复下载 JDK / SDK / Gradle。

### 本地个人包

按[项目规则](../AGENTS.md#autonomous-maintenance)，本机离线生成个人 ARM64 APK 时，复用既有固定个人签名是构建的一部分，无需再请示一次。只用于本项目个人包，不等于安装、公开发布或更换签名。

1. 核对当前源码和构建脚本。用可信本地工具先核对既有签名身份的公开证书 SHA-256，与预先固定的[个人证书记录](STATUS.md#个人签名与本机插件更新)一致才构建。缺失、无法核实或不符则跳过签包，继续 `-TestOnly` 等独立检查。不生成、复制、导出私钥或改用其他签名。
2. 使用 `./scripts/build-android.ps1 -Offline -Abi arm64-v8a`，仅在需要时通过 `-SigningKey` 指向已核实的同一身份。保留旧包，不传 `-CreateLocalDebugKey`、`-NatPierceApk` 或 `-LiveSyncCertificate`。
3. 只验收本次成功构建的原始输出。核对测试结果、源码未漂移、APK SHA-256、`aapt2` 包名 `dev.codexlan.remote.render`、版本、仅 ARM64、`apksigner` 验签及唯一证书指纹。失败不交付。未核对手机已装包就不承诺覆盖安装；不要求连接手机或补造公开发布记录。

### 个人版双端交付

用户要求“给我最新修复版本个人 APK”或同义请求时，一次完成以下两项，无需分别询问。以当前工作树实际源码为准，不能凭版本号复用旧包。

1. 按[本地个人包](#本地个人包)构建并核验，将带修复标识的 APK 放到系统实际桌面。核对源文件和桌面副本的 SHA-256；保留旧包，同名不同内容用新文件名。
2. 按[Windows 插件](#windows-插件)生成并核验同批离线 ZIP。定位 `codex-lan-desktop@codex-lan-local` 的登记来源和安装缓存。对照包内插件文件，先备份再更新差异项，两处均校验；相同文件不重写。保留配置、配对、证书、监听及本机附加依赖，不运行会中断后台的安装流程。

汇报桌面路径、摘要、插件文件和运行状态。单端失败要说明缺口，不重复已成功的操作。更新磁盘文件不表示旧进程已加载。手机安装、重启、独立 Codex++ 兼容桥部署和公开发布不在此请求内。

## Windows 插件

使用已核实的现有插件副本（不访问其配对配置，也不启动插件）：

```powershell
./scripts/verify-project.ps1 -Mode Package -ReuseInstalledPlugin 'C:\Path\To\Trusted\codex-lan-desktop'
```

`-PackageRoot` 同样适用于直接调用 `build-desktop-plugin.ps1`。它控制唯一打包子目录、暂存目录和 ZIP 的父路径；不传时仍使用仓库 `.local/releases/`。

```powershell
./scripts/build-desktop-plugin.ps1 -Offline `
  -ReuseInstalledPlugin 'C:\Path\To\Trusted\codex-lan-desktop' `
  -PackageRoot 'C:\Build Cache\codex-lan-packages'
```

没有副本时，仅在允许准备依赖和联网的环境（例如 CI）使用：

```powershell
npm ci --ignore-scripts --no-audit --no-fund
./scripts/verify-project.ps1 -Mode Package -AllowDownloads
```

直接调用 `build-desktop-plugin.ps1` 也默认离线，只有显式 `-AllowDownloads` 可获取缺失的第三方归档或许可证，不自动运行 npm。无可信副本的离线构建需已准备锁定的 QR 文件、`.local/toolchain/easytier-desktop-2.6.4/` 的 Windows x64 ZIP 及 `.local/toolchain/desktop-dependencies/` 的 Node 对应版本和 EasyTier 许可证、Wintun 0.14.1 ZIP。`-Version` 覆盖仅用于独立试包。

只复制 `scripts/desktop-package-files.ps1` 所列文件。严格核对依赖清单的四个唯一键、固定的 EasyTier、Wintun、QR 摘要、可信 Node 和对应许可证，拒绝异常路径、链接、额外或缺失条目、无效编码和源码差异。敏感内容扫描是启发式检查，不能替代隐私审查。每次使用 `.local/releases/desktop-<唯一编号>/`，通过包校验才将 `.staging` 和 `.zip.partial` 改名。Package 随后对临时副本运行反例；任何步骤失败均不得交付。可用 `./tests/verify-desktop-package.ps1 -ZipPath $zipPath -NodePath $node24 -WorkRoot $workRoot` 单独复查与当前源码一致的包。

`Packet.dll` 不包含在插件 ZIP；安装器按上游流程从官方固定版本压缩包取得并验证。不需要内置 EasyTier 时仍保留上游安装流程，首次安装可能访问该下载。

## 独立构建留证

以下仅适用于公开升级，不阻塞个人构建。此步骤在创建公开候选目录**之前**完成。由发布负责人预先指定可信构建环境及独立记录保管位置；候选整理者不能改写那份记录。下列流程不是对本地工作树、CI 测试包或既有散件的追认。

1. 在隔离工作树固定完整提交，核对 `git rev-parse HEAD`、`git status --porcelain=v1 -uall`、工具来源及版本。工作树须干净。另从目标手机的已装包确认包名、版本码和证书摘要；无可靠设备证据时不放行升级。
2. 同一提交依次执行定向、Standard、Compatibility、离线 Package。用原升级签名离线构建默认 `.render`、`arm64-v8a` 轻量版，不传 `-NatPierceApk` 或 `-LiveSyncCertificate`。只接收本次成功构建直接输出的 ZIP 和 APK，不从历史目录挑包。
3. 构建方直接对两个原始输出计算 SHA-256，用 `aapt2`、`apksigner` 核对身份和签名，确认版本码递增、签名与已装包一致。重新核对提交与工作树。任一环节失败、代码变化或输出来源不清即停止。
4. 构建方按下节六字段格式保存 `build-info.txt`，将其原始字节的 SHA-256、提交、构建批次及验收结果存入独立受保护记录。交付方通过该记录取得预期摘要，随后才复制原始两包及原样的记录文件到新目录、生成双行清单。不得在候选目录反算预期值，亦不得把自己另存的一份副本当作独立来源。
5. 通过真实 ReleaseCheck 后仍需关闭未解释的关键回退并核对发布目标。发布时只上传两包和清单，逐项核对远端标签提交与三份资产摘要；内部构建记录不公开。

## ReleaseCheck

仅在独立、干净的目标提交上验证。先从已安装的目标版本独立确认包名、版本码和签名证书 SHA-256；不可从候选 APK 自填。核实升级版本关系、构建记录与回退方案后，将以下四份文件放入仓库外或忽略的独立目录，不要直接指向历史产物目录：

- `Codex-LAN-Enhanced-<Android版本>-arm64.apk`：公开轻量版，包名 `dev.codexlan.remote.render`，不得带内嵌 APK 或个人 LiveSync 指纹。
- `codex-lan-desktop-<桌面版本>.zip`：与当前源码和独立可信的 Windows Node 24 x64 运行时一致。
- `SHA256SUMS.txt`：仅上述两项，各一行小写 SHA-256、两个空格、精确文件名。
- `build-info.txt`：由可信构建流程保留，逐行 `字段=值`，仅 `source_sha`（完整提交）、`package`、`version_code`、`version_name`、`apk_sha256`、`desktop_sha256`。该文件用于内部核对，不作为第四个公开资产。自填清单无法证明构建来源。

`-ExpectedBuildInfoSha256` 必须从独立保存的可信构建记录取得，不能对候选目录临时计算后自填。两种摘要均为 64 位十六进制，不带分隔符。没有外部记录或已装包证书基准就停止。构建脚本不会签发可信来源证明。

```powershell
./scripts/verify-project.ps1 -Mode ReleaseCheck -ReleaseDir $candidateDir `
  -ExpectedSignerSha256 $installedCertDigest -ExpectedBuildInfoSha256 $trustedRecordDigest `
  -NodePath $trustedNode
```

使用 SDK 36.0.0 的 `aapt2` 和 `apksigner verify --print-certs`，要求唯一签名匹配。检查不会访问设备、改签、安装或发布。合成夹具只验证检查逻辑，不能替代可信构建溯源和真实升级签名。

## 兼容桥

`integrations/codexpp-live-bridge/` 中的 renderer/backend 在 Codex++ 中连接当前桌面 app-server。后端只监听本机回环并验证短期本机令牌；外部手机通过插件 HTTPS 网关鉴权，不能将本机桥直接开放到公网。

`server/modern-desktop.mjs` 自动选择旧 IPC 或新版兼容桥。Codex 私有接口存在版本依赖；调整后须用已安装桌面程序生成 schema、验证实际接口，不能仅根据 npm CLI 推断桌面行为。
