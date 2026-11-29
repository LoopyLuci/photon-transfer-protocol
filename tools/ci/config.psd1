# Settings for the local CI pipeline (tools/ci/run.ps1).
# Machine-specific paths live here, so a new machine changes this file and nothing else.
@{
    Rust = @{
        # image@0.25.10 needs rustc 1.88. The pipeline sets RUSTUP_TOOLCHAIN to this.
        Toolchain  = '1.88.0'
        Components = @('rustfmt', 'clippy')
    }

    # One APK and one native library per ABI.
    Abis = @(
        @{ Abi = 'arm64-v8a';   Triple = 'aarch64-linux-android';   ClangPrefix = 'aarch64-linux-android';    ElfMachine = 183; VersionDigit = 2 }
        @{ Abi = 'armeabi-v7a'; Triple = 'armv7-linux-androideabi'; ClangPrefix = 'armv7a-linux-androideabi'; ElfMachine = 40;  VersionDigit = 1 }
    )

    Ndk = @{
        Root   = 'C:\Users\Server\AppData\Local\Android\Sdk\ndk\27.0.12077973'
        MinApi = 28
    }

    Sdk = @{
        Root = 'C:\Users\Server\AppData\Local\Android\Sdk'
    }

    Android = @{
        Package = 'com.protonp.ot.debug'
        # Generation flavors. Each has its own minSdk and version code base (see build.gradle.kts).
        Apks = @(
            @{ Flavor = 'modern'; MinSdk = 31; VersionBase = 2 }
            @{ Flavor = 'legacy'; MinSdk = 28; VersionBase = 1 }
        )
    }

    # Used by the device stage. Override with -Serial on run.ps1.
    Device = @{
        Serial = 'G8S1KT06151202JN'
    }

    Timeouts = @{
        Default = 1800
        Gradle  = 3600
        Adb     = 120
    }
}
