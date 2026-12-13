$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $Root

$PortalPort = if ($env:PORTAL_PORT) { [int]$env:PORTAL_PORT } else { 8080 }
$ExistingConns = Get-NetTCPConnection -LocalPort $PortalPort -State Listen -ErrorAction SilentlyContinue
if ($ExistingConns) {
    foreach ($c in $ExistingConns) {
        if ($c.OwningProcess -gt 0 -and $c.OwningProcess -ne $PID) {
            Write-Host "Phat hien tien trinh cu dang chiem cong $PortalPort (PID $($c.OwningProcess)). Dang tat..." -ForegroundColor Yellow
            Stop-Process -Id $c.OwningProcess -Force -ErrorAction SilentlyContinue
        }
    }
    Start-Sleep -Milliseconds 800
}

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
