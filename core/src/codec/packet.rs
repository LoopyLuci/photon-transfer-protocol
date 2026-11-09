//! Wire format for one optical packet.
//!
//! All integers are little-endian:
//!
//! ```text
//! offset  size  field
//!      0     4  magic "PTP2"
//!      4     4  seq            packet sequence number
//!      8     4  k              number of source symbols in the transfer
//!     12     4  symbol_bytes   bytes per symbol (payload length)
//!     16     8  body_len       length of the transmitted body in bytes
//!     24    32  sha256         digest of the transmitted body
//!     56     1  flags          FLAG_COMPRESSED | FLAG_ENCRYPTED
//!     57    12  nonce          AES-GCM nonce (zero when not encrypted)
//!     69     n  payload        XOR of the neighbour symbols
//! ```
//!
//! The transmitted body is the file after optional zstd compression and
//! optional AES-256-GCM encryption, in that order.

/// Magic bytes identifying a version-2 packet.
pub const MAGIC: [u8; 4] = *b"PTP2";

/// Length of the fixed header that precedes the payload.
pub const HEADER_LEN: usize = 69;

/// The body is zstd-compressed.
pub const FLAG_COMPRESSED: u8 = 0b01;
/// The body is AES-256-GCM encrypted (ciphertext followed by the 16-byte tag).
pub const FLAG_ENCRYPTED: u8 = 0b10;

/// Length of the AES-GCM nonce.
pub const NONCE_LEN: usize = 12;

/// Decoded packet header.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Header {
    pub seq: u32,
    pub k: u32,
    pub symbol_bytes: u32,
    pub body_len: u64,
    pub body_sha256: [u8; 32],
    pub flags: u8,
    pub nonce: [u8; NONCE_LEN],
}

/// Serialises `header` and `payload` into one packet.
pub fn write_packet(header: &Header, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(HEADER_LEN + payload.len());
    out.extend_from_slice(&MAGIC);
    out.extend_from_slice(&header.seq.to_le_bytes());
    out.extend_from_slice(&header.k.to_le_bytes());
    out.extend_from_slice(&header.symbol_bytes.to_le_bytes());
    out.extend_from_slice(&header.body_len.to_le_bytes());
    out.extend_from_slice(&header.body_sha256);
    out.push(header.flags);
    out.extend_from_slice(&header.nonce);
    out.extend_from_slice(payload);
    out
}

/// Splits a packet into its header and payload, validating the framing.
pub fn parse_packet(bytes: &[u8]) -> Result<(Header, &[u8]), String> {
    if bytes.len() < HEADER_LEN {
        return Err(format!("packet too short: {} bytes", bytes.len()));
    }
    if bytes[..4] != MAGIC[..] {
        return Err("not a PTP2 packet".to_string());
    }
    let u32_at = |offset: usize| {
        let mut buf = [0u8; 4];
        buf.copy_from_slice(&bytes[offset..offset + 4]);
        u32::from_le_bytes(buf)
    };
    let mut body_len_bytes = [0u8; 8];
    body_len_bytes.copy_from_slice(&bytes[16..24]);
    let mut body_sha256 = [0u8; 32];
    body_sha256.copy_from_slice(&bytes[24..56]);
    let mut nonce = [0u8; NONCE_LEN];
    nonce.copy_from_slice(&bytes[57..HEADER_LEN]);

    let header = Header {
        seq: u32_at(4),
        k: u32_at(8),
        symbol_bytes: u32_at(12),
        body_len: u64::from_le_bytes(body_len_bytes),
        body_sha256,
        flags: bytes[56],
        nonce,
    };
    if header.flags & !(FLAG_COMPRESSED | FLAG_ENCRYPTED) != 0 {
        return Err(format!("unknown packet flags {:#04x}", header.flags));
    }
    if header.k == 0 {
        return Err("packet declares zero source symbols".to_string());
    }
    let payload = &bytes[HEADER_LEN..];
    if payload.len() != header.symbol_bytes as usize {
        return Err(format!(
            "payload is {} bytes but header declares {}",
            payload.len(),
            header.symbol_bytes
        ));
    }
    Ok((header, payload))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_header() -> Header {
        Header {
            seq: 7,
            k: 3,
            symbol_bytes: 4,
            body_len: 11,
            body_sha256: [9; 32],
            flags: FLAG_COMPRESSED | FLAG_ENCRYPTED,
            nonce: [5; NONCE_LEN],
        }
    }

    #[test]
    fn round_trips_header_and_payload() {
        let header = sample_header();
        let bytes = write_packet(&header, &[1, 2, 3, 4]);
        let (parsed, payload) = parse_packet(&bytes).unwrap();
        assert_eq!(parsed, header);
        assert_eq!(payload, &[1, 2, 3, 4]);
    }

    #[test]
    fn rejects_bad_magic_length_and_flags() {
        assert!(parse_packet(&[0u8; HEADER_LEN]).is_err());

        let mut truncated = write_packet(&sample_header(), &[0u8; 4]);
        truncated.pop();
        assert!(parse_packet(&truncated).is_err());

        let mut unknown = write_packet(&sample_header(), &[0u8; 4]);
        unknown[56] = 0b1000_0000;
        assert!(parse_packet(&unknown).is_err());
    }
}
