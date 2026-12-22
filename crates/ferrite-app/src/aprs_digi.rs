//! Pure path and scheduling rules for the full APRS digipeater.

use uaprs::ax25::{Address, Frame, MAX_DIGIS};

use crate::{aprs::INFO_MAX, aprs_live::FRAME_MAX};

/// Attribute only fresh DMA input. A route change or dropped half invalidates the parser history.
#[derive(Default)]
pub struct DigiRxFence {
    epoch: u32,
    dropped: u32,
    clean_halves: u8,
}

impl DigiRxFence {
    /// Return the tag for this half and whether to restart the decoder before feeding it.
    pub fn observe(&mut self, epoch: u32, dropped: u32) -> (u32, bool) {
        if epoch != self.epoch || dropped != self.dropped {
            self.epoch = epoch;
            self.dropped = dropped;
            self.clean_halves = 0;
        }
        if epoch == 0 {
            return (0, false);
        }
        let pass = self.clean_halves >= 2;
        let reset = self.clean_halves == 2;
        self.clean_halves = self.clean_halves.saturating_add(1);
        (if pass { epoch } else { 0 }, reset)
    }
}

const ADDRESS: usize = 7;
const PATH: usize = 2 * ADDRESS;
const DUPES: usize = 8; // Measured fall-back: preserve the non-evicting cache within the TX RAM budget.
const DUPE_MS: u32 = 30_000;
const AIRTIME_MS: u32 = 8_000;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PathClass {
    Own,
    Wide1,
    WideN,
}

impl PathClass {
    fn gap_ms(self) -> u32 {
        match self {
            Self::Own | Self::Wide1 => 10_000,
            Self::WideN => 20_000,
        }
    }
}

/// Hop budget for full operation. Fill-in has its own legacy policy.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HopCap {
    One,
    Two,
}

#[derive(Clone, Copy)]
struct Rewrite {
    index: usize,
    class: PathClass,
    insert: bool,
}

fn alias_like(call: &[u8]) -> bool {
    call.starts_with(b"WIDE") || call.starts_with(b"TRACE") ||
        call == b"RELAY" || call.len() == 3 && call[..2].iter().all(u8::is_ascii_alphabetic) && call[2].is_ascii_digit()
}

fn wide(call: &[u8]) -> Option<u8> {
    match call {
        [b'W', b'I', b'D', b'E', digit @ b'1'..=b'7'] => Some(digit - b'0'),
        _ => None,
    }
}

fn plan_relay(f: &Frame<'_>, local: Address, own: bool, cap: Option<HopCap>) -> Option<Rewrite> {
    if f.info.first() == Some(&b'}') || f.info.len() > INFO_MAX ||
        alias_like(local.call()) || f.src.call().eq_ignore_ascii_case(local.call()) {
        return None;
    }
    let limit = cap.map(|cap| match cap { HopCap::One => 1, HopCap::Two => 2 });
    let path = f.digis();
    let next = path.iter().position(|a| !a.repeated)?;
    let mut hops = 0;
    for (index, address) in path.iter().enumerate() {
        let me = address.ssid == local.ssid && address.call().eq_ignore_ascii_case(local.call());
        if address.repeated != (index < next) || me && index != next {
            return None;
        }
        let Some(limit) = limit else { continue };
        let mut call = [b' '; 6];
        for (slot, &byte) in call.iter_mut().zip(address.call()) {
            *slot = byte.to_ascii_uppercase();
        }
        let call = &call[..address.call().len()];
        let count = if let Some(n) = wide(call) {
            if address.repeated || address.ssid == 0 || address.ssid > n || n > limit ||
                n == 1 && index != 0 {
                return None;
            }
            address.ssid
        } else if !alias_like(call) {
            1
        } else {
            return None;
        };
        hops += count;
        if hops > limit {
            return None;
        }
    }

    let target = path[next];
    let class = if own && target.ssid == local.ssid && target.call().eq_ignore_ascii_case(local.call()) {
        PathClass::Own
    } else {
        match target.call().len() {
            5 if target.call().eq_ignore_ascii_case(b"WIDE1") && target.ssid == 1 => PathClass::Wide1,
            5 if cap.is_some() && target.call()[..4].eq_ignore_ascii_case(b"WIDE") => PathClass::WideN,
            _ => return None,
        }
    };
    Some(Rewrite { index: next, class, insert: class == PathClass::WideN && target.ssid > 1 })
}

/// Rewrite exactly the next hop in a validated packet. Preserve all unaffected raw fields.
pub fn rewrite(raw: &[u8], local: Address, own: bool, cap: HopCap, out: &mut [u8]) -> Option<(usize, PathClass)> {
    let frame = Frame::parse(raw)?;
    let edit = plan_relay(&frame, local, own, Some(cap))?;
    write_relay(raw, &frame, local, edit, out)
}

/// Rewrite a legacy WIDE1-1 or own-call candidate with the same trace rules as Full.
pub(crate) fn fill_in(raw: &[u8], frame: &Frame<'_>, local: Address, own: bool, out: &mut [u8]) -> Option<usize> {
    let edit = plan_relay(frame, local, own, None)?;
    write_relay(raw, frame, local, edit, out).map(|(len, _)| len)
}

fn write_relay(raw: &[u8], frame: &Frame<'_>, local: Address, edit: Rewrite, out: &mut [u8]) -> Option<(usize, PathClass)> {
    let growth = if edit.insert { ADDRESS } else { 0 };
    if edit.insert && frame.digis().len() == MAX_DIGIS {
        return None;
    }
    let size = raw.len() + growth;
    if size > FRAME_MAX {
        return None;
    }
    let out = out.get_mut(..size)?;
    let start = PATH + edit.index * ADDRESS;
    let end = start + ADDRESS;
    let mut trace = local;
    trace.repeated = true;
    let last = raw[end - 1] & 1 != 0;
    out[..start].copy_from_slice(&raw[..start]);
    out[start..end].copy_from_slice(&trace.to_field(last && !edit.insert));
    if edit.insert {
        out[end..].copy_from_slice(&raw[start..]);
        // N exceeds 1. Subtracting one SSID leaves the original reserved and extension bits intact.
        out[end + ADDRESS - 1] -= 2;
    } else {
        out[end..].copy_from_slice(&raw[end..]);
    }
    Some((size, edit.class))
}

fn crc32(crc: u32, byte: u8) -> u32 {
    let mut crc = crc ^ u32::from(byte);
    for _ in 0..8 {
        crc = (crc >> 1) ^ (0xedb8_8320 & 0u32.wrapping_sub(crc & 1));
    }
    crc
}

fn key(frame: &Frame<'_>) -> u32 {
    let mut crc = !0;
    for address in [frame.src, frame.dest] {
        for i in 0..6 {
            crc = crc32(crc, address.call().get(i).copied().unwrap_or(b' ').to_ascii_uppercase());
        }
        crc = crc32(crc, address.ssid);
    }
    !frame.info.iter().copied().fold(crc, crc32)
}

/// Recent admitted packets with a fixed lifetime. A full cache refuses new packets.
struct DigiCache {
    entries: [(u32, u32); DUPES],
    occupied: u16,
}

impl Default for DigiCache {
    fn default() -> Self {
        Self::new()
    }
}

impl DigiCache {
    pub const fn new() -> Self {
        Self { entries: [(0, 0); DUPES], occupied: 0 }
    }

    pub fn prune(&mut self, now: u32) {
        for (i, &(_, seen)) in self.entries.iter().enumerate() {
            if now.wrapping_sub(seen) >= DUPE_MS {
                self.occupied &= !(1 << i);
            }
        }
    }

    pub fn admit(&mut self, now: u32, frame: &Frame<'_>) -> bool {
        self.prune(now);
        let key = key(frame);
        if self.entries.iter().enumerate().any(|(i, entry)| self.occupied & (1 << i) != 0 && entry.0 == key) {
            return false;
        }
        let index = self.occupied.trailing_ones() as usize;
        let Some(entry) = self.entries.get_mut(index) else { return false };
        *entry = (key, now);
        self.occupied |= 1 << index;
        true
    }
}

/// Detect another trace that advanced exactly one hop. Use the pending output as the expected
/// shape. Its newly inserted callsign is the only address another digipeater may change.
pub fn advanced(pending: &Frame<'_>, observed: &Frame<'_>, local: Address) -> bool {
    if !observed.src.same(&pending.src) || !observed.dest.same(&pending.dest) || observed.info != pending.info {
        return false;
    }
    let (expected, actual) = (pending.digis(), observed.digis());
    if expected.len() != actual.len() {
        return false;
    }
    let Some(i) = expected.iter().position(|address| address.repeated && address.same(&local)) else { return false };
    actual[i].repeated && !alias_like(actual[i].call()) && !local.same(&actual[i]) &&
        expected[..i] == actual[..i] && expected[i + 1..] == actual[i + 1..]
}

/// A full reservation for one attempt, with a shared 5% refill and class-specific gaps.
/// The caller must reserve before keying and close the reservation only after confirmed unkey.
struct DigiAirtime {
    last: [Option<u32>; 3],
    refill_at: u32,
    credit: u32,
    reserved: Option<(u32, PathClass)>,
    inhibited: bool,
}

impl DigiAirtime {
    pub const fn new(boot_ms: u32) -> Self {
        Self { last: [None; 3], refill_at: boot_ms, credit: 0, reserved: None, inhibited: false }
    }

    pub fn reserve(&mut self, now: u32, class: PathClass) -> bool {
        if self.inhibited || self.reserved.is_some() {
            return false;
        }
        let refill = now.wrapping_sub(self.refill_at) / 20;
        self.refill_at = self.refill_at.wrapping_add(refill * 20);
        self.credit = self.credit.saturating_add(refill).min(AIRTIME_MS);
        if self.credit < AIRTIME_MS || self.last[class as usize].is_some_and(|at| now.wrapping_sub(at) < class.gap_ms()) {
            return false;
        }
        self.credit = 0;
        self.reserved = Some((now, class));
        true
    }

    pub fn keyed_request_accepted(&mut self) {
        if let Some((at, class)) = self.reserved {
            self.last[class as usize] = Some(at);
        }
    }

    pub fn confirmed_unkey(&mut self, now: u32) {
        let Some((at, _)) = self.reserved.take() else { return };
        let elapsed = now.wrapping_sub(at);
        if elapsed > AIRTIME_MS {
            self.inhibited = true;
        } else {
            self.credit = AIRTIME_MS - elapsed;
        }
        self.refill_at = now;
    }

    pub fn lose_confirmation(&mut self) {
        self.inhibited = true;
    }
}

/// One bounded candidate. The radio owner must prove a route and lease before using this state.
pub struct DigiAir {
    cache: DigiCache,
    airtime: DigiAirtime,
    bytes: [u8; FRAME_MAX],
    queued: Option<Candidate>,
    route: Option<u32>,
    lease: Option<Lease>,
    next_lease: u32,
    legacy_len: u16,
}

struct Candidate {
    len: u16,
    class: PathClass,
    ready: u32,
    expires: u32,
}

impl DigiAir {
    pub const fn new(boot_ms: u32) -> Self {
        Self {
            cache: DigiCache::new(),
            airtime: DigiAirtime::new(boot_ms),
            bytes: [0; FRAME_MAX],
            queued: None,
            route: None,
            lease: None,
            next_lease: 0,
            legacy_len: 0,
        }
    }

    pub(crate) fn queue_fill_in(&mut self, raw: &[u8], frame: &Frame<'_>, local: Address, own: bool) -> bool {
        if self.queued.is_some() || self.lease.is_some() {
            return false;
        }
        let Some(len) = fill_in(raw, frame, local, own, &mut self.bytes) else { return false };
        self.legacy_len = len as u16;
        true
    }

    pub(crate) fn take_fill_in(&mut self, out: &mut [u8]) -> usize {
        let len = core::mem::take(&mut self.legacy_len) as usize;
        out[..len].copy_from_slice(&self.bytes[..len]);
        len
    }

    pub(crate) fn cancel_fill_in(&mut self) {
        self.legacy_len = 0;
    }

    pub(crate) fn has_fill_in(&self) -> bool {
        self.legacy_len != 0
    }

    pub(crate) fn pending(&self) -> bool {
        self.queued.is_some()
    }

    pub(crate) fn waiting(&self, now: u32) -> bool {
        self.queued.as_ref().is_some_and(|p| reached(now, p.ready) && !reached(now, p.expires))
    }

    /// Admit a candidate or cancel it on a verified downstream trace. Returns whether a packet was queued.
    fn receive(&mut self, raw: &[u8], now: u32, local: Address, policy: Policy) -> bool {
        self.expire(now);
        let Some(frame) = Frame::parse(raw) else { return false };
        let viscous = policy.viscous;
        if let Some(pending) = &self.queued {
            if viscous && Frame::parse(&self.bytes[..pending.len as usize])
                .is_some_and(|f| advanced(&f, &frame, local))
            {
                self.cancel();
                return false;
            }
        }
        let Some(edit) = plan_relay(&frame, local, policy.own, Some(policy.cap)) else { return false };
        if !self.cache.admit(now, &frame) ||
            self.queued.is_some() || self.airtime.inhibited || self.airtime.reserved.is_some() {
            return false;
        }
        self.cancel_fill_in();
        let Some((len, class)) = write_relay(raw, &frame, local, edit, &mut self.bytes) else {
            return false;
        };
        let wait = u32::from(if viscous && policy.wait_s == 0 { 2 } else { policy.wait_s.min(5) }) * 1_000;
        self.queued = Some(Candidate {
            len: len as u16,
            class,
            ready: now.wrapping_add(wait),
            expires: now.wrapping_add(wait + 5_000),
        });
        true
    }

    fn expire(&mut self, now: u32) {
        if self.queued.as_ref().is_some_and(|p| reached(now, p.expires)) {
            self.cancel();
        }
    }

    /// Drop pending data with no duplicate or airtime credit reset.
    fn cancel(&mut self) {
        self.queued = None;
    }

    /// Hand the frame to an already permitted radio owner after channel clearing.
    /// Reserves airtime before handoff and consumes the candidate on acceptance or rate refusal.
    fn clear(&mut self, now: u32, permit: bool, channel_clear: bool) -> Option<&[u8]> {
        self.cache.prune(now);
        self.expire(now);
        if !permit {
            self.cancel();
            return None;
        }
        let pending = self.queued.as_ref()?;
        if !channel_clear || !reached(now, pending.ready) {
            return None;
        }
        let pending = self.queued.take()?;
        if !self.airtime.reserve(now, pending.class) {
            return None;
        }
        Some(&self.bytes[..pending.len as usize])
    }

    /// Charge the class gap only if the radio owner accepted the request.
    pub fn keyed_request_accepted(&mut self) {
        self.airtime.keyed_request_accepted();
    }

    /// Update airtime from owner-confirmed RF-off status. Ambiguous outcomes inhibit the lane.
    fn finish(&mut self, confirmed_rf_off_ms: Option<u32>) {
        if let Some(now) = confirmed_rf_off_ms {
            self.airtime.confirmed_unkey(now);
        } else if self.airtime.reserved.is_some() {
            self.airtime.lose_confirmation();
        }
    }
}

const KEY_WAIT_MS: u32 = 1_500;
const STOP_MS: u32 = 7_500;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum LeasePhase {
    Requested,
    AwaitingKey,
    Playing,
    Unkeying,
}

#[derive(Clone, Copy)]
struct Lease {
    id: u32,
    since: u32,
    len: u16,
    phase: LeasePhase,
}

/// A route identifier includes native slot-C ownership, frequency, local authorization and mode
/// generation. The owner must change it on every interruption, including an away-and-back transition.
pub enum DigiIn<'a> {
    Receive { frame: &'a [u8], route: u32, local: Address, policy: Policy },
    Poll { route: Option<u32>, channel_clear: bool },
    Accepted { route: Option<u32>, id: u32 },
    Keyed { route: Option<u32>, id: u32 },
    Done { id: u32 },
    Unkeyed { id: u32 },
    Refused { id: u32 },
    Cancel,
}

#[derive(Debug, PartialEq, Eq)]
pub enum DigiOut<T> {
    None,
    Drop,
    /// The radio owner must enforce its own hard RF-off deadline starting when this is requested.
    RequestKey { id: u32, hard_limit_ms: u32 },
    Play(T),
    Unkey { id: u32 },
}

fn stop(air: &mut DigiAir) -> DigiOut<&[u8]> {
    air.cancel();
    air.route = None;
    let Some(lease) = &mut air.lease else { return DigiOut::Drop };
    if lease.phase == LeasePhase::Unkeying {
        return DigiOut::None;
    }
    lease.phase = LeasePhase::Unkeying;
    DigiOut::Unkey { id: lease.id }
}

/// Host-verifiable owner boundary. The radio adapter must stamp receive provenance, enforce
/// the lease deadline independently of this poller and report confirmed RF-off by lease ID.
pub fn digi_gate<'a>(air: &'a mut DigiAir, input: DigiIn<'_>, now: u32) -> DigiOut<&'a [u8]> {
    if let DigiIn::Unkeyed { id } = input {
        if air.lease.is_some_and(|lease| lease.id == id) {
            air.lease = None;
            air.route = None;
            air.finish(Some(now));
        }
        return DigiOut::None;
    }
    if let DigiIn::Refused { id } = input {
        if air.lease.is_some_and(|lease| lease.id == id) {
            air.lease = None;
            air.route = None;
            air.airtime.reserved = None;
            air.airtime.refill_at = now;
        }
        return DigiOut::Drop;
    }
    if let Some(lease) = air.lease {
        let elapsed = now.wrapping_sub(lease.since);
        if elapsed > AIRTIME_MS {
            air.finish(None);
        }
        if elapsed >= STOP_MS || elapsed >= KEY_WAIT_MS && matches!(lease.phase, LeasePhase::Requested | LeasePhase::AwaitingKey) {
            return stop(air);
        }
    }
    match input {
        DigiIn::Receive { frame, route, local, policy } => {
            if air.route.is_some_and(|old| old != route) {
                return stop(air);
            }
            if air.receive(frame, now, local, policy) {
                air.route = Some(route);
            }
            DigiOut::None
        }
        DigiIn::Poll { route, channel_clear } => {
            if route.is_none() || air.route.is_some_and(|old| Some(old) != route) {
                return stop(air);
            }
            if air.lease.is_some() {
                return DigiOut::None;
            }
            let Some(len) = air.clear(now, true, channel_clear).map(<[u8]>::len) else { return DigiOut::None };
            let id = (air.next_lease as u16).wrapping_add(1).max(1) as u32;
            air.next_lease = id;
            air.lease = Some(Lease { id, since: now, len: len as u16, phase: LeasePhase::Requested });
            DigiOut::RequestKey { id, hard_limit_ms: AIRTIME_MS }
        }
        DigiIn::Accepted { route, id } => {
            let Some(lease) = air.lease else { return DigiOut::Drop };
            if lease.id != id || lease.phase != LeasePhase::Requested {
                return DigiOut::Drop;
            }
            air.keyed_request_accepted();
            if route.is_none() || route != air.route {
                return stop(air);
            }
            air.lease = Some(Lease { phase: LeasePhase::AwaitingKey, ..lease });
            DigiOut::None
        }
        DigiIn::Keyed { route, id } => {
            let Some(lease) = air.lease else { return DigiOut::Drop };
            if lease.id != id || lease.phase != LeasePhase::AwaitingKey {
                return DigiOut::Drop;
            }
            if route.is_none() || route != air.route {
                return stop(air);
            }
            air.lease = Some(Lease { phase: LeasePhase::Playing, ..lease });
            DigiOut::Play(&air.bytes[..lease.len as usize])
        }
        DigiIn::Done { id } if air.lease.is_some_and(|lease| lease.id == id && lease.phase == LeasePhase::Playing) => stop(air),
        DigiIn::Cancel => stop(air),
        _ => DigiOut::None,
    }
}

fn reached(now: u32, deadline: u32) -> bool {
    now.wrapping_sub(deadline) < (1 << 31)
}

#[derive(Clone, Copy)]
pub struct Policy {
    pub own: bool,
    pub cap: HopCap,
    pub viscous: bool,
    pub wait_s: u8,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn local() -> Address {
        Address::from_text(b"N0DIG-1").unwrap()
    }

    fn packet(src: &[u8], dest: &[u8], path: &[&[u8]], info: &[u8]) -> ([u8; FRAME_MAX], usize) {
        let mut raw = [0; FRAME_MAX];
        let mut digis = [local(); MAX_DIGIS];
        for (entry, text) in digis.iter_mut().zip(path) {
            *entry = Address::from_text(text).unwrap();
        }
        let n = Frame::new(Address::from_text(src).unwrap(), Address::from_text(dest).unwrap(), &digis[..path.len()], info)
            .unwrap().write(&mut raw).unwrap();
        (raw, n)
    }

    #[test]
    fn rx_fence_restarts_after_stale_dma_and_away_back() {
        let mut fence = DigiRxFence::default();
        assert_eq!(fence.observe(8, 0), (0, false));
        assert_eq!(fence.observe(8, 0), (0, false));
        assert_eq!(fence.observe(8, 0), (8, true));
        assert_eq!(fence.observe(8, 0), (8, false));
        assert_eq!(fence.observe(8, 1), (0, false));
        assert_eq!(fence.observe(0, 1), (0, false));
        assert_eq!(fence.observe(9, 1), (0, false));
        assert_eq!(fence.observe(9, 1), (0, false));
        assert_eq!(fence.observe(9, 1), (9, true));
    }

    #[test]
    fn traced_wide2_decrements_then_finishes_across_two_same_base_stations() {
        let (mut raw, len) = packet(b"N0SRC-9", b"APRS", &[b"WIDE2-2"], b">Station");
        // The decoder strips the C bit from its logical addresses. The original header must survive.
        raw[6] |= 0x80;
        raw[13] &= !0x20;
        let mut out = [0xA5; FRAME_MAX];
        let (n, class) = rewrite(&raw[..len], local(), false, HopCap::Two, &mut out).unwrap();
        assert_eq!(class, PathClass::WideN);
        assert_eq!(&out[..PATH], &raw[..PATH]);
        let f = Frame::parse(&out[..n]).unwrap();
        assert_eq!(f.digis(), &[Address::from_text(b"N0DIG-1*").unwrap(), Address::from_text(b"WIDE2-1").unwrap()]);
        assert_eq!(out[20], 0xE2);
        assert_eq!(out[27], 0x63);
        assert_eq!(rewrite(&out[..n], local(), false, HopCap::Two, &mut raw), None);
        let local2 = Address::from_text(b"N0DIG-2").unwrap();
        let (m, _) = rewrite(&out[..n], local2, false, HopCap::Two, &mut raw).unwrap();
        assert_eq!(m, n);
        assert_eq!(raw[27], 0xE5);
        assert_eq!(Frame::parse(&raw[..m]).unwrap().info, b">Station");
    }

    #[test]
    fn malformed_or_excessive_path_is_never_partially_rewritten() {
        let paths: &[&[&[u8]]] = &[
            &[b"WIDE2-3"], &[b"WIDE2"], &[b"WIDE3-1"], &[b"WIDE1-1", b"WIDE2-2"],
            &[b"WIDE2-1", b"WIDE1-1"], &[b"N0FAR", b"WIDE2-1"], &[b"WIDE1-1", b"N0USED*"],
            &[b"RELAY"], &[b"WIDE2-2*"], &[b"WIDE2-1", b"N0DIG-1"], &[b"CA2-2"],
        ];
        for path in paths {
            let (raw, n) = packet(b"N0SRC", b"APRS", path, b">Station");
            let mut out = [0xA5; FRAME_MAX];
            assert_eq!(rewrite(&raw[..n], local(), true, HopCap::Two, &mut out), None, "{path:?}");
            assert_eq!(out, [0xA5; FRAME_MAX]);
        }
        for (src, info) in [(b"N0DIG-2".as_slice(), b">Station".as_slice()), (b"N0SRC", b"}Nested")] {
            let (raw, n) = packet(src, b"APRS", &[b"WIDE1-1"], info);
            assert_eq!(rewrite(&raw[..n], local(), true, HopCap::Two, &mut [0; FRAME_MAX]), None);
        }
        let (raw, n) = packet(b"N0SRC", b"APRS", &[b"WIDE2-1"], b">Station");
        assert_eq!(rewrite(&raw[..n], local(), true, HopCap::One, &mut [0; FRAME_MAX]), None);
    }

    #[test]
    fn cache_uses_destination_not_path_and_hit_does_not_refresh() {
        assert_eq!(!b"123456789".iter().copied().fold(!0, crc32), 0xCBF4_3926);
        let (raw, n) = packet(b"N0SRC", b"APRS", &[b"WIDE1-1"], b">Station");
        let (copy, m) = packet(b"N0SRC", b"APRS", &[b"N0USED*"], b">Station");
        let (other, o) = packet(b"N0SRC", b"APZLDS", &[b"WIDE1-1"], b">Station");
        let mut cache = DigiCache::new();
        let f = Frame::parse(&raw[..n]).unwrap();
        let now = u32::MAX - 12;
        assert!(cache.admit(now, &f));
        assert!(!cache.admit(17, &Frame::parse(&copy[..m]).unwrap()));
        assert!(cache.admit(18, &Frame::parse(&other[..o]).unwrap()));
        assert!(!cache.admit(now.wrapping_add(29_999), &f));
        assert!(cache.admit(now.wrapping_add(30_000), &f));
    }

    #[test]
    fn full_cache_never_evicts_a_live_packet() {
        let mut cache = DigiCache::new();
        for i in 0..DUPES as u8 {
            let (raw, n) = packet(b"N0SRC", b"APRS", &[], &[i]);
            assert!(cache.admit(u32::from(i), &Frame::parse(&raw[..n]).unwrap()));
        }
        let (raw, n) = packet(b"N0SRC", b"APRS", &[], b">New");
        let f = Frame::parse(&raw[..n]).unwrap();
        assert!(!cache.admit(29_999, &f));
        assert!(cache.admit(30_000, &f));
    }

    const VISCOUS: Policy = Policy { own: false, cap: HopCap::Two, viscous: true, wait_s: 2 };

    #[test]
    fn viscous_ignores_direct_dupe_and_cancels_for_proven_advance() {
        let mut air = DigiAir::new(0);
        let (raw, n) = packet(b"N0SRC", b"APRS", &[b"WIDE2-2"], b">Station");
        let (wrong, w) = packet(b"N0SRC", b"APRS", &[b"N0USED*", b"WIDE1-1"], b">Station");
        let (advance, a) = packet(b"N0SRC", b"APRS", &[b"N0USED*", b"WIDE2-1"], b">Station");
        assert!(air.receive(&raw[..n], 160_000, local(), VISCOUS));
        assert!(!air.receive(&raw[..n], 160_200, local(), VISCOUS));
        assert!(!air.receive(&wrong[..w], 160_400, local(), VISCOUS));
        assert!(air.queued.is_some());
        assert!(!air.receive(&advance[..a], 160_900, local(), VISCOUS));
        assert!(air.queued.is_none());
        assert!(air.clear(162_000, true, true).is_none());
    }

    #[test]
    fn wait_and_expiry_are_absolute_and_no_permit_drops() {
        let (raw, n) = packet(b"N0SRC", b"APRS", &[b"WIDE1-1"], b">Station");
        let mut air = DigiAir::new(0);
        assert!(air.receive(&raw[..n], 160_000, local(), VISCOUS));
        assert!(air.clear(161_999, true, true).is_none());
        assert!(air.clear(162_000, true, false).is_none());
        assert!(air.clear(162_001, true, true).is_some());
        air.finish(Some(162_100));
        assert!(air.receive(&raw[..n], 190_000, local(), VISCOUS));
        assert!(air.clear(197_000, true, true).is_none());
        assert!(air.receive(&raw[..n], 220_000, local(), VISCOUS));
        assert!(air.clear(222_000, false, true).is_none());
        assert!(air.clear(222_001, true, true).is_none());
    }

    #[test]
    fn owner_gate_binds_route_and_rejects_late_key_or_unkey() {
        let mut air = DigiAir::new(0);
        let (raw, n) = packet(b"N0SRC", b"APRS", &[b"WIDE1-1"], b">Station");
        let frame = &raw[..n];
        let rx = |route| DigiIn::Receive { frame, route, local: local(), policy: VISCOUS };
        let poll = |route| DigiIn::Poll { route: Some(route), channel_clear: true };
        assert_eq!(digi_gate(&mut air, rx(1), 160_000), DigiOut::None);
        assert_eq!(digi_gate(&mut air, poll(2), 162_000), DigiOut::Drop);
        assert_eq!(digi_gate(&mut air, poll(1), 162_001), DigiOut::None);
        assert_eq!(digi_gate(&mut air, rx(1), 190_000), DigiOut::None);
        assert_eq!(digi_gate(&mut air, poll(1), 192_000), DigiOut::RequestKey { id: 1, hard_limit_ms: AIRTIME_MS });
        assert_eq!(digi_gate(&mut air, DigiIn::Unkeyed { id: 0 }, 192_100), DigiOut::None);
        assert_eq!(digi_gate(&mut air, poll(2), 192_200), DigiOut::Unkey { id: 1 });
        assert_eq!(digi_gate(&mut air, DigiIn::Keyed { route: Some(1), id: 1 }, 192_250), DigiOut::Drop);
        assert_eq!(digi_gate(&mut air, DigiIn::Unkeyed { id: 1 }, 192_300), DigiOut::None);
        assert_eq!(digi_gate(&mut air, DigiIn::Keyed { route: Some(1), id: 1 }, 192_350), DigiOut::Drop);
    }

    #[test]
    fn owner_gate_stops_at_deadline_and_latches_on_missing_confirmation() {
        let mut air = DigiAir::new(0);
        let (raw, n) = packet(b"N0SRC", b"APRS", &[b"WIDE2-2"], b">Station");
        let rx = DigiIn::Receive { frame: &raw[..n], route: 1, local: local(), policy: VISCOUS };
        let poll = || DigiIn::Poll { route: Some(1), channel_clear: true };
        digi_gate(&mut air, rx, 160_000);
        assert_eq!(digi_gate(&mut air, poll(), 162_000), DigiOut::RequestKey { id: 1, hard_limit_ms: AIRTIME_MS });
        assert_eq!(digi_gate(&mut air, DigiIn::Accepted { route: Some(1), id: 1 }, 162_001), DigiOut::None);
        assert!(matches!(digi_gate(&mut air, DigiIn::Keyed { route: Some(1), id: 1 }, 162_100), DigiOut::Play(_)));
        assert_eq!(digi_gate(&mut air, poll(), 169_499), DigiOut::None);
        assert_eq!(digi_gate(&mut air, poll(), 169_500), DigiOut::Unkey { id: 1 });
        assert_eq!(digi_gate(&mut air, poll(), 170_001), DigiOut::None);
        assert!(air.airtime.inhibited);
    }

    #[test]
    fn class_limits_and_shared_credit_with_confirmed_unkey() {
        let mut air = DigiAirtime::new(0);
        assert!(!air.reserve(159_999, PathClass::WideN));
        assert!(air.reserve(160_000, PathClass::WideN));
        air.keyed_request_accepted();
        air.confirmed_unkey(160_100);
        assert!(!air.reserve(162_099, PathClass::Wide1));
        assert!(!air.reserve(162_100, PathClass::WideN));
        assert!(air.reserve(162_100, PathClass::Wide1));
        air.keyed_request_accepted();
        air.confirmed_unkey(162_100);
        assert!(!air.reserve(172_099, PathClass::Wide1));
        assert!(air.reserve(172_100, PathClass::Wide1));
        air.lose_confirmation();
        assert!(!air.reserve(400_000, PathClass::Own));
    }
}
