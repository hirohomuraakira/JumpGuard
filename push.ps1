# 一键提交并推送到 GitHub
#
# 用法：
#   .\push.ps1                  自动生成提交信息（当前时间）
#   .\push.ps1 "修了xxx问题"     用自定义提交信息
#
# 说明：只提交源码和文档；APK、签名文件、构建中间产物已在 .gitignore 里排除。

param([string]$Message = "")

$ErrorActionPreference = "Stop"
Set-Location -LiteralPath $PSScriptRoot

if (-not $Message) {
    $Message = "更新 " + (Get-Date -Format "yyyy-MM-dd HH:mm")
}

git add -A

$staged = git diff --cached --name-only
if (-not $staged) {
    Write-Host "没有需要提交的改动。"
    return
}

Write-Host "本次提交的文件："
$staged | ForEach-Object { Write-Host "  $_" }

git commit -m $Message
if ($LASTEXITCODE -ne 0) {
    Write-Host "提交失败，已中止。"
    return
}

# 国内访问 GitHub 经常被重置，失败自动重试几次
$pushed = $false
for ($i = 1; $i -le 4; $i++) {
    Write-Host "推送中（第 $i 次）..."
    git push
    if ($LASTEXITCODE -eq 0) {
        $pushed = $true
        break
    }
    if ($i -lt 4) { Start-Sleep -Seconds 5 }
}

if (-not $pushed) {
    Write-Host ""
    Write-Host "推送失败，提交已保存在本地。稍后重跑本脚本即可，或检查：gh auth status"
    return
}

Write-Host ""
Write-Host "已推送：https://github.com/hirohomuraakira/JumpGuard"
