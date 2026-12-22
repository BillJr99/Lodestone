//! Host simulation of voice frame bytes: sequence number, codec id, length, payload.
//! Nothing here runs on a radio, and there is no link opcode yet. The codec id is opaque.

use crate::voicebridge::FRAME;

/// Header bytes: sequence, codec id, payload length.
pub const HEADER: usize = 3;

/// Why a buffer is not a frame, or a payload cannot be framed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FrameError {
    /// Fewer bytes than the header, or the output buffer is too small.
    Short,
    /// The length byte does not match the bytes present.
    Length,
    /// Payload longer than `FRAME`, or empty.
    Payload,
}

/// One decoded frame. Only `payload[..len]` is meaningful.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Frame {
    pub seq: u8,
    pub codec: u8,
    pub len: u8,
    pub payload: [u8; FRAME],
}

impl Frame {
    pub fn bytes(&self) -> &[u8] {
        &self.payload[..self.len as usize]
    }
}

/// Write one frame into `out`. Returns the bytes written.
pub fn encode(seq: u8, codec: u8, payload: &[u8], out: &mut [u8]) -> Result<usize, FrameError> {
    if payload.is_empty() || payload.len() > FRAME {
        return Err(FrameError::Payload);
    }
    let n = HEADER + payload.len();
    if out.len() < n {
        return Err(FrameError::Short);
    }
    out[0] = seq;
    out[1] = codec;
    out[2] = payload.len() as u8;
    out[HEADER..n].copy_from_slice(payload);
    Ok(n)
}

/// Parse exactly one frame. Extra or missing bytes are a `Length` error.
pub fn decode(buf: &[u8]) -> Result<Frame, FrameError> {
    if buf.len() < HEADER {
        return Err(FrameError::Short);
    }
    let len = buf[2] as usize;
    if len == 0 || len > FRAME {
        return Err(FrameError::Payload);
    }
    if buf.len() != HEADER + len {
        return Err(FrameError::Length);
    }
    let mut payload = [0u8; FRAME];
    payload[..len].copy_from_slice(&buf[HEADER..]);
    Ok(Frame { seq: buf[0], codec: buf[1], len: len as u8, payload })
}

/// What a sequence number means against the last one seen.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Seq {
    /// First frame, or the next one in order.
    InOrder,
    /// Same number as the last frame.
    Duplicate,
    /// Frames missing before this one (wrapping count).
    Gap(u8),
}

/// Tracks the last sequence number. Wraps at 256.
#[derive(Clone, Copy, Debug, Default)]
pub struct SeqTracker {
    last: Option<u8>,
}

impl SeqTracker {
    pub const fn new() -> Self {
        Self { last: None }
    }

    /// Record `seq` and classify it. A duplicate does not move the tracker.
    pub fn observe(&mut self, seq: u8) -> Seq {
        let r = match self.last {
            None => Seq::InOrder,
            Some(l) if l == seq => return Seq::Duplicate,
            Some(l) => match seq.wrapping_sub(l) {
                1 => Seq::InOrder,
                d => Seq::Gap(d - 1),
            },
        };
        self.last = Some(seq);
        r
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip() {
        let mut b = [0u8; 16];
        let n = encode(7, 2, &[1, 2, 3], &mut b).unwrap();
        assert_eq!(n, HEADER + 3);
        let f = decode(&b[..n]).unwrap();
        assert_eq!((f.seq, f.codec, f.bytes()), (7, 2, &[1u8, 2, 3][..]));
    }

    #[test]
    fn round_trip_full_payload() {
        let p = [9u8; FRAME];
        let mut b = [0u8; 16];
        let n = encode(255, 0, &p, &mut b).unwrap();
        assert_eq!(decode(&b[..n]).unwrap().bytes(), &p[..]);
    }

    #[test]
    fn short_buffer() {
        assert_eq!(decode(&[1, 2]), Err(FrameError::Short));
        assert_eq!(decode(&[]), Err(FrameError::Short));
        let mut small = [0u8; 3];
        assert_eq!(encode(0, 0, &[1], &mut small), Err(FrameError::Short));
    }

    #[test]
    fn length_mismatch() {
        assert_eq!(decode(&[0, 0, 3, 1, 2]), Err(FrameError::Length));
        assert_eq!(decode(&[0, 0, 1, 1, 2]), Err(FrameError::Length));
    }

    #[test]
    fn bad_payload_length() {
        assert_eq!(decode(&[0, 0, 0]), Err(FrameError::Payload));
        assert_eq!(decode(&[0, 0, FRAME as u8 + 1]), Err(FrameError::Payload));
        let mut b = [0u8; 32];
        assert_eq!(encode(0, 0, &[], &mut b), Err(FrameError::Payload));
        assert_eq!(encode(0, 0, &[0; FRAME + 1], &mut b), Err(FrameError::Payload));
    }

    #[test]
    fn gap_duplicate_wrap() {
        let mut t = SeqTracker::new();
        assert_eq!(t.observe(254), Seq::InOrder);
        assert_eq!(t.observe(255), Seq::InOrder);
        assert_eq!(t.observe(0), Seq::InOrder);
        assert_eq!(t.observe(0), Seq::Duplicate);
        assert_eq!(t.observe(3), Seq::Gap(2));
        assert_eq!(t.observe(4), Seq::InOrder);
    }
}
