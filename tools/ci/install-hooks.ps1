#requires -Version 7.2
<#
.SYNOPSIS
    Installs or removes the pre-push git hook that runs the fast local CI profile.

.DESCRIPTION
    Opt-in. Nothing installs this hook by itself. Once installed, every `git push` runs
    `tools/ci/run.ps1 -Profile fast` first and is blocked when a stage fails or another
    run holds the lock. Bypass one push with `git push --no-verify` only when there is a
    reason, and say why in the pull request.

    The script only touches a pre-push hook that it wrote (the file carries a marker line).
    An existing hook that is not ours is left alone unless -Force is given.

.PARAMETER Remove
    Remove the hook, if this script wrote it.

.PARAMETER Force
    Replace an existing pre-push hook that this script did not write.

.EXAMPLE
    pwsh -NoProfile -File tools/ci/install-hooks.ps1
#>
[CmdletBinding()]
param(
    [switch]$Remove,
    [switch]$Force
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$marker = '# photon-transfer-protocol: local CI pre-push hook (tools/ci/install-hooks.ps1)'
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path

# `--git-path` gives the hooks directory for this checkout, including linked worktrees.
$hooksRelative = (git -C $repo rev-parse --git-path hooks).Trim()
if ($LASTEXITCODE -ne 0) { throw 'not a git checkout' }
$hookFile = Join-Path ([System.IO.Path]::Combine($repo, $hooksRelative)) 'pre-push'

$ours = (Test-Path -LiteralPath $hookFile) -and ((Get-Content -LiteralPath $hookFile -Raw) -match [regex]::Escape($marker))

if ($Remove) {
    if (-not (Test-Path -LiteralPath $hookFile)) { Write-Host 'No pre-push hook installed.'; exit 0 }
    if (-not $ours) { Write-Host "The pre-push hook at $hookFile was not written by this script. Left alone."; exit 0 }
    Remove-Item -LiteralPath $hookFile
    Write-Host "Removed $hookFile"
    exit 0
}

if ((Test-Path -LiteralPath $hookFile) -and -not $ours -and -not $Force) {
    Write-Host "A pre-push hook already exists at $hookFile and was not written by this script."
    Write-Host 'Re-run with -Force to replace it, or add the fast profile to that hook yourself.'
    exit 1
}

# Git for Windows runs hooks with sh, so the hook is a POSIX shell script that calls pwsh.
$hook = @"
#!/bin/sh
$marker
# Runs the fast local CI profile before every push. Remove with:
#   pwsh -NoProfile -File tools/ci/install-hooks.ps1 -Remove
top="`$(git rev-parse --show-toplevel)"
pwsh -NoProfile -ExecutionPolicy Bypass -File "`$top/tools/ci/run.ps1" -Profile fast
status=`$?
if [ `$status -ne 0 ]; then
  echo "Local CI exited with `$status. Push blocked. Summary: `$top/build/ci/latest/summary.md"
  exit `$status
fi
"@

New-Item -ItemType Directory -Force -Path (Split-Path $hookFile) | Out-Null
# LF endings: sh rejects CRLF in the shebang line.
[System.IO.File]::WriteAllText($hookFile, ($hook -replace "`r`n", "`n"), [System.Text.UTF8Encoding]::new($false))
Write-Host "Installed the pre-push hook at $hookFile"
Write-Host 'Every push now runs the fast local CI profile first.'
