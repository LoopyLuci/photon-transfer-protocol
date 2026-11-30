//! JNI exports called by the Android app. Each submodule mirrors one Kotlin
//! class and holds only argument conversion; the logic lives in `session` and
//! the codec modules so it can be tested on the host.

pub mod codec;
pub mod ml;
pub mod zoi;
