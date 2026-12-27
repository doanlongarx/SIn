# SIn — 1-Click GitHub Release Publisher (uses `gh` CLI)
# Usage: .\publish_github_release.ps1 -Tag "v3.2.0" -Notes "SIn release notes"
param(
    [string]$Repo = "doanlongarx/SIn",
    [string]$Tag = "v3.2.0",
    [string]$Notes = "SIn: Giao diện Swiss Micrographics 3 chế độ + Cập nhật OTA từ GitHub"
)

$outDir = "D:\STORAGE - D\SETUP\WINDOWS\App Long\SIn"
$apk = Get-ChildItem "$outDir\SIn-Android-*.apk" | Sort-Object LastWriteTime -Descending | Select-Object -First 1
$rbz = Get-ChildItem "$outDir\SIn_SketchUp_*.rbz" | Sort-Object LastWriteTime -Descending | Select-Object -First 1

if (-not $apk -or -not $rbz) {
    Write-Error "Không tìm thấy đủ file APK và RBZ trong $outDir"
    exit 1
}

# Create repo if it does not exist yet
gh repo view $Repo 2>$null | Out-Null
if ($LASTEXITCODE -ne 0) {
    Write-Host "Creating public GitHub repository $Repo..."
    gh repo create $Repo --public --description "SIn — Architectural Laser Survey App (Android + SketchUp Plugin)"
}

Write-Host "Publishing release $Tag to $Repo with $($apk.Name) & $($rbz.Name)..."
gh release create $Tag $apk.FullName $rbz.FullName --repo $Repo --title "SIn $Tag" --notes $Notes
