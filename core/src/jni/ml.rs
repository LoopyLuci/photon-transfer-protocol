//! JNI exports for `com.photonp.ot.ml.NativeMlCore`.
//!
//! Only `version` is provided. The Spectre template bank and CIELAB transform
//! are not part of this core build yet, so they are not exported and the
//! Kotlin side must not call them.

use jni::objects::JObject;
use jni::sys::jstring;
use jni::JNIEnv;

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_ml_NativeMlCore_version(
    env: JNIEnv,
    _this: JObject,
) -> jstring {
    match env.new_string(crate::VERSION) {
        Ok(version) => version.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
