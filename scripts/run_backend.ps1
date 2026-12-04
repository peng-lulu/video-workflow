# 启动后端（后台常驻）
# 路径基于脚本自身位置解析；端口显式指定，避免 SERVER_PORT 环境变量覆盖
$repoRoot = Split-Path -Parent $PSScriptRoot
$jar = Join-Path $repoRoot 'code\backend\target\workflow-1.0.0.jar'
$port = 8081

if (-not (Test-Path $jar)) {
    throw "jar 不存在，请先跑 scripts/build_backend.ps1: $jar"
}

$java = "D:/Java/graalvm-jdk-17.0.9+11.1/bin/java.exe"
Write-Host "[run] jar  = $jar"
Write-Host "[run] port = $port"

& $java -jar $jar "--server.port=$port"
