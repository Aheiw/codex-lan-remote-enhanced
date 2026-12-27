#Requires -Version 7.0
param([string]$NodePath, [string]$WorkRoot)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$root = Split-Path -Parent $PSScriptRoot
if (-not $NodePath) { $NodePath = (Get-Command node.exe -CommandType Application).Source }
$NodePath = (Resolve-Path -LiteralPath $NodePath).ProviderPath
if (-not $WorkRoot) { $WorkRoot = Join-Path $root '.local/verification' }
$scratch = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($WorkRoot)
$fixture = Join-Path $scratch ('entry-' + [guid]::NewGuid().ToString('N'))
$scripts = Join-Path $fixture 'scripts'
$verify = Join-Path $scripts 'verify-project.ps1'
$build = Join-Path $scripts 'build-android.ps1'
$cache = Join-Path $fixture 'cache'
$jdk = Join-Path $fixture 'jdk'
$sdk = Join-Path $fixture 'sdk'
$gradle = Join-Path $fixture 'gradle/bin/gradle.bat'
$android = @{JavaPath=$jdk; SdkPath=$sdk; GradlePath=$gradle; GradleUserHome=$cache}
$work = Join-Path $fixture 'scratch space'
$run = @{NodePath=$NodePath; WorkRoot=$work}
$tests = 0
$downloads = 0

function curl.exe { $script:downloads++; throw 'Unexpected Android download.' }
function Invoke-WebRequest { $script:downloads++; throw 'Unexpected desktop download.' }
function Reject([string]$Message, [scriptblock]$Action) {
    try { $null = & $Action }
    catch {
        if (-not $_.Exception.Message.Contains($Message)) { throw }
        $script:tests++
        return
    }
    throw "Expected rejection: $Message"
}
function Fixture-File([string]$Path, [string]$Text = 'fixture') {
    $null = [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($Path))
    [IO.File]::WriteAllText($Path, $Text)
}
try {
    $null = [IO.Directory]::CreateDirectory($scripts)
    foreach ($file in 'verify-project','android-toolchain','build-android','prepare-easytier',
             'build-desktop-plugin','desktop-package-files','desktop-dependency-hashes','archive-integrity') {
        Copy-Item -LiteralPath "$root/scripts/$file.ps1" -Destination $scripts
    }
    Reject 'not supported in Quick' { & $verify -Mode Quick -AllowDownloads }
    Reject 'not supported in Standard' { & $verify -Mode Standard -Baseline HEAD }
    Reject 'not supported in Compatibility' { & $verify -Mode Compatibility -ReleaseDir $fixture }
    Reject 'conflicts' { & $verify -Mode Package -Offline -AllowDownloads }
    Reject 'conflicts' { & $verify -Mode Package -AllowDownloads -ReuseInstalledPlugin $fixture }
    Reject 'must not be blank' { & $verify -Mode Package -ReuseInstalledPlugin '  ' }
    Reject 'ReleaseCheck requires' { & $verify -Mode ReleaseCheck -ReleaseDir $fixture -NodePath $NodePath -ExpectedSignerSha256 ('a' * 64) }
    Reject 'ReleaseCheck requires' { & $verify -Mode ReleaseCheck -ReleaseDir $fixture -NodePath $NodePath -ExpectedSignerSha256 'abc' -ExpectedBuildInfoSha256 ('b' * 64) }
    Reject 'Performance requires' { & $verify -Mode Performance }
    Reject 'Performance requires' { & $verify -Mode Performance -Baseline HEAD }
    Reject 'Performance requires' { & $verify -Mode Performance -Baseline refs/heads/main }
    Reject 'Performance requires' { & $verify -Mode Performance -Baseline 'HEAD..main' }
    Reject 'trusted node.exe' { & $verify -Mode Quick -NodePath "$fixture/missing/node.exe" }
    Reject 'fresh -BuildRoot' { & $build -TestOnly -BuildRoot $fixture }
    Reject 'Missing signing key' { & $build -Offline -SigningKey "$fixture/missing.keystore" }
    Reject 'do not accept signing' { & $build -TestOnly -SigningKey "$fixture/missing.keystore" }
    Reject 'do not accept signing' { & $build -TestOnly -CreateLocalDebugKey }
    if (Test-Path -LiteralPath "$fixture/missing.keystore") { throw 'Missing identity was silently created.' }

    Reject 'Missing JDK 17' { & $verify -Mode Standard @android @run }
    foreach ($file in 'bin/java.exe','bin/javac.exe','bin/keytool.exe') { Fixture-File "$jdk/$file" }
    Fixture-File "$jdk/release" 'JAVA_VERSION="21.0.1"'
    Reject 'Expected JDK 17' { & $verify -Mode Standard @android @run }
    Fixture-File "$jdk/release" 'JAVA_VERSION="17.0.1"'
    Reject 'Missing Android SDK 36' { & $verify -Mode Standard @android @run }
    foreach ($file in 'platforms/android-36/android.jar','build-tools/36.0.0/aapt2.exe','build-tools/36.0.0/apksigner.bat') {
        Fixture-File "$sdk/$file"
    }
    Reject 'Supply an existing Gradle' { & $verify -Mode Compatibility @android @run }
    Fixture-File $gradle '@exit /b 99'
    Reject 'Missing Gradle 9.5.0' { & $verify -Mode Standard @android @run }
    Fixture-File "$fixture/gradle/lib/gradle-launcher-9.5.0.jar"
    Reject 'Offline: missing Gradle dependency cache' { & $verify -Mode Standard @android @run }
    $null = [IO.Directory]::CreateDirectory("$cache/caches/modules-2")
    Reject 'Offline: missing verified native library' { & $verify -Mode Compatibility @android @run }
    Reject 'Offline: missing verified native library' { & $build -TestOnly @android }
    if (Test-Path -LiteralPath "$fixture/.local/native") { throw 'Offline validation initialized the native cache.' }

    # Fail before Git or Node tests. Check both in-process cleanup and the real pwsh -File exit status.
    Fixture-File "$scripts/verify-source.mjs" 'process.exit(29);'
    $location = (Get-Location).Path
    $before = @{}
    foreach ($key in 'TMP','TEMP','CODEX_HOME','CODEX_LAN_DATA_DIR','CODEX_PLUS_STATE_DIR','CODEXX_DB_PATH',
                     'NODE_OPTIONS','NODE_PATH','GIT_NO_LAZY_FETCH','GIT_TERMINAL_PROMPT') {
        $before[$key] = [Environment]::GetEnvironmentVariable($key)
    }
    Reject 'Source, metadata or link check failed' { & $verify -Mode Quick @run }
    if ((Get-Location).Path -cne $location) { throw 'Caller location changed.' }
    foreach ($key in $before.Keys) {
        if ([Environment]::GetEnvironmentVariable($key) -cne $before[$key]) { throw "Caller environment changed: $key" }
    }
    $output = & "$PSHOME/pwsh.exe" -NoProfile -NonInteractive -File $verify -Mode Quick -NodePath $NodePath -WorkRoot $work 2>&1
    if (-not $LASTEXITCODE -or ($output -join ' ') -notmatch 'Source, metadata or link check failed') { throw 'Child failure was not propagated.' }
    $tests++

    Fixture-File "$scripts/verify-source.mjs" 'process.exit(0);'
    Fixture-File "$fixture/plugins/codex-lan-desktop/.codex-plugin/plugin.json" '{"name":"codex-lan-desktop","version":"1.2.3-render.7"}'
    Reject 'Missing qrcode-generator' { & $verify -Mode Package @run }
    Fixture-File "$fixture/node_modules/qrcode-generator/dist/qrcode.js"
    Reject 'Offline: missing desktop dependency' { & $verify -Mode Package -Offline @run }
    Reject 'Offline: missing desktop dependency' { & "$scripts/build-desktop-plugin.ps1" -NodePath $NodePath }
    if ($downloads -or (Test-Path -LiteralPath "$fixture/.local/releases")) { throw 'Offline preflight attempted a download or created an output.' }
    Write-Output "$tests verification entry and offline checks passed."
} finally {
    $actual = (Resolve-Path -LiteralPath $fixture).ProviderPath
    if ([IO.Path]::GetDirectoryName($actual) -ne $scratch.TrimEnd('\','/') -or $actual -ne $fixture) { throw 'Unexpected fixture location.' }
    Remove-Item -LiteralPath $actual -Recurse -Force
}
