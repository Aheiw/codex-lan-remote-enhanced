# 自行构建与测试

## Node 测试

Node.js 24，JDK 17 的 keytool（TLS 测试生成临时证书）：

```powershell
$env:CODEX_LAN_TEST_KEYTOOL = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
npm test
```

测试无需真实登录账号，也不会向模型发送消息。GitHub Actions 的 `Verify enhanced source` 会运行 Node 与 Android 单元测试，并上传经过包名/版本/SHA 核验的 debug 测试 APK；它不会自动替换 Release 或使用发行签名。

## Android

复用自己已有的 JDK、SDK 和 Gradle。已验证的组合：JDK 17、Gradle 9.5、Android Gradle Plugin 9.2.1、SDK platform 36 和 build-tools 36.0.0。最低 Android 9，输出 ARM64。仓库不附加或自动下载 JDK / SDK / Gradle。

```powershell
.\scripts\build-android.ps1 `
  -SdkPath 'C:\Android\Sdk' `
  -JavaPath 'C:\Tools\jdk17' `
  -GradlePath 'C:\Tools\gradle-9.5.0\bin\gradle.bat'
```

构建脚本运行单元测试和 `assembleDebug`，输出到 `.local/releases/`。Android 原生 EasyTier 库有固定哈希，`prepare-easytier.ps1` 优先使用 `.local/native/easytier/arm64-v8a/` 的已有文件，缺失时才获取固定版本；它不会下载编译工具。Maven 应用依赖仅在缓存缺失且未选择离线时下载。

只运行单元测试可加 `-TestOnly`；该模式不访问签名密钥、不构建 APK，默认使用 768 MB 堆、Serial GC 和单 worker。资源紧张时可配合 `-GradleMaxHeap 512m` 调低测试进程堆；正式构建默认值仍为 2048 MB。

可选参数：

| 参数 | 用途 |
| --- | --- |
| `-GradleUserHome` | 使用已有 Gradle 缓存目录 |
| `-BuildRoot` | 指定可写构建目录，包括临时文件和测试输出 |
| `-SigningKey` | 自己持续使用的本地调试签名，脚本使用默认 Android debug alias/password |
| `-ApplicationIdSuffix` | 隔离测试安装的应用 ID 后缀；默认 `.render`，非默认值会在 APK 文件名标记 `emutest` |
| `-MavenRepository` | 复用已有 Maven 格式本地仓库 |
| `-Offline` | 禁止 Gradle 网络解析；要求 Maven 依赖已完整缓存 |
| `-NatPierceApk` | 提供已下载的、匹配固定 SHA256 的官方 v1.06 APK，构建包含皎月连组件的完整版；不提供则构建首次从官网下载的轻量版 |

默认生成自己的本地 debug 签名；本仓库不公开 keystore、私钥或发行账号凭据。自行编译的 APK 使用自己的签名，通常不能覆盖已安装的发行 APK。当前提供的发行 APK 是签名的 debug 构建，保留了调试能力，不应视为加固的正式企业发行包。

完整版的组件来源、哈希、使用方式与许可边界见 [皎月连接入](NATPIERCE.md)。两种构建均复用已有编译工具，不会重复下载 JDK / SDK / Gradle。

## Windows 插件

有 Node.js 24 和网络：

```powershell
npm ci
.\scripts\build-desktop-plugin.ps1 -NodePath (Get-Command node.exe).Source
```

若已经安装完整插件，可以复用已有 Node / EasyTier / QR 与许可证，避免重复下载运行组件：

```powershell
.\scripts\build-desktop-plugin.ps1 -ReuseInstalledPlugin 'C:\Path\To\Installed\codex-lan-desktop'
```

脚本按 `dependency-hashes.json` 校验被复用的二进制，仅复制明确的源码、脚本、扩展及许可证，不复制电脑配置、证书、日志和上传文件。输出 `.local/releases/codex-lan-desktop-<插件清单版本>.zip`。未指定 `-Version` 时使用插件清单版本；显式指定时，包内清单会同步为该版本。

`Packet.dll` 不包含在插件 ZIP；安装器按上游流程从官方固定版本压缩包取得并验证。不需要内置 EasyTier 时仍保留上游安装流程，首次安装可能访问该下载。

## 兼容桥

`integrations/codexpp-live-bridge/` 中的 renderer/backend 在 Codex++ 中连接当前桌面 app-server。后端只监听本机回环并验证短期本机令牌；外部手机通过插件 HTTPS 网关鉴权，不能将本机桥直接开放到公网。

`server/modern-desktop.mjs` 自动选择旧 IPC 或新版兼容桥。Codex 私有接口存在版本依赖；调整后须用已安装桌面程序生成 schema、验证实际接口，不能仅根据 npm CLI 推断桌面行为。
