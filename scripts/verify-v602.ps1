$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
$Android = 'C:\Users\mrfz\.workbuddy\binaries\android'
$Java = Join-Path $Android 'jdk17\bin\java.exe'
$Caches = 'C:\Users\mrfz\.gradle\caches'

function Find-Jar([string]$Pattern) {
    $Jar = Get-ChildItem -LiteralPath $Caches -Recurse -Filter $Pattern -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -notmatch 'sources' } | Select-Object -First 1
    if (-not $Jar) { throw "Cannot find $Pattern" }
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
$Out = Join-Path $Root 'verification\jvm\out-v602'
$ExpectedOut = [System.IO.Path]::GetFullPath((Join-Path $Root 'verification\jvm\out-v602'))
if ($Out -ne $ExpectedOut -or -not $Out.StartsWith($Root)) { throw 'Invalid output directory' }
if (Test-Path -LiteralPath $Out) { Remove-Item -LiteralPath $Out -Recurse -Force }
New-Item -ItemType Directory -Path $Out | Out-Null

$Source = Join-Path $Root 'androidApp\app\src\main\java\com\xiaozhangben\ledger'
$Util = Join-Path $Source 'util'
$Jvm = Join-Path $Root 'verification\jvm'
$Args = @(
    '-cp', $CompilerCp, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
    '-no-stdlib', '-classpath', $Runtime, '-d', $Out, "-Xplugin=$SerPlugin",
    (Join-Path $Source 'data\Models.kt'),
    (Join-Path $Util 'Format.kt'),
    (Join-Path $Util 'TableParsing.kt'),
    (Join-Path $Util 'BillImport.kt'),
    (Join-Path $Util 'Http.kt'),
    (Join-Path $Util 'UpdateManifest.kt'),
    (Join-Path $Util 'UpdateNet.kt'),
    (Join-Path $Util 'UpdateCheckCenter.kt'),
    (Join-Path $Util 'AiService.kt'),
    (Join-Path $Util 'AiOcrParser.kt'),
    (Join-Path $Util 'AiImagePlan.kt'),
    (Join-Path $Util 'AiImportDuplicate.kt'),
    (Join-Path $Util 'RecurringRules.kt'),
    (Join-Path $Jvm 'V602LogicTest.kt')
)
& $Java @Args
if ($LASTEXITCODE -ne 0) { throw "Kotlin compile failed, exit=$LASTEXITCODE" }
& $Java '--add-modules' 'jdk.httpserver' '-Dfile.encoding=UTF-8' '-cp' (@($Out, $Runtime) -join ';') 'acceptance.V602LogicTestKt'
if ($LASTEXITCODE -ne 0) { throw "v6.0.2 logic verification failed, exit=$LASTEXITCODE" }

# Regression (2026-12-18): every persistent fragment must be hidden by showTab(),
# otherwise a newly added sub-page (recurring rules) stays on top after Back.
$MainPath = Join-Path $Root 'androidApp\app\src\main\java\com\xiaozhangben\ledger\ui\MainActivity.kt'
$Main = Get-Content -LiteralPath $MainPath -Raw -Encoding UTF8
$ShowTab = [regex]::Match($Main, 'private fun showTab\([\s\S]*?\.commit\(\)').Value
if ($ShowTab.Length -eq 0) { throw 'showTab() source block not found' }
$Fragments = @(
    'homeFragment','billsFragment','addFragment','statsFragment','settingsFragment',
    'accountsFragment','bookManageFragment','backupFragment','budgetFragment','helpFragment',
    'aboutFragment','changelogFragment','importFragment','aiSettingsFragment',
    'updateFragment','recurringFragment'
)
foreach ($Name in $Fragments) {
    if ($ShowTab -notmatch ('\.hide\(' + [regex]::Escape($Name) + '\)')) {
        throw "showTab() is missing .hide($Name); a sub-page may remain visible after Back"
    }
}
Write-Host "showTab navigation hide-list check passed: $($Fragments.Count) fragments."

# Regression (2026-12-18): on the dedicated Update page only its own listener may show
# the "new version" dialog. MainActivity's startup prompt must stay out of that page.
$Prompt = [regex]::Match($Main, 'private fun maybePromptStartupUpdate\([\s\S]*?private fun showStartupUpdateDialog').Value
if ($Prompt.Length -eq 0) { throw 'maybePromptStartupUpdate() source block not found' }
if ($Prompt -notmatch 'inSubPage && subPageTag == "updatePage"') {
    throw 'maybePromptStartupUpdate() must skip while updatePage is open to avoid a duplicate dialog'
}
Write-Host 'update dialog ownership check passed: MainActivity stays quiet on updatePage.'
