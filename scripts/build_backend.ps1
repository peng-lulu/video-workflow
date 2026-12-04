# 构建后端 jar
# 路径全部基于脚本自身位置解析 —— 目录重整/换机器都不会失效
$ErrorActionPreference = 'Continue'

$repoRoot = Split-Path -Parent $PSScriptRoot
$backendDir = Join-Path $repoRoot 'code\backend'
$pom = Join-Path $backendDir 'pom.xml'
$log = Join-Path $repoRoot 'build_backend.log'

$env:JAVA_HOME = "D:/Java/graalvm-jdk-17.0.9+11.1"
$env:M2_HOME = "D:/Java/apache-maven-3.6.3"

Write-Host "[build] repo    = $repoRoot"
Write-Host "[build] pom     = $pom"
Write-Host "[build] log     = $log"

if (-not (Test-Path $pom)) { throw "pom.xml 不存在: $pom" }

& "$env:M2_HOME/bin/mvn.cmd" -f $pom clean package -DskipTests *> $log 2>&1
$exit = $LASTEXITCODE
Add-Content -Path $log -Value "`n=== BUILD EXIT CODE: $exit ==="

$jar = Join-Path $backendDir 'target\workflow-1.0.0.jar'
if ($exit -eq 0 -and (Test-Path $jar)) {
    Write-Host "[build] OK -> $jar"
} else {
    Write-Host "[build] FAILED (exit=$exit), see $log"
}
exit $exit
