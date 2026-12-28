# MuseDive Windows build (Windows PowerShell 5.1, ASCII only).
# Usage: powershell -ExecutionPolicy Bypass -File .\build.ps1
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

Write-Host "[1/3] Core tests"
dotnet run --project tests/MuseDive.Core.Tests -c Release
if ($LASTEXITCODE -ne 0) { throw "core tests failed" }

Write-Host "[2/3] Publish win-x64 single file"
dotnet publish src/MuseDive.Windows -c Release -r win-x64 --self-contained true `
    -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true `
    -o publish
if ($LASTEXITCODE -ne 0) { throw "publish failed" }

Write-Host "[3/3] Hash"
$exe = Join-Path $PSScriptRoot "publish\musedive-windows.exe"
$hash = (Get-FileHash $exe -Algorithm SHA256).Hash.ToLower()
"$hash  musedive-windows.exe" | Set-Content -Encoding ascii "$exe.sha256"
Write-Host "Done: $exe"
Write-Host "SHA256: $hash"
