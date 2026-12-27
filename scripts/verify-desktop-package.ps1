#Requires -Version 7.0
param([Parameter(Mandatory)][string]$ZipPath, [string]$Version, [string]$NodePath)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/archive-integrity.ps1"
$root = Split-Path -Parent $PSScriptRoot
$plugin = 'plugins/codex-lan-desktop'
$manifestPath = "$plugin/.codex-plugin/plugin.json"
$manifest = [IO.File]::ReadAllText((Join-Path $root $manifestPath)) | ConvertFrom-Json
if ($Version) { $manifest.version = $Version }
if ($manifest.name -cne 'codex-lan-desktop' -or $manifest.version -cnotmatch '^\d+\.\d+\.\d+(?:-[A-Za-z0-9.-]+)?$') {
    throw 'Invalid desktop plugin identity'
}

# Pin the reviewed EasyTier 2.6.4 binaries and qrcode-generator 2.0.4 independently
# of the bundled hash file. Compare Node with a trusted external runtime, never execute the ZIP.
if (-not $NodePath) { $NodePath = (Get-Command node.exe -ErrorAction Stop).Source }
$node = Get-Item -LiteralPath $NodePath
if ($node.PSIsContainer -or $node.Name -ine 'node.exe') { throw 'Expected trusted node.exe.' }
$trustedVersion = 'v' + $node.VersionInfo.FileVersion
$pinned = @{
    'node.exe' = (Get-FileHash -LiteralPath $node.FullName -Algorithm SHA256).Hash
    'easytier-core.exe' = 'da7eb2d24b5416f3d3407636949e964a0750e3f9dc53a828cb6799a57ead445d'
    'easytier-cli.exe' = 'd8783e851e944b44a9b71b39fd02f227ec0a2a82b3165c55ead5dd32dcde53a1'
    'wintun.dll' = 'e5da8447dc2c320edc0fc52fa01885c103de8c118481f683643cacc3220dafce'
    'qrcode.js' = '79ec86f82856005b1c887905cfccfcfbec3821ca61c7fd5a952faa5f778f791c'
}

Add-Type -AssemblyName System.IO.Compression.FileSystem
if ((Get-Item -LiteralPath $ZipPath).Length -gt 512MB) { throw 'Desktop ZIP exceeds size limit.' }
$zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $ZipPath).ProviderPath)
try {
    $plan = & (Join-Path $PSScriptRoot 'desktop-package-files.ps1') -NodeVersion $trustedVersion
    $expected = [Collections.Generic.HashSet[string]]::new([string[]]$plan.Entries, [StringComparer]::Ordinal)
    $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    foreach ($entry in $zip.Entries) {
        Assert-ArchiveEntry $entry $seen
        if (-not $expected.Remove($entry.FullName)) { throw 'Unexpected desktop ZIP entry.' }
        $limit = if ($entry.Name -match '\.(exe|dll)$') { 160MB } else { 4MB }
        if ($entry.Length -le 0 -or $entry.Length -gt $limit) { throw "Invalid entry size: $($entry.FullName)" }
    }
    if ($expected.Count) { throw "Missing desktop ZIP entries: $($expected -join ', ')" }

    # Unpack to streams only: neither run packaged programs nor write ZIP paths to disk.
    $utf8 = [Text.UTF8Encoding]::new($false, $true)
    $scripts = 0
    $hashes = $null
    foreach ($entry in $zip.Entries) {
        $path = $entry.FullName
        if ($entry.Name -match '\.(exe|dll)$') { continue }
        $bytes = Read-ArchiveTextBytes $entry
        try { $text = $utf8.GetString($bytes) }
        catch { throw "Invalid UTF-8: $path" }
        if ($text.StartsWith([string][char]0xfeff, [StringComparison]::Ordinal)) { $text = $text.Substring(1) }
        if ([string]::IsNullOrWhiteSpace($text) -or $text.Contains([char]0) -or $text.Contains([char]0xfeff)) {
            throw "Invalid text content: $path"
        }
        if ($text -match '-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----|[a-z]:[\\/]+Users[\\/]+[^\\/\s]+[\\/]|(?:github_pat_|gh[opusr]_|sk-)[a-z0-9_-]{32,}' -or
            $text -match '(?i)\bBearer\s+[a-z0-9._~-]{24,}|https?://[^/\s:@]+:[^/\s@]+@|["''](?:access_token|refresh_token|api[_-]?key|password|pairingToken)["'']\s*:\s*["''][^"''\r\n]{12,}["'']') {
            throw "Potential private content: $path"
        }
        if ($path.EndsWith('.ps1')) {
            if ($bytes[0] -ne 239 -or $bytes[1] -ne 187 -or $bytes[2] -ne 191) { throw "Missing UTF-8 BOM: $path" }
            $tokens = $errors = $null
            [Management.Automation.Language.Parser]::ParseInput($text, [ref]$tokens, [ref]$errors) | Out-Null
            if ($errors.Count) { throw "Invalid PowerShell: $path" }
            $scripts++
        }
        if ($path -ceq "$plugin/desktop/web/qrcode.js") {
            if ((Get-ArchiveEntryHash $entry 4MB) -ne $pinned['qrcode.js']) { throw 'QR asset mismatch' }
        } elseif ($plan.Sources.Contains($path)) {
            $source = [IO.File]::ReadAllText((Join-Path $root $plan.Sources[$path]), $utf8)
            if (-not $text.Replace("`r`n","`n").Equals($source.Replace("`r`n","`n"))) { throw "Source mismatch: $path" }
        } elseif ($path -ceq $manifestPath) {
            # Compare the exact generated JSON; parsing alone would conceal duplicate fields.
            $generated = ($manifest | ConvertTo-Json -Depth 100) + [Environment]::NewLine
            if (-not $text.Replace("`r`n","`n").Equals($generated.Replace("`r`n","`n"))) { throw 'Plugin manifest or version mismatch' }
        } elseif ($path -ceq "$plugin/dependency-hashes.json") {
            $hashes = & "$PSScriptRoot/desktop-dependency-hashes.ps1" -Json $text
        } elseif ($path -ceq "$plugin/licenses/SOURCES.txt") {
            foreach ($component in "Node.js ${trustedVersion}:",'EasyTier 2.6.4','Wintun 0.14.1','qrcode-generator 2.0.4') {
                if (-not $text.Contains($component)) { throw 'Missing or incorrect bundled component notice.' }
            }
        } elseif ($path.StartsWith("$plugin/licenses/") -and ($text.Length -lt 100 -or $text -notmatch '(license|copyright)')) {
            throw "Invalid license notice: $path"
        }
    }
    if ($hashes.Count -ne $plan.Runtime.Count) { throw 'Invalid dependency hash list' }
    foreach ($file in $plan.Runtime) {
        $entry = $zip.GetEntry("$plugin/$file")
        $name = $entry.Name
        $hash = Get-ArchiveEntryHash $entry 160MB
        if ($hash -ne $hashes[$name] -or $hash -ne $pinned[$name]) {
            throw "Dependency hash mismatch: $name"
        }
    }
    Write-Output "Verified desktop $($manifest.version): $($zip.Entries.Count) files, $scripts scripts, $($plan.Runtime.Count) runtime hashes"
} finally { $zip.Dispose() }
