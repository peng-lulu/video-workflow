
@echo off
chcp 65001 >nul
title Comic Drama Factory - Start Script

echo =========================================
echo      Comic Drama Factory - Start Script
echo =========================================
echo.

:check_env
echo [1/5] Checking environment dependencies...

where node >nul 2>&1
if %errorlevel% neq 0 (
    echo ERROR: Node.js not found. Please install Node.js first.
    pause
    exit /b 1
)
echo   OK: Node.js installed

where npm >nul 2>&1
if %errorlevel% neq 0 (
    echo ERROR: npm not found. Please install Node.js first.
    pause
    exit /b 1
)
echo   OK: npm installed

:set_java
echo [2/5] Setting up Java environment...

set JAVA_HOME=D:\Java\graalvm-jdk-17.0.9+11.1

if not exist "%JAVA_HOME%" (
    echo ERROR: Java environment not found at: %JAVA_HOME%
    pause
    exit /b 1
)
set PATH=%JAVA_HOME%\bin;%PATH%
echo   OK: Java 17 GraalVM configured

:start_backend
echo [3/5] Starting backend service...

set BACKEND_DIR=%~dp0backend
if not exist "%BACKEND_DIR%" (
    echo ERROR: Backend directory not found: %BACKEND_DIR%
    pause
    exit /b 1
)

set JAR_FILE=%BACKEND_DIR%\target\workflow-1.0.0.jar
cd /d "%BACKEND_DIR%"
echo   Building backend (mvn package)...
call "D:\Java\apache-maven-3.6.3\bin\mvn.cmd" package -DskipTests -q
if %errorlevel% neq 0 (
    echo ERROR: Backend build failed!
    pause
    exit /b 1
)
echo   OK: Build complete
cd /d "%~dp0"

start "Backend Service" /min cmd /c "cd /d "%BACKEND_DIR%\target" && "%JAVA_HOME%\bin\java" -jar "%JAR_FILE%" --server.port=8081"
echo   Backend service starting on port 8081...

:wait_backend
echo [4/5] Waiting for backend to start...
timeout /t 15 /nobreak >nul

curl -s http://localhost:8081/api/projects >nul 2>&1
if %errorlevel% equ 0 (
    echo   OK: Backend service started successfully (http://localhost:8081)
) else (
    echo   WARN: Backend may still be starting, continuing...
    timeout /t 5 /nobreak >nul
)

:start_frontend
echo [5/5] Starting frontend service...

set FRONTEND_DIR=%~dp0frontend
if not exist "%FRONTEND_DIR%" (
    echo ERROR: Frontend directory not found: %FRONTEND_DIR%
    pause
    exit /b 1
)

cd /d "%FRONTEND_DIR%"

if not exist "node_modules" (
    echo   Installing frontend dependencies...
    npm install --registry=https://registry.npmmirror.com
    if %errorlevel% neq 0 (
        echo ERROR: Failed to install frontend dependencies
        pause
        exit /b 1
    )
    echo   OK: Frontend dependencies installed
)

echo   Starting Vite dev server...
echo.
echo =========================================
echo      Services starting...
echo =========================================
echo.
echo   Frontend: http://localhost:5175
echo   Backend: http://localhost:8081
echo.
echo   Press Ctrl+C to stop frontend service
echo.

npm run dev
