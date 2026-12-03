param(
    [string]$SdkPath = $env:ANDROID_HOME,
    [string]$JavaPath = $env:JAVA_HOME,
    [string]$GradlePath,
    [string]$GradleUserHome = $env:GRADLE_USER_HOME,
    [string]$BuildRoot,
    [string]$SigningKey,
    [string]$MavenRepository,
    [string]$NatPierceApk,
    [ValidateSet('arm64-v8a','x86_64')][string]$Abi = 'arm64-v8a',
    [switch]$Offline
)
$ErrorActionPreference = 'Stop'
$taskRoot = Split-Path -Parent $PSScriptRoot
if (-not $SdkPath) { $SdkPath = $env:ANDROID_SDK_ROOT }
if (-not $GradlePath) { $GradlePath = (Get-Command gradle.bat -ErrorAction Stop).Source }
if (-not $JavaPath -or -not (Test-Path -LiteralPath (Join-Path $JavaPath 'bin\java.exe'))) { throw '请用 -JavaPath 指定已有 JDK 17 或更新版本' }
if (-not $SdkPath -or -not (Test-Path -LiteralPath (Join-Path $SdkPath 'platforms\android-36\android.jar'))) { throw '请用 -SdkPath 指定已有 Android SDK（需要 platform 36）' }
if (-not (Test-Path -LiteralPath (Join-Path $SdkPath 'build-tools\36.0.0\aapt2.exe'))) { throw '需要已有 Android build-tools 36.0.0' }
if (-not (Test-Path -LiteralPath $GradlePath)) { throw '请用 -GradlePath 指定已有 Gradle 9.5 的 bin\gradle.bat' }
& (Join-Path $PSScriptRoot 'prepare-easytier.ps1')
if (-not $BuildRoot) { $BuildRoot = Join-Path $taskRoot '.local\android-build' }
if (-not $GradleUserHome) { $GradleUserHome = Join-Path $taskRoot '.local\gradle-home' }
if (-not $SigningKey) { $SigningKey = Join-Path $taskRoot '.local\secrets\android-debug.keystore' }
$BuildRoot = [IO.Path]::GetFullPath($BuildRoot)
New-Item -ItemType Directory -Force -Path $BuildRoot,(Join-Path $BuildRoot 'tmp'),(Join-Path $BuildRoot 'android-user'),(Split-Path -Parent $SigningKey) | Out-Null
if (-not (Test-Path -LiteralPath $SigningKey)) {
    & (Join-Path $JavaPath 'bin\keytool.exe') -genkeypair -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=Codex LAN Enhanced Local Build' -keystore $SigningKey -storepass android -keypass android -noprompt
    if ($LASTEXITCODE -ne 0) { throw '无法创建本地构建签名' }
}
$env:JAVA_HOME = $JavaPath
$env:ANDROID_HOME = $SdkPath
$env:ANDROID_SDK_ROOT = $SdkPath
$env:ANDROID_USER_HOME = Join-Path $BuildRoot 'android-user'
Remove-Item Env:ANDROID_PREFS_ROOT -ErrorAction SilentlyContinue
$env:GRADLE_USER_HOME = $GradleUserHome
$env:PATH = $env:PATH.Replace('"','')
$env:TEMP = Join-Path $BuildRoot 'tmp'
$env:TMP = $env:TEMP
$taskTmpJava = $env:TEMP.Replace('\','/')
$taskArgs = @('-p',(Join-Path $taskRoot 'android'),'--project-cache-dir',(Join-Path $BuildRoot 'project-cache'),'--no-daemon','--max-workers=2','--console=plain',
    ('-Dorg.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8 -Djava.io.tmpdir=' + $taskTmpJava),
    ('-PcodexRootBuildDir=' + (Join-Path $BuildRoot 'root').Replace('\','/')),
    ('-PcodexBuildDir=' + (Join-Path $BuildRoot 'app').Replace('\','/')),
    ('-PcodexSigningKey=' + [IO.Path]::GetFullPath($SigningKey).Replace('\','/')),
    ('-PcodexTestAbi=' + $Abi),
    ('-Pandroid.aapt2FromMavenOverride=' + (Join-Path $SdkPath 'build-tools\36.0.0\aapt2.exe').Replace('\','/')))
if ($Offline) { $taskArgs += '--offline' }
if ($NatPierceApk) {
    if (-not (Test-Path -LiteralPath $NatPierceApk -PathType Leaf)) { throw '请用 -NatPierceApk 指定已下载的皎月连官方 v1.06 APK' }
    if ((Get-FileHash -LiteralPath $NatPierceApk -Algorithm SHA256).Hash -ne 'CB59EE0A67E1866CE4C2F09559AF1AFDA7848754363F7131FE3650DF4AC6FF39') { throw '皎月连 APK 不符合已核验的官方 v1.06 哈希' }
    $taskArgs += ('-PcodexNatPierceApk=' + [IO.Path]::GetFullPath($NatPierceApk).Replace('\','/'))
}
if ($MavenRepository) {
    $taskInit = Join-Path $BuildRoot 'reuse-repository.init.gradle'
    $taskRepositoryUri = ([Uri]([IO.Path]::GetFullPath($MavenRepository) + '\')).AbsoluteUri.Replace("'","%27")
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
$taskArgs += @('testDebugUnitTest','assembleDebug')
# Recreate the archive when switching full/light variants. Incremental ZIP updates
# can leave removed asset bytes in unused regions even when no ZIP entry remains.
$taskPreviousApk = Join-Path $BuildRoot 'app\outputs\apk\debug\app-debug.apk'
if (Test-Path -LiteralPath $taskPreviousApk -PathType Leaf) { Remove-Item -LiteralPath $taskPreviousApk -Force }
& $GradlePath @taskArgs
if ($LASTEXITCODE -ne 0) { throw 'Android 测试或构建失败' }
$taskOutput = Join-Path $taskRoot '.local\releases'
New-Item -ItemType Directory -Force -Path $taskOutput | Out-Null
$taskAppGradle = [IO.File]::ReadAllText((Join-Path $taskRoot 'android\app\build.gradle'))
$taskVersion = [regex]::Match($taskAppGradle, "versionName\s+'([0-9A-Za-z.-]+)'").Groups[1].Value
if (-not $taskVersion) { throw '无法读取 Android 版本号' }
$taskVariant = if ($NatPierceApk) { '-full' } else { '' }
$taskArchitecture = if ($Abi -eq 'arm64-v8a') { 'arm64' } else { $Abi }
$taskApk = Join-Path $taskOutput ('Codex-LAN-Enhanced-' + $taskVersion + $taskVariant + '-' + $taskArchitecture + '.apk')
Copy-Item -LiteralPath (Join-Path $BuildRoot 'app\outputs\apk\debug\app-debug.apk') -Destination $taskApk -Force
Write-Output $taskApk
