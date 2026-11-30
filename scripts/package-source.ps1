param([string]$Revision = 'HEAD')

# Package committed blobs, including the wrapper's hidden configuration.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$tree = & git -C $root rev-parse --verify --end-of-options "$Revision^{tree}"
if ($LASTEXITCODE) { throw 'Cannot resolve the requested source tree.' }

$report = & git -C $root -c i18n.logOutputEncoding=utf-8 show "${tree}:docs/REPRODUCIBILITY.md"
if ($LASTEXITCODE) { throw 'Missing reproducibility guide in this source tree.' }
$marker = [Array]::IndexOf($report, '<!-- detached-receipt -->')
if ($marker -lt 1) { throw 'Missing boundary between the guide and its post-build receipt.' }
$scratch = Join-Path $root ('.run/package-' + [guid]::NewGuid().ToString('N'))
$delivery = Join-Path $root 'submission'
[void][IO.Directory]::CreateDirectory($scratch)
[void][IO.Directory]::CreateDirectory($delivery)
$guide = Join-Path $scratch 'REPRODUCIBILITY.md'
$zip = Join-Path $delivery 'ContentionGuard-Source-Candidate.zip'
try {
    # The archive includes the guide. The measured receipt (including this ZIP's hash) accompanies it.
    [IO.File]::WriteAllText($guide, (($report[0..($marker - 1)] -join "`n").TrimEnd() + "`n"), [Text.UTF8Encoding]::new($false))
    $stamp = '2026-11-30T00:00:00Z'
    [IO.File]::SetLastWriteTimeUtc($guide, [DateTimeOffset]::Parse($stamp).UtcDateTime)
    & git -C $root -c core.autocrlf=false archive --format=zip "--mtime=$stamp" "--output=$zip" `
        --prefix=ContentionGuard/docs/ "--add-file=$guide" --prefix=ContentionGuard/ $tree
    if ($LASTEXITCODE) { throw 'git archive failed.' }
    Get-FileHash -LiteralPath $zip -Algorithm SHA256
} finally {
    if (Test-Path -LiteralPath $guide) { Remove-Item -LiteralPath $guide }
    [IO.Directory]::Delete($scratch)
}
