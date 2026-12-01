Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# Stage bodies for tools/ci/run.ps1. Each one is called as & $Body $Run $Log
# from Invoke-CiStage. Helpers throw on failure; a stage that cannot run here throws (New-CiSkip ...).

function Get-CiAapt2 {
    param([Parameter(Mandatory)]$Config)
    $buildTools = Join-Path $Config.Sdk.Root 'build-tools'
    if (-not (Test-Path -LiteralPath $buildTools)) { return $null }
    $newest = Get-ChildItem -LiteralPath $buildTools -Directory | Sort-Object { [version]($_.Name -replace '[^\d\.]', '') } -Descending | Select-Object -First 1
    if (-not $newest) { return $null }
    $exe = Join-Path $newest.FullName 'aapt2.exe'
    if (Test-Path -LiteralPath $exe) { return $exe }
    return $null
}

function Get-CiNdkBin {
    param([Parameter(Mandatory)]$Config)
    Join-Path $Config.Ndk.Root 'toolchains\llvm\prebuilt\windows-x86_64\bin'
}

function Get-CiNdkClang {
    param([Parameter(Mandatory)]$Config, [Parameter(Mandatory)]$Abi)
    Join-Path (Get-CiNdkBin $Config) ("$($Abi.ClangPrefix)$($Config.Ndk.MinApi)-clang.cmd")
}

function Get-CiRustEnv {
    param([Parameter(Mandatory)]$Config)
    @{ RUSTUP_TOOLCHAIN = $Config.Rust.Toolchain }
}

function Get-CiSourceFiles {
    param([Parameter(Mandatory)][string]$Root)
    Get-ChildItem -LiteralPath $Root -Recurse -File | Where-Object { $_.Extension -in '.rs', '.kt' }
}

# ---------------------------------------------------------------- preflight

function Invoke-PreflightStage {
    param($Run, [string]$Log)
    $cfg = $Run.Config
    $repo = $Run.RepoRoot
    $problems = [System.Collections.Generic.List[string]]::new()
    $notes = [System.Collections.Generic.List[string]]::new()

    foreach ($tool in 'cargo.exe', 'rustup.exe', 'python.exe', 'java.exe', 'git.exe') {
        if (-not (Get-Command $tool -CommandType Application -ErrorAction SilentlyContinue)) {
            $problems.Add("missing tool: $tool")
        }
    }
    if (-not (Get-CiAapt2 $cfg)) { $problems.Add('aapt2.exe not found in the Android SDK build-tools') }

    # Rust toolchain: install components and targets when they are missing.
    $tc = $cfg.Rust.Toolchain
    $toolchains = (Invoke-CiTool -Run $Run -FilePath 'rustup.exe' -Arguments @('toolchain', 'list') -WorkingDirectory $repo -LogFile $Log).Output
    if ($toolchains -notmatch ('(?m)^' + [regex]::Escape($tc))) {
        $problems.Add("rust toolchain $tc is not installed (rustup toolchain install $tc --profile minimal)")
    }
    else {
        $installed = (Invoke-CiTool -Run $Run -FilePath 'rustup.exe' -Arguments @('component', 'list', '--installed', '--toolchain', $tc) -WorkingDirectory $repo -LogFile $Log).Output
        $missingComponents = @($cfg.Rust.Components | Where-Object { $installed -notmatch ('(?m)^' + [regex]::Escape($_)) })
        if ($missingComponents) {
            $add = Invoke-CiTool -Run $Run -FilePath 'rustup.exe' -Arguments (@('component', 'add', '--toolchain', $tc) + $missingComponents) -WorkingDirectory $repo -LogFile $Log
            if ($add.ExitCode -ne 0) { $problems.Add("could not add rust components: $($missingComponents -join ', ')") }
            else { $notes.Add("added components $($missingComponents -join ', ')") }
        }

        $targets = (Invoke-CiTool -Run $Run -FilePath 'rustup.exe' -Arguments @('target', 'list', '--installed', '--toolchain', $tc) -WorkingDirectory $repo -LogFile $Log).Output
        foreach ($triple in @($cfg.Abis | ForEach-Object { $_.Triple })) {
            if ($targets -notmatch ('(?m)^' + [regex]::Escape($triple))) {
                $add = Invoke-CiTool -Run $Run -FilePath 'rustup.exe' -Arguments @('target', 'add', $triple, '--toolchain', $tc) -WorkingDirectory $repo -LogFile $Log
                if ($add.ExitCode -ne 0) { $problems.Add("could not add rust target $triple") }
                else { $notes.Add("added target $triple") }
            }
        }
    }

    foreach ($abi in $cfg.Abis) {
        $clang = Get-CiNdkClang $cfg $abi
        if (-not (Test-Path -LiteralPath $clang)) { $problems.Add("NDK clang missing: $clang") }
    }

    # Nothing secret may be tracked. Keystores and local property files stay on this machine.
    $tracked = (Invoke-CiTool -Run $Run -FilePath 'git.exe' -Arguments @('ls-files') -WorkingDirectory $repo -LogFile $Log).Output -split "`n"
    foreach ($file in $tracked | Where-Object { $_ -match '(^|/)(key\.properties|local\.properties|\.env)$' -or $_ -match '\.(jks|keystore)$' }) {
        $problems.Add("secret-like file is tracked: $file")
    }

    # The same TODO/FIXME rule the GitHub workflow uses.
    $sources = @(
        Get-CiSourceFiles (Join-Path $repo 'core\src')
        Get-CiSourceFiles (Join-Path $repo 'android\app\src\main\java')
    ) | ForEach-Object { $_.FullName }
    # Case-sensitive, like the workflow's grep. Select-String is case-insensitive by default,
    # and that matched "toDouble" as TODO.
    $markers = Select-String -LiteralPath $sources -Pattern 'TODO|FIXME' -CaseSensitive -ErrorAction SilentlyContinue |
        Where-Object { $_.Line -cnotmatch '//.*(TODO|FIXME)' }
    foreach ($marker in $markers) { $problems.Add("unresolved TODO/FIXME: $($marker.Path):$($marker.LineNumber)") }

    # Calibration dumps must not reach a release. Warn while they exist.
    $tempCal = @(Select-String -LiteralPath $sources -Pattern 'TEMP-CAL' -CaseSensitive -ErrorAction SilentlyContinue).Count
    if ($tempCal -gt 0) { $notes.Add("$tempCal TEMP-CAL marker line(s) in source") }

    if ($problems.Count -gt 0) {
        throw ("preflight found $($problems.Count) problem(s): " + ($problems -join '; '))
    }
    $Run.StageDetail = if ($notes.Count) { $notes -join '; ' } else { 'all checks passed' }
}

# ---------------------------------------------------------------- rust

function Invoke-RustStage {
    param($Run, [string]$Log, [string]$Level)
    $cfg = $Run.Config
    $core = Join-Path $Run.RepoRoot 'core'
    $envMap = Get-CiRustEnv $cfg
    $steps = @()
    $steps += , @('fmt', '--check')
    if ($Level -eq 'full') { $steps += , @('clippy', '--all-targets', '--all-features', '--', '-D', 'warnings') }
    # `cargo test` runs every integration target (cli, tile_cli, qr_cli, jni_smoke, ...).
    $steps += , @('test', '--all-features')
    # The photo lighting and colour matrix and the decoder-limits report are release-only:
    # they are too slow in debug, so they are skipped there.
    $steps += , @('test', '--release', '--lib', 'scan::tests')
    $steps += , @('build', '--release')

    foreach ($step in $steps) {
        $result = Invoke-CiTool -Run $Run -FilePath 'cargo.exe' -Arguments $step -WorkingDirectory $core `
            -LogFile $Log -TimeoutSeconds $cfg.Timeouts.Default -Environment $envMap
        Assert-CiExit $result ('cargo ' + ($step -join ' '))
    }
    $Run.StageDetail = if ($Level -eq 'full') { 'fmt, clippy, tests, photo matrix, host build' } else { 'fmt, tests, photo matrix, host build' }
}

# ---------------------------------------------------------------- native

function Invoke-NativeStage {
    param($Run, [string]$Log)
    $cfg = $Run.Config
    $core = Join-Path $Run.RepoRoot 'core'
    $jniRoot = Join-Path $Run.RepoRoot 'android\app\src\main\jniLibs'
    $cacheDir = Join-Path $Run.RepoRoot 'build\ci\cache'
    New-Item -ItemType Directory -Force -Path $cacheDir | Out-Null
    $envBase = Get-CiRustEnv $cfg

    $rustc = (Invoke-CiTool -Run $Run -FilePath 'rustc.exe' -Arguments @('-V') -WorkingDirectory $core -LogFile $Log -Environment $envBase).Output.Trim()
    $sourceHash = Get-CiSourceHash -Paths @(
        (Join-Path $core 'src'), (Join-Path $core 'Cargo.toml'), (Join-Path $core 'Cargo.lock'), (Join-Path $core 'build.rs')
    )

    $built = [System.Collections.Generic.List[string]]::new()
    $cached = [System.Collections.Generic.List[string]]::new()
    foreach ($abi in $cfg.Abis) {
        # Everything that changes the output goes into the key. Source, toolchain, NDK and API level.
        $key = Get-CiSha256Text -Text "$($abi.Abi)|$rustc|$($cfg.Ndk.Root)|$($cfg.Ndk.MinApi)|$sourceHash"
        $keyFile = Join-Path $cacheDir "native-$($abi.Abi).key"
        $target = Join-Path $jniRoot "$($abi.Abi)\libphotonp_core.so"
        $fresh = (Test-Path -LiteralPath $target) -and (Test-Path -LiteralPath $keyFile) -and ((Get-Content -LiteralPath $keyFile -Raw).Trim() -eq $key)
        if ($fresh -and -not $Run.Options.ForceNative) { $cached.Add($abi.Abi); continue }

        $ndkBin = Get-CiNdkBin $cfg
        $clang = Get-CiNdkClang $cfg $abi
        $underscored = $abi.Triple.Replace('-', '_')
        $envMap = @{}
        foreach ($pair in $envBase.GetEnumerator()) { $envMap[$pair.Key] = $pair.Value }
        $envMap["CARGO_TARGET_$($underscored.ToUpper())_LINKER"] = $clang
        $envMap["CC_$underscored"] = $clang
        $envMap["AR_$underscored"] = (Join-Path $ndkBin 'llvm-ar.exe')

        $build = Invoke-CiTool -Run $Run -FilePath 'cargo.exe' -Arguments @('build', '--release', '--target', $abi.Triple) `
            -WorkingDirectory $core -LogFile $Log -TimeoutSeconds $cfg.Timeouts.Default -Environment $envMap
        Assert-CiExit $build "native build for $($abi.Abi)"

        $produced = Join-Path $core "target\$($abi.Triple)\release\libphotonp_core.so"
        if (-not (Test-Path -LiteralPath $produced)) { throw "build produced no library for $($abi.Abi)" }
        $machine = Get-CiElfMachine ([System.IO.File]::ReadAllBytes($produced))
        if ($machine -ne $abi.ElfMachine) { throw "library for $($abi.Abi) has ELF machine $machine, expected $($abi.ElfMachine)" }

        New-Item -ItemType Directory -Force -Path (Split-Path $target) | Out-Null
        Copy-Item -LiteralPath $produced -Destination $target -Force
        Set-Content -LiteralPath $keyFile -Value $key -Encoding ascii
        $built.Add($abi.Abi)
    }
    $parts = @()
    if ($built.Count) { $parts += "built $($built -join ', ')" }
    if ($cached.Count) { $parts += "up to date: $($cached -join ', ')" }
    $Run.StageDetail = $parts -join '; '
}

# ---------------------------------------------------------------- android

function Read-CiApkEntry {
    param([Parameter(Mandatory)][string]$Apk, [Parameter(Mandatory)][string]$Entry)
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($Apk)
    try {
        $item = $zip.GetEntry($Entry)
        if (-not $item) { return $null }
        $buffer = [System.IO.MemoryStream]::new()
        $stream = $item.Open()
        try { $stream.CopyTo($buffer) } finally { $stream.Dispose() }
        return , $buffer.ToArray()
    }
    finally { $zip.Dispose() }
}

function Test-CiDebugApks {
    <# Checks every split APK: minSdk, version code, and the native library for its ABI. #>
    param($Run, [string]$Log)
    $cfg = $Run.Config
    $aapt2 = Get-CiAapt2 $cfg
    if (-not $aapt2) { throw 'aapt2.exe not found' }
    $verified = 0
    foreach ($spec in $cfg.Android.Apks) {
        foreach ($abi in $cfg.Abis) {
            $apk = Join-Path $Run.RepoRoot "android\app\build\outputs\apk\$($spec.Flavor)\debug\photonp-$($spec.Label)-$($abi.Abi)-debug.apk"
            $name = Split-Path $apk -Leaf
            if (-not (Test-Path -LiteralPath $apk)) { throw "missing APK: $name" }

            $badging = (Invoke-CiTool -Run $Run -FilePath $aapt2 -Arguments @('dump', 'badging', $apk) -WorkingDirectory $Run.RepoRoot -LogFile $Log).Output
            # aapt2 prints minSdkVersion. The version code is read from the package line only,
            # so platformBuildVersionCode cannot match.
            $sdk = [regex]::Match($badging, "minSdkVersion:'(\d+)'").Groups[1].Value
            $code = [regex]::Match($badging, "package:[^\r\n]*\bversionCode='(\d+)'").Groups[1].Value
            if ($sdk -ne [string]$spec.MinSdk) { throw "$name has minSdk $sdk, expected $($spec.MinSdk)" }
            $expectedCode = [string]($spec.VersionBase * 10 + $abi.VersionDigit)
            if ($code -ne $expectedCode) { throw "$name has versionCode $code, expected $expectedCode" }

            $lib = Read-CiApkEntry -Apk $apk -Entry "lib/$($abi.Abi)/libphotonp_core.so"
            if (-not $lib) { throw "$name has no libphotonp_core.so for $($abi.Abi)" }
            if ((Get-CiElfMachine $lib) -ne $abi.ElfMachine) { throw "$name has a native library for the wrong architecture" }
            $verified++
        }
    }
    return $verified
}

function Invoke-AndroidStage {
    param($Run, [string]$Log, [string]$Level)
    $cfg = $Run.Config
    $android = Join-Path $Run.RepoRoot 'android'
    $gradle = Join-Path $android 'gradlew.bat'
    if ($Level -eq 'fast') {
        $tasks = @(':app:testApi24DebugUnitTest')
    }
    else {
        # Flavors make the aggregate names (lintDebug, testDebugUnitTest, ...) ambiguous to Gradle,
        # so every flavor task is named. The androidTest compile catches broken instrumented tests
        # without needing a device.
        $tasks = @()
        foreach ($apk in $cfg.Android.Apks) {
            $f = $apk.Flavor.Substring(0, 1).ToUpper() + $apk.Flavor.Substring(1)
            $tasks += ":app:lint${f}Debug", ":app:test${f}DebugUnitTest", ":app:assemble${f}Debug", ":app:compile${f}DebugAndroidTestKotlin"
        }
    }
    $result = Invoke-CiTool -Run $Run -FilePath $gradle -Arguments (@('--console=plain') + $tasks) -WorkingDirectory $android `
        -LogFile $Log -TimeoutSeconds $cfg.Timeouts.Gradle
    Assert-CiExit $result 'gradle'

    if ($Level -eq 'fast') {
        $Run.StageDetail = 'api24 debug unit tests'
    }
    else {
        $count = Test-CiDebugApks -Run $Run -Log $Log
        $Run.StageDetail = "lint, unit tests, $count split APKs verified"
    }
}

# ---------------------------------------------------------------- python

function Invoke-PythonStage {
    param($Run, [string]$Log)
    $cfg = $Run.Config
    $core = Join-Path $Run.RepoRoot 'core'
    $pyDir = Join-Path $Run.RepoRoot 'python'
    $envMap = Get-CiRustEnv $cfg

    $cli = Invoke-CiTool -Run $Run -FilePath 'cargo.exe' -Arguments @('build', '--release', '--bin', 'protonp') `
        -WorkingDirectory $core -LogFile $Log -TimeoutSeconds $cfg.Timeouts.Default -Environment $envMap
    Assert-CiExit $cli 'build the protonp CLI'

    # A virtualenv under build/ keeps the CI packages off the global Python.
    $venv = Join-Path $Run.RepoRoot 'build\ci\venv'
    $venvPython = Join-Path $venv 'Scripts\python.exe'
    if (-not (Test-Path -LiteralPath $venvPython)) {
        $create = Invoke-CiTool -Run $Run -FilePath 'python.exe' -Arguments @('-m', 'venv', $venv) `
            -WorkingDirectory $pyDir -LogFile $Log -TimeoutSeconds $cfg.Timeouts.Default
        Assert-CiExit $create 'create the CI virtualenv'
    }
    # Reinstall only when requirements.txt changes.
    $reqKey = Get-CiSourceHash -Paths @((Join-Path $pyDir 'requirements.txt'))
    $keyFile = Join-Path $Run.RepoRoot 'build\ci\cache\python-requirements.key'
    New-Item -ItemType Directory -Force -Path (Split-Path $keyFile) | Out-Null
    $installed = (Test-Path -LiteralPath $keyFile) -and ((Get-Content -LiteralPath $keyFile -Raw).Trim() -eq $reqKey)
    if (-not $installed) {
        $pip = Invoke-CiTool -Run $Run -FilePath $venvPython -Arguments @('-m', 'pip', 'install', '-r', 'requirements.txt') `
            -WorkingDirectory $pyDir -LogFile $Log -TimeoutSeconds $cfg.Timeouts.Default
        Assert-CiExit $pip 'pip install'
        Set-Content -LiteralPath $keyFile -Value $reqKey -Encoding ascii
    }

    $bin = Join-Path $core 'target\release\protonp.exe'
    $pytest = Invoke-CiTool -Run $Run -FilePath $venvPython -Arguments @('-m', 'pytest') -WorkingDirectory $pyDir `
        -LogFile $Log -TimeoutSeconds $cfg.Timeouts.Default -Environment @{ PROTONP_BIN = $bin }
    Assert-CiExit $pytest 'pytest'

    $summary = ($pytest.Output -split "`n" | Where-Object { $_ -match '\b(passed|failed|error)' } | Select-Object -Last 1)
    $Run.StageDetail = if ($summary) { $summary.Trim() } else { 'pytest passed' }
}

# ---------------------------------------------------------------- device

function Invoke-DeviceStage {
    param($Run, [string]$Log)
    $cfg = $Run.Config
    $adb = Join-Path $cfg.Sdk.Root 'platform-tools\adb.exe'
    if (-not (Test-Path -LiteralPath $adb)) { throw "adb not found at $adb" }
    $serial = if ($Run.Options.Serial) { $Run.Options.Serial } else { $cfg.Device.Serial }

    $adbRun = {
        param([string[]]$Arguments)
        Invoke-CiTool -Run $Run -FilePath $adb -Arguments (@('-s', $serial) + $Arguments) -WorkingDirectory $Run.RepoRoot `
            -LogFile $Log -TimeoutSeconds $cfg.Timeouts.Adb
    }

    $listed = (Invoke-CiTool -Run $Run -FilePath $adb -Arguments @('devices') -WorkingDirectory $Run.RepoRoot -LogFile $Log).Output
    if ($listed -notmatch ('(?m)^' + [regex]::Escape($serial) + '\s+device\b')) {
        $message = "device $serial is not connected"
        if ($Run.Options.RequireDevice) { throw $message }
        throw (New-CiSkip $message)
    }

    $sdk = [int]((& $adbRun @('shell', 'getprop', 'ro.build.version.sdk')).Output.Trim())
    $abiList = (& $adbRun @('shell', 'getprop', 'ro.product.cpu.abilist')).Output.Trim()
    $model = (& $adbRun @('shell', 'getprop', 'ro.product.model')).Output.Trim()

    # The newest flavor whose minSdk the device meets.
    $spec = $cfg.Android.Apks | Where-Object { $_.MinSdk -le $sdk } | Sort-Object MinSdk -Descending | Select-Object -First 1
    if (-not $spec) { throw (New-CiSkip "device API $sdk is below every minSdk") }
    # Prefer the 64-bit build when the device supports it.
    $abi = $cfg.Abis | Where-Object { $abiList -match [regex]::Escape($_.Abi) } | Sort-Object { $_.Abi -ne 'arm64-v8a' } | Select-Object -First 1
    if (-not $abi) { throw "device supports no ABI this build provides ($abiList)" }

    $apk = Join-Path $Run.RepoRoot "android\app\build\outputs\apk\$($spec.Flavor)\debug\app-$($spec.Flavor)-$($abi.Abi)-debug.apk"
    if (-not (Test-Path -LiteralPath $apk)) { throw "APK not built: $apk (run the android stage first)" }

    $install = & $adbRun @('install', '-r', $apk)
    if ($install.Output -notmatch 'Success') { throw "install failed: $($install.Output.Trim())" }

    $pkg = $cfg.Android.Package
    [void](& $adbRun @('logcat', '-c'))
    [void](& $adbRun @('shell', 'monkey', '-p', $pkg, '-c', 'android.intent.category.LAUNCHER', '1'))
    $pid_ = ''
    for ($i = 0; $i -lt 20 -and -not $pid_; $i++) {
        Start-Sleep -Seconds 1
        $pid_ = (& $adbRun @('shell', 'pidof', $pkg)).Output.Trim()
    }
    if (-not $pid_) { throw "$pkg did not stay running after launch" }

    # The process appears before the application's start-up code logs, so poll logcat for up to 30 s
    # for either the load message or a crash. Reading it once races the start-up.
    $loaded = $false
    for ($i = 0; $i -lt 30 -and -not $loaded; $i++) {
        Start-Sleep -Seconds 1
        $logcat = (& $adbRun @('logcat', '-d')).Output
        if ($logcat -match 'FATAL EXCEPTION') { throw "$pkg crashed after launch (see the device stage log)" }
        $loaded = $logcat -match 'Native PHOTONP core loaded'
    }
    if (-not $loaded) { throw "native core did not report loading on $model within 30 s" }
    if (-not (& $adbRun @('shell', 'pidof', $pkg)).Output.Trim()) { throw "$pkg exited after the native core loaded" }

    $instrumented = ''
    if ($Run.Options.Instrumented) {
        $androidTest = Join-Path $Run.RepoRoot 'android\app\src\androidTest'
        if (-not (Test-Path -LiteralPath $androidTest)) { throw (New-CiSkip 'no androidTest sources in this branch') }
        $flavor = $spec.Flavor
        $task = ':app:connected' + (Get-Culture).TextInfo.ToTitleCase($flavor) + 'DebugAndroidTest'
        $testStart = Get-Date
        $tests = Invoke-CiTool -Run $Run -FilePath (Join-Path $Run.RepoRoot 'android\gradlew.bat') `
            -Arguments @('--console=plain', $task) -WorkingDirectory (Join-Path $Run.RepoRoot 'android') `
            -LogFile $Log -TimeoutSeconds $cfg.Timeouts.Gradle -Environment @{ ANDROID_SERIAL = $serial }
        Assert-CiExit $tests "$task on $model"

        # Count from this run's result files only. Older files in the folder are ignored.
        $resultDir = Join-Path $Run.RepoRoot 'android\app\build\outputs\androidTest-results\connected'
        $reports = @(Get-ChildItem -LiteralPath $resultDir -Recurse -Filter *.xml -ErrorAction SilentlyContinue |
            Where-Object { $_.LastWriteTime -ge $testStart } |
            ForEach-Object { ([xml](Get-Content -LiteralPath $_.FullName -Raw)).testsuite })
        $ran = [int](($reports | ForEach-Object { [int]$_.tests } | Measure-Object -Sum).Sum)
        $bad = [int](($reports | ForEach-Object { [int]$_.failures + [int]$_.errors } | Measure-Object -Sum).Sum)
        if ($ran -eq 0) { throw "$task reported no test results" }
        if ($bad -gt 0) { throw "$bad of $ran instrumented tests failed on $model" }
        $instrumented = "; $ran instrumented tests passed"
    }

    $Run.StageDetail = "$($spec.Flavor) $($abi.Abi) on $model (API $sdk) launched, core loaded$instrumented"
}

Export-ModuleMember -Function Invoke-PreflightStage, Invoke-RustStage, Invoke-NativeStage,
    Invoke-AndroidStage, Invoke-PythonStage, Invoke-DeviceStage
