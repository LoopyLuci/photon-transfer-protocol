//! Wire format for one optical packet.
//!
//! All integers are little-endian:
//!
//! ```text
//! offset  size  field
//!      0     4  magic "PTP1"
//!      4     4  seq            packet sequence number
//!      8     4  k              number of source symbols in the transfer
//!     12     4  symbol_bytes   bytes per symbol (payload length)
//!     16     8  file_len       unpadded payload length in bytes
//!     24    32  sha256         digest of the unpadded payload
//!     56     n  payload        XOR of the neighbour symbols
//! ```

/// Magic bytes identifying a version-1 packet.
pub const MAGIC: [u8; 4] = *b"PTP1";

/// Length of the fixed header that precedes the payload.
pub const HEADER_LEN: usize = 56;

/// Decoded packet header.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Header {
    pub seq: u32,
    pub k: u32,
    pub symbol_bytes: u32,
    pub file_len: u64,
    pub file_sha256: [u8; 32],
}

/// Serialises `header` and `payload` into one packet.
pub fn write_packet(header: &Header, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(HEADER_LEN + payload.len());
    out.extend_from_slice(&MAGIC);
    out.extend_from_slice(&header.seq.to_le_bytes());
    out.extend_from_slice(&header.k.to_le_bytes());
    out.extend_from_slice(&header.symbol_bytes.to_le_bytes());
    out.extend_from_slice(&header.file_len.to_le_bytes());
    out.extend_from_slice(&header.file_sha256);
    out.extend_from_slice(payload);
    out
}

/// Splits a packet into its header and payload, validating the framing.
pub fn parse_packet(bytes: &[u8]) -> Result<(Header, &[u8]), String> {
    if bytes.len() < HEADER_LEN {
        return Err(format!("packet too short: {} bytes", bytes.len()));
    }
    if bytes[..4] != MAGIC[..] {
        return Err("not a PTP1 packet".to_string());
    }
    let u32_at = |offset: usize| {
        u32::from_le_bytes([
            bytes[offset],
            bytes[offset + 1],
            bytes[offset + 2],
            bytes[offset + 3],
        ])
    };
    let mut file_len_bytes = [0u8; 8];
    file_len_bytes.copy_from_slice(&bytes[16..24]);
    let mut file_sha256 = [0u8; 32];
    file_sha256.copy_from_slice(&bytes[24..HEADER_LEN]);

    let header = Header {
        seq: u32_at(4),
        k: u32_at(8),
        symbol_bytes: u32_at(12),
        file_len: u64::from_le_bytes(file_len_bytes),
        file_sha256,
    };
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

    #[test]
    fn round_trips_header_and_payload() {
        let header = Header {
            seq: 7,
            k: 3,
            symbol_bytes: 4,
            file_len: 11,
            file_sha256: [9; 32],
        };
        let bytes = write_packet(&header, &[1, 2, 3, 4]);
        let (parsed, payload) = parse_packet(&bytes).unwrap();
        assert_eq!(parsed, header);
        assert_eq!(payload, &[1, 2, 3, 4]);
    }

    #[test]
    fn rejects_bad_magic_and_length() {
        assert!(parse_packet(&[0u8; HEADER_LEN]).is_err());
        let header = Header {
            seq: 0,
            k: 1,
            symbol_bytes: 8,
            file_len: 8,
            file_sha256: [0; 32],
        };
        let mut bytes = write_packet(&header, &[0u8; 8]);
        bytes.pop();
        assert!(parse_packet(&bytes).is_err());
    }
}
