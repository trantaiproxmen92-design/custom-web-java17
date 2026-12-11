$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $Root

$JavaExe = "C:\Program Files\Java\jdk-17\bin\java.exe"
$JavacExe = "C:\Program Files\Java\jdk-17\bin\javac.exe"
if (-not (Test-Path $JavaExe)) {
    $JavaExe = "java"
    $JavacExe = "javac"
}

$OutDir = Join-Path $Root "target\classes"
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$Sources = Get-ChildItem -Path (Join-Path $Root "src\main\java") -Filter "*.java" -Recurse | ForEach-Object { $_.FullName }
& $JavacExe --release 17 -encoding UTF-8 -d $OutDir $Sources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Copy-Item -Path (Join-Path $Root "src\main\resources\*") -Destination $OutDir -Recurse -Force

Write-Host "Dang khoi dong MusePortal Java 17 Web..." -ForegroundColor Cyan
& $JavaExe -cp $OutDir com.museportal.MusePortalApp
