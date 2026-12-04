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

git push
if ($LASTEXITCODE -ne 0) {
    Write-Host "推送失败，检查网络或登录状态（gh auth status）。"
    return
}

Write-Host ""
Write-Host "已推送：https://github.com/hirohomuraakira/JumpGuard"
