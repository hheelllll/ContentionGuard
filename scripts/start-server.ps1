. "$PSScriptRoot/native.ps1"
$lock = $null
try {
    $java = Get-Java
    $jar = Get-ExecJar server
    $settings = Get-Settings
    $lock = Enter-LifecycleLock
    $state = Read-ActiveServer
    if ($state -and (Test-ActiveProcess $state)) { throw 'This project already has a running server.' }
    $launch = [guid]::NewGuid().ToString('N')
    $control = Join-Path $RunRoot $launch
    [void][IO.Directory]::CreateDirectory($control)
    $process = Invoke-WithEnvironment $settings {
        Start-Process -FilePath $java -ArgumentList @('-jar', ('"' + $jar + '"'), '--control-dir', ('"' + $control + '"')) `
            -WorkingDirectory $ProjectRoot -WindowStyle Hidden -PassThru `
            -RedirectStandardOutput (Join-Path $control 'stdout.log') -RedirectStandardError (Join-Path $control 'stderr.log')
    }
    try {
        if ($process.HasExited) { throw "Server exited with code $($process.ExitCode). Logs: $control" }
        $state = @{ launch=$launch; processId=$process.Id; startTicks=$process.StartTime.ToUniversalTime().Ticks.ToString() }
        [IO.File]::WriteAllText($StatePath, ($state | ConvertTo-Json))
        $timer = [Diagnostics.Stopwatch]::StartNew()
        while (!(Test-Path -LiteralPath (Join-Path $control 'started'))) {
            if ($process.HasExited) { throw "Server exited with code $($process.ExitCode). Logs: $control" }
            if ($timer.Elapsed.TotalSeconds -ge 20) { throw "Server startup exceeded 20 seconds. Logs: $control" }
            Start-Sleep -Milliseconds 200
        }
    } catch {
        [IO.File]::WriteAllText((Join-Path $control 'stop'), '')
        throw
    }
    Write-Host "HTTP server started (PID $($process.Id)). Use /ready to check PostgreSQL. Logs: $control"
} catch { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }
finally { if ($lock) { $lock.Dispose() } }
exit 0
