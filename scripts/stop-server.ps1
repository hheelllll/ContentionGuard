. "$PSScriptRoot/native.ps1"
$lock = $null
try {
    $lock = Enter-LifecycleLock
    $state = Read-ActiveServer
    if ($state) {
        if (Test-ActiveProcess $state) {
            $control = Join-Path $RunRoot $state.launch
            [IO.File]::WriteAllText((Join-Path $control 'stop'), '')
            $timer = [Diagnostics.Stopwatch]::StartNew()
            while (Test-ActiveProcess $state) {
                if ($timer.Elapsed.TotalSeconds -ge 20) { throw "Server shutdown exceeded 20 seconds. Logs: $control" }
                Start-Sleep -Milliseconds 200
            }
        }
        Remove-Item -LiteralPath $StatePath
        Write-Host 'Project server stopped.'
    } else { Write-Host 'No managed server is registered.' }
} catch { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }
finally { if ($lock) { $lock.Dispose() } }
exit 0
