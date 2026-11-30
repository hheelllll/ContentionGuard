# Shared by the project scripts. Keep configuration changes within each child invocation.
$ErrorActionPreference = 'Stop'
$ProjectRoot = Split-Path -Parent $PSScriptRoot
$RunRoot = Join-Path $ProjectRoot '.run'
$StatePath = Join-Path $RunRoot 'active.json'
$DbKeys = @('DB_HOST','DB_PORT','DB_NAME','DB_USER','DB_PASSWORD','DB_POOL_MAX_SIZE','DB_SCHEMA')
$SettingKeys = @('SERVER_HOST','SERVER_PORT','CLIENT_BASE_URL') + $DbKeys

function Get-Settings {
    param([string[]]$Keys = $SettingKeys)
    $values = @{}
    $file = Join-Path $ProjectRoot '.env'
    if (Test-Path -LiteralPath $file) {
        $lineNumber = 0
        foreach ($line in [IO.File]::ReadAllLines($file, [Text.Encoding]::UTF8)) {
            $lineNumber++
            if ($line -match '^\s*(#|$)') { continue }
            if ($line -cnotmatch '^([A-Z][A-Z0-9_]*)=(.*)$' -or $Matches[1] -cnotin $SettingKeys) {
                throw "Invalid configuration key or syntax at .env line $lineNumber."
            }
            $key = $Matches[1]
            if ($key -cin $Keys) {
                if ($values.ContainsKey($key)) { throw "Duplicate $key at .env line $lineNumber." }
                $values[$key] = $Matches[2]
            }
        }
    }
    foreach ($key in $Keys) {
        $override = [Environment]::GetEnvironmentVariable($key, 'Process')
        if ($null -ne $override) { $values[$key] = $override }
    }
    return $values
}

function Invoke-WithEnvironment {
    param([hashtable]$Values, [scriptblock]$Action)
    $previous = @{}
    try {
        foreach ($key in $Values.Keys) {
            $previous[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
            if ($null -eq $Values[$key]) { Remove-Item -LiteralPath "Env:$key" -ErrorAction SilentlyContinue }
            else { [Environment]::SetEnvironmentVariable($key, $Values[$key], 'Process') }
        }
        & $Action
    } finally {
        foreach ($key in $previous.Keys) {
            if ($null -eq $previous[$key]) { Remove-Item -LiteralPath "Env:$key" -ErrorAction SilentlyContinue }
            else { [Environment]::SetEnvironmentVariable($key, $previous[$key], 'Process') }
        }
    }
}

function Get-ClientSettings {
    $settings = Get-Settings -Keys @('CLIENT_BASE_URL')
    foreach ($key in ($DbKeys + @('PGPASSWORD','PGPASSFILE'))) { $settings[$key] = $null }
    return $settings
}

function Get-Java {
    if ($env:JAVA_HOME) { $java = Join-Path $env:JAVA_HOME 'bin/java.exe' }
    else { $java = (Get-Command java.exe -ErrorAction Stop).Source }
    if (!(Test-Path -LiteralPath $java -PathType Leaf)) { throw 'JAVA_HOME must point to a Java 21 JDK.' }
    if (!(Test-Path -LiteralPath (Join-Path (Split-Path $java) 'javac.exe') -PathType Leaf)) {
        throw 'javac.exe is missing. Select a full Java 21 JDK using JAVA_HOME.'
    }
    $version = @(& $java --version)[0]
    if ($LASTEXITCODE -ne 0 -or $version -notmatch '^(java|openjdk) 21([. +\-]|$)') {
        throw "Java 21 required. Detected: $version"
    }
    return $java
}

function Get-ExecJar([string]$Module) {
    $jars = @(Get-ChildItem -LiteralPath (Join-Path $ProjectRoot "$Module/target") -Filter "$Module-*-exec.jar" -File -ErrorAction SilentlyContinue)
    if ($jars.Count -ne 1) { throw "Expected one executable $Module JAR. Run scripts/build.ps1." }
    return $jars[0].FullName
}

function Invoke-Maven([string[]]$Goals) {
    $null = Get-Java
    # All arguments here come from the fixed lifecycle commands in build.ps1 and test.ps1.
    $info = New-Object Diagnostics.ProcessStartInfo
    $info.FileName = $env:ComSpec
    $info.Arguments = '/d /c mvnw.cmd -B -ntp ' + ($Goals -join ' ')
    $info.WorkingDirectory = $ProjectRoot
    $info.UseShellExecute = $false
    $process = [Diagnostics.Process]::Start($info)
    try {
        if (!$process.WaitForExit(900000)) {
            & taskkill.exe /PID $process.Id /T /F | Out-Null
            throw 'Maven exceeded 15 minutes.'
        }
        if ($process.ExitCode -ne 0) { throw "Maven exited with code $($process.ExitCode)." }
    } finally {
        $process.Dispose()
    }
}

function Enter-LifecycleLock {
    [void][IO.Directory]::CreateDirectory($RunRoot)
    try {
        return [IO.File]::Open((Join-Path $RunRoot 'lifecycle.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
    } catch [IO.IOException] {
        throw 'Another server start or stop operation is in progress.'
    }
}

function Read-ActiveServer {
    if (!(Test-Path -LiteralPath $StatePath)) { return }
    $state = Get-Content -LiteralPath $StatePath -Raw | ConvertFrom-Json
    if ($state.launch -notmatch '^[0-9a-f]{32}$') { throw 'Invalid server lifecycle metadata.' }
    return $state
}

function Test-ActiveProcess($State) {
    $process = Get-Process -Id $State.processId -ErrorAction SilentlyContinue
    return ($null -ne $process -and $process.StartTime.ToUniversalTime().Ticks.ToString() -eq $State.startTicks)
}

function Get-Psql {
    $command = Get-Command psql.exe -ErrorAction SilentlyContinue
    if ($command) { return $command.Source }
    $standard = Join-Path $env:ProgramFiles 'PostgreSQL/16/bin/psql.exe'
    if (Test-Path -LiteralPath $standard) { return $standard }
    throw 'psql.exe unavailable. Add the actual PostgreSQL bin directory to this session PATH.'
}

function Test-Postgres {
    $settings = Get-Settings -Keys $DbKeys
    $pg = @{ PGCONNECT_TIMEOUT='3'; PGOPTIONS='-c statement_timeout=3000' }
    if (!$settings['DB_PASSWORD']) { throw 'DB_PASSWORD is required to test the project role.' }
    $pg['PGPASSWORD'] = $settings['DB_PASSWORD']
    $defaults = @{ DB_HOST='127.0.0.1'; DB_PORT='5432'; DB_USER='contentionguard'; DB_NAME='contentionguard' }
    foreach ($key in $defaults.Keys) {
        if (!$settings.ContainsKey($key)) { $settings[$key] = $defaults[$key] }
    }
    $psql = Get-Psql
    Invoke-WithEnvironment $pg {
        $result = & $psql -X -w -h $settings.DB_HOST -p $settings.DB_PORT -U $settings.DB_USER -d $settings.DB_NAME `
            -v ON_ERROR_STOP=1 -At -c "SELECT current_setting('server_version_num'), inet_server_addr(), inet_server_port(), 1"
        if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL connection or probe query failed.' }
        if ($result -notmatch '^16\d{4}\|[^|]+\|\d+\|1$') { throw "PostgreSQL 16 required. Probe: $result" }
        Write-Host "PostgreSQL (version_num|address|port|probe): $result"
    }
}
