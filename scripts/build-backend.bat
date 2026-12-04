@echo off
REM Backend builder. Uses correct JDK17 + mvn.cmd (not the unix mvn script).
setlocal
set JAVA_HOME=D:/Java/graalvm-jdk-17.0.9+11.1
set M2_HOME=D:/Java/apache-maven-3.6.3
set PATH=%JAVA_HOME%\bin;%M2_HOME%\bin;%PATH%
cd /d D:\Knowlege\Knowlege\video-generate\video-workflow\code\backend
call "%M2_HOME%\bin\mvn.cmd" clean package -DskipTests
endlocal
