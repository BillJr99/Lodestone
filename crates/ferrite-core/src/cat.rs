//! Bounded FT-817 CAT codec (no_std, allocation-free).
//!
//! Wire format: 5-byte fixed requests (four parameter bytes followed by one opcode) at 9600 8N2
//! over the programming cable or transparent serial over Bluetooth LE.

use crate::freq::Freq10;

/// Length of every FT-817 CAT request frame.
pub const FRAME_LEN: usize = 5;
/// Maximum reply length produced by the supported command subset.
pub const MAX_REPLY: usize = 5;
/// Documented FT-817 cable baud rate (8N2).
pub const CAT_BAUD: u32 = 9_600;
/// Maximum idle gap between bytes inside a single 5-byte frame (ms).
pub const INTER_BYTE_TIMEOUT_MS: u32 = 200;
/// Synthetic Hamlib EEPROM VFO state query parameter prefix (`00 55 00 00 BB`).
pub const SYNTH_VFO_ADDR: [u8; 4] = [0x00, 0x55, 0x00, 0x00];
/// Maximum 8-digit BCD frequency in 10 Hz units (999.99999 MHz).
pub const MAX_BCD_FREQ10: Freq10 = 99_999_999;

/// Single-byte setter acknowledgement (`0x00`).
pub const ACK: u8 = 0x00;
/// Documented rejection byte for invalid arguments or refused slot state (`0xF0`).
pub const NACK: u8 = 0xF0;
/// FT-817 TX status byte when unkeyed (idle).
pub const TX_IDLE: u8 = 0xFF;
/// Documented non-`0xFF` TX status byte when keyed (`0x00`: PTT active).
pub const TX_KEYED: u8 = 0x00;

/// Supported and explicitly rejected FT-817 opcodes.
pub mod op {
    pub const SET_FREQ: u8 = 0x01;
    pub const GET_FREQ_MODE: u8 = 0x03;
    pub const SET_MODE: u8 = 0x07;
    pub const PTT_ON: u8 = 0x08;
    pub const TOGGLE_VFO: u8 = 0x81;
    pub const PTT_OFF: u8 = 0x88;
    pub const READ_EEPROM: u8 = 0xBB;
    pub const READ_RX_STATUS: u8 = 0xE7;
    pub const READ_TX_STATUS: u8 = 0xF7;
}

/// FT-817 operating mode wire bytes in scope.
pub mod mode {
    pub const LSB: u8 = 0x00;
    pub const USB: u8 = 0x01;
    pub const CW: u8 = 0x02;
    pub const AM: u8 = 0x04;
    pub const FM: u8 = 0x08;
}

/// Operating modes defined on the FT-817 CAT wire format.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CatMode {
    Lsb,
    Usb,
    Cw,
    Am,
    Fm,
}

impl CatMode {
    /// Parses an FT-817 mode byte; returns `None` for any mode outside the supported set.
    pub const fn from_wire(b: u8) -> Option<Self> {
        match b {
            mode::LSB => Some(Self::Lsb),
            mode::USB => Some(Self::Usb),
            mode::CW => Some(Self::Cw),
            mode::AM => Some(Self::Am),
            mode::FM => Some(Self::Fm),
            _ => None,
        }
    }

    /// Encodes the mode onto the FT-817 CAT wire byte.
    pub const fn to_wire(self) -> u8 {
        match self {
            Self::Lsb => mode::LSB,
            Self::Usb => mode::USB,
            Self::Cw => mode::CW,
            Self::Am => mode::AM,
            Self::Fm => mode::FM,
        }
    }
}

/// Validated FT-817 CAT command decoded from a 5-byte frame.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Cmd {
    SetFreq(Freq10),
    SetMode(CatMode),
    GetFreqMode,
    ToggleVfo,
    ReadRxStatus,
    ReadTxStatus,
    ReadVfoState,
}

/// Reason a 5-byte FT-817 frame was rejected.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ParseErr {
    BadBcd,
    BadParams,
    UnsupportedMode(u8),
    PttForbidden(u8),
    EepromForbidden,
    UnsupportedOpcode(u8),
}

/// Encodes `freq` (in 10 Hz units, 8 packed BCD digits) into 4 big-endian BCD bytes.
pub fn encode_bcd_freq(mut freq: Freq10) -> Option<[u8; 4]> {
    if freq > MAX_BCD_FREQ10 {
        return None;
    }
    let mut out = [0u8; 4];
    let mut i = 4;
    while i > 0 {
        i -= 1;
        let lo = (freq % 10) as u8;
        freq /= 10;
        let hi = (freq % 10) as u8;
        freq /= 10;
        out[i] = (hi << 4) | lo;
    }
    Some(out)
}

/// Decodes 4 big-endian packed BCD bytes into `Freq10` (10 Hz units); rejects any nibble > 9.
pub fn decode_bcd_freq(bytes: [u8; 4]) -> Option<Freq10> {
    let mut freq: Freq10 = 0;
    for b in bytes {
        let hi = b >> 4;
        let lo = b & 0x0F;
        if hi > 9 || lo > 9 {
            return None;
        }
        freq = freq * 100 + (hi as u32) * 10 + (lo as u32);
    }
    Some(freq)
}

/// Decodes one complete 5-byte FT-817 CAT request frame.
pub fn decode_frame(frame: [u8; FRAME_LEN]) -> Result<Cmd, ParseErr> {
    let params = [frame[0], frame[1], frame[2], frame[3]];
    match frame[4] {
        op::SET_FREQ => decode_bcd_freq(params)
            .map(Cmd::SetFreq)
            .ok_or(ParseErr::BadBcd),
        op::SET_MODE => {
            if frame[1] != 0 || frame[2] != 0 || frame[3] != 0 {
                Err(ParseErr::BadParams)
            } else {
                CatMode::from_wire(frame[0])
                    .map(Cmd::SetMode)
                    .ok_or(ParseErr::UnsupportedMode(frame[0]))
            }
        }
        op::GET_FREQ_MODE => {
            if params == [0; 4] { Ok(Cmd::GetFreqMode) } else { Err(ParseErr::BadParams) }
        }
        op::TOGGLE_VFO => {
            if params == [0; 4] { Ok(Cmd::ToggleVfo) } else { Err(ParseErr::BadParams) }
        }
        op::READ_RX_STATUS => {
            if params == [0; 4] { Ok(Cmd::ReadRxStatus) } else { Err(ParseErr::BadParams) }
        }
        op::READ_TX_STATUS => {
            if params == [0; 4] { Ok(Cmd::ReadTxStatus) } else { Err(ParseErr::BadParams) }
        }
        op::READ_EEPROM => {
            if params == SYNTH_VFO_ADDR {
                Ok(Cmd::ReadVfoState)
            } else {
                Err(ParseErr::EepromForbidden)
            }
        }
        code @ (op::PTT_ON | op::PTT_OFF) => Err(ParseErr::PttForbidden(code)),
        other => Err(ParseErr::UnsupportedOpcode(other)),
    }
}

/// Maps receiver RSSI (dBm) into FT-817 4-bit S-meter bins (0..=15).
///
/// S0..=S9 follow the radio meter's 6 dB/S-unit slope (`S9 = -73 dBm`), and
/// S9+10..=S9+60 follow 10 dB/bin above -73 dBm (clamped to `0..=15`).
pub fn rssi_to_s_nibble(dbm: i16) -> u8 {
    let d = dbm as i32;
    if d <= -73 {
        ((d + 127).max(0) / 6).min(9) as u8
    } else {
        (9 + (d + 73) / 10).min(15) as u8
    }
}

/// Fixed-capacity CAT reply (0..=5 bytes).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Reply {
    buf: [u8; MAX_REPLY],
    len: u8,
}

impl Default for Reply {
    fn default() -> Self {
        Self::empty()
    }
}

impl Reply {
    pub const fn empty() -> Self {
        Self { buf: [0; MAX_REPLY], len: 0 }
    }

    pub const fn ack() -> Self {
        Self { buf: [ACK, 0, 0, 0, 0], len: 1 }
    }

    pub const fn nack() -> Self {
        Self { buf: [NACK, 0, 0, 0, 0], len: 1 }
    }

    pub fn freq_mode(freq: Freq10, mode: CatMode) -> Option<Self> {
        let bcd = encode_bcd_freq(freq)?;
        Some(Self {
            buf: [bcd[0], bcd[1], bcd[2], bcd[3], mode.to_wire()],
            len: 5,
        })
    }

    /// Synthetic `00 55 00 00 BB` reply: `[0x00, 0x00]` for VFO A, `[0x01, 0x00]` for VFO B.
    pub const fn vfo_state(is_b: bool) -> Self {
        Self {
            buf: [if is_b { 0x01 } else { 0x00 }, 0x00, 0, 0, 0],
            len: 2,
        }
    }

    /// FT-817 RX status byte: bit 7 set when squelch is closed, bits 0..=3 S-meter nibble.
    pub const fn rx_status(s_nibble: u8, squelch_closed: bool) -> Self {
        let sq = if squelch_closed { 0x80 } else { 0x00 };
        Self {
            buf: [sq | (s_nibble & 0x0F), 0, 0, 0, 0],
            len: 1,
        }
    }

    /// FT-817 TX status byte: `0xFF` idle, `0x00` keyed.
    pub const fn tx_status(keyed: bool) -> Self {
        Self {
            buf: [if keyed { TX_KEYED } else { TX_IDLE }, 0, 0, 0, 0],
            len: 1,
        }
    }

    pub fn as_slice(&self) -> &[u8] {
        &self.buf[..self.len as usize]
    }

    pub const fn len(&self) -> usize {
        self.len as usize
    }

    pub const fn is_empty(&self) -> bool {
        self.len == 0
    }
}

/// Streaming 5-byte frame assembler with inter-byte timeout and framing-loss recovery.
///
/// Protocol limitation: FT-817 CAT uses fixed 5-byte binary frames with no delimiter, sync byte,
/// or checksum. Strict parameter checks, desync-until-idle (`INTER_BYTE_TIMEOUT_MS` >= 200 ms),
/// and UART framing/overrun resets reject misaligned bursts in practice, but a shifted 5-byte
/// window arriving within `< 200 ms` whose bytes happen to match a valid opcode and parameters
/// remains fundamentally indistinguishable on the wire.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Parser {
    buf: [u8; FRAME_LEN],
    len: u8,
    last_ms: u32,
    desynced: bool,
}

impl Default for Parser {
    fn default() -> Self {
        Self::new()
    }
}

impl Parser {
    pub const fn new() -> Self {
        Self { buf: [0; FRAME_LEN], len: 0, last_ms: 0, desynced: false }
    }

    pub fn clear(&mut self) {
        self.len = 0;
        self.buf = [0; FRAME_LEN];
        self.last_ms = 0;
        self.desynced = false;
    }

    pub const fn pending(&self) -> usize {
        self.len as usize
    }

    pub const fn is_desynced(&self) -> bool {
        self.desynced
    }

    /// Drops an incomplete partial frame or latched desync once [`INTER_BYTE_TIMEOUT_MS`] has elapsed.
    pub fn expire(&mut self, now: u32) -> bool {
        if (self.len > 0 || self.desynced) && now.wrapping_sub(self.last_ms) >= INTER_BYTE_TIMEOUT_MS {
            self.len = 0;
            self.desynced = false;
            return true;
        }
        false
    }

    /// Consumes one incoming byte and decodes a full 5-byte frame when complete.
    pub fn push(&mut self, b: u8, now: u32) -> Option<Result<Cmd, ParseErr>> {
        self.expire(now);
        if self.desynced {
            self.last_ms = now;
            return None;
        }
        self.buf[self.len as usize] = b;
        self.len += 1;
        self.last_ms = now;
        if (self.len as usize) < FRAME_LEN {
            return None;
        }
        let frame = self.buf;
        self.len = 0;
        let res = decode_frame(frame);
        if matches!(res, Err(ParseErr::UnsupportedOpcode(_) | ParseErr::BadParams)) {
            self.desynced = true;
        }
        Some(res)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cat_bcd_roundtrip_and_invalid_nibbles() {
        let f = 14_550_000;
        let bcd = encode_bcd_freq(f).unwrap();
        assert_eq!(bcd, [0x14, 0x55, 0x00, 0x00]);
        assert_eq!(decode_bcd_freq(bcd), Some(f));

        assert_eq!(encode_bcd_freq(44_600_000), Some([0x44, 0x60, 0x00, 0x00]));
        assert_eq!(encode_bcd_freq(100_000_000), None);
        assert_eq!(decode_bcd_freq([0x1A, 0x55, 0x00, 0x00]), None);
        assert_eq!(decode_bcd_freq([0x14, 0x5F, 0x00, 0x00]), None);
    }

    #[test]
    fn cat_decode_supported_and_rejected_frames() {
        assert_eq!(decode_frame([0x14, 0x55, 0x00, 0x00, 0x01]), Ok(Cmd::SetFreq(14_550_000)));
        assert_eq!(decode_frame([0x08, 0x00, 0x00, 0x00, 0x07]), Ok(Cmd::SetMode(CatMode::Fm)));
        assert_eq!(decode_frame([0x04, 0x00, 0x00, 0x00, 0x07]), Ok(Cmd::SetMode(CatMode::Am)));
        assert_eq!(decode_frame([0x00, 0x00, 0x00, 0x00, 0x03]), Ok(Cmd::GetFreqMode));
        assert_eq!(decode_frame([0x00, 0x00, 0x00, 0x00, 0x81]), Ok(Cmd::ToggleVfo));
        assert_eq!(decode_frame([0x00, 0x00, 0x00, 0x00, 0xE7]), Ok(Cmd::ReadRxStatus));
        assert_eq!(decode_frame([0x00, 0x00, 0x00, 0x00, 0xF7]), Ok(Cmd::ReadTxStatus));
        assert_eq!(decode_frame([0x00, 0x55, 0x00, 0x00, 0xBB]), Ok(Cmd::ReadVfoState));

        assert_eq!(decode_frame([0x00, 0x56, 0x00, 0x00, 0xBB]), Err(ParseErr::EepromForbidden));
        assert_eq!(decode_frame([0x00, 0x55, 0x00, 0x01, 0xBB]), Err(ParseErr::EepromForbidden));
        assert_eq!(decode_frame([0x00, 0x00, 0x00, 0x00, 0x08]), Err(ParseErr::PttForbidden(0x08)));
        assert_eq!(decode_frame([0x00, 0x00, 0x00, 0x00, 0x88]), Err(ParseErr::PttForbidden(0x88)));
        assert_eq!(decode_frame([0x0C, 0x00, 0x00, 0x00, 0x07]), Err(ParseErr::UnsupportedMode(0x0C)));
        assert_eq!(decode_frame([0x08, 0x01, 0x00, 0x00, 0x07]), Err(ParseErr::BadParams));
        assert_eq!(decode_frame([0x00, 0x00, 0x00, 0x01, 0x03]), Err(ParseErr::BadParams));
        assert_eq!(decode_frame([0x01, 0x00, 0x00, 0x00, 0x81]), Err(ParseErr::BadParams));
        assert_eq!(decode_frame([0x00, 0x01, 0x00, 0x00, 0xE7]), Err(ParseErr::BadParams));
        assert_eq!(decode_frame([0x00, 0x00, 0x01, 0x00, 0xF7]), Err(ParseErr::BadParams));
        assert_eq!(decode_frame([0x1A, 0x00, 0x00, 0x00, 0x01]), Err(ParseErr::BadBcd));
        assert_eq!(decode_frame([0x00, 0x00, 0x00, 0x00, 0x21]), Err(ParseErr::UnsupportedOpcode(0x21)));
    }

    #[test]
    fn cat_truncated_frame_followed_by_request_desyncs_until_idle() {
        let mut p = Parser::new();
        // Truncated 2-byte prefix followed closely (< 200 ms) by a mutating SetMode + SetFreq.
        let mut t = 100u32;
        assert_eq!(p.push(0x14, t), None);
        t += 5;
        assert_eq!(p.push(0x55, t), None);

        let mut decoded = [None, None];
        let mut n = 0usize;
        for &b in &[0x04u8, 0x00, 0x00, 0x00, 0x07, 0x14, 0x55, 0x00, 0x00, 0x01] {
            t += 5;
            if let Some(res) = p.push(b, t) {
                if n < decoded.len() {
                    decoded[n] = Some(res);
                }
                n += 1;
            }
        }
        assert_eq!(n, 1);
        assert_eq!(decoded[0], Some(Err(ParseErr::UnsupportedOpcode(0x00))));
        assert!(p.is_desynced());

        // Still within < 200 ms of last byte: another valid request is ignored while desynced.
        t += 50;
        for (i, b) in [0x00u8, 0x00, 0x00, 0x00, 0x81].into_iter().enumerate() {
            assert_eq!(p.push(b, t + i as u32), None);
        }
        assert!(p.is_desynced());

        // After >= 200 ms silence, desync clears cleanly and a valid frame decodes.
        t += INTER_BYTE_TIMEOUT_MS + 10;
        let mut last = None;
        for (i, b) in [0x00u8, 0x00, 0x00, 0x00, 0x03].into_iter().enumerate() {
            last = p.push(b, t + i as u32);
        }
        assert!(!p.is_desynced());
        assert_eq!(last, Some(Ok(Cmd::GetFreqMode)));
    }

    #[test]
    fn cat_parser_timeout_clear_and_concatenation() {
        let mut p = Parser::new();
        assert_eq!(p.push(0x14, 100), None);
        assert_eq!(p.push(0x55, 150), None);
        assert_eq!(p.pending(), 2);

        // Timed out stale half-frame must not combine with later bytes.
        assert_eq!(p.push(0x14, 350), None);
        assert_eq!(p.pending(), 1);
        for (i, b) in [0x55, 0x00, 0x00].into_iter().enumerate() {
            assert_eq!(p.push(b, 355 + i as u32), None);
        }
        assert_eq!(p.push(0x01, 360), Some(Ok(Cmd::SetFreq(14_550_000))));
        assert_eq!(p.pending(), 0);

        // Two concatenated frames back to back.
        let stream = [
            0x14, 0x55, 0x00, 0x00, 0x01,
            0x00, 0x00, 0x00, 0x00, 0x03,
        ];
        let mut decoded = [None, None];
        let mut count = 0;
        for (i, &b) in stream.iter().enumerate() {
            if let Some(res) = p.push(b, 500 + i as u32) {
                decoded[count] = Some(res);
                count += 1;
            }
        }
        assert_eq!(count, 2);
        assert_eq!(decoded[0], Some(Ok(Cmd::SetFreq(14_550_000))));
        assert_eq!(decoded[1], Some(Ok(Cmd::GetFreqMode)));

        assert_eq!(p.push(0x00, 700), None);
        p.clear();
        assert_eq!(p.pending(), 0);
        assert_eq!(p.push(0x00, 710), None);
        assert_eq!(p.pending(), 1);
    }

    #[test]
    fn cat_reply_encodings_and_s_meter_bins() {
        assert_eq!(Reply::empty().as_slice(), &[] as &[u8]);
        assert_eq!(Reply::ack().as_slice(), &[0x00]);
        assert_eq!(Reply::nack().as_slice(), &[0xF0]);
        assert_eq!(Reply::freq_mode(14_550_000, CatMode::Fm).unwrap().as_slice(), &[0x14, 0x55, 0x00, 0x00, 0x08]);
        assert_eq!(Reply::vfo_state(false).as_slice(), &[0x00, 0x00]);
        assert_eq!(Reply::vfo_state(true).as_slice(), &[0x01, 0x00]);
        assert_eq!(Reply::rx_status(9, false).as_slice(), &[0x09]);
        assert_eq!(Reply::rx_status(3, true).as_slice(), &[0x83]);
        assert_eq!(Reply::tx_status(false).as_slice(), &[0xFF]);
        assert_eq!(Reply::tx_status(true).as_slice(), &[0x00]);

        assert_eq!(rssi_to_s_nibble(-140), 0);
        assert_eq!(rssi_to_s_nibble(-127), 0);
        assert_eq!(rssi_to_s_nibble(-97), 5);
        assert_eq!(rssi_to_s_nibble(-73), 9);
        assert_eq!(rssi_to_s_nibble(-53), 11);
        assert_eq!(rssi_to_s_nibble(-13), 15);
        assert_eq!(rssi_to_s_nibble(0), 15);
    }
}
