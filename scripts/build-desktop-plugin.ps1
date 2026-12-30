#Requires -Version 7.0
param(
    [string]$NodePath,
    [string]$ReuseInstalledPlugin,
    [string]$Version,
    [switch]$Offline,
    [switch]$AllowDownloads,
    [string]$PackageRoot = (Join-Path $PSScriptRoot '../.local/releases')
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/archive-integrity.ps1"
if ($AllowDownloads -and ($Offline -or $ReuseInstalledPlugin)) { throw '-AllowDownloads conflicts with -Offline or -ReuseInstalledPlugin.' }
$Offline = -not $AllowDownloads
$taskRoot = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($PackageRoot)) { throw '-PackageRoot must not be blank.' }
$PackageRoot = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($PackageRoot)
if (Test-Path -LiteralPath $PackageRoot -PathType Leaf) { throw '-PackageRoot must be a directory.' }
$taskManifestPath = Join-Path $taskRoot 'plugins\codex-lan-desktop\.codex-plugin\plugin.json'
$taskManifest = Get-Content -LiteralPath $taskManifestPath -Raw | ConvertFrom-Json
if (-not $Version) { $Version = [string]$taskManifest.version }
if ($Version -cnotmatch '\A[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?\z') { throw '无效的发布版本号' }
$taskManifest.version = $Version
if ($ReuseInstalledPlugin -and -not $NodePath) { $NodePath = Join-Path $ReuseInstalledPlugin 'runtime\node.exe' }
if (-not $NodePath) { $NodePath = (Get-Command node.exe -ErrorAction Stop).Source }
if ($ReuseInstalledPlugin) {
    $taskExpectedHashes = & "$PSScriptRoot/desktop-dependency-hashes.ps1" -Json ([IO.File]::ReadAllText((Resolve-Path -LiteralPath (Join-Path $ReuseInstalledPlugin 'dependency-hashes.json')).ProviderPath))
    if ((Get-FileHash -LiteralPath $NodePath -Algorithm SHA256).Hash -ne $taskExpectedHashes['node.exe']) { throw '已有 Node 运行时校验失败' }
}
$NodePath = (Resolve-Path -LiteralPath $NodePath).ProviderPath
$taskVersion = & $NodePath -p "process.arch === 'x64' ? process.version : 'unsupported'"
if ($LASTEXITCODE -or $taskVersion -isnot [string] -or $taskVersion -cnotmatch '^v24\.\d+\.\d+$') { throw '桌面插件需要 Node.js 24 运行时' }
$taskQrSource = if ($ReuseInstalledPlugin) { Join-Path $ReuseInstalledPlugin 'desktop\web\qrcode.js' } else { Join-Path $taskRoot 'node_modules\qrcode-generator\dist\qrcode.js' }
if (-not (Test-Path -LiteralPath $taskQrSource -PathType Leaf)) { throw 'Missing qrcode-generator 2.0.4. Supply a verified plugin or prepare the locked dependency separately.' }
$taskPlan = & (Join-Path $PSScriptRoot 'desktop-package-files.ps1') -NodeVersion $taskVersion
$taskDependencies = Join-Path $taskRoot '.local\toolchain\desktop-dependencies'
$taskEtArchive = Join-Path $taskRoot '.local\toolchain\easytier-desktop-2.6.4\easytier-windows-x86_64-v2.6.4.zip'
if ($Offline) {
    if ($ReuseInstalledPlugin) {
        $required = @($taskPlan.Runtime | ForEach-Object { Join-Path $ReuseInstalledPlugin $_ })
        $required += @($taskPlan.Licenses | ForEach-Object { Join-Path $ReuseInstalledPlugin "licenses/$_" })
    } else {
        $required = @($taskEtArchive, "$taskDependencies/Node-$taskVersion-LICENSE.txt",
                      "$taskDependencies/EasyTier-2.6.4-LICENSE.txt", "$taskDependencies/wintun-0.14.1.zip")
    }
    foreach ($file in $required) {
        if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { throw "Offline: missing desktop dependency $(Split-Path -Leaf $file)" }
    }
}
$taskRelease = Join-Path $PackageRoot ('desktop-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $taskRelease | Out-Null
$taskFinal = Join-Path $taskRelease ('codex-lan-desktop-' + $Version)
$taskOutput = $taskFinal + '.staging'
$taskPlugin = Join-Path $taskOutput 'plugins\codex-lan-desktop'
New-Item -ItemType Directory -Path (Join-Path $taskPlugin '.codex-plugin') | Out-Null
foreach ($taskEntry in $taskPlan.Sources.GetEnumerator()) {
    $taskSource = Join-Path $taskRoot $taskEntry.Value
    $sourceInfo = Get-Item -LiteralPath $taskSource -Force
    if ($sourceInfo.PSIsContainer -or $sourceInfo.LinkType) { throw "Expected a regular file: $($taskEntry.Value)" }
    $taskTarget = Join-Path $taskOutput $taskEntry.Key
    New-Item -ItemType Directory -Path (Split-Path -Parent $taskTarget) -Force | Out-Null
    # Windows PowerShell 5.1 requires UTF-8 BOM for non-ASCII launcher scripts.
    if ($taskSource.EndsWith('.ps1')) {
        [IO.File]::WriteAllText($taskTarget, [IO.File]::ReadAllText($taskSource), [Text.UTF8Encoding]::new($true))
    } else {
        Copy-Item -LiteralPath $taskSource -Destination $taskTarget
    }
}
[IO.File]::WriteAllText(
    (Join-Path $taskPlugin '.codex-plugin\plugin.json'),
    (($taskManifest | ConvertTo-Json -Depth 100) + [Environment]::NewLine),
    [Text.UTF8Encoding]::new($false)
)
Copy-Item -LiteralPath $taskQrSource -Destination (Join-Path $taskPlugin 'desktop\web\qrcode.js') -Force
$taskRuntime = Join-Path $taskPlugin 'runtime'
$taskVendor = Join-Path $taskPlugin 'vendor\easytier'
$taskLicenses = Join-Path $taskPlugin 'licenses'
New-Item -ItemType Directory -Force -Path $taskRuntime,$taskVendor,$taskLicenses | Out-Null
Copy-Item -LiteralPath $NodePath -Destination (Join-Path $taskRuntime 'node.exe') -Force
function Get-TaskDownload([string]$Url, [string]$Target) {
    if (-not (Test-Path -LiteralPath $Target)) {
        if ($Offline) { throw "Offline: missing desktop dependency $(Split-Path -Leaf $Target)" }
        New-Item -ItemType Directory -Force -Path (Split-Path -Parent $Target) | Out-Null
        $part = "$Target.$([guid]::NewGuid().ToString('N')).partial"
        try {
            Invoke-WebRequest -Uri $Url -OutFile $part -ErrorAction Stop
            [IO.File]::Move($part, $Target)
        } finally {
            if (Test-Path -LiteralPath $part -PathType Leaf) { Remove-Item -LiteralPath $part }
        }
    }
}
if ($ReuseInstalledPlugin) {
    foreach ($taskName in @('easytier-core.exe','easytier-cli.exe','wintun.dll')) {
        $taskCached = Join-Path $ReuseInstalledPlugin ('vendor\easytier\' + $taskName)
        if ((Get-FileHash -LiteralPath $taskCached -Algorithm SHA256).Hash.ToLowerInvariant() -ne $taskExpectedHashes.$taskName) { throw ('已有运行库校验失败：' + $taskName) }
        Copy-Item -LiteralPath $taskCached -Destination (Join-Path $taskVendor $taskName) -Force
    }
    foreach ($taskName in $taskPlan.Licenses) {
        Copy-Item -LiteralPath (Join-Path $ReuseInstalledPlugin "licenses/$taskName") -Destination $taskLicenses
    }
} else {
Get-TaskDownload 'https://github.com/EasyTier/EasyTier/releases/download/v2.6.4/easytier-windows-x86_64-v2.6.4.zip' $taskEtArchive
if ((Get-FileHash -LiteralPath $taskEtArchive -Algorithm SHA256).Hash -ne '27AF91E270E554709B048BD32327FEFD2DFCE5062AE1E8701AF7550C6F525F84') { throw 'EasyTier 固定版本摘要不匹配' }
$archive = [IO.Compression.ZipFile]::OpenRead($taskEtArchive)
try {
    foreach ($taskName in 'easytier-core.exe','easytier-cli.exe','wintun.dll') {
        $taskFile = @($archive.Entries | Where-Object { $_.Name -ceq $taskName })
        if ($taskFile.Count -ne 1) { throw "Expected one EasyTier $taskName" }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($taskFile[0], (Join-Path $taskVendor $taskName), $false)
    }
} finally { $archive.Dispose() }
Get-TaskDownload ('https://raw.githubusercontent.com/nodejs/node/' + $taskVersion + '/LICENSE') (Join-Path $taskDependencies ('Node-' + $taskVersion + '-LICENSE.txt'))
Get-TaskDownload 'https://raw.githubusercontent.com/EasyTier/EasyTier/v2.6.4/LICENSE' (Join-Path $taskDependencies 'EasyTier-2.6.4-LICENSE.txt')
$taskQrLicense = @'
MIT License
Copyright (c) 2009 Kazuhiko Arase

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
'@
Set-Content -LiteralPath (Join-Path $taskLicenses 'qrcode-LICENSE.txt') -Value $taskQrLicense -Encoding utf8
Get-TaskDownload 'https://www.wintun.net/builds/wintun-0.14.1.zip' (Join-Path $taskDependencies 'wintun-0.14.1.zip')
$archive = [IO.Compression.ZipFile]::OpenRead((Join-Path $taskDependencies 'wintun-0.14.1.zip'))
try {
    $dll = @($archive.Entries | Where-Object { $_.FullName -ceq 'wintun/bin/amd64/wintun.dll' })
    $license = @($archive.Entries | Where-Object { $_.FullName -ceq 'wintun/LICENSE.txt' })
    if ($dll.Count -ne 1 -or $license.Count -ne 1) { throw 'Unexpected Wintun archive layout.' }
    if ((Get-ArchiveEntryHash $dll[0] 4MB) -ne (Get-FileHash -LiteralPath (Join-Path $taskVendor 'wintun.dll')).Hash) {
        throw 'EasyTier Wintun 与官方 0.14.1 不匹配，需要核对对应源码版本'
    }
    [IO.File]::WriteAllBytes((Join-Path $taskLicenses 'Wintun-LICENSE.txt'), (Read-ArchiveTextBytes $license[0]))
} finally { $archive.Dispose() }
foreach ($taskName in @(('Node-' + $taskVersion + '-LICENSE.txt'),'EasyTier-2.6.4-LICENSE.txt')) { Copy-Item -LiteralPath (Join-Path $taskDependencies $taskName) -Destination $taskLicenses -Force }
$taskNotice = @"
Node.js ${taskVersion}: https://github.com/nodejs/node/tree/$taskVersion
EasyTier 2.6.4-8428a89d, unmodified Windows x86_64 release executables:
https://github.com/EasyTier/EasyTier/releases/tag/v2.6.4
Corresponding source: https://github.com/EasyTier/EasyTier/archive/refs/tags/v2.6.4.tar.gz
Wintun 0.14.1: https://www.wintun.net/ ; source: https://git.zx2c4.com/wintun/
qrcode-generator 2.0.4 source: https://registry.npmjs.org/qrcode-generator/-/qrcode-generator-2.0.4.tgz
These programs remain separately replaceable. No EasyTier GUI or WinDivert is bundled.
Packet.dll is excluded from the distributable ZIP. The installer obtains it from
the official EasyTier archive for the local user's installation (see prepare-desktop-native.ps1).
Unofficial project; third-party components retain their respective licenses.
"@
Set-Content -LiteralPath (Join-Path $taskLicenses 'SOURCES.txt') -Value $taskNotice -Encoding utf8
}
$taskHashes = @{}
foreach ($taskFile in $taskPlan.Runtime) {
    $taskHashes[[IO.Path]::GetFileName($taskFile)] = (Get-FileHash -LiteralPath (Join-Path $taskPlugin $taskFile) -Algorithm SHA256).Hash.ToLowerInvariant()
}
$taskHashes | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $taskPlugin 'dependency-hashes.json') -Encoding utf8
$taskParseCheck = '$ProgressPreference="SilentlyContinue";$failures=@();$count=0;Get-ChildItem -LiteralPath ''' + $taskOutput.Replace("'","''") + ''' -Recurse -Filter *.ps1 | ForEach-Object {$count++;$t=$null;$e=$null;[Management.Automation.Language.Parser]::ParseFile($_.FullName,[ref]$t,[ref]$e)|Out-Null;foreach($problem in $e){$failures+=$problem.ErrorId}};[pscustomobject]@{WindowsPowerShellScripts=$count;Errors=$failures.Count}|ConvertTo-Json -Compress;if($failures.Count){exit 1}'
& powershell.exe -NoProfile -NonInteractive -EncodedCommand ([Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($taskParseCheck)))
if ($LASTEXITCODE -ne 0) { throw '发布包中的脚本无法由 Windows PowerShell 正确解析' }
$taskZip = $taskFinal + '.zip'
$taskPartial = $taskZip + '.partial'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$taskZipStream = [IO.File]::Open($taskPartial, [IO.FileMode]::CreateNew)
$taskZipWriter = [IO.Compression.ZipArchive]::new($taskZipStream, [IO.Compression.ZipArchiveMode]::Create)
try {
    foreach ($taskRelative in $taskPlan.Entries) {
        $taskSource = Join-Path $taskOutput $taskRelative
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($taskZipWriter, $taskSource, $taskRelative, [IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
} finally { $taskZipWriter.Dispose(); $taskZipStream.Dispose() }
& (Join-Path $PSScriptRoot 'verify-desktop-package.ps1') -ZipPath $taskPartial -Version $Version -NodePath $NodePath
[IO.Directory]::Move($taskOutput, $taskFinal)
[IO.File]::Move($taskPartial, $taskZip)
Write-Output $taskFinal
Write-Output $taskZip
