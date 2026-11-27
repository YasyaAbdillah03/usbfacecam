$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $root

$javaCmd = Get-Command java -ErrorAction SilentlyContinue
if (-not $javaCmd -and $env:JAVA_HOME) {
  $candidate = Join-Path $env:JAVA_HOME 'bin\java.exe'
  if (Test-Path $candidate) { $javaCmd = $candidate }
}
if (-not $javaCmd) {
  Write-Error "JDK 17 belum terpasang. Jalankan: winget install Microsoft.OpenJDK.17"
  exit 1
}

$sdkDir = $env:ANDROID_HOME
if (-not $sdkDir) { $sdkDir = $env:ANDROID_SDK_ROOT }
if (-not $sdkDir -and (Test-Path "$env:LOCALAPPDATA\Android\Sdk")) {
  $sdkDir = "$env:LOCALAPPDATA\Android\Sdk"
}
if (-not $sdkDir) {
  Write-Error "Android SDK belum ditemukan (ANDROID_HOME). Pakai cara GitHub Actions di PANDUAN.md kalau tidak punya SDK."
  exit 1
}

$escapedSdk = $sdkDir.Replace('\', '\\')
Set-Content -Path (Join-Path $root 'local.properties') -Value "sdk.dir=$escapedSdk" -Encoding ASCII

Write-Host "[INFO] Membangun APK dengan Gradle..."
.\gradlew.bat :app:assembleDebug
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$distDir = Join-Path $root 'dist'
New-Item -ItemType Directory -Force -Path $distDir | Out-Null
$apkDest = Join-Path $distDir 'USB-FaceCam-HD.apk'
Copy-Item -Path (Join-Path $root 'app\build\outputs\apk\debug\app-debug.apk') -Destination $apkDest -Force
Write-Host "[OK] APK berhasil dibuat di: $apkDest"
