fn main() {
    // No extra link argument is needed for Android. rustc already passes
    // `-Wl,--eh-frame-hdr` when it links. The NDK clang driver rejects the
    // `--eh-frame-hdr=llvm` form that this script used to pass.
    println!("cargo:rerun-if-changed=build.rs");
}
