$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
$Android = 'C:\Users\mrfz\.workbuddy\binaries\android'
$Java = Join-Path $Android 'jdk17\bin\java.exe'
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
$Out = Join-Path $Root 'verification\jvm\out-models'
$ExpectedOut = [System.IO.Path]::GetFullPath((Join-Path $Root 'verification\jvm\out-models'))
if ($Out -ne $ExpectedOut -or -not $Out.StartsWith($Root)) { throw '输出目录校验失败' }
if (Test-Path -LiteralPath $Out) { Remove-Item -LiteralPath $Out -Recurse -Force }
New-Item -ItemType Directory -Path $Out | Out-Null

$Models = Join-Path $Root 'androidApp\app\src\main\java\com\xiaozhangben\ledger\data\Models.kt'
$Format = Join-Path $Root 'androidApp\app\src\main\java\com\xiaozhangben\ledger\util\Format.kt'
$Test = Join-Path $Root 'verification\jvm\ModelCompatibilityTest.kt'
$FormatTest = Join-Path $Root 'verification\jvm\FormatCompatibilityTest.kt'
$Args = @(
    '-cp', $CompilerCp, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
    '-no-stdlib', '-classpath', $Runtime, '-d', $Out, "-Xplugin=$SerPlugin",
    $Models, $Format, $Test, $FormatTest
)
& $Java @Args
if ($LASTEXITCODE -ne 0) { throw "Kotlin 编译失败，exit=$LASTEXITCODE" }
& $Java '-Dfile.encoding=UTF-8' '-cp' (@($Out, $Runtime) -join ';') 'acceptance.ModelCompatibilityTestKt'
if ($LASTEXITCODE -ne 0) { throw "模型兼容验证失败，exit=$LASTEXITCODE" }
& $Java '-Dfile.encoding=UTF-8' '-cp' (@($Out, $Runtime) -join ';') 'acceptance.FormatCompatibilityTestKt'
if ($LASTEXITCODE -ne 0) { throw "金额解析验证失败，exit=$LASTEXITCODE" }
