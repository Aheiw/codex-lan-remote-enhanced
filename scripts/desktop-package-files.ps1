# Only reviewed files enter the public package. Map ZIP paths to repository paths.
param([Parameter(Mandatory)][string]$NodeVersion)
if ($NodeVersion -cnotmatch '^v24\.\d+\.\d+$') { throw 'Expected a Node 24 release' }
$prefix = 'plugins/codex-lan-desktop'
$sources = [ordered]@{
    'install-desktop-plugin.ps1' = 'scripts/install-desktop-plugin.ps1'
    '.agents/plugins/marketplace.json' = 'desktop/marketplace.json'
    'README.md' = 'docs/CONFIGURATION.md'
}
foreach ($path in @(
    'NOTICE.md', 'docs/CONFIGURATION.md', 'docs/BUILD.md', 'docs/电脑端插件使用指南.md',
    'scripts/install-live-bridge.ps1', 'scripts/configure-obsidian-sync.mjs',
    'integrations/codexpp-live-bridge/backend.mjs', 'integrations/codexpp-live-bridge/codexpp.json',
    'integrations/codexpp-live-bridge/README.md', 'integrations/codexpp-live-bridge/renderer.js',
    'integrations/obsidian-note-guard/main.js', 'integrations/obsidian-note-guard/manifest.json',
    "$prefix/.mcp.json", "$prefix/launch.cmd", "$prefix/skills/phone-settings/SKILL.md",
    "$prefix/skills/phone-settings/agents/openai.yaml"
)) { $sources[$path] = $path }
foreach ($path in @(
    'desktop/autostart.mjs', 'desktop/background.mjs', 'desktop/client.mjs', 'desktop/config.mjs',
    'desktop/create-certificate.ps1', 'desktop/daemon.mjs', 'desktop/easytier.mjs',
    'desktop/listeners.mjs', 'desktop/live-sync.mjs', 'desktop/manager.mjs', 'desktop/marketplace.json',
    'desktop/mcp.mjs', 'desktop/open.mjs', 'desktop/pairing.mjs', 'desktop/runtime.mjs',
    'desktop/version.mjs', 'desktop/wired-lan.mjs', 'desktop/wired-lan.ps1',
    'desktop/web/app.js', 'desktop/web/chat-status.js', 'desktop/web/index.html', 'desktop/web/style.css',
    'scripts/configure-desktop-autostart.ps1', 'scripts/install-settings-shortcuts.ps1',
    'scripts/prepare-desktop-native.ps1', 'scripts/run-desktop-background.ps1', 'scripts/start-desktop-plugin.ps1',
    'server/account-usage.mjs', 'server/attachment-input.mjs', 'server/chat-creator.mjs',
    'server/chat-files.mjs', 'server/computer-files.mjs', 'server/codexx-prompts.mjs',
    'server/desktop-binary.mjs', 'server/desktop-bridge.mjs', 'server/desktop-ipc.mjs',
    'server/gateway.mjs', 'server/history-reader.mjs', 'server/lan-access.mjs',
    'server/modern-desktop.mjs', 'server/provider-balance.mjs', 'server/sidebar.mjs',
    'server/state-stream.mjs', 'server/state-sync.mjs', 'server/task-failure.mjs',
    'server/thread-state.mjs', 'server/thread-tasks.mjs', 'server/token-stats.mjs',
    'server/turn-timeline.mjs', 'server/upload-store.mjs', 'server/user-questions.mjs',
    'server/workspace-creator.mjs', 'server/workspace-mkdir.mjs'
)) { $sources["$prefix/$path"] = $path }

$licenses = @('EasyTier-2.6.4-LICENSE.txt', "Node-$NodeVersion-LICENSE.txt", 'qrcode-LICENSE.txt', 'SOURCES.txt', 'Wintun-LICENSE.txt')
$runtime = @('runtime/node.exe', 'vendor/easytier/easytier-core.exe', 'vendor/easytier/easytier-cli.exe', 'vendor/easytier/wintun.dll')
$generated = @("$prefix/.codex-plugin/plugin.json", "$prefix/dependency-hashes.json", "$prefix/desktop/web/qrcode.js")
[pscustomobject]@{
    Sources = $sources
    Licenses = $licenses
    Runtime = $runtime
    Entries = @($sources.Keys) + $generated + @($licenses | ForEach-Object { "$prefix/licenses/$_" }) + @($runtime | ForEach-Object { "$prefix/$_" })
}
