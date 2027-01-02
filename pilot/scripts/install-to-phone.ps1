<#
.SYNOPSIS
  MuseDive pilot line: Release APK -> S23+ overwrite install, one command.
  Run on the home PC (MG-HOME). Never uninstalls, never re-pairs.
  Stops before installing if SHA256 or signer fingerprint mismatches.

.EXAMPLE
  .\install-to-phone.ps1 -OrderId MD-2026-001 -Tag android-v0.3.22 -AdbTarget 192.168.0.10:5555
  .\install-to-phone.ps1 -OrderId MD-2026-001 -ApkPath C:\Users\papi\Downloads\musedive-android-patch20.apk -ExpectedSha256 d33c... -AdbTarget 192.168.0.10:5555
#>
param(
    [Parameter(Mandatory = $true)][string]$OrderId,
    [string]$Tag = "",
    [string]$Repo = "papilion-ui/musedive-iphone",
    [string]$ApkPath = "",
    [string]$ExpectedSha256 = "",
    [Parameter(Mandatory = $true)][string]$AdbTarget,   # host:port for adb connect (wireless debugging)
    [string]$ExpectedSignerSha256 = "9c2201a4d05f571c839aaed18ab36aa9ef08dd93eceffe61720be992461e49ff",
    [string]$Package = "io.github.papilion.musedive",
    [string]$RecordDir = "$PSScriptRoot\..\measurements",
    [int]$MaxConnectRetries = 3,          # adb connect 재시도 상한. 초과 = 회수 중단
    [string]$RollbackApkPath = ""         # 설치 전 버전 APK. 있으면 SHA256 기록
)
$ErrorActionPreference = "Stop"
function Fail($msg) { Write-Host "STOP: $msg" -ForegroundColor Red; exit 1 }
# 회수 중단 기록: 집PC 절전/네트워크/페어링 실패는 수동 개입 1회로 계수하고 멈춘다.
# 우회(앱 삭제, 재페어링, 다른 경로 임의 설치) 금지. 재개는 원인 해소 후 같은 명령 재실행.
function Abort-Recovery($reason, $manualType) {
    New-Item -ItemType Directory -Force $RecordDir | Out-Null
    $rec = [ordered]@{ order = $OrderId; kind = "install_abort"; manual_type = $manualType
        reason = $reason; ts = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ") } |
        ConvertTo-Json -Compress
    Add-Content -Path (Join-Path $RecordDir "$OrderId.jsonl") -Value $rec -Encoding UTF8
    Write-Host "ABORT($manualType): $reason -- 수동 개입으로 계수됨. ledger.py manual $OrderId $manualType <분> 로 시간 기록" -ForegroundColor Yellow
    exit 2
}

# 1. Obtain APK (Release download via gh, or local path)
if (-not $ApkPath) {
    if (-not $Tag) { Fail "give -Tag (release) or -ApkPath (local file)" }
    $dl = Join-Path $env:TEMP "musedive-$Tag"
    New-Item -ItemType Directory -Force $dl | Out-Null
    gh release download $Tag --repo $Repo --dir $dl --clobber
    if ($LASTEXITCODE -ne 0) { Fail "gh release download failed" }
    $ApkPath = Join-Path $dl "musedive-android.apk"
    $shaFile = Join-Path $dl "musedive-android.apk.sha256"
    if (Test-Path $shaFile) { $ExpectedSha256 = ((Get-Content $shaFile -Raw).Trim() -split '\s+')[0] }
}
if (-not (Test-Path $ApkPath)) { Fail "APK not found: $ApkPath" }

# 2. SHA256 gate
$sha = (Get-FileHash $ApkPath -Algorithm SHA256).Hash.ToLower()
Write-Host "APK SHA256: $sha"
if ($ExpectedSha256 -and $sha -ne $ExpectedSha256.ToLower()) { Fail "SHA256 mismatch, not installing" }

# 3. Signer fingerprint gate (apksigner from Android SDK build-tools, if present)
$apksigner = Get-Command apksigner -ErrorAction SilentlyContinue
if ($apksigner) {
    $certs = & apksigner verify --print-certs $ApkPath 2>&1 | Out-String
    if ($certs -notmatch [regex]::Escape($ExpectedSignerSha256)) {
        Fail "signer fingerprint mismatch (expected $ExpectedSignerSha256), not installing"
    }
    Write-Host "Signer fingerprint OK"
} else {
    Write-Host "WARN: apksigner not on PATH; relying on SHA256 + adb signature check (install -r refuses mismatched signatures)"
}

# 3b. Rollback APK 보관 확인 (없으면 경고만, 설치는 진행하되 장부에 남김)
if ($RollbackApkPath -and (Test-Path $RollbackApkPath)) {
    $rbSha = (Get-FileHash $RollbackApkPath -Algorithm SHA256).Hash.ToLower()
    Write-Host "Rollback APK: $RollbackApkPath sha256=$rbSha"
} else { Write-Host "WARN: rollback APK not recorded; ledger.py rollback 으로 보관 기록 필요" }

# 4. Connect (재시도 상한) + record version before
$connected = $false
for ($i = 1; $i -le $MaxConnectRetries; $i++) {
    $out = (adb connect $AdbTarget 2>&1 | Out-String)
    Write-Host $out
    if ($out -match "connected to|already connected") { $connected = $true; break }
    Start-Sleep -Seconds 5
}
if (-not $connected) { Abort-Recovery "adb connect $AdbTarget 실패 ${MaxConnectRetries}회 (절전/네트워크/무선디버깅 페어링 확인)" "adb-failure" }
$state = (adb -s $AdbTarget get-state 2>&1 | Out-String).Trim()
if ($state -ne "device") { Abort-Recovery "adb 상태=$state (unauthorized면 폰에서 페어링 승인 필요, 자동 우회 금지)" "pairing" }
$before = (adb -s $AdbTarget shell dumpsys package $Package | Select-String "versionName=|versionCode=" | Out-String).Trim()
Write-Host "Before:`n$before"

# 5. Secure-folder residue check: package visible to more than one user?
$users = (adb -s $AdbTarget shell pm list users | Out-String)
$perUser = (adb -s $AdbTarget shell dumpsys package $Package | Select-String "User \d+:.*installed=" | Out-String).Trim()
Write-Host "Users:`n$users`nPer-user install state:`n$perUser"

# 6. Overwrite install only (-r keeps data/pairing; no uninstall anywhere)
adb -s $AdbTarget install -r $ApkPath | Out-Host
if ($LASTEXITCODE -ne 0) { Fail "adb install -r failed (signature mismatch or device issue); nothing was uninstalled" }

# 7. Record version after + ledger record
$after = (adb -s $AdbTarget shell dumpsys package $Package | Select-String "versionName=|versionCode=" | Out-String).Trim()
Write-Host "After:`n$after"
New-Item -ItemType Directory -Force $RecordDir | Out-Null
$record = [ordered]@{
    order = $OrderId; kind = "install"; ts = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    apk = $ApkPath; sha256 = $sha; signer = $ExpectedSignerSha256
    before = $before; after = $after; perUser = $perUser
} | ConvertTo-Json -Compress
Add-Content -Path (Join-Path $RecordDir "$OrderId.jsonl") -Value $record -Encoding UTF8
Write-Host "Recorded to $RecordDir\$OrderId.jsonl"
Write-Host "Next: run measure-checklist.md items."
Write-Host "생체인증 인계: 지문/얼굴 프롬프트가 뜨면 자동화가 멈추고 사용자가 직접 인증한다."
Write-Host "그 구간은 수동 개입 1회로 계수: ledger.py manual $OrderId biometric-handoff <분> \"인증 인계\""
