//! Stateful codec sessions for callers that hold a handle rather than Rust
//! values, such as the JNI bridge.
//!
//! Each session records the message from its most recent failed call, so a
//! caller can report the reason after the call has returned.

use crate::codec::packet;
use crate::codec::{Decoder, Encoder, SessionConfig};

/// One codec session: either sending a file or receiving one.
pub enum Session {
    Encoder(EncoderSession),
    Decoder(DecoderSession),
}

impl Session {
    /// Message from the most recent failed call on this session, if any.
    pub fn last_error(&self) -> Option<&str> {
        match self {
            Session::Encoder(session) => session.last_error.as_deref(),
            Session::Decoder(session) => session.last_error.as_deref(),
        }
    }
}

/// Sending side: holds the packets for one file and a cursor into them.
pub struct EncoderSession {
    encoder: Encoder,
    packets: Vec<Vec<u8>>,
    source_symbols: usize,
    next: usize,
    last_error: Option<String>,
}

impl EncoderSession {
    /// Creates an encoder session. Fails if `config` is invalid.
    pub fn new(config: SessionConfig) -> Result<Self, String> {
        Ok(Self {
            encoder: Encoder::new(config)?,
            packets: Vec::new(),
            source_symbols: 0,
            next: 0,
            last_error: None,
        })
    }

    /// Encodes `data`, replacing any packets from an earlier call. Returns the
    /// packet count.
    pub fn begin(&mut self, data: &[u8]) -> Result<usize, String> {
        let packets = self.encoder.encode(data);
        let packets = self.record(packets)?;
        let header = self.record(packet::parse_packet(&packets[0]).map(|(header, _)| header))?;
        self.source_symbols = header.k as usize;
        self.packets = packets;
        self.next = 0;
        Ok(self.packets.len())
    }

    /// Returns the next packet with its index, or `None` once all are taken.
    pub fn next_packet(&mut self) -> Option<(usize, &[u8])> {
        let index = self.next;
        let packet = self.packets.get(index)?;
        self.next += 1;
        Some((index, packet.as_slice()))
    }

    /// Number of source symbols in the transfer. Packets at or beyond this
    /// index are repair packets.
    pub fn source_symbols(&self) -> usize {
        self.source_symbols
    }

    /// True once every packet has been taken.
    pub fn is_complete(&self) -> bool {
        self.next >= self.packets.len()
    }

    fn record<T>(&mut self, result: Result<T, String>) -> Result<T, String> {
        if let Err(message) = &result {
            self.last_error = Some(message.clone());
        }
        result
    }
}

/// Receiving side: feeds packets to a decoder and returns the file once complete.
pub struct DecoderSession {
    decoder: Decoder,
    last_error: Option<String>,
}

impl DecoderSession {
    /// Creates a decoder session. Fails if `config` is invalid.
    pub fn new(config: SessionConfig) -> Result<Self, String> {
        Ok(Self {
            decoder: Decoder::new(config)?,
            last_error: None,
        })
    }

    /// Feeds one packet. Returns `true` once the whole file is recoverable.
    pub fn ingest(&mut self, bytes: &[u8]) -> Result<bool, String> {
        let result = self.decoder.ingest(bytes);
        self.record(result)
    }

    /// Returns the file once it is recoverable, `None` while it is not.
    pub fn take_file(&mut self) -> Result<Option<Vec<u8>>, String> {
        let result = self.decoder.take_file();
        self.record(result)
    }

    /// Number of distinct packets ingested so far.
    pub fn packets_collected(&self) -> usize {
        self.decoder.packets_collected()
    }

    /// Number of source symbols the transfer needs, or 0 before the first packet.
    pub fn packets_required(&self) -> usize {
        self.decoder.packets_required()
    }

    fn record<T>(&mut self, result: Result<T, String>) -> Result<T, String> {
        if let Err(message) = &result {
            self.last_error = Some(message.clone());
        }
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn config() -> SessionConfig {
        SessionConfig {
            symbol_bytes: 16,
            ..Default::default()
        }
    }

    fn sample(len: usize) -> Vec<u8> {
        (0..len).map(|i| ((i * 37 + 11) % 251) as u8).collect()
    }

    #[test]
    fn encoder_session_hands_out_every_packet_then_stops() {
        let mut encoder = EncoderSession::new(config()).unwrap();
        let count = encoder.begin(&sample(100)).unwrap();
        assert!(count >= encoder.source_symbols() + 8);

        let mut taken = 0;
        while encoder.next_packet().is_some() {
            taken += 1;
        }
        assert_eq!(taken, count);
        assert!(encoder.is_complete());
    }

    #[test]
    fn sessions_round_trip_a_file() {
        let data = sample(1_000);
        let mut encoder = EncoderSession::new(config()).unwrap();
        encoder.begin(&data).unwrap();
        let mut decoder = DecoderSession::new(config()).unwrap();

        let mut complete = false;
        while let Some((_, packet)) = encoder.next_packet() {
            complete = decoder.ingest(packet).unwrap();
            if complete {
                break;
            }
        }
        assert!(complete);
        assert_eq!(
            decoder.take_file().unwrap().as_deref(),
            Some(data.as_slice())
        );
        assert!(decoder.packets_collected() > 0);
        assert_eq!(decoder.packets_required(), encoder.source_symbols());
    }

    #[test]
    fn failed_calls_record_the_last_error() {
        let mut decoder = Session::Decoder(DecoderSession::new(config()).unwrap());
        let Session::Decoder(inner) = &mut decoder else {
            unreachable!()
        };
        assert!(inner.ingest(b"not a packet").is_err());
        assert!(decoder.last_error().unwrap().contains("packet"));
    }

    #[test]
    fn invalid_config_is_rejected_at_creation() {
        let bad = SessionConfig {
            symbol_bytes: 0,
            ..Default::default()
        };
        assert!(EncoderSession::new(bad).is_err());
    }
}
