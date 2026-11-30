. "$PSScriptRoot/native.ps1"
try { Invoke-WithEnvironment (Get-ClientSettings) { Invoke-Maven @('clean','verify') } }
catch { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }
exit 0
