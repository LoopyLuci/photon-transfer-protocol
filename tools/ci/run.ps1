#requires -Version 7.2
<#
.SYNOPSIS
    Local CI for the photon transfer protocol project. Runs on this PC, not on a hosted runner.

.DESCRIPTION
    Profiles (details in tools/ci/README.md):
      fast    preflight, Rust fmt and tests, host build, native libraries (cached),
              Android unit tests for the api24 flavor
      full    fast, but with Rust clippy and CLI tests, every Android flavor (lint, unit
              tests, assemble and APK checks), Python tests, and the device stage
      device  install and launch the matching debug APK on the connected device

    Stops at the first FAIL. A stage that cannot run here (no device connected) is SKIP,
    unless -RequireDevice is given.

    Exit codes: 0 passed, 1 a stage failed, 2 setup error, 3 another run holds the lock.

.EXAMPLE
    pwsh -NoProfile -File tools/ci/run.ps1 -Profile fast

.EXAMPLE
    pwsh -NoProfile -File tools/ci/run.ps1 -Profile device -Serial G8S1KT06151202JN -Instrumented
#>
[CmdletBinding()]
param(
    [ValidateSet('fast', 'full', 'device')]
    [string]$Profile = 'fast',

    # Run only these stages. The profile's order is kept.
    [ValidateSet('preflight', 'rust', 'native', 'android', 'python', 'device')]
    [string[]]$Stage,

    # Device stage: use this adb serial instead of the one in config.psd1.
    [string]$Serial,

    # Device stage: also run the androidTest suite on the device.
    [switch]$Instrumented,

    # Rebuild the native libraries even when the cache says they are current.
    [switch]$ForceNative,

    # Device stage: fail, instead of skipping, when the device is not connected.
    [switch]$RequireDevice
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path
$libDir = Join-Path $PSScriptRoot 'lib'

function Invoke-LocalCi {
    param(
        [Parameter(Mandatory)][hashtable]$Config,
        [Parameter(Mandatory)][string]$RepoRoot,
        [Parameter(Mandatory)][string]$Profile,
        [string[]]$Stage,
        [Parameter(Mandatory)][hashtable]$Options
    )

    # One body per stage. Each receives ($Run, $Log) from Invoke-CiStage.
    $bodies = @{
        preflight = { param($r, $l) Invoke-PreflightStage -Run $r -Log $l }
        rust      = { param($r, $l) Invoke-RustStage -Run $r -Log $l -Level $r.Profile }
        native    = { param($r, $l) Invoke-NativeStage -Run $r -Log $l }
        android   = { param($r, $l) Invoke-AndroidStage -Run $r -Log $l -Level $r.Profile }
        python    = { param($r, $l) Invoke-PythonStage -Run $r -Log $l }
        device    = { param($r, $l) Invoke-DeviceStage -Run $r -Log $l }
    }
    $order = @(switch ($Profile) {
            'fast' { 'preflight', 'rust', 'native', 'android' }
            'full' { 'preflight', 'rust', 'native', 'android', 'python', 'device' }
            'device' { 'device' }
        })
    $names = @($order | Where-Object { -not $Stage -or $Stage -contains $_ })

    $run = New-CiRun -RepoRoot $RepoRoot -Config $Config -Profile $Profile -Options $Options
    Write-CiLog $run "Local CI: profile $Profile, run $($run.Stamp), stages: $($names -join ', ')"
    $clock = [System.Diagnostics.Stopwatch]::StartNew()

    $failedAt = $null
    foreach ($name in $names) {
        if ($failedAt) {
            $run.Results.Add([pscustomobject]@{
                    Stage   = $name
                    Status  = 'NOT RUN'
                    Seconds = 0
                    Detail  = "stage $failedAt failed"
                    Log     = ''
                })
            continue
        }
        Invoke-CiStage -Run $run -Name $name -Body $bodies[$name] | Out-Null
        if ($run.Results[$run.Results.Count - 1].Status -eq 'FAIL') { $failedAt = $name }
    }

    $failed = @(Write-CiSummary -Run $run)[-1]
    $clock.Stop()
    Write-CiLog $run ("Finished in {0:N0}s: {1}" -f $clock.Elapsed.TotalSeconds, $(if ($failed) { 'FAILED' } else { 'PASSED' }))
    if ($failed) { return 1 }
    return 0
}

# ---------------------------------------------------------------- entry

$exitCode = 2
try {
    Import-Module -Name (Join-Path $libDir 'CiCore.psm1') -Force
    Import-Module -Name (Join-Path $libDir 'CiStages.psm1') -Force
    $config = Import-PowerShellDataFile -LiteralPath (Join-Path $PSScriptRoot 'config.psd1')
}
catch {
    Write-Host "CI setup error: $($_.Exception.Message)"
    exit 2
}

# One run at a time on this PC. A second run exits 3 instead of racing the first for the build outputs.
$mutex = [System.Threading.Mutex]::new($false, 'Local\PhotonTransferProtocolLocalCi')
$locked = $false
try {
    try { $locked = $mutex.WaitOne(0) }
    catch [System.Threading.AbandonedMutexException] { $locked = $true }

    if (-not $locked) {
        Write-Host 'Another local CI run holds the lock. Wait for it to finish, then run again.'
        $exitCode = 3
    }
    else {
        $options = @{
            Serial        = $Serial
            Instrumented  = [bool]$Instrumented
            ForceNative   = [bool]$ForceNative
            RequireDevice = [bool]$RequireDevice
        }
        $exitCode = Invoke-LocalCi -Config $config -RepoRoot $repo -Profile $Profile -Stage $Stage -Options $options
    }
}
catch {
    Write-Host "CI error: $($_.Exception.Message)"
    $exitCode = 2
}
finally {
    if ($locked) { $mutex.ReleaseMutex() }
    $mutex.Dispose()
}
exit $exitCode
