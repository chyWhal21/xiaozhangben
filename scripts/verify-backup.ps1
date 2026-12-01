$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
$Java = 'C:\Users\mrfz\.workbuddy\binaries\android\jdk17\bin\java.exe'
$Caches = 'C:\Users\mrfz\.gradle\caches'
function Find-Jar([string]$Pattern) {
    $Jar = Get-ChildItem -LiteralPath $Caches -Recurse -Filter $Pattern -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -notmatch 'sources' } | Select-Object -First 1
    if (-not $Jar) { throw "找不到 $Pattern" }
    $Jar.FullName
}
$Compiler = Find-Jar 'kotlin-compiler-embeddable-1.9.24.jar'
$Stdlib = Find-Jar 'kotlin-stdlib-1.9.24.jar'
$Reflect = Find-Jar 'kotlin-reflect-1.9*.jar'
$Trove = Find-Jar 'trove4j*.jar'
$Annotations = Find-Jar 'annotations-13.0.jar'
$SerCore = Find-Jar 'kotlinx-serialization-core-jvm-1.6.3.jar'
$SerJson = Find-Jar 'kotlinx-serialization-json-jvm-1.6.3.jar'
$SerPlugin = Find-Jar 'kotlin-serialization-compiler-plugin-embeddable-1.9.24.jar'
$Runtime = @($Stdlib, $SerCore, $SerJson) -join ';'
$CompilerCp = @($Compiler, $Stdlib, $Reflect, $Trove, $Annotations) -join ';'
$Out = Join-Path $Root 'verification\jvm\out-backup'
$ExpectedOut = [System.IO.Path]::GetFullPath((Join-Path $Root 'verification\jvm\out-backup'))
if ($Out -ne $ExpectedOut -or -not $Out.StartsWith($Root)) { throw '输出目录校验失败' }
if (Test-Path -LiteralPath $Out) { Remove-Item -LiteralPath $Out -Recurse -Force }
New-Item -ItemType Directory -Path $Out | Out-Null
$Source = Join-Path $Root 'androidApp\app\src\main\java\com\xiaozhangben\ledger'
$Jvm = Join-Path $Root 'verification\jvm'
$Args = @(
    '-cp', $CompilerCp, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
    '-no-stdlib', '-classpath', $Runtime, '-d', $Out, "-Xplugin=$SerPlugin",
    (Join-Path $Source 'data\Models.kt'),
    (Join-Path $Source 'util\Backup.kt'),
    (Join-Path $Source 'util\Crypto.kt'),
    (Join-Path $Jvm 'AndroidStubs.kt'),
    (Join-Path $Jvm 'UtilStubs.kt'),
    (Join-Path $Jvm 'LedgerStub.kt'),
    (Join-Path $Jvm 'BackupCompatibilityTest.kt'),
    (Join-Path $Jvm 'AccountSeedImportTest.kt')
)
& $Java @Args
if ($LASTEXITCODE -ne 0) { throw "Kotlin 编译失败，exit=$LASTEXITCODE" }
& $Java '-Dfile.encoding=UTF-8' '-cp' (@($Out, $Runtime) -join ';') 'acceptance.BackupCompatibilityTestKt'
if ($LASTEXITCODE -ne 0) { throw "备份 JVM 验证失败，exit=$LASTEXITCODE" }
& $Java '-Dfile.encoding=UTF-8' '-cp' (@($Out, $Runtime) -join ';') 'acceptance.AccountSeedImportTestKt'
if ($LASTEXITCODE -ne 0) { throw "账户种子合并验证失败，exit=$LASTEXITCODE" }
