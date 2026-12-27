param(
    [string]$SdkPath = $env:ANDROID_HOME,
    [string]$JavaPath = $env:JAVA_HOME,
    [string]$GradlePath,
    [string]$GradleUserHome = $env:GRADLE_USER_HOME,
    [ValidatePattern('\A[1-9]\d*[mMgG]\z')][string]$GradleMaxHeap = '2048m',
    [string]$BuildRoot,
    [string]$SigningKey,
    [switch]$CreateLocalDebugKey,
    [string]$MavenRepository,
    [string]$NatPierceApk,
    [string]$LiveSyncCertificate,
    [ValidatePattern('^\.[A-Za-z0-9]+(?:\.[A-Za-z0-9]+)*$')][string]$ApplicationIdSuffix = '.render',
    [ValidateSet('arm64-v8a','x86_64')][string]$Abi = 'arm64-v8a',
    [switch]$Offline,
    [switch]$Compatibility,
    [switch]$TestOnly
)
$ErrorActionPreference = 'Stop'
$taskRoot = Split-Path -Parent $PSScriptRoot
foreach ($key in $PSBoundParameters.Keys) {
    if ($PSBoundParameters[$key] -is [string] -and [string]::IsNullOrWhiteSpace($PSBoundParameters[$key])) {
        throw "-$key must not be blank."
    }
}
if ($Compatibility -and -not $TestOnly) { throw '-Compatibility requires -TestOnly.' }
if ($TestOnly) {
    if ($SigningKey -or $CreateLocalDebugKey -or $NatPierceApk -or $LiveSyncCertificate) {
        throw 'Tests do not accept signing or private build inputs.'
    }
    $Offline = $true
}
if ($CreateLocalDebugKey -and ($TestOnly -or $SigningKey)) {
    throw '-CreateLocalDebugKey is only for the first local build using the default debug key path.'
}
function Select-DefaultBuildRoot {
    $configured = if ($env:CODEX_LAN_BUILD_ROOT) {
        $env:CODEX_LAN_BUILD_ROOT
    } elseif ($GradleUserHome) {
        Join-Path $GradleUserHome 'codex-lan-builds'
    } else {
        $null
    }
    if ($configured) {
        $resolved = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($configured)
        New-Item -ItemType Directory -Force -Path $resolved | Out-Null
        return Join-Path $resolved ('android-' + [guid]::NewGuid().ToString('N'))
    }
    $parent = Join-Path $taskRoot '.local'
    foreach ($candidate in @($parent)) {
        $probe = $null
        try {
            $resolved = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($candidate)
            $probe = Join-Path $resolved ('.codex-lan-write-probe-' + [guid]::NewGuid().ToString('N'))
            New-Item -ItemType Directory -Force -Path (Join-Path $probe 'project-cache\9.5.0\fileHashes') | Out-Null
            Remove-Item -LiteralPath $probe -Recurse -Force
            return Join-Path $resolved ('android-' + [guid]::NewGuid().ToString('N'))
        } catch {
            if ($probe -and (Test-Path -LiteralPath $probe)) {
                Remove-Item -LiteralPath $probe -Recurse -Force -ErrorAction SilentlyContinue
            }
        }
    }
    throw 'No writable default Android BuildRoot. Supply an explicit -BuildRoot.'
}
if (-not $BuildRoot) { $BuildRoot = Select-DefaultBuildRoot }
$BuildRoot = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($BuildRoot)
if (Test-Path -LiteralPath $BuildRoot) { throw 'Choose a fresh -BuildRoot. Existing build directories are never reused.' }
if ($TestOnly) {
    $SigningKey = Join-Path $BuildRoot 'unused.keystore'
} else {
    if (-not $SigningKey) { $SigningKey = Join-Path $taskRoot '.local\secrets\android-debug.keystore' }
    $SigningKey = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($SigningKey)
    if ($CreateLocalDebugKey -and (Test-Path -LiteralPath $SigningKey)) { throw 'Local debug identity already exists. Refusing key creation.' }
    if (-not $CreateLocalDebugKey -and -not (Test-Path -LiteralPath $SigningKey -PathType Leaf)) {
        throw 'Missing signing key. Stop the upgrade; supply the existing -SigningKey. Only a first local build may use -CreateLocalDebugKey.'
    }
}
if (-not $SdkPath) { $SdkPath = $env:ANDROID_SDK_ROOT }
$tools = & "$PSScriptRoot/android-toolchain.ps1" -JavaPath $JavaPath -SdkPath $SdkPath -GradlePath $GradlePath `
    -GradleUserHome $GradleUserHome -Offline:$Offline -MavenRepository $MavenRepository
$JavaPath = $tools.JavaPath
$SdkPath = $tools.SdkPath
$GradlePath = $tools.GradlePath
$GradleUserHome = $tools.GradleUserHome
& (Join-Path $PSScriptRoot 'prepare-easytier.ps1') -Offline:$Offline
New-Item -ItemType Directory -Path $BuildRoot | Out-Null
$taskDirectories = @((Join-Path $BuildRoot 'tmp'),(Join-Path $BuildRoot 'android-user'))
if ($CreateLocalDebugKey) { $taskDirectories += (Split-Path -Parent $SigningKey) }
New-Item -ItemType Directory -Force -Path $taskDirectories | Out-Null
if ($CreateLocalDebugKey -and -not (Test-Path -LiteralPath $SigningKey)) {
    & (Join-Path $JavaPath 'bin\keytool.exe') -genkeypair -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=Codex LAN Enhanced Local Build' -keystore $SigningKey -storepass android -keypass android -noprompt
    if ($LASTEXITCODE -ne 0) { throw '无法创建本地构建签名' }
}
$taskTmp = Join-Path $BuildRoot 'tmp'
$taskTmpJava = $taskTmp.Replace('\','/')
$taskMaxHeap = $GradleMaxHeap
$taskGcOption = ''
$taskWorkers = '--max-workers=2'
if ($TestOnly) {
    if (-not $PSBoundParameters.ContainsKey('GradleMaxHeap')) { $taskMaxHeap = '768m' }
    $taskGcOption = ' -XX:+UseSerialGC'
    $taskWorkers = '--max-workers=1'
}
$taskArgs = @('-p',(Join-Path $taskRoot 'android'),'--project-cache-dir',(Join-Path $BuildRoot 'project-cache'),'--no-daemon',$taskWorkers,'--console=plain',
    ('-Dorg.gradle.jvmargs=-Xmx' + $taskMaxHeap + $taskGcOption + ' -Dfile.encoding=UTF-8'),
    ('-Djava.io.tmpdir=' + $taskTmpJava),
    ('-PcodexRootBuildDir=' + (Join-Path $BuildRoot 'root').Replace('\','/')),
    ('-PcodexBuildDir=' + (Join-Path $BuildRoot 'app').Replace('\','/')),
    ('-PcodexSigningKey=' + [IO.Path]::GetFullPath($SigningKey).Replace('\','/')),
    ('-PcodexApplicationIdSuffix=' + $ApplicationIdSuffix),
    ('-PcodexTestAbi=' + $Abi),
    ('-Pandroid.aapt2FromMavenOverride=' + (Join-Path $SdkPath 'build-tools\36.0.0\aapt2.exe').Replace('\','/')))
if ($Offline) {
    $taskArgs += @('--offline', '-Porg.gradle.java.installations.auto-download=false', '-Pandroid.builder.sdkDownload=false')
}
if ($LiveSyncCertificate) {
    $certificate = [Security.Cryptography.X509Certificates.X509Certificate2]::new(
        [IO.File]::ReadAllBytes((Resolve-Path -LiteralPath $LiveSyncCertificate).Path))
    $hasher = [Security.Cryptography.SHA256]::Create()
    try {
        $syncPin = ([BitConverter]::ToString($hasher.ComputeHash($certificate.RawData))).Replace('-', '').ToLowerInvariant()
        $taskArgs += "-PliveSyncCertificate=$syncPin"
    } finally {
        $certificate.Dispose()
        $hasher.Dispose()
    }
}
if ($NatPierceApk) {
    if (-not (Test-Path -LiteralPath $NatPierceApk -PathType Leaf)) { throw '请用 -NatPierceApk 指定已下载的皎月连官方 v1.06 APK' }
    if ((Get-FileHash -LiteralPath $NatPierceApk -Algorithm SHA256).Hash -ne 'CB59EE0A67E1866CE4C2F09559AF1AFDA7848754363F7131FE3650DF4AC6FF39') { throw '皎月连 APK 不符合已核验的官方 v1.06 哈希' }
    $taskArgs += ('-PcodexNatPierceApk=' + (Resolve-Path -LiteralPath $NatPierceApk).ProviderPath.Replace('\','/'))
}
if ($MavenRepository) {
    $taskInit = Join-Path $BuildRoot 'reuse-repository.init.gradle'
    $taskRepositoryUri = ([Uri]((Resolve-Path -LiteralPath $MavenRepository).ProviderPath + '\')).AbsoluteUri.Replace("'","%27")
    $taskInitText = @"
settingsEvaluated { settings ->
    settings.pluginManagement.resolutionStrategy.eachPlugin {
        if (requested.id.id == 'com.android.application' && requested.version != null) useModule('com.android.tools.build:gradle:' + requested.version)
    }
    settings.pluginManagement.repositories.maven { url = uri('$taskRepositoryUri') }
    settings.dependencyResolutionManagement.repositories.maven { url = uri('$taskRepositoryUri') }
}
"@
    [IO.File]::WriteAllText($taskInit,$taskInitText,[Text.UTF8Encoding]::new($false))
    $taskArgs += @('-I',$taskInit)
}
# A shared Gradle home may supply private properties even when the caller did not.
$guard = Join-Path $BuildRoot 'check-variant.init.gradle'
$allowCore = ([bool]$NatPierceApk).ToString().ToLowerInvariant()
$allowPin = ([bool]$LiveSyncCertificate).ToString().ToLowerInvariant()
$guardText = @"
beforeProject { project ->
    if (project.path == ':app') {
        if (project.providers.gradleProperty('codexNatPierceApk').isPresent() != $allowCore ||
            project.providers.gradleProperty('liveSyncCertificate').isPresent() != $allowPin)
            throw new GradleException('Unexpected private Android variant properties')
    }
}
"@
[IO.File]::WriteAllText($guard, $guardText)
$taskArgs += @('--init-script', $guard)
if ($TestOnly) { $taskArgs += 'testDebugUnitTest' } else { $taskArgs += @('testDebugUnitTest','assembleDebug') }
if ($Compatibility) {
    foreach ($suite in 'ConnectionRecovery','LanRecovery','SessionRetryBoundary','MobileState','ReplyAppend','RemoteApiUploadIntegration','UploadDiagnostics') {
        $taskArgs += @('--tests',"dev.codexlan.remote.${suite}Test")
    }
}
$taskPreviousApk = Join-Path $BuildRoot 'app\outputs\apk\debug\app-debug.apk'
$vars = @{
    JAVA_HOME=$JavaPath; ANDROID_HOME=$SdkPath; ANDROID_SDK_ROOT=$SdkPath
    ANDROID_USER_HOME=(Join-Path $BuildRoot 'android-user'); ANDROID_PREFS_ROOT=$null
    GRADLE_USER_HOME=$GradleUserHome; PATH=$env:PATH.Replace('"',''); TEMP=$taskTmp; TMP=$taskTmp
}
$saved = @{}
try {
    foreach ($name in $vars.Keys) {
        $saved[$name] = [Environment]::GetEnvironmentVariable($name)
        if ($null -eq $vars[$name]) { Remove-Item -LiteralPath "Env:$name" -ErrorAction SilentlyContinue }
        else { [Environment]::SetEnvironmentVariable($name, $vars[$name]) }
    }
    if (-not $TestOnly -and -not (Test-Path -LiteralPath $SigningKey -PathType Leaf)) { throw 'Missing signing key before Gradle.' }
    & $GradlePath @taskArgs
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed (exit $LASTEXITCODE, offline=$Offline). Check dependency resolution before attributing a test failure." }
} finally {
    foreach ($name in $saved.Keys) {
        if ($null -eq $saved[$name]) { Remove-Item -LiteralPath "Env:$name" -ErrorAction SilentlyContinue }
        else { [Environment]::SetEnvironmentVariable($name, $saved[$name]) }
    }
}
if ($TestOnly) {
    Write-Output 'Android 单元测试通过（未读取签名密钥，未构建 APK）'
    return
}
$taskOutput = Join-Path $taskRoot ('.local\releases\android-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $taskOutput | Out-Null
$taskAppGradle = [IO.File]::ReadAllText((Join-Path $taskRoot 'android\app\build.gradle'))
$taskVersion = [regex]::Match($taskAppGradle, "versionName\s+'([0-9A-Za-z.-]+)'").Groups[1].Value
if (-not $taskVersion) { throw '无法读取 Android 版本号' }
$taskVariant = if ($NatPierceApk) { '-full' } else { '' }
if ($LiveSyncCertificate) {
    $resources = & (Join-Path $SdkPath 'build-tools\36.0.0\aapt2.exe') dump resources $taskPreviousApk
    if ($LASTEXITCODE -ne 0 -or ($resources -join "`n") -notmatch ('string/live_sync_certificate\s*\(\) "' + $syncPin + '"')) {
        throw 'APK 未包含指定的 LiveSync 证书指纹'
    }
    $taskVariant += '-livesync'
}
$taskArchitecture = if ($Abi -eq 'arm64-v8a') { 'arm64' } else { $Abi }
$taskTestVariant = switch ($ApplicationIdSuffix) {
    '.render' { '' }
    '.render.uploaddiagtest' { '-uploaddiagtest' }
    default { '-emutest' }
}
$taskApk = Join-Path $taskOutput ('Codex-LAN-Enhanced-' + $taskVersion + $taskVariant + '-' + $taskArchitecture + $taskTestVariant + '.apk')
[IO.File]::Copy($taskPreviousApk, $taskApk, $false)
Write-Output $taskApk
