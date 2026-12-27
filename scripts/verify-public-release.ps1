#Requires -Version 7.0
param(
    [Parameter(Mandatory)][string]$ReleaseDir,
    [Parameter(Mandatory)][ValidatePattern('\A[0-9a-fA-F]{64}\z')][string]$ExpectedSignerSha256,
    [Parameter(Mandatory)][ValidatePattern('\A[0-9a-fA-F]{64}\z')][string]$ExpectedBuildInfoSha256,
    [Parameter(Mandatory)][string]$NodePath,
    [string]$SdkPath = $env:ANDROID_HOME
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
. "$PSScriptRoot/archive-integrity.ps1"
$root = Split-Path -Parent $PSScriptRoot
if (-not $SdkPath) { $SdkPath = $env:ANDROID_SDK_ROOT }
if (-not $SdkPath) { throw 'Supply -SdkPath for Android build-tools 36.0.0.' }
$tools = Join-Path $SdkPath 'build-tools/36.0.0'
foreach ($tool in 'aapt2.exe','apksigner.bat') {
    if (-not (Test-Path -LiteralPath (Join-Path $tools $tool) -PathType Leaf)) { throw "Missing release tool: $tool" }
}
function Get-CleanCommit {
    $sha = & git --no-optional-locks -C $root rev-parse --verify 'HEAD^{commit}'
    if ($LASTEXITCODE -ne 0 -or $sha -isnot [string] -or $sha -cnotmatch '\A[0-9a-f]{40}\z') { throw 'Cannot identify the source commit.' }
    $dirty = & git --no-optional-locks -C $root status --porcelain=v1 --untracked-files=all --ignore-submodules=none
    if ($LASTEXITCODE -ne 0 -or $dirty) { throw 'Release verification requires a clean source checkout.' }
    return $sha
}
$head = Get-CleanCommit

$gradle = Get-Content -LiteralPath "$root/android/app/build.gradle" -Raw
$versions = [regex]::Matches($gradle, "(?m)^\s*versionName\s+'([^']+)'\s*$")
$codes = [regex]::Matches($gradle, '(?m)^\s*versionCode\s+([1-9][0-9]*)\s*$')
if ($versions.Count -ne 1 -or $codes.Count -ne 1) { throw 'Missing or ambiguous Android identity in source.' }
$android = $versions[0].Groups[1].Value
$code = $codes[0].Groups[1].Value
$desktop = (Get-Content -LiteralPath "$root/plugins/codex-lan-desktop/.codex-plugin/plugin.json" -Raw | ConvertFrom-Json).version
$versionFormat = '\A[0-9]+\.[0-9]+\.[0-9]+-render\.[0-9]+\z'
if (-not $code -or $android -cnotmatch $versionFormat -or $desktop -cnotmatch $versionFormat) {
    throw 'Invalid Android or desktop version in source.'
}

$dir = Get-Item -LiteralPath $ReleaseDir -Force
$apkName = "Codex-LAN-Enhanced-$android-arm64.apk"
$zipName = "codex-lan-desktop-$desktop.zip"
$allowed = @($apkName, $zipName, 'SHA256SUMS.txt', 'build-info.txt')
function Assert-ReleaseDirectory {
    if (-not $dir.PSIsContainer -or $dir.LinkType -or ($dir.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw 'Expected a real release directory.'
    }
    $files = @(Get-ChildItem -LiteralPath $dir.FullName -Force)
    if ($files.Count -ne $allowed.Count -or ($files | Where-Object {
        $_.PSIsContainer -or $_.LinkType -or ($_.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
        $_.Length -eq 0 -or $_.Name -cnotin $allowed -or $_.Length -gt 512MB -or
        ($_.Extension -eq '.txt' -and $_.Length -gt 4KB)
    })) { throw 'Expected only a public ARM64 APK, desktop ZIP, SHA256SUMS.txt and build-info.txt.' }
}
Assert-ReleaseDirectory
$apk = Join-Path $dir.FullName $apkName
$zip = Join-Path $dir.FullName $zipName
$infoPath = Join-Path $dir.FullName 'build-info.txt'
$sumsPath = Join-Path $dir.FullName 'SHA256SUMS.txt'
if ((Get-FileHash -LiteralPath $infoPath).Hash -ne $ExpectedBuildInfoSha256) {
    throw 'Untrusted build-info.txt: expected an independent build record digest.'
}
$apkHash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
$zipHash = (Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash.ToLowerInvariant()
$sumsHash = (Get-FileHash -LiteralPath $sumsPath).Hash
$sums = [IO.File]::ReadAllLines($sumsPath)
if ($sums.Count -ne 2 -or -not $sums.Contains("$apkHash  $apkName") -or -not $sums.Contains("$zipHash  $zipName")) {
    throw 'SHA256SUMS.txt must contain exactly the two public sha256sum records.'
}
$package = 'dev.codexlan.remote.render'
$expected = @("source_sha=$head", "package=$package", "version_code=$code", "version_name=$android",
              "apk_sha256=$apkHash", "desktop_sha256=$zipHash")
$info = [IO.File]::ReadAllLines($infoPath)
if ($info.Count -ne $expected.Count -or ($expected | Where-Object { -not $info.Contains($_) })) {
    throw 'build-info.txt does not match the source commit, Android identity and both artifact hashes.'
}

$archive = [IO.Compression.ZipFile]::OpenRead($apk)
try {
    $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    foreach ($entry in $archive.Entries) {
        Assert-ArchiveEntry $entry $seen
        $path = $entry.FullName
        if ($path -match '^assets/natpierce(?:/|$)|(?:^|/)(?:\.local|secrets|\.env(?:\..*)?)(?:/|$)|\.(?:apk|apks|jks|keystore|pfx|p12|key|pem|crt|local\.json)$') {
            throw 'APK contains private material or a bundled APK.'
        }
        if ($path -match '^lib/' -and $path -cnotmatch '^lib/arm64-v8a/[^/]+\.so$') { throw 'Expected an ARM64-only APK with EasyTier.' }
        if ($path -match '^assets/') {
            $stream = $entry.Open()
            try {
                if ($stream.ReadByte() -eq 80 -and $stream.ReadByte() -eq 75 -and
                    $stream.ReadByte() -eq 3 -and $stream.ReadByte() -eq 4) { throw 'APK contains a nested ZIP asset.' }
            } finally { $stream.Dispose() }
        }
    }
    foreach ($required in 'AndroidManifest.xml','resources.arsc','classes.dex',
             'lib/arm64-v8a/libeasytier_android_jni.so','lib/arm64-v8a/libeasytier_ffi.so') {
        $entry = $archive.GetEntry($required)
        if (-not $entry -or $entry.Length -le 0) { throw "Missing or empty required APK entry: $required" }
    }
} finally { $archive.Dispose() }

$aapt = Join-Path $tools 'aapt2.exe'
$badging = & $aapt dump badging $apk
$identity = "package: name='$package' versionCode='$code' versionName='$android'"
$packages = @($badging | Where-Object { $_ -cmatch '^package:' })
if ($LASTEXITCODE -ne 0 -or $packages.Count -ne 1 -or $packages[0] -cnotmatch ('^' + [regex]::Escape($identity) + '(\s|$)')) {
    throw 'APK identity does not match the Android build.'
}
# Require one default empty string and no other configuration for this resource.
$resources = (& $aapt dump resources $apk) -join "`n"
$pin = [regex]::Matches($resources, '(?m)^\s*resource \S+ string/live_sync_certificate\b[^\n]*\n')
if ($LASTEXITCODE -ne 0 -or $pin.Count -ne 1 -or
    $resources.Substring($pin[0].Index + $pin[0].Length) -cnotmatch '^\s*\(\) ""\s*(?:resource |type |Package |\z)') {
    throw 'Cannot confirm an empty LiveSync certificate in the public APK.'
}
$certs = & (Join-Path $tools 'apksigner.bat') verify --print-certs $apk 2>&1
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
$digests = @($certs | Where-Object { $_ -match '^\s*Signer #\d+ certificate SHA-256 digest:' })
if ($digests.Count -ne 1 -or $digests[0] -notmatch "^Signer #1 certificate SHA-256 digest: $ExpectedSignerSha256$") {
    throw 'Expected exactly one signer matching the independently verified installed APK certificate.'
}
& "$PSScriptRoot/verify-desktop-package.ps1" -ZipPath $zip -NodePath $NodePath
Assert-ReleaseDirectory
if ((Get-CleanCommit) -cne $head -or (Get-FileHash -LiteralPath $apk).Hash -ne $apkHash -or
    (Get-FileHash -LiteralPath $zip).Hash -ne $zipHash -or (Get-FileHash -LiteralPath $infoPath).Hash -ne $ExpectedBuildInfoSha256 -or
    (Get-FileHash -LiteralPath $sumsPath).Hash -ne $sumsHash) { throw 'Release inputs changed during verification.' }
Write-Output "Public release checks passed: $head, Android $android ($code), desktop $desktop. No publication performed."
