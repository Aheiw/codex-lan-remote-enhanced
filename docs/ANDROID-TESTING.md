# Android 模拟器回归测试

使用官方 Android Emulator、Google APIs API 35 x86_64 系统镜像与 ADB。已有 Android SDK 只需补齐 `emulator` 和系统镜像；复用已有 JDK、platform-tools、构建工具与 Gradle。Windows 硬件加速需按官方说明配置 WHPX 或 Android Emulator Hypervisor Driver，避免无必要改动现有虚拟化设置。

## 构建

按 [BUILD.md](BUILD.md) 提供已有工具路径。测试构建额外指定 `-Abi x86_64`，需要离线皎月连组件时继续指定 `-NatPierceApk`。公开手机发行仍使用默认 ARM64。x86_64 包主要验证皎月连与聊天界面；仓库的 EasyTier 原生组件目前仅准备 ARM64，不代表完整 x86_64 发行支持。

官方皎月连 APK 自带多个 ABI 的 `libgojni.so`。应用按 `Build.SUPPORTED_ABIS` 选择对应库，使用同一份接口适配和 VPN 传输代码，不需要在模拟器安装外部皎月连应用。

## 启动与操作

用 `avdmanager create avd` 创建持久 AVD，使用 `emulator -avd <name> -no-snapshot` 启动。自动化可增加 `-no-window -no-audio`，通过 `adb install -r`、`adb shell uiautomator dump`、`adb shell input` 和截图检查界面。

在启动进程前将 `ANDROID_AVD_HOME`、`ANDROID_USER_HOME`、`ANDROID_EMULATOR_HOME` 和临时目录设置到可写的本地测试目录，避免默认用户目录不可写时模拟器反复等待锁。测试账户仅在应用内输入，凭据由应用加密保存；不要写入脚本、测试源码或公开日志。

## 必测路径

- 初次登录与电脑选择、VPN 授权、真实虚拟 IP 的 HTTPS 连接。
- 明确区分隧道建立、电脑插件验证、会话同步成功三个阶段。
- 页面显示正确连接方式；连接页返回、Home 返回、进程重启后仍能加载会话。
- 手动断开再连接、错误端口、授权失效、旧会话不存在时的恢复。
- 断网后准确显示离线，恢复网络后重新同步，不能被旧请求或缓存覆盖状态。

UI dump 失败时必须丢弃旧 XML；不要根据上一次截图或文件声称本次操作成功。测试截图与日志保存在忽略目录，发布说明只保留不含身份和凭据的结果。模拟器成功后，异地或蜂窝网络仍应使用真实手机补测。
