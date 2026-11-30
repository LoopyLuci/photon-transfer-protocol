//! JNI exports for the zero-overhead models that run in Rust.
//!
//! Handles are `Box` pointers cast to `jlong`. Each one must be released with
//! its `nativeRelease` export. Handles are not thread-safe, so the Kotlin side
//! serialises access.

use jni::objects::{JByteArray, JClass, JFloatArray, JObject};
use jni::sys::{jfloat, jfloatArray, jint, jlong};
use jni::JNIEnv;

use crate::ml::classifier::SymbolClassifier;
use crate::ml::deepsets::DeepSets;
use crate::ml::motor::MotorPolicy;

const ILLEGAL_ARGUMENT: &str = "java/lang/IllegalArgumentException";

/// Throws a Java exception. If the throw itself fails, the original failure
/// already applies, so the error is ignored here.
fn throw(env: &mut JNIEnv, message: &str) {
    let _ = env.throw_new(ILLEGAL_ARGUMENT, message);
}

/// Borrows the object behind a handle, or `None` for the null handle.
///
/// # Safety
/// `handle` must be 0 or a pointer returned by the matching `nativeCreate` that
/// has not been released.
pub(super) unsafe fn handle_ref<'a, T>(handle: jlong) -> Option<&'a T> {
    if handle == 0 {
        None
    } else {
        Some(&*(handle as *const T))
    }
}

/// Frees a handle returned by the matching `nativeCreate`.
///
/// # Safety
/// `handle` must be 0 or a pointer from `Box::into_raw` for a `T`, released once.
unsafe fn release<T>(handle: jlong) {
    if handle != 0 {
        drop(Box::from_raw(handle as *mut T));
    }
}

fn read_floats(env: &mut JNIEnv, array: &JFloatArray) -> Result<Vec<f32>, String> {
    let len = env.get_array_length(array).map_err(|e| e.to_string())? as usize;
    let mut values = vec![0.0f32; len];
    env.get_float_array_region(array, 0, &mut values)
        .map_err(|e| e.to_string())?;
    Ok(values)
}

fn write_floats(env: &mut JNIEnv, values: &[f32]) -> Result<jfloatArray, String> {
    let out = env
        .new_float_array(values.len() as jint)
        .map_err(|e| e.to_string())?;
    env.set_float_array_region(&out, 0, values)
        .map_err(|e| e.to_string())?;
    Ok(out.into_raw())
}

// ---- M5: shape-colour classifier -------------------------------------------

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_ml_zoi_ZoiClassifierNative_nativeCreate(
    mut env: JNIEnv,
    _class: JClass,
    weights: JByteArray,
    alphabet_size: jint,
    temperature: jfloat,
) -> jlong {
    let bytes = match env.convert_byte_array(&weights) {
        Ok(bytes) => bytes,
        Err(e) => {
            throw(&mut env, &e.to_string());
            return 0;
        }
    };
    if alphabet_size <= 0 {
        throw(&mut env, "alphabet size must be positive");
        return 0;
    }
    match SymbolClassifier::new(&bytes, alphabet_size as usize, temperature) {
        Ok(classifier) => Box::into_raw(Box::new(classifier)) as jlong,
        Err(e) => {
            throw(&mut env, &e.to_string());
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_ml_zoi_ZoiClassifierNative_nativeForward(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    input: JFloatArray,
) -> jfloatArray {
    // SAFETY: the Kotlin wrapper passes only handles that nativeCreate returned
    // and that nativeRelease has not freed.
    let Some(classifier) = (unsafe { handle_ref::<SymbolClassifier>(handle) }) else {
        throw(&mut env, "classifier handle has been released");
        return std::ptr::null_mut();
    };
    let values = match read_floats(&mut env, &input) {
        Ok(v) => v,
        Err(message) => {
            throw(&mut env, &message);
            return std::ptr::null_mut();
        }
    };
    match classifier
        .probabilities(&values)
        .map_err(|e| e.to_string())
        .and_then(|p| write_floats(&mut env, &p))
    {
        Ok(out) => out,
        Err(message) => {
            throw(&mut env, &message);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_ml_zoi_ZoiClassifierNative_nativeRelease(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    // SAFETY: the handle came from nativeCreate and is released exactly once,
    // because the Kotlin wrapper closes the instance once.
    unsafe { release::<SymbolClassifier>(handle) }
}

// ---- M4: chromatic calibrator ------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_ml_zoi_ZoiCalibratorNative_nativeCreate(
    mut env: JNIEnv,
    _class: JClass,
    weights: JByteArray,
) -> jlong {
    let bytes = match env.convert_byte_array(&weights) {
        Ok(bytes) => bytes,
        Err(e) => {
            throw(&mut env, &e.to_string());
            return 0;
        }
    };
    match DeepSets::parse(&bytes) {
        Ok(net) => Box::into_raw(Box::new(net)) as jlong,
        Err(e) => {
            throw(&mut env, &e.to_string());
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_ml_zoi_ZoiCalibratorNative_nativeCalibrate(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    packed_pilots: JFloatArray,
    pilot_count: jint,
) -> jfloatArray {
    // SAFETY: see nativeForward above.
    let Some(net) = (unsafe { handle_ref::<DeepSets>(handle) }) else {
        throw(&mut env, "calibrator handle has been released");
        return std::ptr::null_mut();
    };
    let values = match read_floats(&mut env, &packed_pilots) {
        Ok(v) => v,
        Err(message) => {
            throw(&mut env, &message);
            return std::ptr::null_mut();
        }
    };
    if pilot_count <= 0 || values.len() != pilot_count as usize * net.element_dim() {
        throw(&mut env, "packed pilots do not match the pilot count");
        return std::ptr::null_mut();
    }
    match net
        .forward(&values)
        .map_err(|e| e.to_string())
        .and_then(|out| write_floats(&mut env, &out))
    {
        Ok(out) => out,
        Err(message) => {
            throw(&mut env, &message);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_ml_zoi_ZoiCalibratorNative_nativeRelease(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    // SAFETY: see the classifier release above.
    unsafe { release::<DeepSets>(handle) }
}

// ---- M10: motor synchroniser ---------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_ml_zoi_ZoiMotorPolicyNative_nativeCreate(
    mut env: JNIEnv,
    _class: JClass,
    weights: JByteArray,
) -> jlong {
    let bytes = match env.convert_byte_array(&weights) {
        Ok(bytes) => bytes,
        Err(e) => {
            throw(&mut env, &e.to_string());
            return 0;
        }
    };
    match MotorPolicy::new(&bytes) {
        Ok(policy) => Box::into_raw(Box::new(policy)) as jlong,
        Err(e) => {
            throw(&mut env, &e.to_string());
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_ml_zoi_ZoiMotorPolicyNative_nativeSuggest(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    camera_fps: jfloat,
    decode_rate: jfloat,
    blur_sigma_px: jfloat,
    current_hz: jfloat,
) -> jfloat {
    // SAFETY: see nativeForward above.
    let Some(policy) = (unsafe { handle_ref::<MotorPolicy>(handle) }) else {
        throw(&mut env, "motor policy handle has been released");
        return current_hz;
    };
    match policy.suggest(camera_fps, decode_rate, blur_sigma_px, current_hz) {
        Ok(hz) => hz,
        Err(e) => {
            throw(&mut env, &e.to_string());
            current_hz
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_ml_zoi_ZoiMotorPolicyNative_nativeRelease(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    // SAFETY: see the classifier release above.
    unsafe { release::<MotorPolicy>(handle) }
}
