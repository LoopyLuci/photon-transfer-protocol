//! On-device smoke test, run via `cargo ndk-test` on Android only.
//!
//! Some JNI exports the Kotlin layer calls are not implemented yet (see
//! `core/src/jni/codec.rs`). The Kotlin host tests cover the exports that are,
//! so this test only checks the codec is usable from the Android test binary.

#![cfg(target_os = "android")]

#[test]
fn core_codec_works_on_device() {
    assert!(!protonp_core::VERSION.is_empty());
    assert!(protonp_core::self_test());
}
