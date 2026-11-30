# Codex++ 实时聊天兼容桥

完整 Windows 增强版安装器会将本目录三个文件复制到 `%APPDATA%\Codex++\user_scripts\codex-lan-live-bridge`。

单独安装时，先自行安装并启用 [Codex++](https://github.com/BigPizzaV3/CodexPlusPlus)，再把 `codexpp.json`、`backend.mjs`、`renderer.js` 放进上述目录。等待任务结束后完全退出并重新打开 Codex，使扩展加载。

还需配套安装本仓库 Windows 手机连接插件并授权会话。桥仅监听回环地址，不对外提供直接访问；配置与凭据使用 `%LOCALAPPDATA%\CodexLAN`。自行更改数据目录需同步后端的 `root` 解析。

此桥读取桌面当前的 app-server 实例并订阅实时事件，不启动另一个会话运行时。Codex 私有接口变化时可能需要更新。
