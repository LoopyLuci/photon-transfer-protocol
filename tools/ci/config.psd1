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

    # MinApi is the lowest API any APK targets (the api22 flavor), so the native libraries load on every device.
    Ndk = @{
        Root   = 'C:\Users\Server\AppData\Local\Android\Sdk\ndk\27.0.12077973'
        MinApi = 22
    }

    Sdk = @{
        Root = 'C:\Users\Server\AppData\Local\Android\Sdk'
    }

    Android = @{
        Package = 'com.photonp.ot.debug'
        # One flavor per Android SDK: flavor, minSdk, version code base, and the Android
        # version in the APK file name (photonp-<Label>-<abi>-debug.apk). Keep in step with build.gradle.kts.
        Apks = @(
            @{ Flavor = 'api22'; MinSdk = 22; VersionBase = 3; Label = 'android5.1-api22' }
            @{ Flavor = 'api24'; MinSdk = 24; VersionBase = 4; Label = 'android7.0-api24' }
            @{ Flavor = 'api30'; MinSdk = 30; VersionBase = 5; Label = 'android11-api30' }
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
