$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
Add-Type -AssemblyName System.IO.Compression.FileSystem

$RepoRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$AndroidDir = Join-Path $RepoRoot 'android'

# 1. Locate JDK 17+ (Temurin 21 / 17 installed on host)
$JdkCandidates = @(
    'C:\Program Files\Eclipse Adoptium\jdk-21.0.5.11-hotspot'
) + (Get-ChildItem 'C:\Program Files\Eclipse Adoptium', 'C:\Program Files\Java', 'C:\Program Files\Microsoft' -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -match '^jdk-(17|21)' } |
    ForEach-Object { $_.FullName })

$JdkHome = $JdkCandidates | Where-Object { Test-Path (Join-Path $_ 'bin\java.exe') } | Select-Object -First 1
if (-not $JdkHome) {
    throw 'Aucun JDK 17 ou 21 trouve (Eclipse Adoptium / Java / Microsoft).'
}
$env:JAVA_HOME = $JdkHome
$env:PATH = "$JdkHome\bin;$env:PATH"
$WinTrustOpts = '-Djavax.net.ssl.trustStoreType=Windows-ROOT -Djavax.net.ssl.trustStore=NONE'
$env:SDKMANAGER_OPTS = $WinTrustOpts
$env:GRADLE_OPTS = $WinTrustOpts
Write-Host "[1/5] JAVA_HOME = $env:JAVA_HOME"

# 2. Bootstrap Android SDK Command-Line Tools + API 34 + Build-Tools 34.0.0 + Platform-Tools (ADB)
$SdkRoot = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
$env:ANDROID_HOME = $SdkRoot
$env:ANDROID_SDK_ROOT = $SdkRoot
$SdkManager = Join-Path $SdkRoot 'cmdline-tools\latest\bin\sdkmanager.bat'

function Assert-FileSha256 {
    param([string]$Path, [string]$ExpectedSha256)
    $actual = (Get-FileHash -Algorithm SHA256 -Path $Path).Hash.ToLowerInvariant()
    if ($actual -ne $ExpectedSha256.ToLowerInvariant()) {
        Remove-Item -Force $Path -ErrorAction SilentlyContinue
        throw "Integrite SHA-256 invalide pour $Path (attendu=$ExpectedSha256, obtenu=$actual)"
    }
}

$CmdToolsSha256 = '4d6931209eebb1bfb7c7e8b240a6a3cb3ab24479ea294f3539429574b1eec862'
$Gradle89Sha256 = 'd725d707bfabd4dfdc958c624003b3c80accc03f7037b5122c4b1d0ef15cecab'

if (-not (Test-Path $SdkManager)) {
    Write-Host "[2/5] Telechargement des Android Command-Line Tools officiels (Google)..."
    New-Item -ItemType Directory -Force -Path (Join-Path $SdkRoot 'cmdline-tools') | Out-Null
    $CmdZip = Join-Path $env:TEMP 'commandlinetools-win-11076708_latest.zip'
    $CmdExtract = Join-Path $env:TEMP 'cmdline-tools-extract'
    if (Test-Path $CmdExtract) { Remove-Item -Recurse -Force $CmdExtract }
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest -Uri 'https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip' -OutFile $CmdZip
    Assert-FileSha256 -Path $CmdZip -ExpectedSha256 $CmdToolsSha256
    [System.IO.Compression.ZipFile]::ExtractToDirectory($CmdZip, $CmdExtract)
    Move-Item -Force (Join-Path $CmdExtract 'cmdline-tools') (Join-Path $SdkRoot 'cmdline-tools\latest')
    Remove-Item -Force $CmdZip -ErrorAction SilentlyContinue
    Remove-Item -Recurse -Force $CmdExtract -ErrorAction SilentlyContinue
} else {
    Write-Host "[2/5] Android Command-Line Tools deja presents."
}

if (-not (Test-Path (Join-Path $SdkRoot 'platforms\android-34')) -or
    -not (Test-Path (Join-Path $SdkRoot 'build-tools\34.0.0')) -or
    -not (Test-Path (Join-Path $SdkRoot 'platform-tools\adb.exe'))) {
    Write-Host "[3/5] Installation des composants SDK (platform-tools, platforms;android-34, build-tools;34.0.0)..."
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    1..10 | ForEach-Object { 'y' } | & $SdkManager --sdk_root="$SdkRoot" --licenses | Out-Null
    & $SdkManager --sdk_root="$SdkRoot" 'platform-tools' 'platforms;android-34' 'build-tools;34.0.0'
    $sdkExit = $LASTEXITCODE
    $ErrorActionPreference = $prevEap
    if ($sdkExit -ne 0) { throw "sdkmanager a echoue avec le code $sdkExit" }
} else {
    Write-Host "[3/5] Composants Android SDK API 34 & ADB deja installes."
}

# Ensure local.properties points to SdkRoot
$EscapedSdk = $SdkRoot.Replace('\', '\\')
Set-Content -Path (Join-Path $AndroidDir 'local.properties') -Value "sdk.dir=$EscapedSdk" -Encoding ASCII

# 3. Bootstrap Gradle 8.9 (same version as .github/workflows/build.yml)
$GradleRoot = Join-Path $env:USERPROFILE '.gradle\tools'
$GradleBin = Join-Path $GradleRoot 'gradle-8.9\bin\gradle.bat'
if (-not (Test-Path $GradleBin)) {
    Write-Host "[4/5] Telechargement de Gradle 8.9 officiel..."
    New-Item -ItemType Directory -Force -Path $GradleRoot | Out-Null
    $GradleZip = Join-Path $env:TEMP 'gradle-8.9-bin.zip'
    Invoke-WebRequest -Uri 'https://services.gradle.org/distributions/gradle-8.9-bin.zip' -OutFile $GradleZip
    Assert-FileSha256 -Path $GradleZip -ExpectedSha256 $Gradle89Sha256
    [System.IO.Compression.ZipFile]::ExtractToDirectory($GradleZip, $GradleRoot)
    Remove-Item -Force $GradleZip -ErrorAction SilentlyContinue
} else {
    Write-Host "[4/5] Gradle 8.9 deja present."
}

# 4. Run unit/integration tests, lint, and R8 release build
Write-Host "[5/5] Tests unitaires, lintRelease et compilation de l'APK release signe (assembleRelease)..."
Push-Location $AndroidDir
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
& $GradleBin --no-daemon "-Dorg.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8 $WinTrustOpts" testReleaseUnitTest lintRelease assembleRelease
$gradleExit = $LASTEXITCODE
$ErrorActionPreference = $prevEap
Pop-Location
if ($gradleExit -ne 0) { throw "La compilation Gradle a echoue avec le code $gradleExit" }

$BuiltApk = Join-Path $AndroidDir 'app\build\outputs\apk\release\app-release.apk'
$TargetApk = Join-Path $RepoRoot 'AmbiHueSync.apk'
Copy-Item -Force $BuiltApk $TargetApk

$ApkSigner = Join-Path $SdkRoot 'build-tools\34.0.0\apksigner.bat'
if (Test-Path $ApkSigner) {
    Write-Host "`n--- Verification cryptographique de la signature APK ---"
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    & $ApkSigner verify -v --print-certs $TargetApk
    $ErrorActionPreference = $prevEap
}

$Hash = (Get-FileHash -Algorithm SHA256 $TargetApk).Hash
$SizeKB = [Math]::Round((Get-Item $TargetApk).Length / 1KB, 1)
Write-Host "`nSUCCES : APK genere -> $TargetApk ($SizeKB Ko)"
Write-Host "SHA-256 : $Hash"
Write-Host "ADB     : $(Join-Path $SdkRoot 'platform-tools\adb.exe')"
