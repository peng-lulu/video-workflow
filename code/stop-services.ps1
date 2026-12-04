$ErrorActionPreference = 'Continue'
$ports = @(8081, 5175)
$names = @{8081 = 'Backend'; 5175 = 'Frontend'}

Write-Host "========================================="
Write-Host "     Stop Frontend & Backend Services"
Write-Host "========================================="
Write-Host ""

foreach ($port in $ports) {
    Write-Host ("Stopping {0} (port {1})..." -f $names[$port], $port)
    $conns = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue
    if (-not $conns) {
        Write-Host "  Not listening, skip"
        continue
    }
    $procIds = $conns | Select-Object -ExpandProperty OwningProcess -Unique
    foreach ($targetPid in $procIds) {
        $procName = ''
        try { $procName = (Get-Process -Id $targetPid -ErrorAction Stop).ProcessName } catch {}
        Write-Host ("  Kill process tree PID: {0} ({1})" -f $targetPid, $procName)
        & taskkill /F /T /PID $targetPid 2>&1 | Out-Null
    }
}

Write-Host ""
Write-Host "Port status:"
$stillListening = $false
foreach ($port in $ports) {
    $c = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue
    if ($c) {
        Write-Host ("  WARN: {0} still occupied (PID {1})" -f $port, ($c.OwningProcess -join ','))
        $stillListening = $true
    } else {
        Write-Host ("  OK: {0} released" -f $port)
    }
}

Write-Host ""
if ($stillListening) {
    Write-Host "Some ports still occupied, check WARN above."
} else {
    Write-Host "All services stopped."
}
