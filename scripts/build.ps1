$ErrorActionPreference = 'Stop'
# ASCII-only: Windows PowerShell 5.1 otherwise misreads UTF-8 comments.
$ProjRoot = (Get-Location).Path
if (-not (Test-Path -LiteralPath (Join-Path $ProjRoot 'androidApp\app\build.gradle.kts'))) {
    throw 'Run this script from the independent project root.'
}
$Android = 'C:\Users\mrfz\.workbuddy\binaries\android'
$Project = Join-Path $ProjRoot 'androidApp'
$env:JAVA_HOME = Join-Path $Android 'jdk17'
$env:ANDROID_HOME = Join-Path $Android 'sdk'
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:ANDROID_USER_HOME = Join-Path $env:TEMP 'android-user-home'
New-Item -ItemType Directory -Force -Path $env:ANDROID_USER_HOME | Out-Null
$env:GRADLE_USER_HOME = Join-Path $env:TEMP 'gradle-home'
# Reuse the existing dependency artifacts without writing outside the workspace.
$env:GRADLE_RO_DEP_CACHE = 'C:\Users\mrfz\.gradle\caches'
$Gradle = Join-Path $Android 'gradle-8.7\bin\gradle.bat'

& $Gradle -p $Project assembleDebug --offline --no-daemon --no-watch-fs --console=plain '-Pkotlin.compiler.execution.strategy=in-process'
if ($LASTEXITCODE -ne 0) { throw "Build failed, exit=$LASTEXITCODE" }

$GradleKts = Get-Content -LiteralPath (Join-Path $Project 'app\build.gradle.kts') -Raw
$VersionName = ([regex]'versionName\s*=\s*"([^"]+)"').Match($GradleKts).Groups[1].Value
if ($VersionName -ne '6.0.0-dev6') { throw "Unexpected version: $VersionName" }
$Apk = Join-Path $Project 'app\build\outputs\apk\debug\app-debug.apk'
if (-not (Test-Path -LiteralPath $Apk)) { throw "APK not found: $Apk" }
$Target = Join-Path $ProjRoot "releases\xiaozhangben-v$VersionName.apk"
Copy-Item -LiteralPath $Apk -Destination $Target -Force

$ApkSigner = Join-Path $Android 'sdk\build-tools\34.0.0\apksigner.bat'
$Aapt2 = Join-Path $Android 'sdk\build-tools\34.0.0\aapt2.exe'
& $ApkSigner verify --print-certs $Target
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed' }
& $Aapt2 dump badging $Target | Select-String '^package'
if ($LASTEXITCODE -ne 0) { throw 'APK version inspection failed' }
Get-Item -LiteralPath $Target | Select-Object FullName,Length,LastWriteTime
Get-FileHash -LiteralPath $Target -Algorithm SHA256 | Select-Object Algorithm,Hash,Path
