param(
    [ValidateRange(1, [int]::MaxValue)]
    [int]$Repeats = 5,
    [switch]$KeepData
)

. "$PSScriptRoot/native.ps1"
$PSNativeCommandUseErrorActionPreference = $false
try {
    Invoke-WithEnvironment (Get-ClientSettings) { Invoke-Maven @('-pl', 'server,verifier', '-am', 'package') }
    $java = Get-Java
    $verifier = Get-ExecJar verifier
    $server = Get-ExecJar server
    $out = Join-Path $ProjectRoot 'experiments/phase5/results/raw'
    Invoke-WithEnvironment (Get-Settings -Keys $DbKeys) {
        & $java -jar $verifier run $Repeats ($KeepData.IsPresent.ToString().ToLowerInvariant()) $out $server
    }
    exit $LASTEXITCODE
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    exit 1
}
