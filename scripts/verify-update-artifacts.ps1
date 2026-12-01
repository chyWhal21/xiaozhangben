param(
    [string]$ApkPath = 'releases\xiaozhangben-v6.0.0-dev6.apk',
    [string]$ExpectedSigner = '84a51f27dce2c554336ae45337e343f3685db11f42f81fef8d0c7ba0964d400d'
)
$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
$Apk = if ([System.IO.Path]::IsPathRooted($ApkPath)) { $ApkPath } else { Join-Path $Root $ApkPath }
if (-not (Test-Path -LiteralPath $Apk)) { throw "APK not found: $Apk" }
$ResolvedApk = (Resolve-Path -LiteralPath $Apk).Path
$Android = 'C:\Users\mrfz\.workbuddy\binaries\android'
$JavaHome = Join-Path $Android 'jdk17'
$env:JAVA_HOME = $JavaHome
$env:PATH = (Join-Path $JavaHome 'bin') + ';' + $env:PATH
$KeyTool = Join-Path $JavaHome 'bin\keytool.exe'
$ApkSigner = Join-Path $Android 'sdk\build-tools\34.0.0\apksigner.bat'
$Temp = Join-Path $Root 'verification\artifact-temp'
$ExpectedTemp = [System.IO.Path]::GetFullPath((Join-Path $Root 'verification\artifact-temp'))
if ([System.IO.Path]::GetFullPath($Temp) -ne $ExpectedTemp -or -not $Temp.StartsWith($Root)) { throw 'Temp path check failed' }
if (Test-Path -LiteralPath $Temp) { Remove-Item -LiteralPath $Temp -Recurse -Force }
New-Item -ItemType Directory -Path $Temp | Out-Null
try {
    $OriginalHash = (Get-FileHash -LiteralPath $ResolvedApk -Algorithm SHA256).Hash

    # Artifact-level tamper check: SHA-256 must change.
    $Tampered = Join-Path $Temp 'tampered.apk'
    Copy-Item -LiteralPath $ResolvedApk -Destination $Tampered
    $Stream = [System.IO.File]::Open($Tampered, [System.IO.FileMode]::Append, [System.IO.FileAccess]::Write)
    try { $Stream.WriteByte(0x00) } finally { $Stream.Dispose() }
    $TamperedHash = (Get-FileHash -LiteralPath $Tampered -Algorithm SHA256).Hash
    if ($TamperedHash -eq $OriginalHash) { throw 'Tampered SHA-256 did not change' }
    Write-Output 'TAMPERED_SHA256_CHANGED=1'
    Write-Output "ORIGINAL_SHA256=$OriginalHash"
    Write-Output "TAMPERED_SHA256=$TamperedHash"

    # Artifact-level foreign signature check.
    $KeyStore = Join-Path $Temp 'foreign.p12'
    $ForeignApk = Join-Path $Temp 'foreign-signed.apk'
    & $KeyTool -genkeypair -keystore $KeyStore -storetype PKCS12 -storepass xzbtest -keypass xzbtest -alias foreign -keyalg RSA -keysize 2048 -validity 1 -dname 'CN=Foreign Update Test' -noprompt
    if ($LASTEXITCODE -ne 0) { throw "keytool failed: $LASTEXITCODE" }
    & $ApkSigner sign --ks $KeyStore --ks-pass pass:xzbtest --key-pass pass:xzbtest --ks-key-alias foreign --out $ForeignApk $ResolvedApk
    if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed: $LASTEXITCODE" }
    $OriginalCerts = (& $ApkSigner verify --print-certs $ResolvedApk) -join "`n"
    $ForeignCerts = (& $ApkSigner verify --print-certs $ForeignApk) -join "`n"
    if ($LASTEXITCODE -ne 0) { throw "apksigner verify foreign failed: $LASTEXITCODE" }
    $CertPattern = 'Signer #1 certificate SHA-256 digest: ([0-9a-fA-F]{64})'
    $OriginalMatch = [regex]::Match($OriginalCerts, $CertPattern)
    $ForeignMatch = [regex]::Match($ForeignCerts, $CertPattern)
    if (-not $OriginalMatch.Success -or -not $ForeignMatch.Success) { throw 'Cannot read signer certificate' }
    $OriginalCert = $OriginalMatch.Groups[1].Value.ToLowerInvariant()
    $ForeignCert = $ForeignMatch.Groups[1].Value.ToLowerInvariant()
    if ($OriginalCert -ne $ExpectedSigner.ToLowerInvariant()) { throw 'Delivered APK signer does not match expected cert' }
    if ($ForeignCert -eq $ExpectedSigner.ToLowerInvariant()) { throw 'Foreign cert unexpectedly equals expected cert' }
    if ($ForeignCert -eq $OriginalCert) { throw 'Foreign cert did not change' }
    Write-Output "ORIGINAL_CERT=$OriginalCert"
    Write-Output "FOREIGN_CERT=$ForeignCert"
    Write-Output 'ARTIFACT_SIGNATURE_MISMATCH=1'
    Write-Output 'SUPPLEMENTAL_ONLY=1 (not an Android app signature/install test)'
} finally {
    if (Test-Path -LiteralPath $Temp) { Remove-Item -LiteralPath $Temp -Recurse -Force }
}
