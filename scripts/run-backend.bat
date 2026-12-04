@echo off
REM Backend launcher. Explicit --server.port=8081 to avoid SERVER_PORT env override.
setlocal
set JAVA_HOME=D:/Java/graalvm-jdk-17.0.9+11.1
set PATH=%JAVA_HOME%\bin;%PATH%
cd /d D:\Knowlege\Knowlege\video-generate\video-workflow\code\backend
java -jar target\workflow-1.0.0.jar --server.port=8081
endlocal
