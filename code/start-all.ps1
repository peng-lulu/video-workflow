
$ErrorActionPreference = "Stop"

$scriptPath = Split-Path -Parent $MyInvocation.MyCommand.Definition
$backendPath = Join-Path $scriptPath "backend"
$frontendPath = Join-Path $scriptPath "frontend"

Write-Host "=========================================" -ForegroundColor Cyan
Write-Host "     Comic Drama Factory - Start Script" -ForegroundColor Cyan
Write-Host "=========================================" -ForegroundColor Cyan
Write-Host ""

function Test-CommandExists {
    param([string]$command)
    $exists = $null -ne (Get-Command $command -ErrorAction SilentlyContinue)
    return $exists
}

Write-Host "[1/5] Checking environment dependencies..." -ForegroundColor Yellow

if (-not (Test-CommandExists "node")) {
    Write-Host "ERROR: Node.js not found. Please install Node.js first." -ForegroundColor Red
    Read-Host "Press any key to exit..."
    exit 1
}
Write-Host "  OK: Node.js installed" -ForegroundColor Green

if (-not (Test-CommandExists "npm")) {
    Write-Host "ERROR: npm not found. Please install Node.js first." -ForegroundColor Red
    Read-Host "Press any key to exit..."
    exit 1
}
Write-Host "  OK: npm installed" -ForegroundColor Green

Write-Host "[2/5] Setting up Java environment..." -ForegroundColor Yellow

$javaHome = "C:\Users\16422\.codebuddycn\extensions\redhat.java-1.54.0-win32-x64\jre\21.0.10-win32-x86_64"

if (-not (Test-Path $javaHome)) {
    Write-Host "ERROR: Java environment not found at: $javaHome" -ForegroundColor Red
    Read-Host "Press any key to exit..."
    exit 1
}

$env:JAVA_HOME = $javaHome
$env:PATH = "$javaHome\bin;$env:PATH"

Write-Host "  OK: Java 21 environment configured" -ForegroundColor Green

Write-Host "[3/5] Starting backend service in new window..." -ForegroundColor Yellow

if (-not (Test-Path $backendPath)) {
    Write-Host "ERROR: Backend directory not found: $backendPath" -ForegroundColor Red
    Read-Host "Press any key to exit..."
    exit 1
}

Start-Process -FilePath "cmd.exe" -ArgumentList "/c cd /d ""$backendPath"" && mvn spring-boot:run" -WindowStyle Minimized

Write-Host "  Backend service is starting in background window..." -ForegroundColor Cyan

Write-Host "[4/5] Waiting for backend to start..." -ForegroundColor Yellow
Start-Sleep -Seconds 15

try {
    $response = Invoke-WebRequest -Uri "http://localhost:8081/api/projects" -Method GET -UseBasicParsing -TimeoutSec 5
    Write-Host "  OK: Backend service started successfully (http://localhost:8081)" -ForegroundColor Green
} catch {
    Write-Host "  WARN: Backend may still be starting, continuing..." -ForegroundColor Yellow
    Start-Sleep -Seconds 5
}

Write-Host "[5/5] Starting frontend service..." -ForegroundColor Yellow

if (-not (Test-Path $frontendPath)) {
    Write-Host "ERROR: Frontend directory not found: $frontendPath" -ForegroundColor Red
    Read-Host "Press any key to exit..."
    exit 1
}

Set-Location $frontendPath

if (-not (Test-Path "node_modules")) {
    Write-Host "  Installing frontend dependencies..." -ForegroundColor Cyan
    npm install --registry=https://registry.npmmirror.com
    if ($LASTEXITCODE -ne 0) {
        Write-Host "ERROR: Failed to install frontend dependencies" -ForegroundColor Red
        Read-Host "Press any key to exit..."
        exit 1
    }
    Write-Host "  OK: Frontend dependencies installed" -ForegroundColor Green
}

Write-Host "  Starting Vite dev server..." -ForegroundColor Cyan
npm run dev

Set-Location $scriptPath
