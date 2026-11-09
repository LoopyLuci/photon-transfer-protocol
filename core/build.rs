fn main() {
    // The NDK linker needs this flag. Host linkers (GNU ld, MSVC link.exe)
    // reject it, so it is only passed when building for Android.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
        println!("cargo:rustc-link-arg=--eh-frame-hdr=llvm");
    }
    println!("cargo:rerun-if-changed=build.rs");
}
