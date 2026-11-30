. "$PSScriptRoot/native.ps1"
$failed = $false
function Test-Requirement([scriptblock]$Check) {
    try { & $Check } catch { [Console]::Error.WriteLine($_.Exception.Message); $script:failed = $true }
}
Write-Host "Windows: $([Environment]::OSVersion.VersionString); workspace: $ProjectRoot"
Write-Host "JAVA_HOME: $env:JAVA_HOME"
Test-Requirement { $java = Get-Java; & $java --version; if ($LASTEXITCODE) { throw 'Java failed.' } }
Test-Requirement { Invoke-Maven @('--version') }
if (Test-Path -LiteralPath (Join-Path $ProjectRoot '.git')) {
    Test-Requirement { & git --version; if ($LASTEXITCODE) { throw 'Git failed.' } }
} else { Write-Host 'Source archive: Git metadata is optional.' }
Test-Requirement {
    $services = @(Get-CimInstance Win32_Service -Filter "PathName LIKE '%pg_ctl%' OR PathName LIKE '%postgres.exe%' OR Name LIKE '%postgres%'")
    if ($services.Count -eq 0) { Write-Host 'No PostgreSQL Windows service found.' }
    $services | Select-Object Name,State | Format-Table
    $servers = @(Get-Process -Name postgres -ErrorAction SilentlyContinue)
    if ($servers.Count) {
        Get-NetTCPConnection -State Listen | Where-Object OwningProcess -in $servers.Id |
            Select-Object LocalAddress,LocalPort,OwningProcess | Format-Table
    }
}
Test-Requirement { $psql = Get-Psql; & $psql --version; if ($LASTEXITCODE) { throw 'psql failed.' } }
Test-Requirement { Test-Postgres }
if ($failed) { exit 1 }
exit 0
