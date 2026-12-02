//! JNI exports for `com.photonp.ot.codec.CodecBridgeImpl`.
//!
//! Session methods, version and diagnostics are implemented on top of
//! [`crate::session`]. Methods for features the core does not have yet
//! (NB-LDPC inner code, RaptorQ, channel reconfiguration) throw
//! `UnsupportedOperationException`, so every declared `external` function
//! links and fails with a clear message instead of `UnsatisfiedLinkError`.
//!
//! Handles are `Box<Session>` pointers cast to `jlong`. Each one must be
//! released with `releaseEncoder` or `releaseDecoder`. Handles are not
//! thread-safe; the Kotlin side serialises access.

use std::ptr;
use std::sync::atomic::{AtomicU64, Ordering};

use jni::objects::{JByteArray, JObject, JString, JValue};
use jni::sys::{
    jboolean, jbyteArray, jfloat, jint, jintArray, jlong, jlongArray, jobject, jstring,
};
use jni::JNIEnv;

use super::zoi::handle_ref;
use crate::cgg::Geometry;
use crate::codec::packet::HEADER_LEN;
use crate::codec::{AlphabetMode, SessionConfig};
use crate::ml::classifier::SymbolClassifier;
use crate::scan;
use crate::session::{DecoderSession, EncoderSession, Session};

const ILLEGAL_ARGUMENT: &str = "java/lang/IllegalArgumentException";
const ILLEGAL_STATE: &str = "java/lang/IllegalStateException";
const UNSUPPORTED: &str = "java/lang/UnsupportedOperationException";
const UNSUPPORTED_MESSAGE: &str = "not implemented in this core build";

/// Throws a Java exception. If the throw itself fails, the original failure is
/// already pending, so the error is ignored here.
fn throw(env: &mut JNIEnv, class: &str, message: &str) {
    let _ = env.throw_new(class, message);
}

/// Borrows the session behind a handle, or `None` for the null handle.
///
/// # Safety
/// `handle` must be 0 or a pointer returned by a `create*` export that has not
/// been released.
unsafe fn session_mut<'a>(handle: jlong) -> Option<&'a mut Session> {
    if handle == 0 {
        None
    } else {
        Some(&mut *(handle as *mut Session))
    }
}

fn to_jni_error(error: jni::errors::Error) -> String {
    error.to_string()
}

fn alphabet_from_name(name: &str) -> Result<AlphabetMode, String> {
    match name {
        "DENSE_64" => Ok(AlphabetMode::Dense64),
        other => Err(format!("unknown alphabet mode {other}")),
    }
}

/// Reads the fields this core understands from a Kotlin `SessionConfig`.
/// Fields the core does not use yet are left at their defaults.
fn read_config(env: &mut JNIEnv, config: &JObject) -> Result<SessionConfig, String> {
    let symbol_bytes = env
        .call_method(config, "getSymbolBytes", "()I", &[])
        .and_then(|v| v.i())
        .map_err(to_jni_error)?;
    let target_overhead = env
        .call_method(config, "getTargetOverhead", "()F", &[])
        .and_then(|v| v.f())
        .map_err(to_jni_error)?;
    let mode = env
        .call_method(
            config,
            "getAlphabetMode",
            "()Lcom/photonp/ot/codec/AlphabetMode;",
            &[],
        )
        .and_then(|v| v.l())
        .map_err(to_jni_error)?;
    let name_object = env
        .call_method(&mode, "name", "()Ljava/lang/String;", &[])
        .and_then(|v| v.l())
        .map_err(to_jni_error)?;
    let name: String = env
        .get_string(&JString::from(name_object))
        .map_err(to_jni_error)?
        .into();

    let outer = enum_name(
        env,
        config,
        "getOuterCodeMode",
        "()Lcom/photonp/ot/codec/OuterCodeMode;",
    )?;
    let inner = enum_name(
        env,
        config,
        "getInnerCodeMode",
        "()Lcom/photonp/ot/codec/InnerCodeMode;",
    )?;
    check_supported_codes(&outer, &inner)?;

    Ok(SessionConfig {
        symbol_bytes: usize::try_from(symbol_bytes)
            .map_err(|_| "symbolBytes must not be negative".to_string())?,
        target_overhead,
        alphabet_mode: alphabet_from_name(&name)?,
        ..Default::default()
    })
}

/// Reads the name of an enum-valued Kotlin getter, such as `LT_FOUNTAIN`.
fn enum_name(
    env: &mut JNIEnv,
    config: &JObject,
    getter: &str,
    signature: &str,
) -> Result<String, String> {
    let value = env
        .call_method(config, getter, signature, &[])
        .and_then(|v| v.l())
        .map_err(to_jni_error)?;
    let name_object = env
        .call_method(&value, "name", "()Ljava/lang/String;", &[])
        .and_then(|v| v.l())
        .map_err(to_jni_error)?;
    let name: String = env
        .get_string(&JString::from(name_object))
        .map_err(to_jni_error)?
        .into();
    Ok(name)
}

/// The core implements one code stack: the LT fountain with no inner code. Any
/// other choice would be read as LT and mislabel the transfer, so session
/// creation refuses it instead.
fn check_supported_codes(outer: &str, inner: &str) -> Result<(), String> {
    if outer == "LT_FOUNTAIN" && inner == "NONE" {
        Ok(())
    } else {
        Err(format!(
            "outer code {outer} with inner code {inner} is not implemented in this core build"
        ))
    }
}

fn read_bytes(env: &mut JNIEnv, array: &JByteArray) -> Result<Vec<u8>, String> {
    env.convert_byte_array(array).map_err(to_jni_error)
}

/// Builds a Kotlin `EncodedTileBytes` for one packet. The symbol bytes are the
/// packet payload, without the header.
fn encoded_tile<'local>(
    env: &mut JNIEnv<'local>,
    index: usize,
    is_repair: bool,
    packet: &[u8],
) -> Result<JObject<'local>, String> {
    let packet_bytes = env.byte_array_from_slice(packet).map_err(to_jni_error)?;
    let symbol_bytes = env
        .byte_array_from_slice(&packet[HEADER_LEN..])
        .map_err(to_jni_error)?;
    let class = env
        .find_class("com/photonp/ot/codec/EncodedTileBytes")
        .map_err(to_jni_error)?;
    let no_face = JObject::null();
    env.new_object(
        class,
        "(ILjava/lang/Integer;[B[BZ)V",
        &[
            JValue::Int(index as jint),
            JValue::Object(&no_face),
            JValue::Object(&packet_bytes),
            JValue::Object(&symbol_bytes),
            JValue::Bool(is_repair as jboolean),
        ],
    )
    .map_err(to_jni_error)
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_nativeVersion(
    mut env: JNIEnv,
    _this: JObject,
) -> jstring {
    match env.new_string(crate::VERSION) {
        Ok(version) => version.into_raw(),
        Err(error) => {
            throw(&mut env, ILLEGAL_STATE, &error.to_string());
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_createEncoder(
    mut env: JNIEnv,
    _this: JObject,
    config: JObject,
) -> jlong {
    let created = read_config(&mut env, &config).and_then(EncoderSession::new);
    match created {
        Ok(session) => Box::into_raw(Box::new(Session::Encoder(session))) as jlong,
        Err(message) => {
            throw(&mut env, ILLEGAL_ARGUMENT, &message);
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_releaseEncoder(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    release(handle);
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_createDecoder(
    mut env: JNIEnv,
    _this: JObject,
    config: JObject,
) -> jlong {
    let created = read_config(&mut env, &config).and_then(DecoderSession::new);
    match created {
        Ok(session) => Box::into_raw(Box::new(Session::Decoder(session))) as jlong,
        Err(message) => {
            throw(&mut env, ILLEGAL_ARGUMENT, &message);
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_releaseDecoder(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    release(handle);
}

fn release(handle: jlong) {
    if handle != 0 {
        // SAFETY: a non-zero handle came from `Box::into_raw` in a `create*`
        // export and the Kotlin side releases each handle exactly once.
        drop(unsafe { Box::from_raw(handle as *mut Session) });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_beginEncoding(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    file: JByteArray,
    // The packet format has no slot for a metadata header yet, so it is
    // accepted for API compatibility and not carried.
    _metadata_header: JByteArray,
) -> jint {
    let data = match read_bytes(&mut env, &file) {
        Ok(data) => data,
        Err(message) => {
            throw(&mut env, ILLEGAL_ARGUMENT, &message);
            return 0;
        }
    };
    // SAFETY: the handle is checked for null and type inside `session_mut`.
    let session = unsafe { session_mut(handle) };
    match session {
        Some(Session::Encoder(encoder)) => match encoder.begin(&data) {
            Ok(count) => count as jint,
            Err(message) => {
                throw(&mut env, ILLEGAL_ARGUMENT, &message);
                0
            }
        },
        _ => {
            throw(&mut env, ILLEGAL_STATE, "handle is not an encoder");
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_nextEncodedTile(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jobject {
    // SAFETY: the handle is checked for null and type inside `session_mut`.
    let Some(Session::Encoder(encoder)) = (unsafe { session_mut(handle) }) else {
        throw(&mut env, ILLEGAL_STATE, "handle is not an encoder");
        return ptr::null_mut();
    };
    let source_symbols = encoder.source_symbols();
    let Some((index, packet)) = encoder.next_packet() else {
        return ptr::null_mut();
    };
    match encoded_tile(&mut env, index, index >= source_symbols, packet) {
        Ok(tile) => tile.into_raw(),
        Err(message) => {
            throw(&mut env, ILLEGAL_STATE, &message);
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_isEncodingComplete(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jboolean {
    // SAFETY: the handle is checked for null and type inside `session_mut`.
    match unsafe { session_mut(handle) } {
        Some(Session::Encoder(encoder)) => encoder.is_complete() as jboolean,
        _ => true as jboolean,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_ingestPacket(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
    packet: JByteArray,
) -> jboolean {
    let bytes = match read_bytes(&mut env, &packet) {
        Ok(bytes) => bytes,
        Err(message) => {
            throw(&mut env, ILLEGAL_ARGUMENT, &message);
            return false as jboolean;
        }
    };
    // SAFETY: the handle is checked for null and type inside `session_mut`.
    match unsafe { session_mut(handle) } {
        Some(Session::Decoder(decoder)) => match decoder.ingest(&bytes) {
            Ok(complete) => complete as jboolean,
            Err(message) => {
                throw(&mut env, ILLEGAL_ARGUMENT, &message);
                false as jboolean
            }
        },
        _ => {
            throw(&mut env, ILLEGAL_STATE, "handle is not a decoder");
            false as jboolean
        }
    }
}

/// Reads the tile in an RGBA photo of a screen and returns the packet it
/// carries, or null when the photo holds no readable tile. A photo without a
/// tile is the usual case for a frame, so it is not an exception.
#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_decodePhotoTile(
    mut env: JNIEnv,
    _this: JObject,
    rgba: JByteArray,
    width: jint,
    height: jint,
) -> jbyteArray {
    let Some(photo) = rgba_photo(&mut env, &rgba, width, height) else {
        return ptr::null_mut();
    };
    match scan::decode_photo(&photo) {
        Ok(packet) => packet_to_java(&mut env, &packet),
        Err(_) => ptr::null_mut(),
    }
}

/// Builds the photo from an RGBA array of `width` × `height` pixels. Throws and
/// returns `None` when the sizes do not match.
fn rgba_photo(
    env: &mut JNIEnv,
    rgba: &JByteArray,
    width: jint,
    height: jint,
) -> Option<image::RgbImage> {
    let pixels = match read_bytes(env, rgba) {
        Ok(pixels) => pixels,
        Err(message) => {
            throw(env, ILLEGAL_ARGUMENT, &message);
            return None;
        }
    };
    let (Ok(width), Ok(height)) = (u32::try_from(width), u32::try_from(height)) else {
        throw(env, ILLEGAL_ARGUMENT, "photo size must not be negative");
        return None;
    };
    let expected = width as usize * height as usize * 4;
    if pixels.len() != expected {
        throw(
            env,
            ILLEGAL_ARGUMENT,
            &format!(
                "photo is {} bytes; {width}×{height} RGBA needs {expected}",
                pixels.len()
            ),
        );
        return None;
    }
    Some(image::RgbImage::from_fn(width, height, |x, y| {
        let i = (y as usize * width as usize + x as usize) * 4;
        image::Rgb([pixels[i], pixels[i + 1], pixels[i + 2]])
    }))
}

/// Copies a packet into a new Java byte array.
fn packet_to_java(env: &mut JNIEnv, packet: &[u8]) -> jbyteArray {
    match env.byte_array_from_slice(packet) {
        Ok(array) => array.into_raw(),
        Err(error) => {
            throw(env, ILLEGAL_STATE, &error.to_string());
            ptr::null_mut()
        }
    }
}

/// Photos read since the process started, by reader: `[classifier, deterministic, unread]`.
static PHOTO_READS: [AtomicU64; 3] = [const { AtomicU64::new(0) }; 3];

/// The read budget the app passed in. A negative value means the core's default.
fn photo_budget(classifier_ms: jlong, search_ms: jlong) -> scan::PhotoBudget {
    let default = scan::PhotoBudget::DEFAULT;
    let millis = |value: jlong, fallback: std::time::Duration| {
        u64::try_from(value)
            .map(std::time::Duration::from_millis)
            .unwrap_or(fallback)
    };
    scan::PhotoBudget {
        classifier: millis(classifier_ms, default.classifier),
        search: millis(search_ms, default.search),
    }
}

/// Reads the tile in an RGBA photo with the M5 classifier first, and with the
/// deterministic reader when the classifier does not read it. `classifier_handle` is
/// the M5 handle, or 0 when M5 is not loaded, in which case only the deterministic
/// reader runs. The two budgets are in milliseconds; a negative value keeps the core's
/// default. Returns the packet, or null when no tile is read.
#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_decodePhotoTileMl(
    mut env: JNIEnv,
    _this: JObject,
    classifier_handle: jlong,
    rgba: JByteArray,
    width: jint,
    height: jint,
    classifier_budget_ms: jlong,
    search_budget_ms: jlong,
) -> jbyteArray {
    let Some(photo) = rgba_photo(&mut env, &rgba, width, height) else {
        return ptr::null_mut();
    };
    // SAFETY: the handle is 0 or a live M5 handle. The Kotlin side holds the
    // classifier's lock for the whole call, so it is not released during the read.
    let classifier = unsafe { handle_ref::<SymbolClassifier>(classifier_handle) };
    let budget = photo_budget(classifier_budget_ms, search_budget_ms);
    match scan::decode_photo_primary_with_budget(&photo, Geometry::DEFAULT, classifier, budget) {
        Ok((packet, reader)) => {
            let slot = match reader {
                scan::Reader::Classifier => 0,
                scan::Reader::Deterministic => 1,
            };
            PHOTO_READS[slot].fetch_add(1, Ordering::Relaxed);
            packet_to_java(&mut env, &packet)
        }
        Err(_) => {
            PHOTO_READS[2].fetch_add(1, Ordering::Relaxed);
            ptr::null_mut()
        }
    }
}

/// Photos read since the process started: `[classifier, deterministic, unread]`.
#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_photoDecodeCounters(
    mut env: JNIEnv,
    _this: JObject,
) -> jlongArray {
    let counts: [jlong; 3] =
        std::array::from_fn(|i| PHOTO_READS[i].load(Ordering::Relaxed) as jlong);
    let Ok(array) = env.new_long_array(3) else {
        throw(
            &mut env,
            ILLEGAL_STATE,
            "cannot allocate the photo counters",
        );
        return ptr::null_mut();
    };
    if env.set_long_array_region(&array, 0, &counts).is_err() {
        throw(&mut env, ILLEGAL_STATE, "cannot fill the photo counters");
        return ptr::null_mut();
    }
    array.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_takeReconstructedFile(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jbyteArray {
    // SAFETY: the handle is checked for null and type inside `session_mut`.
    let Some(Session::Decoder(decoder)) = (unsafe { session_mut(handle) }) else {
        throw(&mut env, ILLEGAL_STATE, "handle is not a decoder");
        return ptr::null_mut();
    };
    match decoder.take_file() {
        Ok(Some(file)) => match env.byte_array_from_slice(&file) {
            Ok(array) => array.into_raw(),
            Err(error) => {
                throw(&mut env, ILLEGAL_STATE, &error.to_string());
                ptr::null_mut()
            }
        },
        Ok(None) => ptr::null_mut(),
        Err(message) => {
            throw(&mut env, ILLEGAL_STATE, &message);
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_packetsCollected(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jint {
    // SAFETY: the handle is checked for null and type inside `session_mut`.
    match unsafe { session_mut(handle) } {
        Some(Session::Decoder(decoder)) => decoder.packets_collected() as jint,
        _ => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_packetsRequired(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jint {
    // SAFETY: the handle is checked for null and type inside `session_mut`.
    match unsafe { session_mut(handle) } {
        Some(Session::Decoder(decoder)) => decoder.packets_required() as jint,
        _ => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_lastErrorCode(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jint {
    // SAFETY: the handle is checked for null inside `session_mut`.
    let failed =
        unsafe { session_mut(handle) }.is_some_and(|session| session.last_error().is_some());
    failed as jint
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_lastErrorMessage(
    mut env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jstring {
    // SAFETY: the handle is checked for null inside `session_mut`.
    let message = unsafe { session_mut(handle) }
        .and_then(|session| session.last_error().map(str::to_owned))
        .unwrap_or_default();
    match env.new_string(message) {
        Ok(text) => text.into_raw(),
        Err(error) => {
            throw(&mut env, ILLEGAL_STATE, &error.to_string());
            ptr::null_mut()
        }
    }
}

// ---- Declared by the Kotlin bridge but not provided by this core build ----

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_encodeSymbols(
    mut env: JNIEnv,
    _this: JObject,
    _handle: jlong,
    _packet: JByteArray,
) -> jintArray {
    throw(&mut env, UNSUPPORTED, UNSUPPORTED_MESSAGE);
    ptr::null_mut()
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_decodeSymbols(
    mut env: JNIEnv,
    _this: JObject,
    _handle: jlong,
    _soft_symbols: JObject,
) -> jbyteArray {
    throw(&mut env, UNSUPPORTED, UNSUPPORTED_MESSAGE);
    ptr::null_mut()
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_raptorQParams(
    mut env: JNIEnv,
    _this: JObject,
    _payload_bytes: jlong,
    _symbol_bytes: jint,
) -> jobject {
    throw(&mut env, UNSUPPORTED, UNSUPPORTED_MESSAGE);
    ptr::null_mut()
}

#[no_mangle]
pub extern "system" fn Java_com_photonp_ot_codec_CodecBridgeImpl_reconfigurePolicy(
    mut env: JNIEnv,
    _this: JObject,
    _handle: jlong,
    _distribution_id: jint,
    _target_overhead: jfloat,
) {
    throw(&mut env, UNSUPPORTED, UNSUPPORTED_MESSAGE);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_implemented_code_stack_is_accepted() {
        assert!(check_supported_codes("LT_FOUNTAIN", "NONE").is_ok());
        assert!(check_supported_codes("RAPTORQ", "NONE").is_err());
        assert!(check_supported_codes("LT_FOUNTAIN", "NB_LDPC_GF64").is_err());
    }

    #[test]
    fn alphabet_names_map_to_modes() {
        assert!(matches!(
            alphabet_from_name("DENSE_64"),
            Ok(AlphabetMode::Dense64)
        ));
        assert!(
            alphabet_from_name("DENSE_PLUS_128").is_err(),
            "retired alphabet"
        );
        assert!(
            alphabet_from_name("READABLE_52").is_err(),
            "not implemented"
        );
        assert!(alphabet_from_name("HYPER_1024").is_err());
    }
}
