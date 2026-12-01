Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function New-CiSkip {
    <#
      A stage that cannot run here (for example, no device connected) throws
      the result of this. Invoke-CiStage reports it as SKIP, not FAIL. A plain
      exception type is used so the marker works across module boundaries.
    #>
    param([Parameter(Mandatory)][string]$Message)
    $exception = [System.Exception]::new($Message)
    $exception.Data['CiStatus'] = 'SKIP'
    $exception
}

function New-CiRun {
    param(
        [Parameter(Mandatory)][string]$RepoRoot,
        [Parameter(Mandatory)][hashtable]$Config,
        [Parameter(Mandatory)][string]$Profile,
        [hashtable]$Options = @{}
    )
    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
    $runDir = Join-Path $RepoRoot ('build\ci\runs\' + $stamp)
    New-Item -ItemType Directory -Force -Path $runDir | Out-Null
    [pscustomobject]@{
        RepoRoot    = $RepoRoot
        Config      = $Config
        Profile     = $Profile
        Options     = $Options
        Stamp       = $stamp
        RunDir      = $runDir
        Results     = [System.Collections.Generic.List[object]]::new()
        StageDetail = ''
    }
}

function Write-CiLog {
    param([Parameter(Mandatory)]$Run, [Parameter(Mandatory)][string]$Message)
    $line = '{0:HH:mm:ss} {1}' -f (Get-Date), $Message
    Write-Host $line
    Add-Content -LiteralPath (Join-Path $Run.RunDir 'run.log') -Value $line
}

function Invoke-CiTool {
    <#
      Runs one external program with a timeout. Output goes to the log file and
      is returned, so callers can parse it. Never throws on a non-zero exit code;
      use Assert-CiExit for that.
    #>
    param(
        [Parameter(Mandatory)]$Run,
        [Parameter(Mandatory)][string]$FilePath,
        [string[]]$Arguments = @(),
        [Parameter(Mandatory)][string]$WorkingDirectory,
        [Parameter(Mandatory)][string]$LogFile,
        [int]$TimeoutSeconds = 1800,
        [hashtable]$Environment = @{}
    )
    $exe = $FilePath
    if ($FilePath -notmatch '[\\/]') {
        $found = Get-Command $FilePath -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
        if (-not $found) { throw "tool not found on PATH: $FilePath" }
        $exe = $found.Source
    }
    $psi = [System.Diagnostics.ProcessStartInfo]::new()
    # .NET cannot start a batch file directly with UseShellExecute = false, so batch files go through cmd.exe.
    if ([System.IO.Path]::GetExtension($exe) -in '.bat', '.cmd') {
        $psi.FileName = 'cmd.exe'
        $psi.ArgumentList.Add('/d')
        $psi.ArgumentList.Add('/c')
        $psi.ArgumentList.Add($exe)
    }
    else {
        $psi.FileName = $exe
    }
    foreach ($argument in $Arguments) { $psi.ArgumentList.Add($argument) }
    $psi.WorkingDirectory = $WorkingDirectory
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true
    foreach ($key in $Environment.Keys) { $psi.Environment[$key] = [string]$Environment[$key] }

    Add-Content -LiteralPath $LogFile -Value ("`n> " + $FilePath + ' ' + ($Arguments -join ' '))
    $process = [System.Diagnostics.Process]::Start($psi)
    $stdout = $process.StandardOutput.ReadToEndAsync()
    $stderr = $process.StandardError.ReadToEndAsync()
    $timedOut = -not $process.WaitForExit($TimeoutSeconds * 1000)
    if ($timedOut) { $process.Kill($true) }
    $process.WaitForExit()
    $text = $stdout.Result + $stderr.Result
    Add-Content -LiteralPath $LogFile -Value $text

    $code = if ($timedOut) { -1 } else { $process.ExitCode }
    [pscustomobject]@{ ExitCode = $code; TimedOut = $timedOut; Output = $text }
}

function Assert-CiExit {
    param([Parameter(Mandatory)]$Result, [Parameter(Mandatory)][string]$Label)
    if ($Result.TimedOut) { throw "$Label timed out" }
    if ($Result.ExitCode -ne 0) { throw "$Label failed with exit code $($Result.ExitCode)" }
}

function Invoke-CiStage {
    <#
      Runs one stage body and records PASS, FAIL or SKIP with its duration.
      The body is called as & $Body $Run $Log. It sets $Run.StageDetail to add
      a one-line note to the report.
    #>
    param(
        [Parameter(Mandatory)]$Run,
        [Parameter(Mandatory)][string]$Name,
        [Parameter(Mandatory)][scriptblock]$Body
    )
    $log = Join-Path $Run.RunDir "$Name.log"
    New-Item -ItemType File -Force -Path $log | Out-Null
    $Run.StageDetail = ''
    Write-CiLog $Run "== $Name"
    $clock = [System.Diagnostics.Stopwatch]::StartNew()
    $status = 'PASS'
    try {
        & $Body $Run $log | Out-Null
    }
    catch {
        $status = if ($_.Exception.Data['CiStatus'] -eq 'SKIP') { 'SKIP' } else { 'FAIL' }
        $Run.StageDetail = $_.Exception.Message
    }
    $clock.Stop()
    $seconds = [math]::Round($clock.Elapsed.TotalSeconds, 1)
    $Run.Results.Add([pscustomobject]@{
        Stage   = $Name
        Status  = $status
        Seconds = $seconds
        Detail  = $Run.StageDetail
        Log     = $log
    })
    Write-CiLog $Run ('   {0}: {1} ({2}s) {3}' -f $Name, $status, $seconds, $Run.StageDetail)
}

function Get-CiSha256Text {
    param([Parameter(Mandatory)][string]$Text)
    $bytes = [System.Text.Encoding]::UTF8.GetBytes($Text)
    [Convert]::ToHexString([System.Security.Cryptography.SHA256]::HashData($bytes))
}

function Get-CiSourceHash {
    <# Hash of every file under the given paths, so an unchanged input can skip a build. #>
    param([Parameter(Mandatory)][string[]]$Paths)
    $lines = foreach ($path in $Paths) {
        if (Test-Path -LiteralPath $path -PathType Container) {
            Get-ChildItem -LiteralPath $path -Recurse -File | Sort-Object FullName | ForEach-Object {
                $_.FullName + '|' + (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash
            }
        }
        elseif (Test-Path -LiteralPath $path) {
            $path + '|' + (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash
        }
    }
    Get-CiSha256Text -Text (($lines | Where-Object { $_ }) -join "`n")
}

function Get-CiElfMachine {
    <# Returns the ELF e_machine field (183 = AArch64, 40 = ARM), or $null if the bytes are not ELF. #>
    param([Parameter(Mandatory)][byte[]]$Bytes)
    if ($Bytes.Length -lt 20 -or $Bytes[0] -ne 0x7F -or $Bytes[1] -ne 0x45 -or $Bytes[2] -ne 0x4C -or $Bytes[3] -ne 0x46) {
        return $null
    }
    [BitConverter]::ToUInt16($Bytes, 18)
}

function Write-CiSummary {
    param([Parameter(Mandatory)]$Run)
    $failed = @($Run.Results | Where-Object { $_.Status -eq 'FAIL' }).Count
    $rows = foreach ($result in $Run.Results) {
        '| {0} | {1} | {2} | {3} |' -f $result.Stage, $result.Status, $result.Seconds, ($result.Detail -replace '\|', '/')
    }
    $markdown = @(
        "# Local CI run $($Run.Stamp)",
        '',
        "Profile: $($Run.Profile). Result: $(if ($failed) { 'FAILED' } else { 'PASSED' }).",
        '',
        '| Stage | Status | Seconds | Detail |',
        '|---|---|---|---|'
    ) + $rows
    Set-Content -LiteralPath (Join-Path $Run.RunDir 'summary.md') -Value $markdown -Encoding utf8
    $Run.Results | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $Run.RunDir 'summary.json') -Encoding utf8

    $latest = Join-Path $Run.RepoRoot 'build\ci\latest'
    if (Test-Path -LiteralPath $latest) { Remove-Item -LiteralPath $latest -Recurse -Force }
    Copy-Item -LiteralPath $Run.RunDir -Destination $latest -Recurse
    Write-CiLog $Run "Summary: $(Join-Path $Run.RunDir 'summary.md')"
    return $failed
}

Export-ModuleMember -Function New-CiRun, New-CiSkip, Write-CiLog, Invoke-CiTool, Assert-CiExit, Invoke-CiStage,
    Get-CiSha256Text, Get-CiSourceHash, Get-CiElfMachine, Write-CiSummary
