#Requires -Version 7.0
param(
    [Parameter(Mandatory)][string]$ZipPath,
    [Parameter(Mandatory)][string]$NodePath,
    [string]$WorkRoot
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$validator = Join-Path $root 'scripts/verify-desktop-package.ps1'
$ZipPath = (Resolve-Path -LiteralPath $ZipPath).ProviderPath
$NodePath = (Resolve-Path -LiteralPath $NodePath).ProviderPath
$null = & $validator -ZipPath $ZipPath -NodePath $NodePath
if (-not $WorkRoot) { $WorkRoot = Join-Path $root '.local/verification' }
$scratch = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($WorkRoot)
$null = [IO.Directory]::CreateDirectory($scratch)
$prefix = 'plugins/codex-lan-desktop'
$hashPath = "$prefix/dependency-hashes.json"
$nodeEntry = "$prefix/runtime/node.exe"
$utf8 = [Text.UTF8Encoding]::new($false)
$checks = 0

function Add-Entry($Archive, [string]$Name, [byte[]]$Bytes, [switch]$Link, [switch]$RealNode) {
    $entry = $Archive.CreateEntry($Name, [IO.Compression.CompressionLevel]::NoCompression)
    if ($Link) { $entry.ExternalAttributes = 0x400 }
    $output = $entry.Open()
    try {
        if ($RealNode) {
            $inputStream = $original.GetEntry($nodeEntry).Open()
            try { $inputStream.CopyTo($output) } finally { $inputStream.Dispose() }
        } else { $output.Write($Bytes, 0, $Bytes.Length) }
    } finally { $output.Dispose() }
}

function Reject-Zip([string]$Case, [string]$Message, [string]$Target, [byte[]]$Replacement, [string]$Extra) {
    $candidate = Join-Path $scratch ("invalid-$([guid]::NewGuid().ToString('N')).zip")
    $stream = [IO.File]::Open($candidate, [IO.FileMode]::CreateNew)
    try {
        $writer = [IO.Compression.ZipArchive]::new($stream, [IO.Compression.ZipArchiveMode]::Create)
        try {
            foreach ($name in $payload.Keys) {
                $bytes = $payload[$name]
                if ($name -ceq $Target) {
                    if ($Case -eq 'missing') { continue }
                    if ($null -ne $Replacement) { $bytes = $Replacement }
                }
                Add-Entry $writer $name $bytes -Link:($name -ceq $Target -and $Case -eq 'link') `
                    -RealNode:($Case -eq 'digest' -and $name -ceq $nodeEntry)
            }
            if ($Extra) { Add-Entry $writer $Extra ([byte[]](1)) }
        } finally { $writer.Dispose(); $stream.Dispose() }
        try { $null = & $validator -ZipPath $candidate -NodePath $NodePath }
        catch {
            if (-not $_.Exception.Message.Contains($Message)) { throw "Unexpected rejection for ${Case}: $($_.Exception.Message)" }
            $script:checks++
            return
        }
        throw "Invalid ZIP accepted: $Case"
    } finally {
        $stream.Dispose()
        Remove-Item -LiteralPath $candidate
    }
}

$original = [IO.Compression.ZipFile]::OpenRead($ZipPath)
try {
    # Text and structure are validated before runtime hashes. Keep those cases small;
    # use the original Node bytes for the specific wrong-declared-digest case.
    $payload = [ordered]@{}
    foreach ($entry in $original.Entries) {
        if ($entry.Name -match '\.(exe|dll)$') { $payload[$entry.FullName] = [byte[]](65); continue }
        $inputStream = $entry.Open()
        $memory = [IO.MemoryStream]::new()
        try { $inputStream.CopyTo($memory); $payload[$entry.FullName] = $memory.ToArray() }
        finally { $inputStream.Dispose(); $memory.Dispose() }
    }
    Reject-Zip 'duplicate' 'Duplicate archive path' -Extra 'README.md'
    Reject-Zip 'case collision' 'Duplicate archive path' -Extra 'readme.md'
    Reject-Zip 'extra' 'Unexpected desktop ZIP entry' -Extra "$prefix/vendor/easytier/Packet.dll"
    Reject-Zip 'missing' 'Missing desktop ZIP entries' 'README.md'
    foreach ($unsafe in '../escape','/absolute','a\b','a//b','a/./b','a/../b','C:/outside','a:alternate','CON.txt','a./b') {
        Reject-Zip $unsafe 'Unsafe archive path' -Extra $unsafe
    }
    Reject-Zip 'link' 'link or non-file' 'README.md'
    Reject-Zip 'empty' 'Invalid entry size' 'README.md' ([byte[]]::new(0))
    Reject-Zip 'encoding' 'Invalid UTF-8' 'README.md' ([byte[]](0xc3,0x28))
    Reject-Zip 'source' 'Source mismatch' 'README.md' ($utf8.GetBytes('unreviewed edit'))
    Reject-Zip 'manifest' 'Plugin manifest or version mismatch' "$prefix/.codex-plugin/plugin.json" ($utf8.GetBytes('{"version":"0"}'))
    Reject-Zip 'BOM' 'Missing UTF-8 BOM' 'install-desktop-plugin.ps1' ($utf8.GetBytes('Write-Output 1'))
    Reject-Zip 'private' 'Potential private content' "$prefix/licenses/SOURCES.txt" ($utf8.GetBytes('-----BEGIN PRIVATE KEY-----'))
    Reject-Zip 'pinned QR' 'QR asset mismatch' "$prefix/desktop/web/qrcode.js" ($utf8.GetBytes('changed'))
    $json = $utf8.GetString($payload[$hashPath]).TrimStart([char]0xfeff)
    $duplicate = $json.Replace('{', ('{"node.exe":"' + ('0' * 64) + '",'))
    Reject-Zip 'duplicate JSON key' 'Invalid dependency hash list' $hashPath ($utf8.GetBytes($duplicate))
    Reject-Zip 'incomplete hashes' 'Invalid dependency hash list' $hashPath ($utf8.GetBytes('{}'))
    $hashes = $json | ConvertFrom-Json -AsHashtable
    $hashes['node.exe'] = '0' * 64
    Reject-Zip 'digest' 'Dependency hash mismatch: node.exe' $hashPath ($utf8.GetBytes(($hashes | ConvertTo-Json)))
    $fakeNode = [IO.MemoryStream]::new([byte[]](65))
    try { $hashes['node.exe'] = (Get-FileHash -InputStream $fakeNode).Hash.ToLowerInvariant() }
    finally { $fakeNode.Dispose() }
    Reject-Zip 'changed runtime and digest' 'Dependency hash mismatch: node.exe' $hashPath ($utf8.GetBytes(($hashes | ConvertTo-Json)))
    Write-Output "Verified desktop ZIP control and $checks negative cases."
} finally { $original.Dispose() }
