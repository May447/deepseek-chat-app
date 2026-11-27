# Build an Android APK for chat-demo without Gradle or Android Studio.
#
# Requirements: Android SDK (platforms;android-35 + build-tools;35.0.0) and JDK 17.
# Run `pnpm build` in the repository root first so that dist/ exists.
#
# Usage:
#   pwsh -File android\build-apk.ps1 -SdkRoot D:\android-sdk -JdkHome D:\jdk17
#
# SdkRoot/JdkHome default to $env:ANDROID_HOME / $env:JAVA_HOME; java from PATH is
# also accepted. The signing keystore defaults to android\release.keystore and is
# generated with keytool when missing (keep it out of version control).
#
# Output: apk\chat-demo-<version>.apk plus a matching .sha256 file.
#
# This file is intentionally ASCII-only so Windows PowerShell 5.1 parses it
# correctly without a BOM. See android/README.md for the Chinese guide.

[CmdletBinding()]
param(
    [string]$SdkRoot = $env:ANDROID_HOME,
    [string]$JdkHome = $env:JAVA_HOME,
    [string]$BuildToolsVersion = '35.0.0',
    [int]$PlatformApi = 35,
    [string]$MinSdkVersion = '26',
    [string]$TargetSdkVersion = '34',
    [string]$Keystore = '',
    [string]$KeystorePassword = 'chat-demo-signing',
    [string]$OutDir = ''
)

$ErrorActionPreference = 'Stop'

function Step($message) {
    Write-Host ''
    Write-Host "==> $message" -ForegroundColor Cyan
}

function Assert-File($path, $label) {
    if (-not (Test-Path -LiteralPath $path)) {
        throw "Missing ${label}: $path"
    }
}

# Single entry point for external tools: capture stdout/stderr and check the exit
# code explicitly, so tool diagnostics on stderr do not become PowerShell errors.
function Invoke-External {
    param(
        [Parameter(Mandatory)] [string]$FilePath,
        [Parameter(Mandatory)] [string[]]$Arguments
    )
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $output = & $FilePath @Arguments 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previous
    }
    foreach ($line in $output) {
        Write-Host ([string]$line)
    }
    if ($code -ne 0) {
        throw "Command failed (exit code $code): $FilePath $($Arguments[0])"
    }
}

$androidDir = $PSScriptRoot
$repoRoot = Split-Path -Path $androidDir -Parent
$appDir = Join-Path $androidDir 'app'
$manifestFile = Join-Path $appDir 'AndroidManifest.xml'
$resDir = Join-Path $appDir 'res'
$srcDir = Join-Path $appDir 'src'
$packApkSource = Join-Path $androidDir 'tools\PackApk.java'
$buildDir = Join-Path $androidDir 'build'
$distDir = Join-Path $repoRoot 'dist'

if (-not $OutDir) { $OutDir = Join-Path $repoRoot 'apk' }

Step 'Check inputs'
Assert-File $manifestFile 'AndroidManifest.xml'
Assert-File $resDir 'resource directory res/'
Assert-File $packApkSource 'tools/PackApk.java'
Assert-File (Join-Path $distDir 'index.html') 'web build output dist/index.html (run pnpm build in the repo root first)'

$manifestText = Get-Content -LiteralPath $manifestFile -Raw -Encoding UTF8
$versionName = '0.0.0'
if ($manifestText -match 'android:versionName="([^"]+)"') { $versionName = $Matches[1] }

if (-not $SdkRoot) { throw 'Pass -SdkRoot or set ANDROID_HOME to the Android SDK root' }
$buildTools = Join-Path $SdkRoot "build-tools\$BuildToolsVersion"
$androidJar = Join-Path (Join-Path $SdkRoot 'platforms') "android-$PlatformApi\android.jar"
$aapt2 = Join-Path $buildTools 'aapt2.exe'
$zipalign = Join-Path $buildTools 'zipalign.exe'
$apksigner = Join-Path $buildTools 'apksigner.bat'
$d8Jar = Join-Path $buildTools 'lib\d8.jar'
Assert-File $androidJar 'platforms android.jar'
Assert-File $aapt2 'aapt2.exe'
Assert-File $zipalign 'zipalign.exe'
Assert-File $apksigner 'apksigner.bat'
Assert-File $d8Jar 'd8.jar'

if (-not $JdkHome) {
    $javaCommand = Get-Command java -ErrorAction SilentlyContinue
    if ($javaCommand) {
        $JdkHome = Split-Path -Path (Split-Path -Path $javaCommand.Source -Parent) -Parent
    }
}
if (-not $JdkHome) { throw 'Pass -JdkHome or set JAVA_HOME to the JDK directory' }
$java = Join-Path $JdkHome 'bin\java.exe'
$javac = Join-Path $JdkHome 'bin\javac.exe'
$keytool = Join-Path $JdkHome 'bin\keytool.exe'
Assert-File $java 'java.exe'
Assert-File $javac 'javac.exe'
Assert-File $keytool 'keytool.exe'

$env:JAVA_HOME = $JdkHome
$env:PATH = "$JdkHome\bin;$env:PATH"

Step 'Prepare build directory'
if (Test-Path -LiteralPath $buildDir) { Remove-Item -LiteralPath $buildDir -Recurse -Force }
$assetsDir = Join-Path $buildDir 'assets'
$assetsWww = Join-Path $assetsDir 'www'
$classesDir = Join-Path $buildDir 'classes'
$dexDir = Join-Path $buildDir 'dex'
$toolClasses = Join-Path $buildDir 'tools'
New-Item -ItemType Directory -Force -Path $assetsWww, $classesDir, $dexDir, $toolClasses | Out-Null
Copy-Item -Path (Join-Path $distDir '*') -Destination $assetsWww -Recurse -Force
$webFiles = @(Get-ChildItem -LiteralPath $assetsWww -Recurse -File)
Write-Host "Copied dist/ -> assets/www/ ($($webFiles.Count) files)"

Step 'aapt2 compile: compile resources'
$resZip = Join-Path $buildDir 'res.zip'
Invoke-External -FilePath $aapt2 -Arguments @('compile', '--dir', $resDir, '-o', $resZip)

Step 'aapt2 link: resource APK (assets are appended by PackApk to avoid backslash paths on Windows)'
$baseApk = Join-Path $buildDir 'base.apk'
Invoke-External -FilePath $aapt2 -Arguments @(
    'link', '-o', $baseApk, '--manifest', $manifestFile, '-I', $androidJar, '-R', $resZip,
    '--min-sdk-version', $MinSdkVersion, '--target-sdk-version', $TargetSdkVersion,
    '--auto-add-overlay'
)

Step 'javac: compile Android sources'
$sources = @(Get-ChildItem -LiteralPath $srcDir -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$javacArguments = @('-source', '8', '-target', '8', '-encoding', 'UTF-8', '-Xlint:-options',
    '-classpath', $androidJar, '-d', $classesDir) + $sources
Invoke-External -FilePath $javac -Arguments $javacArguments

Step 'd8: classes to dex'
$classFiles = @(Get-ChildItem -LiteralPath $classesDir -Recurse -Filter *.class | ForEach-Object { $_.FullName })
$d8Arguments = @('-cp', $d8Jar, 'com.android.tools.r8.D8',
    '--release', '--min-api', $MinSdkVersion, '--lib', $androidJar,
    '--output', $dexDir) + $classFiles
Invoke-External -FilePath $java -Arguments $d8Arguments

Step 'PackApk: assemble APK (resources + classes.dex + assets/www)'
Invoke-External -FilePath $javac -Arguments @('-encoding', 'UTF-8', '-d', $toolClasses, $packApkSource)
$unsignedApk = Join-Path $buildDir 'unsigned.apk'
Invoke-External -FilePath $java -Arguments @('-cp', $toolClasses, 'PackApk',
    $baseApk, $dexDir, $assetsDir, $unsignedApk)

Step 'zipalign: 4-byte alignment'
$alignedApk = Join-Path $buildDir 'aligned.apk'
Invoke-External -FilePath $zipalign -Arguments @('-f', '-p', '4', $unsignedApk, $alignedApk)

Step 'Sign'
if (-not $Keystore) { $Keystore = Join-Path $androidDir 'release.keystore' }
if (-not (Test-Path -LiteralPath $Keystore)) {
    Write-Host "No signing keystore found, generating one: $Keystore"
    Invoke-External -FilePath $keytool -Arguments @(
        '-genkeypair', '-keystore', $Keystore, '-alias', 'chat-demo',
        '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000',
        '-storepass', $KeystorePassword, '-keypass', $KeystorePassword,
        '-dname', 'CN=chat-demo, OU=Android, O=chat-demo, L=NA, ST=NA, C=CN'
    )
}
$signedApk = Join-Path $buildDir "chat-demo-$versionName-signed.apk"
Invoke-External -FilePath $apksigner -Arguments @(
    'sign', '--ks', $Keystore,
    '--ks-pass', "pass:$KeystorePassword", '--key-pass', "pass:$KeystorePassword",
    '--out', $signedApk, $alignedApk
)

Step 'Verify signature and APK info'
$verify = & $apksigner verify --print-certs $signedApk 2>&1
if ($LASTEXITCODE -ne 0) { throw 'apksigner verify failed' }
$verify | Select-Object -First 6 | ForEach-Object { Write-Host ([string]$_) }
$badging = & $aapt2 dump badging $signedApk 2>&1
if ($LASTEXITCODE -ne 0) { throw 'aapt2 dump badging failed' }
$badging | Select-Object -First 4 | ForEach-Object { Write-Host ([string]$_) }

Step "Write output to $OutDir"
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$finalApk = Join-Path $OutDir "chat-demo-$versionName.apk"
Copy-Item -LiteralPath $signedApk -Destination $finalApk -Force
$hash = (Get-FileHash -LiteralPath $finalApk -Algorithm SHA256).Hash.ToLowerInvariant()
"$hash  chat-demo-$versionName.apk" | Out-File -FilePath "$finalApk.sha256" -Encoding ascii
$size = [math]::Round((Get-Item -LiteralPath $finalApk).Length / 1MB, 2)
Write-Host ''
Write-Host "Done: $finalApk ($size MB)" -ForegroundColor Green
Write-Host "SHA256: $hash"
exit 0
