param(
    [ValidateSet('Small', 'Medium', 'Large', 'All')]
    [string]$Scale = 'All',
    [long]$Seed = 42,
    [string]$BaseDate = '2026-11-25',
    [switch]$KeepData,
    [string]$OutputRoot
)

. "$PSScriptRoot/native.ps1"
$PSNativeCommandUseErrorActionPreference = $false
try {
    $null = [datetime]::ParseExact($BaseDate, 'yyyy-MM-dd', [Globalization.CultureInfo]::InvariantCulture)
    if (!$OutputRoot) { $OutputRoot = Join-Path $ProjectRoot 'experiments/phase4/results/raw' }
    if (![IO.Path]::IsPathRooted($OutputRoot)) { $OutputRoot = Join-Path $ProjectRoot $OutputRoot }
    Invoke-WithEnvironment (Get-ClientSettings) { Invoke-Maven @('-pl', 'benchmark', '-am', 'clean', 'package') }
    $java = Get-Java
    $jar = Get-ExecJar benchmark
    $settings = Get-Settings -Keys $DbKeys
    $settings['PHASE4_CPU'] = ((Get-CimInstance -ClassName Win32_Processor).Name -join ' / ').Trim()
    Invoke-WithEnvironment $settings {
        & $java -jar $jar $Scale $Seed $BaseDate $OutputRoot ($KeepData.IsPresent.ToString().ToLowerInvariant())
    }
    exit $LASTEXITCODE
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}
