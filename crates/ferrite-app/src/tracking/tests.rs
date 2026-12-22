use super::*;

fn receive(t: &mut Tracking, freq: u32, tone: u16, rssi: i16) {
    t.observe(&SlotLive { freq, heard_tone: tone, rssi, carrier: true, ..SlotLive::default() });
}

#[test]
fn repeated_hits_consolidate_without_counting_every_sample() {
    let mut t = Tracking::new();
    receive(&mut t, 14_650_000, 0, -102);
    receive(&mut t, 14_650_000, 1000, -92);
    assert_eq!(t.hit(0), Hit { freq: 14_650_000, tone: 1000, peak: -92, count: 1 });
    t.observe(&SlotLive::default());
    receive(&mut t, 44_000_000, 0, -80);
    t.observe(&SlotLive::default());
    receive(&mut t, 14_650_000, DCS, -99);
    assert_eq!(t.hit(0), Hit { freq: 14_650_000, tone: DCS, peak: -92, count: 2 });
    assert_eq!(t.hit(1).freq, 44_000_000);
}

const DCS: u16 = 0x8013;
const DCS_INV: u16 = 0xC123;

#[test]
fn history_is_bounded_and_scratch_is_an_independent_snapshot() {
    let bytes = core::mem::size_of::<Tracking>();
    std::println!("Tracking: {bytes} bytes");
    assert!(bytes <= 96, "compact bounded history, scratch memories and preview VFO snapshot: {bytes} bytes");
    let mut t = Tracking::new();
    receive(&mut t, 14_650_000, DCS_INV, -92);
    t.set_scratch(0, t.hit(0));
    assert_eq!(t.scratch(0), Hit { freq: 14_650_000, tone: DCS_INV, peak: -92, count: 1 });
    for f in 0..CAP as u32 {
        receive(&mut t, 44_000_000 + 1250 * f, 0, -80);
    }
    assert!((0..CAP).all(|i| t.hit(i).freq != 14_650_000));
    assert_eq!(t.scratch(0).tone, DCS_INV);
}

#[test]
fn channel_evidence_keeps_offset_tone_and_provenance() {
    let mut c = Channel { num: 0, zone: crate::chan::NO_ZONE, rx: 14_680_000, name: [0; 16], cfg: crate::slot::DEFAULT_CFG, flags: 0, tones: 0 };
    c.cfg.offset = -60_000;
    c.cfg.tx_tone = 1000;
    let observed = Candidate::from_channel(c);
    assert_eq!(observed.source, Source::Observed);
    c.flags = crate::chan::FLAG_IMPORTED | crate::chan::FLAG_RX_ONLY;
    let imported = Candidate::from_channel(c);
    assert_eq!(imported.source, Source::Imported);
    assert_eq!(imported.tx, 14_620_000);
    assert_eq!(imported.tone, 1000);
}

#[test]
fn candidate_application_requires_a_separate_acceptance_and_leaves_rx_tone_unchanged() {
    let held = Candidate { rx: 14_680_000, tx: 14_620_000, tone: 1000, source: Source::Inferred };
    let mut cfg = crate::slot::DEFAULT_CFG;
    cfg.rx_tone = DCS;
    assert_eq!(cfg.offset, 0);
    let accepted = held.accept(cfg);
    assert_eq!(accepted.offset, -60_000);
    assert_eq!(accepted.tx_tone, 1000);
    assert_eq!(accepted.rx_tone, DCS);
    assert!(!accepted.reverse && !accepted.split);
}

#[test]
fn matching_uses_explicit_import_and_prefers_the_programmed_memory() {
    use crate::chan::ChanWrite;
    let store = crate::sample::Sample::new();
    let rx = 14_691_000;
    let mut c = Channel { num: 301, zone: crate::chan::NO_ZONE, rx, name: [0; 16], cfg: crate::slot::DEFAULT_CFG, flags: FLAG_IMPORTED, tones: 0 };
    c.cfg.offset = -60_000;
    store.apply(ChanWrite::Put { ch: c, from: None });
    assert_eq!(candidate(&store, rx, 60_000).unwrap().source, Source::Imported);
    c.num += 1;
    c.flags = 0;
    c.cfg.offset = 60_000;
    store.apply(ChanWrite::Put { ch: c, from: None });
    let found = candidate(&store, rx, -60_000).unwrap();
    assert_eq!(found.source, Source::Observed);
    assert_eq!(found.tx, rx + 60_000);
    assert_eq!(candidate(&store, rx + 100, 60_000).unwrap().source, Source::Inferred);
}
