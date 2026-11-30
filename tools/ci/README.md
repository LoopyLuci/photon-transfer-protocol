# Local CI

The project's CI runs on this PC. GitHub-hosted runners are blocked by billing, and the
self-hosted runners that the workflow expects are not registered yet, so no GitHub Actions
run has completed. This pipeline is the check that actually runs. It is the same checks
the workflow declares, plus the device work that a hosted runner cannot do.

Everything is PowerShell 7.2 or later. Nothing runs in the background, and nothing is
installed unless you ask for it.

## Run it

```powershell
pwsh -NoProfile -File tools/ci/run.ps1 -Profile fast
pwsh -NoProfile -File tools/ci/run.ps1 -Profile full
pwsh -NoProfile -File tools/ci/run.ps1 -Profile device -Serial <adb-serial> -Instrumented
pwsh -NoProfile -File tools/ci/run.ps1 -Profile fast -Stage rust
```

| Profile | Stages | Use it for |
|---|---|---|
| `fast` | preflight, rust, native, android | before every push; the pre-push hook runs this |
| `full` | fast, plus rust clippy and the python tests, plus both Android flavors and the device stage | before a pull request is merged |
| `device` | device | install and launch the debug APK on a connected device |

`-Stage` runs only the named stages. The profile's order is kept.

## Stages

| Stage | What it checks |
|---|---|
| `preflight` | Required tools exist. The rust toolchain and components are installed, and it installs missing ones. The NDK clang for each ABI exists. No keystore or local property file is tracked by git. No unresolved `TODO` or `FIXME` in `core/src` and `android/app/src/main/java` (the same rule as the workflow). Reports leftover `TEMP-CAL` lines as a note. |
| `rust` | `cargo fmt --check`, and in `full` also `cargo clippy -D warnings`. `cargo test --all-features` runs every integration target. `cargo test --release --lib scan::tests` runs the photo lighting and colour matrix, which is release-only because it is too slow in debug. Then a release host build. |
| `native` | Cross-compiles `libphotonp_core.so` for each ABI in `config.psd1`. The output is checked for the right ELF machine type. Builds are cached: an ABI is rebuilt only when the sources, `Cargo.lock`, rustc, the NDK or the API level change. `-ForceNative` rebuilds regardless. |
| `android` | `fast`: the api24 debug unit tests. `full`: lint, all unit tests, assemble, and compile the androidTest sources, for every flavor (api22, api24, api30). Then each split APK is checked with `aapt2`: minSdk, version code, and that its native library is the right architecture. |
| `python` | Builds `protonp`, installs `python/requirements.txt` into `build/ci/venv` (only when it changes), and runs pytest with `PROTONP_BIN` pointing at the new binary. |
| `device` | Finds the device, picks the newest flavor whose minSdk it meets and a 64-bit ABI when it has one, installs that APK, launches it, and checks that it stays running and that the native core loaded. `-Instrumented` also runs `connected<Flavor>DebugAndroidTest`. |

A stage is `PASS`, `FAIL`, or `SKIP`. A stage that cannot run here, such as `device` with no
device connected, is `SKIP`. Pass `-RequireDevice` to make that a `FAIL` instead. Stages after
the first `FAIL` are reported as `NOT RUN`.

## Output

Each run writes to `build/ci/runs/<yyyyMMdd-HHmmss>/`:

- `summary.md` and `summary.json`: the stage table and the result.
- `run.log`: the orchestrator's timeline.
- `<stage>.log`: the full output of each external program that stage ran.

`build/ci/latest/` is a copy of the most recent run. `build/` is git-ignored.

Exit codes: `0` passed, `1` a stage failed, `2` setup error, `3` another run holds the lock.
Only one run can be active at a time on this PC, through the named mutex
`Local\PhotonTransferProtocolLocalCi`.

## Configuration

Everything that depends on this machine is in `config.psd1`: the rust toolchain, the ABIs and
their ELF machine types, the NDK and SDK paths, the APK flavors and their minSdk and version
codes, the device serial, and the timeouts. A new machine changes that file and nothing else.

`core/rust-toolchain.toml` pins the same rust toolchain for the workflow and for developers.

## Pre-push hook (opt-in)

```powershell
pwsh -NoProfile -File tools/ci/install-hooks.ps1
pwsh -NoProfile -File tools/ci/install-hooks.ps1 -Remove
```

The hook runs `run.ps1 -Profile fast` before every `git push` and blocks the push when it fails.
The installer only replaces a pre-push hook that it wrote. Use `git push --no-verify` for a
single push only when there is a reason, and say why in the pull request.

## Adding a stage

Add a `Invoke-<Name>Stage` function to `lib/CiStages.psm1`, export it, and add a body to
`$bodies` and a name to `$order` in `run.ps1`. A stage throws on failure. A stage that cannot run
here throws `New-CiSkip "reason"`. Log every external program through `Invoke-CiTool`, which
applies a timeout and writes to the stage log.

## Known gaps

- No emulator, so instrumented tests run only on a connected device.
- No release build. Signing, R8 and the release variant are not exercised here.
- The ML model files are not in the repository, so anything that needs them is not covered.
- Hosted CI does not run, so the workflow is not a second check on these results yet.
