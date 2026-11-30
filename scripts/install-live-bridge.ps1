param([string]$ExtensionRoot)
$ErrorActionPreference = 'Stop'
if (-not $ExtensionRoot) {
    if (-not $env:APPDATA) { throw '实时聊天兼容桥需要 Windows 用户配置目录' }
    $ExtensionRoot = Join-Path $env:APPDATA 'Codex++\user_scripts'
}
$taskSource = Join-Path $PSScriptRoot '..\integrations\codexpp-live-bridge'
if (-not (Test-Path -LiteralPath (Join-Path $taskSource 'codexpp.json'))) { throw '缺少兼容桥文件，请完整解压增强版发布包' }
$taskTarget = Join-Path $ExtensionRoot 'codex-lan-live-bridge'
if (Test-Path -LiteralPath $taskTarget) {
    $taskBackup = Join-Path $env:LOCALAPPDATA ('CodexLAN\bridge-backups\' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
    New-Item -ItemType Directory -Force -Path $taskBackup | Out-Null
    foreach ($taskName in @('codexpp.json','backend.mjs','renderer.js')) {
        $taskExisting = Join-Path $taskTarget $taskName
        if (Test-Path -LiteralPath $taskExisting) { Copy-Item -LiteralPath $taskExisting -Destination (Join-Path $taskBackup $taskName) }
    }
}
New-Item -ItemType Directory -Force -Path $taskTarget | Out-Null
foreach ($taskName in @('codexpp.json','backend.mjs','renderer.js')) { Copy-Item -LiteralPath (Join-Path $taskSource $taskName) -Destination (Join-Path $taskTarget $taskName) -Force }
Write-Output 'Codex++ 实时聊天兼容桥文件已安装。若当前 Codex 使用新版会话接口，请先安装并启用 Codex++，然后完全退出并重新打开 Codex，使兼容桥加载。'
Write-Output '安装脚本不会自动关闭 Codex 或中断正在运行的任务。'
