param([ValidateSet('shell','health','ready','help')][string]$Command = 'help')
. "$PSScriptRoot/native.ps1"
try {
    $java = Get-Java
    $jar = Get-ExecJar client
    Invoke-WithEnvironment (Get-ClientSettings) {
        & $java -jar $jar $Command
    }
    exit $LASTEXITCODE
} catch { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }
