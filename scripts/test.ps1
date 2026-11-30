param([switch]$Integration)
. "$PSScriptRoot/native.ps1"
try {
    if ($Integration) {
        Invoke-WithEnvironment (Get-Settings) { Invoke-Maven @('-pl','integration-tests','-Pintegration','verify') }
    } else {
        Invoke-WithEnvironment (Get-ClientSettings) { Invoke-Maven @('test') }
    }
} catch { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }
exit 0
