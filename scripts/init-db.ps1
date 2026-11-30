param(
    [ValidateSet('SchemaOnly', 'example', 'demo')]
    [string]$Seed = 'SchemaOnly',
    [string]$BaseDate = [TimeZoneInfo]::ConvertTimeBySystemTimeZoneId(
        [DateTimeOffset]::UtcNow, 'China Standard Time'
    ).ToString('yyyy-MM-dd', [Globalization.CultureInfo]::InvariantCulture)
)

. "$PSScriptRoot/native.ps1"
$PSNativeCommandUseErrorActionPreference = $false
$null = [datetime]::ParseExact($BaseDate, 'yyyy-MM-dd', [Globalization.CultureInfo]::InvariantCulture)

$db = Get-Settings -Keys $DbKeys
foreach ($key in @('DB_HOST', 'DB_PORT', 'DB_NAME', 'DB_USER', 'DB_PASSWORD')) {
    if ([string]::IsNullOrWhiteSpace($db[$key])) { throw "Set $key before initializing the project database." }
}

$psqlArgs = @(
    '-X', '-w', '-1', '-v', 'ON_ERROR_STOP=1', '-v', "base_date=$BaseDate",
    '-h', $db.DB_HOST, '-p', $db.DB_PORT, '-U', $db.DB_USER, '-d', $db.DB_NAME,
    '-c', 'SET LOCAL search_path TO public, pg_catalog;',
    '-c', 'DROP TABLE IF EXISTS course_applications, courses, registration_periods, users;',
    '-f', (Join-Path $ProjectRoot 'database/schema/001_schema.sql')
)
if ($Seed -ne 'SchemaOnly') {
    $psqlArgs += @('-f', (Join-Path $ProjectRoot "database/seeds/seed_$($Seed.ToLowerInvariant()).sql"))
}

$exitCode = Invoke-WithEnvironment @{ PGPASSWORD = $db.DB_PASSWORD; PGCONNECT_TIMEOUT = '3' } {
    & (Get-Psql) @psqlArgs | Out-Host
    $LASTEXITCODE
}
exit $exitCode
