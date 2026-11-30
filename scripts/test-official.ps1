param(
    [ValidateSet('Example', 'Demo', 'All')]
    [string]$Suite = 'All'
)

. "$PSScriptRoot/native.ps1"
$PSNativeCommandUseErrorActionPreference = $false

$groups = [ordered]@{}
$classes = @()
if ($Suite -in @('Example', 'All')) {
    $groups['Example Set - Standard Workflow'] = @(1..22 | ForEach-Object { 'C{0:00}' -f $_ })
    $groups['Example Set - Edge Cases'] = @(1..4 | ForEach-Object { "C-E$_" })
    $classes += 'OfficialExampleIT'
}
if ($Suite -in @('Demo', 'All')) {
    $groups['Official Test Set - Student'] = @(1..7 | ForEach-Object { "C-U$_" })
    $groups['Official Test Set - Admin'] = @(1..6 | ForEach-Object { "C-A$_" })
    $classes += 'OfficialDemoIT'
}

& "$PSScriptRoot/build.ps1"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$expected = @($groups.Values | ForEach-Object { $_ })
$results = @{}
$invalidMarkers = [System.Collections.Generic.List[string]]::new()
$mavenExit = Invoke-WithEnvironment (Get-Settings) {
    Push-Location -LiteralPath $ProjectRoot
    try {
        $arguments = @('-B', '-ntp', '-Dstyle.color=never', '-pl', 'integration-tests', '-Pintegration',
            "-Dit.test=$($classes -join ',')", 'verify')
        & '.\mvnw.cmd' @arguments | ForEach-Object {
            if ($_ -match '^\[OFFICIAL-CASE\] (PASS|FAIL) (C(?:\d{2}|-[EUA]\d+)) ') {
                $status, $id = $Matches[1], $Matches[2]
                if ($id -notin $expected -or $results.ContainsKey($id)) {
                    $invalidMarkers.Add("Unexpected or repeated case ID: $id")
                } else {
                    $results[$id] = $status
                }
            }
            Write-Host $_
        }
        $LASTEXITCODE
    } finally {
        Pop-Location
    }
}

foreach ($message in $invalidMarkers) { [Console]::Error.WriteLine($message) }
foreach ($id in $expected) {
    if (!$results.ContainsKey($id)) { Write-Host "[OFFICIAL-CASE] NOT RUN $id (no result from Failsafe)" }
}

Write-Host ''
$passed = 0
foreach ($group in $groups.GetEnumerator()) {
    $count = @($group.Value | Where-Object { $results[$_] -eq 'PASS' }).Count
    $passed += $count
    Write-Host ('{0,-36} {1,2}/{2}' -f ($group.Key + ':'), $count, $group.Value.Count)
}
Write-Host ('{0,-36} {1,2}/{2}' -f 'Overall:', $passed, $expected.Count)
if ($mavenExit -ne 0) { exit $mavenExit }
if ($invalidMarkers.Count -or $passed -ne $expected.Count) { exit 1 }
exit 0
