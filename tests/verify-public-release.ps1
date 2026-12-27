#Requires -Version 7.0
param([string]$SdkPath = $env:ANDROID_HOME, [string]$WorkRoot)
$ErrorActionPreference = 'Stop'
if (-not $SdkPath) { $SdkPath = $env:ANDROID_SDK_ROOT }
$aapt = Join-Path $SdkPath 'build-tools/36.0.0/aapt2.exe'
$root = Split-Path -Parent $PSScriptRoot
if (-not $WorkRoot) { $WorkRoot = Join-Path $root '.local' }
$scratch = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath((Join-Path $WorkRoot 'release-check-tests'))
$fixture = Join-Path $scratch ([guid]::NewGuid().ToString('N'))
$out = Join-Path $fixture 'staged release'
$mockSdk = Join-Path $fixture 'sdk'
$tools = Join-Path $mockSdk 'build-tools/36.0.0'
$apk = Join-Path $out 'Codex-LAN-Enhanced-1.2.3-render.11-arm64.apk'
$zip = Join-Path $out 'codex-lan-desktop-1.2.3-render.12.zip'
$signer = 'a' * 64
$commit = 'b' * 40
$tests = 0

# No Git mutations, real packages or signing keys. Only the unsigned rejection uses real apksigner.
function git {
    Set-Variable -Name LASTEXITCODE -Value 0 -Scope 1
    if ($args -contains 'rev-parse') { return $commit }
    if ($args -notcontains 'status') { throw 'Unexpected Git operation.' }
    if ($dirtyTree) { ' M file' }
}
function Make-Apk([string]$Pin = '', [string]$Extra = '', [int]$Code = 42,
                  [string]$AppId = 'dev.codexlan.remote.render', [string]$Version = '1.2.3-render.11',
                  [switch]$NoDex, [switch]$NestedZip) {
    Set-Content -LiteralPath "$fixture/res/values/strings.xml" -Value "<resources><string name='live_sync_certificate'>$Pin</string></resources>"
    Set-Content -LiteralPath "$fixture/AndroidManifest.xml" -Value "<manifest xmlns:android='http://schemas.android.com/apk/res/android' package='$AppId' android:versionCode='$Code' android:versionName='$Version'><application/></manifest>"
    & $aapt compile --dir "$fixture/res" -o "$fixture/res.zip"
    if ($LASTEXITCODE) { throw 'Fixture resource compilation failed.' }
    & $aapt link -o $apk --manifest "$fixture/AndroidManifest.xml" -I "$SdkPath/platforms/android-36/android.jar" "$fixture/res.zip"
    if ($LASTEXITCODE) { throw 'Fixture APK generation failed.' }
    $archive = [IO.Compression.ZipFile]::Open($apk, [IO.Compression.ZipArchiveMode]::Update)
    try {
        $names = @('lib/arm64-v8a/libeasytier_android_jni.so', 'lib/arm64-v8a/libeasytier_ffi.so')
        if (-not $NoDex) { $names += 'classes.dex' }
        if ($Extra) { $names += $Extra }
        foreach ($name in $names) {
            $stream = $archive.CreateEntry($name).Open()
            try {
                if ($NestedZip -and $name -eq $Extra) { $stream.Write([byte[]](80,75,3,4),0,4) }
                else { $stream.WriteByte(1) }
            } finally { $stream.Dispose() }
        }
    } finally { $archive.Dispose() }
    $apkHash = (Get-FileHash -LiteralPath $apk).Hash.ToLowerInvariant()
    $zipHash = (Get-FileHash -LiteralPath $zip).Hash.ToLowerInvariant()
    Set-Content -LiteralPath "$out/SHA256SUMS.txt" -Value @("$apkHash  $(Split-Path $apk -Leaf)", "$zipHash  $(Split-Path $zip -Leaf)")
    Set-Content -LiteralPath "$out/build-info.txt" -Value @("source_sha=$commit", 'package=dev.codexlan.remote.render',
        'version_code=42', 'version_name=1.2.3-render.11', "apk_sha256=$apkHash", "desktop_sha256=$zipHash")
}
function Check([string]$Failure = '', [string]$Sdk = $mockSdk, [string]$Expected = $signer,
               [string]$Record = (Get-FileHash -LiteralPath "$out/build-info.txt").Hash) {
    try {
        $result = & "$fixture/scripts/verify-public-release.ps1" -ReleaseDir $out -SdkPath $Sdk -ExpectedSignerSha256 $Expected `
            -ExpectedBuildInfoSha256 $Record -NodePath "$fixture/mock-node.exe"
    } catch {
        if (-not $Failure -or $_.Exception.Message -notlike "*$Failure*") { throw }
        $script:tests++
        return
    }
    if ($Failure -or $result -notcontains 'ZIP verified') { throw "Release check did not enforce expected result: $Failure" }
    $script:tests++
}
try {
    foreach ($dir in @($out,$tools,"$fixture/scripts","$fixture/res/values","$fixture/android/app","$fixture/plugins/codex-lan-desktop/.codex-plugin")) {
        $null = [IO.Directory]::CreateDirectory($dir)
    }
    Copy-Item -LiteralPath "$root/scripts/verify-public-release.ps1","$root/scripts/archive-integrity.ps1" -Destination "$fixture/scripts"
    Copy-Item -LiteralPath $aapt -Destination $tools
    Set-Content -LiteralPath "$fixture/android/app/build.gradle" -Value "versionCode 42`nversionName '1.2.3-render.11'"
    Set-Content -LiteralPath "$fixture/plugins/codex-lan-desktop/.codex-plugin/plugin.json" -Value '{"version":"1.2.3-render.12"}'
    Set-Content -LiteralPath "$fixture/scripts/verify-desktop-package.ps1" -Value @'
param($ZipPath,$NodePath)
if ((Get-Content -LiteralPath $ZipPath) -ne "fixture") { throw "Invalid ZIP" }
if ($changeZip) { Add-Content -LiteralPath $ZipPath -Value 'changed' }
"ZIP verified"
'@
    Set-Content -LiteralPath "$tools/apksigner.bat" -Encoding ascii -Value "@echo Signer #1 certificate SHA-256 digest: $signer"
    Set-Content -LiteralPath $zip -Value 'fixture'
    $dirtyTree = $false
    $changeZip = $false
    Make-Apk
    Check
    Check 'Untrusted build-info' -Record ('0' * 64)
    $dirtyTree = $true
    Check 'clean source checkout'
    $dirtyTree = $false
    $commit = 'c' * 40
    Check 'build-info.txt does not match'
    $commit = 'b' * 40
    $changeZip = $true
    Check 'Release inputs changed'
    $changeZip = $false
    Check 'SHA256SUMS.txt must contain'
    Set-Content -LiteralPath $zip -Value 'fixture'
    Check 'exactly one signer' -Expected ('c' * 64)
    Add-Content -LiteralPath "$tools/apksigner.bat" -Encoding ascii -Value "@echo Signer #2 certificate SHA-256 digest: $signer"
    Check 'exactly one signer'
    Set-Content -LiteralPath "$tools/apksigner.bat" -Encoding ascii -Value @("@echo Signer #1 certificate SHA-256 digest: $signer",'@exit /b 1')
    Check 'APK signature verification failed'
    Set-Content -LiteralPath "$tools/apksigner.bat" -Encoding ascii -Value "@echo Signer #1 certificate SHA-256 digest: $signer"
    Add-Content -LiteralPath "$out/build-info.txt" -Value "source_sha=$commit"
    Check 'build-info.txt does not match'
    Add-Content -LiteralPath "$out/SHA256SUMS.txt" -Value "extra"
    Check 'SHA256SUMS.txt must contain'
    Set-Content -LiteralPath "$out/private-full.apk" -Value 'unexpected'
    Check 'Expected only'
    Remove-Item -LiteralPath "$out/private-full.apk"
    Make-Apk -Extra 'assets/natpierce/official-v1.06.apk'
    Check 'private material'
    Make-Apk -Extra 'assets/hidden.bin' -NestedZip
    Check 'nested ZIP asset'
    Make-Apk -Extra 'assets/secrets/config.local.json'
    Check 'private material'
    Make-Apk -Extra 'assets/../outside'
    Check 'Unsafe archive path'
    Make-Apk -Extra 'classes.dex'
    Check 'Duplicate archive path'
    Make-Apk -Extra 'lib/x86_64/other.so'
    Check 'ARM64-only'
    Make-Apk -NoDex
    Check 'Missing or empty required APK entry'
    Make-Apk -Pin ('d' * 64)
    Check 'empty LiveSync'
    Make-Apk -Code 43
    Check 'APK identity'
    Make-Apk -AppId 'dev.codexlan.remote.render.preview'
    Check 'APK identity'
    Make-Apk -Version '1.2.3-render.10'
    Check 'APK identity'
    Make-Apk
    Check 'APK signature verification failed' -Sdk $SdkPath
    Check
    Write-Output "$tests synthetic public-release checks passed."
} finally {
    $actual = (Resolve-Path -LiteralPath $fixture).ProviderPath
    if ([IO.Path]::GetDirectoryName($actual) -ne $scratch -or $actual -ne $fixture) { throw 'Unexpected fixture location.' }
    Remove-Item -LiteralPath $actual -Recurse -Force
}
