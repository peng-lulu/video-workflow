$projectId = "13d02d61-0670-4c67-98a2-a6fd18114eee"
Write-Host "Monitoring project: $projectId"
for ($i = 0; $i -lt 30; $i++) {
    Start-Sleep -Seconds 3
    try {
        $project = Invoke-RestMethod -Uri "http://localhost:8000/api/projects/$projectId" -Method Get -TimeoutSec 5
        Write-Host "[$($i*3)s] Status: $($project.status), Traces: $($project.traceLog.Count), Chars: $($project.characters.Count), Scenes: $($project.scenes.Count), Props: $($project.props.Count), Storyboard: $(if ($project.storyboard) { 'yes' } else { 'no' })"
        if ($project.traceLog.Count -gt 0) {
            $lastTrace = $project.traceLog[$project.traceLog.Count - 1]
            Write-Host "      Last trace: $($lastTrace.agent) - $($lastTrace.action) [$($lastTrace.status)]"
        }
        if ($project.status -eq "completed" -or $project.status -eq "draft") {
            Write-Host "Project finished!"
            break
        }
    } catch {
        Write-Host "[$($i*3)s] Error: $_"
    }
}
