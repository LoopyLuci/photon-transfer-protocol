//! Symbol alphabet modes for the PROTONP codec.

#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize)]
pub enum AlphabetMode {
    /// 64 symbols: four pure inks (red, green, blue, black) by 16 shapes.
    Dense64,
}
