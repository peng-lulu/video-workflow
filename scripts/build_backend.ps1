$ErrorActionPreference = 'Continue'
$env:JAVA_HOME = "D:/Java/graalvm-jdk-17.0.9+11.1"
$env:M2_HOME = "D:/Java/apache-maven-3.6.3"
$log = "D:/Knowlege/Knowlege/video-generate/video-workflow/build5.log"
$pom = "D:/Knowlege/Knowlege/video-generate/video-workflow/code/backend/pom.xml"
& "$env:M2_HOME/bin/mvn.cmd" -f $pom clean package -DskipTests *> $log 2>&1
$exit = $LASTEXITCODE
Add-Content -Path $log -Value "`n=== BUILD EXIT CODE: $exit ==="
