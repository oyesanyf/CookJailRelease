param(
    [switch]$SkipLiveCheck,
    [switch]$SkipExecTests
)

$ErrorActionPreference = 'Stop'
$winDir = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $winDir

# Prefer an allowed MSVC toolchain bin dir in-process (never mutates user/system PATH)
$preferredBin = Join-Path $env:USERPROFILE '.rustup\toolchains\1.98.1-x86_64-pc-windows-msvc\bin'
if (Test-Path (Join-Path $preferredBin 'cargo.exe')) {
    $env:PATH = "$preferredBin;$env:PATH"
    $env:RUSTC = Join-Path $preferredBin 'rustc.exe'
}

Write-Host '=== 1. Cargo Test ==='
if ($SkipExecTests) {
    cargo test --no-run
} else {
    cargo test --verbose
}
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host '=== 2. Cargo Release Build ==='
cargo build --release
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$exeBuilt = Join-Path $winDir 'target\release\cook-jail-release-windows.exe'
if (-not (Test-Path $exeBuilt)) { throw "Missing built executable: $exeBuilt" }

$distDir = Join-Path $winDir 'dist'
New-Item -ItemType Directory -Force -Path $distDir | Out-Null
$exeDist = Join-Path $distDir 'CookCountyReleaseMonitor-v1.3.3-windows-x64.exe'
$msiDist = Join-Path $distDir 'CookCountyReleaseMonitor-v1.3.3-windows-x64.msi'
Copy-Item $exeBuilt $exeDist -Force

Write-Host '=== 3. WiX v5 MSI Build ==='
$wixExe = Join-Path $env:USERPROFILE '.dotnet\tools\wix.exe'
if (-not (Test-Path $wixExe)) { $wixExe = 'wix.exe' }
& $wixExe build -arch x64 -o $msiDist installer\CookCountyReleaseMonitor.wxs
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host '=== 4. MSI Table & Zero-Touch PATH Verification (via WiX v5 Decompile) ==='
$inspectDir = Join-Path $distDir 'msi_inspect'
if (Test-Path $inspectDir) { Remove-Item $inspectDir -Recurse -Force }
New-Item -ItemType Directory -Force -Path $inspectDir | Out-Null
$decompiledWxs = Join-Path $inspectDir 'decompiled.wxs'
& $wixExe msi decompile $msiDist -x $inspectDir -o $decompiledWxs
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$wxsText = [System.IO.File]::ReadAllText($decompiledWxs, [System.Text.Encoding]::UTF8)
if ($wxsText -notmatch 'ServiceInstall[^>]*Name="CookJailReleaseService"') {
    throw 'MSI missing CookJailReleaseService in ServiceInstall table!'
}
if ($wxsText -notmatch 'ServiceControl[^>]*Name="CookJailReleaseService"') {
    throw 'MSI missing CookJailReleaseService in ServiceControl table!'
}
if ($wxsText -match '<Environment\b') {
    throw 'MSI violates Zero-Touch PATH Law — found <Environment> element in compiled MSI!'
}
Remove-Item $inspectDir -Recurse -Force
Write-Host 'MSI ServiceInstall + ServiceControl VERIFIED (CookJailReleaseService).'
Write-Host 'MSI Zero-Touch PATH invariant VERIFIED (0 Environment entries).'

$msiHash = (Get-FileHash $msiDist -Algorithm SHA256).Hash.ToLowerInvariant()
$exeHash = (Get-FileHash $exeDist -Algorithm SHA256).Hash.ToLowerInvariant()
$sums = "$msiHash  CookCountyReleaseMonitor-v1.3.3-windows-x64.msi`n$exeHash  CookCountyReleaseMonitor-v1.3.3-windows-x64.exe`n"
[System.IO.File]::WriteAllText((Join-Path $distDir 'SHA256SUMS-windows.txt'), $sums, (New-Object System.Text.UTF8Encoding($false)))
Write-Host "MSI: $msiDist ($((Get-Item $msiDist).Length) bytes, SHA-256: $msiHash)"
Write-Host "EXE: $exeDist ($((Get-Item $exeDist).Length) bytes, SHA-256: $exeHash)"

if (-not $SkipLiveCheck) {
    Write-Host '=== 5. Live CCSO Portal Smoke Check ==='
    & $exeBuilt --check-once
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
