param(
    [ValidateSet('Check','Pilot','Full','Single','BatchCheck','BatchPilot','AdaptiveCheck','AdaptivePilot','Phase7','DynamicHotspot','Capacity')]
    [string]$Mode = 'Single',
    [ValidateSet('B1','B2','B3','B4','P1-Fixed','P1-Adaptive')]
    [string]$Strategy = 'B1',
    [ValidateSet('W1','W2','W3','W4','CAP')]
    [string]$Workload = 'W1',
    [ValidateSet(1,4,8,16,32,64)]
    [int]$Workers = 32,
    [ValidateSet('0','0.0','0.8','1.2')]
    [string]$Theta = '1.2',
    [ValidateRange(1,10)]
    [int]$Repeats,
    [long]$Seed = 42,
    [ValidateSet('Small','Medium','Large')]
    [string]$Scale = 'Large',
    [int]$Requests,
    [ValidateSet(1,2,4,8,16,32)]
    [int]$BatchSize = 8,
    [ValidateSet('Balanced','Cautious')]
    [string]$AdaptiveProfile = 'Cautious',
    [switch]$KeepData,
    [string]$OutputRoot
)

. "$PSScriptRoot/native.ps1"
$PSNativeCommandUseErrorActionPreference = $false
try {
    if (!$PSBoundParameters.ContainsKey('Repeats')) { $Repeats = if ($Mode -in @('Full','Phase7','DynamicHotspot')) { 3 } else { 1 } }
    if (!$PSBoundParameters.ContainsKey('Requests')) { $Requests = if ($Mode -eq 'Pilot') { 400 } else { 1500 } }
    if (!$PSBoundParameters.ContainsKey('Seed')) {
        if ($Mode -eq 'BatchPilot') { $Seed = 43 }
        if ($Mode -eq 'AdaptivePilot') { $Seed = 44 }
    }
    $phase = if ($Mode -in @('BatchCheck','BatchPilot','AdaptiveCheck','AdaptivePilot','Phase7','DynamicHotspot','Capacity') -or $Strategy.StartsWith('P1-')) { 'phase7' } else { 'phase6' }
    if (!$OutputRoot) { $OutputRoot = Join-Path $ProjectRoot "experiments/$phase/results/raw" }
    if (![IO.Path]::IsPathRooted($OutputRoot)) { $OutputRoot = Join-Path $ProjectRoot $OutputRoot }
    Invoke-WithEnvironment (Get-ClientSettings) { Invoke-Maven @('-pl', 'benchmark', '-am', 'package', '-DskipTests') }

    $settings = Get-Settings -Keys $DbKeys
    $settings['CG_OLTP_COMMIT'] = 'source-archive'
    if (Test-Path -LiteralPath (Join-Path $ProjectRoot '.git')) {
        $settings['CG_OLTP_COMMIT'] = & git -C $ProjectRoot rev-parse HEAD
        if ($LASTEXITCODE) { throw 'Could not determine Git baseline' }
    }
    $pom = [xml](Get-Content -Raw -LiteralPath (Join-Path $ProjectRoot 'pom.xml'))
    $sourceFiles = @(
        Get-Item -LiteralPath (Join-Path $ProjectRoot 'pom.xml'), (Join-Path $ProjectRoot '.mvn/wrapper/maven-wrapper.properties')
        foreach ($module in $pom.project.modules.module) {
            Get-Item -LiteralPath (Join-Path $ProjectRoot "$module/pom.xml")
            Get-ChildItem -LiteralPath (Join-Path $ProjectRoot "$module/src") -Recurse -File -Filter '*.java'
        }
        Get-ChildItem -LiteralPath (Join-Path $ProjectRoot 'database') -Recurse -File -Filter '*.sql'
        Get-ChildItem -LiteralPath $PSScriptRoot -File -Filter '*.ps1'
    )
    [string[]]$paths = $sourceFiles | ForEach-Object { $_.FullName.Substring($ProjectRoot.Length + 1).Replace('\', '/') }
    [Array]::Sort($paths, [StringComparer]::Ordinal)
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        $entries = foreach ($path in $paths) {
            $source = [IO.File]::ReadAllText((Join-Path $ProjectRoot $path)).Replace("`r`n", "`n")
            $hex = [BitConverter]::ToString($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($source))).Replace('-', '')
            "$hex $path"
        }
        $digest = $sha.ComputeHash([Text.Encoding]::UTF8.GetBytes(($entries -join "`n")))
        $settings['CG_OLTP_SOURCE'] = [BitConverter]::ToString($digest).Replace('-', '').ToLowerInvariant()
    } finally {
        $sha.Dispose()
    }
    $settings['CG_OLTP_CPU'] = ((Get-CimInstance Win32_Processor).Name -join ' / ').Trim()
    $settings['CG_OLTP_RAM'] = [string](Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory

    $java = Get-Java
    $jar = Get-ExecJar benchmark
    $keep = $KeepData.IsPresent.ToString().ToLowerInvariant()
    Invoke-WithEnvironment $settings {
        & $java '-Xmx1g' -cp $jar io.contentionguard.benchmark.OltpBenchmark $Mode $OutputRoot $Seed $Repeats $keep $Scale.ToUpperInvariant() $Requests $Strategy $Workload $Workers $Theta $BatchSize $AdaptiveProfile
    }
    exit $LASTEXITCODE
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}
