//! Zero-overhead (ZOI) model runtime.
//!
//! The models that run here (M4, M5, M6 and M10) are small dense networks in
//! PZM1 files (see [`pzm`]). They run as plain f32 arithmetic with no deep
//! learning framework linked in, which keeps the runtime small on older phones.

pub mod cell_reader;
pub mod classifier;
pub mod deepsets;
pub mod motor;
pub mod pzm;
