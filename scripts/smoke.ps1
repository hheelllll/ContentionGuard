. "$PSScriptRoot/native.ps1"
$failed = $false
function Test-Step([string]$Name, [scriptblock]$Check) {
    try { & $Check; Write-Host "PASS $Name" }
    catch { [Console]::Error.WriteLine("FAIL $Name - $($_.Exception.Message)"); $script:failed = $true }
}
try {
    $settings = Get-Settings -Keys @('CLIENT_BASE_URL')
    $base = 'http://127.0.0.1:8080'
    if ($settings.ContainsKey('CLIENT_BASE_URL')) { $base = $settings.CLIENT_BASE_URL.TrimEnd('/') }
    Test-Step 'PostgreSQL 16 and project credentials' { Test-Postgres }
    foreach ($command in @('health','ready')) {
        Test-Step "HTTP /$command" {
            $response = Invoke-WebRequest -Uri "$base/$command" -TimeoutSec 8 -UseBasicParsing -MaximumRedirection 0
            $expected = @{health='UP'; ready='READY'}[$command]
            if ($response.StatusCode -ne 200 -or ($response.Content | ConvertFrom-Json).status -cne $expected) {
                throw 'Unexpected probe response.'
            }
        }
        Test-Step "Independent CLI $command" {
            & "$PSScriptRoot/start-client.ps1" $command
            if ($LASTEXITCODE -ne 0) { throw "Client exited with code $LASTEXITCODE." }
        }
    }
} catch { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }
if ($failed) { exit 1 }
exit 0
