//! Decision 333: zones without a zone map. The slots' member lists (CHAN-36) answer exactly as paging through flash
//! does, through every kind of channel write; each zone's count reaches its record once writes are quiet and is put
//! right at mount; a zone takes 256 channels and refuses the 257th (CHAN-35); and what building a list costs.

use ferrite_app::chan::{channel, ChanWrite, Channel, ChannelStore, ZoneId, MAX_CHANNELS, NO_ZONE, ZONE_CAP};
use ferrite_app::data::{Data, NoData, Op, ZoneCfg};
use ferrite_app::screens::alert::AlertInfo;
use ferrite_app::settings::Settings;
use ferrite_app::slot::DEFAULT_CFG;
use ferrite_app::App;
use ferrite_store::sim::SimFlash;
use ferrite_store::FlashStore;

type Store = FlashStore<SimFlash, NoData>;

struct Rng(u64);
impl Rng {
    fn next(&mut self) -> u64 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        self.0
    }
    fn below(&mut self, n: u64) -> u64 {
        self.next() % n.max(1)
    }
}

fn app() -> App {
    let set: &'static mut Settings = Box::leak(Box::new(Settings::DEFAULT));
    let alert: &'static mut AlertInfo = Box::leak(Box::new(AlertInfo::NONE));
    App::new(set, alert)
}

fn ch(num: u16, zone: ZoneId) -> Channel {
    channel(num, zone, 14_400_000 + num as u32 * 125, "C", DEFAULT_CFG)
}

fn zones(s: &Store, n: u16) {
    for _ in 0..n {
        assert!(s.add_zone(b"Z", &ZoneCfg { shown: true, ..ZoneCfg::default() }));
    }
}

/// What a zone holds, by reading every record (no list, no count).
fn truth(s: &Store, z: ZoneId) -> Vec<u16> {
    (0..MAX_CHANNELS).filter(|&n| s.get(n).is_some_and(|c| c.zone == z)).collect()
}

/// Every zone (and no zone) answers as the records say: its length, each channel by position, each channel's
/// position (CHAN-10); the channels in all.
fn agrees(s: &Store, what: &str) {
    for z in (0..s.zones()).chain([NO_ZONE]) {
        let want = truth(s, z);
        assert_eq!(s.zone_len(z), want.len() as u16, "{what}: zone {z}'s length");
        for (i, &n) in want.iter().enumerate() {
            assert_eq!(s.zone_at(z, i as u16).map(|c| c.num), Some(n), "{what}: zone {z} at {i}");
            assert_eq!(s.by_num(n).map(|x| x.1), Some(i as u16), "{what}: channel {n}'s position");
        }
        assert!(s.zone_at(z, want.len() as u16).is_none());
        // and backwards, as ▲ steps (the cursor walks down)
        for (i, &n) in want.iter().enumerate().rev() {
            assert_eq!(s.zone_at(z, i as u16).map(|c| c.num), Some(n), "{what}: zone {z} at {i}, going down");
        }
    }
    let all: Vec<u16> = (0..MAX_CHANNELS).filter(|&n| s.get(n).is_some()).collect();
    assert_eq!(s.count(), all.len() as u16, "{what}: count");
    for (i, &n) in all.iter().enumerate() {
        assert_eq!(s.by_number(i as u16).map(|c| c.num), Some(n), "{what}: all at {i}");
    }
}

/// CHAN-36: with the slots on two zones and on no zone, the lists follow every write (a put, a move between zones,
/// a renumber, a delete, a zone deleted, all erased) and the slots moving to other zones; every answer matches the
/// records. The counts reach the zone records once writes are quiet, and a mount finds nothing to put right.
#[test]
fn member_lists_agree_with_flash() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 6);
    let mut r = Rng(0x5EED_0333);
    for n in 0..300u16 {
        let z = r.below(7) as u16;
        assert!(s.apply(ChanWrite::Put { ch: ch(r.below(MAX_CHANNELS as u64) as u16, if z == 6 { NO_ZONE } else { z }), from: None }));
        let _ = n;
    }
    let mut slots = [0, 1, NO_ZONE];
    s.slot_zones(slots);
    agrees(&s, "start");
    let a = app();
    let mut now = 0u32;
    for i in 0..600u32 {
        let num = r.below(MAX_CHANNELS as u64) as u16;
        let z = match r.below(8) {
            7 => NO_ZONE,
            k => (k as u16).min(s.zones().saturating_sub(1)),
        };
        match r.below(10) {
            0..=3 => {
                let c = s.get(num).map_or(ch(num, z), |c| Channel { zone: z, ..c });
                s.apply(ChanWrite::Put { ch: c, from: None });
            }
            4 => {
                s.apply(ChanWrite::Delete(num));
            }
            5 => {
                s.request(Op::Move(num, z));
            }
            6 => {
                let to = r.below(MAX_CHANNELS as u64) as u16;
                s.request(Op::Renumber(num, to));
            }
            7 => {
                slots[r.below(3) as usize] = z;
                s.slot_zones(slots);
            }
            8 if i % 50 == 8 => {
                s.request(Op::DeleteZone(z.min(s.zones().saturating_sub(1))));
            }
            _ => {
                now += 3000; // quiet: the counts are written
                s.autosave(now, &a);
            }
        }
        if i % 20 == 0 {
            agrees(&s, &format!("op {i}"));
        }
    }
    agrees(&s, "end");
    now += 3000;
    s.autosave(now, &a);
    assert!(!s.counts_pending(), "every count written");
    let lens: Vec<u16> = (0..s.zones()).map(|z| s.zone_len(z)).collect();
    let s = Store::mount(s.into_parts().0, NoData);
    assert!(!s.counts_pending(), "the mount finds every record's count right");
    assert_eq!((0..s.zones()).map(|z| s.zone_len(z)).collect::<Vec<_>>(), lens, "from the records alone");
    agrees(&s, "after a mount, no lists");
    // all erased: every zone's count is 0, written a sector at a time
    assert!(s.apply(ChanWrite::EraseAll));
    assert!(!s.counts_pending());
    let s = Store::mount(s.into_parts().0, NoData);
    assert!(!s.counts_pending() && (0..s.zones()).all(|z| s.zone_len(z) == 0));
}

/// CHAN-36: a count a power cut left wrong (here written wrong on purpose) is put right: the mount counts every zone
/// and marks the wrong one; it is written once things are quiet.
#[test]
fn a_wrong_count_is_put_right_at_mount() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 2);
    for n in 0..10 {
        assert!(s.apply(ChanWrite::Put { ch: ch(n, 1), from: None }));
    }
    let a = app();
    s.autosave(5000, &a);
    assert!(!s.counts_pending());
    // zone 1's count changed behind the store's back (7 instead of 10), its CRC kept good
    let mut f = s.into_parts().0;
    let at = ferrite_store::records::zone_addr(1) as usize;
    let mut rec = [0u8; 32];
    rec.copy_from_slice(&f.mem[at..at + 32]);
    ferrite_store::records::set_zone_count(&mut rec, 7);
    f.mem[at..at + 32].copy_from_slice(&rec);
    let s = Store::mount(f, NoData);
    assert!(s.counts_pending(), "marked at mount");
    assert_eq!(s.zone_len(1), 10, "the count found, not the record's");
    s.autosave(5000, &a);
    assert!(!s.counts_pending());
    let s = Store::mount(s.into_parts().0, NoData);
    assert!(!s.counts_pending() && s.zone_len(1) == 10);
}

/// CHAN-35: a zone takes 256 channels; the 257th is refused whichever way it comes (a write, a move), and nothing
/// changes; a channel already in the full zone can still be edited or renumbered within it; no zone has no limit.
#[test]
fn a_zone_takes_256_channels() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 2);
    for n in 0..ZONE_CAP {
        assert!(s.apply(ChanWrite::Put { ch: ch(n, 0), from: None }), "channel {n}");
    }
    assert_eq!(s.zone_len(0), ZONE_CAP);
    assert!(!s.zone_room(0, 300) && s.zone_room(0, 5) && s.zone_room(1, 300) && s.zone_room(NO_ZONE, 300));
    assert!(!s.apply(ChanWrite::Put { ch: ch(300, 0), from: None }), "a 257th refused");
    assert!(s.get(300).is_none());
    assert!(s.apply(ChanWrite::Put { ch: ch(301, 1), from: None }));
    assert!(!s.request(Op::Move(301, 0)), "a move into the full zone refused");
    assert_eq!(s.get(301).map(|c| c.zone), Some(1));
    assert!(s.apply(ChanWrite::Put { ch: Channel { rx: 14_600_000, ..ch(5, 0) }, from: None }), "an edit of one inside");
    assert!(s.request(Op::Renumber(5, 900)), "a renumber within the zone");
    assert_eq!((s.zone_len(0), s.get(900).map(|c| c.zone)), (ZONE_CAP, Some(0)));
    assert!(s.request(Op::Move(900, 1)) && s.request(Op::Move(301, 0)), "one out, then one in");
    for n in 400..700 {
        assert!(s.apply(ChanWrite::Put { ch: ch(n, NO_ZONE), from: None }));
    }
    s.slot_zones([NO_ZONE, 0, 1]);
    assert_eq!(s.zone_len(NO_ZONE), 300, "no zone: more than a list holds, paged from flash");
    assert_eq!(s.zone_at(NO_ZONE, 299).map(|c| c.num), Some(699));
    assert_eq!(s.by_num(450).map(|x| x.1), Some(50));
}

/// CHAN-36: what building a slot's list costs on the radio's bus: one look (2 bytes) at every record and one whole
/// read of each record that may be in the zone. Printed for the build notes; held under 150 ms at 15 MHz.
#[test]
fn building_a_list_costs() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 18);
    // every number used: a full zone of 256 among them, the rest spread over 17 others (under 256 each) and no zone
    for n in 0..MAX_CHANNELS {
        let z = if n % 4 == 0 && n / 4 < ZONE_CAP { 0 } else { [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, NO_ZONE][n as usize % 18] };
        assert!(s.apply(ChanWrite::Put { ch: ch(n, z), from: None }), "channel {n}");
    }
    assert_eq!(s.zone_len(0), ZONE_CAP.min(MAX_CHANNELS.div_ceil(4)));
    let r0 = s.nor().reads;
    let b0 = s.nor().read_bytes;
    s.slot_zones([0, 0, 0]);
    let reads = s.nor().reads - r0;
    let bytes = s.nor().read_bytes - b0;
    // a read: command and 3 address bytes, then the data, 8 bits each at 15 MHz
    let ms = (bytes + 4 * reads) as f64 * 8.0 / 15_000.0;
    eprintln!("list of {} from {} records: {reads} reads, {bytes} bytes, about {ms:.0} ms on the radio's bus", s.zone_len(0), MAX_CHANNELS);
    assert!(ms < 150.0, "{ms} ms");
}

/// CHAN-36: an empty record below the zone count (a zone deleted over the link, or one the layout 3 update carried
/// over blank) holds no count; the mount doesn't mark it, since its rewrite skips empty records and a mark would rewrite
/// the zone sector at every power-on.
#[test]
fn an_empty_middle_zone_record_needs_no_count() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 3);
    for n in 0..6 {
        assert!(s.apply(ChanWrite::Put { ch: ch(n, if n % 2 == 0 { 0 } else { 2 }), from: None }));
    }
    let a = app();
    s.autosave(5000, &a);
    assert!(!s.counts_pending());
    // zone 1's record erased behind the store's back (the zone count stays 3)
    let mut f = s.into_parts().0;
    let at = ferrite_store::records::zone_addr(1) as usize;
    f.mem[at..at + 32].fill(0xFF);
    let s = Store::mount(f, NoData);
    assert!(!s.counts_pending(), "no count marked for the empty record");
}

/// CHAN-35.1: queued channel writes count against a zone's 256: a bulk write into a nearly full zone is refused at
/// the room check (the link's, which tells Console) once the queued ones fill it, and writes that reach the queue
/// anyway never merge past 256 (a review of Nov 20, 2026: 258 in a zone, or writes dropped after Console was told
/// OK).
#[test]
fn queued_writes_count_against_a_zone() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 1);
    for n in 0..ZONE_CAP - 1 {
        assert!(s.apply(ChanWrite::Put { ch: ch(n, 0), from: None }));
    }
    assert_eq!(s.zone_len(0), ZONE_CAP - 1);
    s.set_deferred(true); // as on the radio: queued, not yet written
    assert!(s.zone_room(0, 300));
    assert!(s.apply(ChanWrite::Put { ch: ch(300, 0), from: None }));
    assert!(!s.zone_room(0, 301), "the queued one fills it");
    assert!(s.zone_room(0, 300), "its own write is no extra");
    assert!(s.apply(ChanWrite::Delete(5)));
    assert!(s.zone_room(0, 301), "a queued delete makes room");
    // written past the check (in one sector, so they'd merge): the zone stops at 256
    assert!(s.apply(ChanWrite::Put { ch: ch(301, 0), from: None }));
    assert!(s.apply(ChanWrite::Put { ch: ch(302, 0), from: None }));
    while let Some(j) = s.next_job() {
        s.run(j);
    }
    s.set_deferred(false);
    assert_eq!(truth(&s, 0).len(), ZONE_CAP as usize, "256, never more");
    assert_eq!(s.zone_len(0), ZONE_CAP);
}

/// CHAN-35.1: "no zone" has no cap, queued writes or not.
#[test]
fn no_zone_has_no_cap() {
    let s = Store::mount(SimFlash::new(), NoData);
    s.set_deferred(true);
    for n in 0..300 {
        assert!(s.zone_room(NO_ZONE, n));
        assert!(s.apply(ChanWrite::Put { ch: ch(n, NO_ZONE), from: None }) || s.next_job().is_some_and(|j| s.run(j)));
    }
    assert!(s.zone_room(NO_ZONE, 3000));
}

/// CHAN-35.1: a channel already in a full zone can be written again (renamed): it adds none.
#[test]
fn a_full_zones_own_channel_is_rewritten() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 1);
    for n in 0..ZONE_CAP {
        assert!(s.apply(ChanWrite::Put { ch: ch(n, 0), from: None }));
    }
    assert!(!s.zone_room(0, 999), "full");
    assert!(s.zone_room(0, 10), "its own");
    s.set_deferred(true);
    assert!(s.apply(ChanWrite::Put { ch: channel(10, 0, 14_600_000, "Renamed", DEFAULT_CFG), from: None }));
    assert!(s.zone_room(0, 11), "a rewrite queued adds none");
}

/// CHAN-35.1: a channel queued to move out of a full zone makes room for one more.
#[test]
fn a_queued_move_out_makes_room() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 2);
    for n in 0..ZONE_CAP {
        assert!(s.apply(ChanWrite::Put { ch: ch(n, 0), from: None }));
    }
    s.set_deferred(true);
    assert!(!s.zone_room(0, 999));
    assert!(s.apply(ChanWrite::Put { ch: ch(7, 1), from: None }));
    assert!(s.zone_room(0, 999), "7 leaves zone 0");
}

/// CHAN-35.1: a queued delete of an empty number frees nothing.
#[test]
fn deleting_an_empty_number_frees_nothing() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 1);
    for n in 0..ZONE_CAP {
        assert!(s.apply(ChanWrite::Put { ch: ch(n, 0), from: None }));
    }
    s.set_deferred(true);
    assert!(s.apply(ChanWrite::Delete(2000)));
    assert!(!s.zone_room(0, 999), "still full");
}

/// CHAN-38: a knob turned through a channel's tones writes the channel at every detent, faster than the store writer
/// empties its queue (8 writes): the newest write replaces the one still waiting at the queue's end, so the tone the
/// knob stopped on is the one stored (0.9.14: the writes past 8 were dropped and an earlier tone stayed).
#[test]
fn a_channel_written_again_keeps_the_newest() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 1);
    assert!(s.apply(ChanWrite::Put { ch: ch(3, 0), from: None }));
    s.set_deferred(true); // as on the radio: queued, not yet written
    let mut c = ch(3, 0);
    for t in 0..12u32 {
        c = channel(3, 0, 14_400_000 + t * 125, "C", DEFAULT_CFG); // a field changed per detent, as the tone
        assert!(s.apply(ChanWrite::Put { ch: c, from: None }), "write {t} refused");
    }
    assert!(s.has_jobs(), "one queued write, not twelve");
    while let Some(j) = s.next_job() {
        assert!(s.run(j));
    }
    s.set_deferred(false);
    assert_eq!(s.get(3), Some(c), "the last write is the one stored");
}

/// CHAN-38: only the write at the queue's end is replaced: one with another write to the same channel behind it keeps
/// its place, so the writes still land in order.
#[test]
fn a_rewrite_never_jumps_a_later_write() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 1);
    assert!(s.apply(ChanWrite::Put { ch: ch(3, 0), from: None }));
    s.set_deferred(true);
    assert!(s.apply(ChanWrite::Delete(3)));
    let last = channel(3, 0, 14_500_000, "C", DEFAULT_CFG);
    assert!(s.apply(ChanWrite::Put { ch: last, from: None }));
    assert!(s.apply(ChanWrite::Delete(3)));
    assert!(s.apply(ChanWrite::Put { ch: ch(3, 0), from: None }));
    assert!(s.apply(ChanWrite::Delete(3)));
    while let Some(j) = s.next_job() {
        assert!(s.run(j));
    }
    s.set_deferred(false);
    assert_eq!(s.get(3), None, "the last write, a delete, stands: no put moved past it");
}

#[test]
fn only_a_plain_put_at_the_wrapped_tail_can_be_replaced_when_full() {
    let s = Store::mount(SimFlash::new(), NoData);
    s.set_deferred(true);
    assert!(s.apply(ChanWrite::Delete(100)));
    assert!(s.run(s.next_job().unwrap()));
    for n in 0..8 {
        assert!(s.apply(ChanWrite::Put { ch: ch(n, NO_ZONE), from: None }));
    }
    let newer = channel(7, NO_ZONE, 14_555_000, "Updated", DEFAULT_CFG);
    assert!(!s.apply(ChanWrite::Put { ch: newer, from: Some(9) }));
    assert!(!s.apply(ChanWrite::Put { ch: ch(6, NO_ZONE), from: None }));
    assert!(s.apply(ChanWrite::Put { ch: newer, from: None }));
    for n in 0..8 {
        let Some(ferrite_store::store::Job::Write(ChanWrite::Put { ch: got, from: None })) = s.next_job() else {
            panic!("missing put {n}");
        };
        assert_eq!(got, if n == 7 { newer } else { ch(n, NO_ZONE) });
    }
    assert!(!s.has_jobs());
}

/// CHAN-35 (0.9.20 adf0490b): a channel written, moved or deleted while a long list is read leaves every cursor
/// right, so the next look is a few reads, not a walk from the list's end. Without the fix, each write cleared the
/// cursor and a look after a delete of 20 of 1200 channels read the list again.
#[test]
fn a_write_keeps_the_places_in_the_lists() {
    let s = Store::mount(SimFlash::new(), NoData);
    for _ in 0..5 {
        assert!(s.add_zone(b"Z", &ZoneCfg { shown: true, ..ZoneCfg::default() }));
    }
    let mut zone = [None; 1_200];
    for n in 0..1_200u16 {
        assert!(s.apply(ChanWrite::Put { ch: ch(n, NO_ZONE), from: None }), "channel {n}");
        zone[n as usize] = Some(NO_ZONE);
    }
    let reads = |s: &Store| {
        let g = s.nor();
        g.reads
    };
    let mut x = 7u32;
    let mut rnd = |n: u32| {
        x = x.wrapping_mul(1_103_515_245).wrapping_add(12_345);
        (x >> 8) % n
    };
    let mut at = 300u16;
    let (mut looks, mut reads_n) = (0u64, 0u64);
    for _ in 0..6_000 {
        let n = rnd(1_200) as u16;
        match rnd(4) {
            0 => {
                if zone[n as usize].take().is_some() {
                    assert!(s.apply(ChanWrite::Delete(n)));
                }
            }
            1 => {
                let z = rnd(5) as u16;
                if s.apply(ChanWrite::Put { ch: ch(n, z), from: None }) {
                    zone[n as usize] = Some(z);
                }
            }
            _ => {
                if s.apply(ChanWrite::Put { ch: ch(n, NO_ZONE), from: None }) {
                    zone[n as usize] = Some(NO_ZONE);
                }
            }
        }
        let all: Vec<u16> = (0..1_200u16).filter(|&m| zone[m as usize] == Some(NO_ZONE)).collect();
        assert_eq!(s.zone_len(NO_ZONE) as usize, all.len());
        if all.is_empty() {
            continue;
        }
        at = (at + 1) % all.len() as u16;
        let i = at as usize;
        let r0 = reads(&s);
        assert_eq!(s.zone_at(NO_ZONE, i as u16).map(|c| c.num), Some(all[i]), "look {i}");
        looks += 1;
        reads_n += reads(&s) - r0;
    }
    assert!(looks > 0 && reads_n < looks * 25, "{reads_n} reads for {looks} looks");
}

/// The cut's cheap check: every channel is in its original zone or, for zone 3's, in none, and the counts agree
/// with the records. [`agrees`] pages every position of every zone and is far too slow to run at every program and
/// erase of a delete.
fn cut_ok(s: &Store, what: &str) {
    for n in 0..300u16 {
        let orig = if n % 3 == 0 { 3 } else { n % 3 };
        let z = s.get(n).map(|c| c.zone);
        assert!(z == Some(orig) || z == Some(NO_ZONE), "{what}: channel {n} in {z:?}");
    }
    for z in (0..s.zones()).chain([NO_ZONE]) {
        assert_eq!(s.zone_len(z), truth(s, z).len() as u16, "{what}: zone {z}");
    }
    assert_eq!(s.count(), 300, "{what}: count");
}

/// CHAN-12 (0.9.20 318000f7): a cut at any program or erase of a zone's delete (its channels go 64 to a rewrite) loses
/// no channel and changes none but for its zone: each of the zone's is still in it or in none, every count is right
/// after the next mount, and asked again the delete finishes.
#[test]
fn a_cut_in_a_zones_delete_loses_no_channel() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 4);
    for n in 0..300u16 {
        let z = if n % 3 == 0 { 3 } else { n % 3 };
        assert!(s.apply(ChanWrite::Put { ch: ch(n, z), from: None }), "channel {n}");
    }
    let a = app();
    s.autosave(5000, &a);
    assert!(!s.counts_pending());
    let base = s.into_parts().0;
    // the ops before each program and erase of a whole delete, to sample cuts from
    let s = Store::mount(base.clone(), NoData);
    s.set_deferred(true);
    {
        let mut g = s.nor();
        g.record = true;
        g.marks.clear();
    }
    assert!(s.request(Op::DeleteZone(3)));
    while let Some(j) = s.next_job() {
        s.run(j);
    }
    let marks = {
        let g = s.nor();
        g.marks.clone()
    };
    assert!(marks.len() > 40 && marks.len() < 20_000, "{} calls", marks.len());
    // as upstream: three cuts a command window, its start, middle and end
    let mut cuts = Vec::new();
    for w in marks.windows(2) {
        cuts.push(w[0] + 1);
        cuts.push((w[0] + w[1]) / 2);
        cuts.push(w[1]);
    }
    cuts.sort_unstable();
    cuts.dedup();
    for &cut in &cuts {
        let s = Store::mount(base.clone(), NoData);
        s.set_deferred(true);
        {
            let mut g = s.nor();
            g.cut_at = Some(cut);
        }
        let _ = s.request(Op::DeleteZone(3));
        while let Some(j) = s.next_job() {
            if !s.run(j) {
                break;
            }
        }
        let mut f = s.into_parts().0;
        f.power_on();
        let s = Store::mount(f, NoData);
        cut_ok(&s, &format!("cut at {cut}"));
        // asked again, the delete finishes (the zone may already be gone: its record cut away)
        if s.zones() > 3 {
            assert!(s.request(Op::DeleteZone(3)), "cut at {cut}");
            while let Some(j) = s.next_job() {
                s.run(j);
            }
        }
        assert_eq!(s.zone_len(3), 0, "cut at {cut}");
    }
}

/// A sector rewrite that merges a queued write for the same channel must move a kept cursor and the counts once,
/// not once for the merged write and again for the initiating one.
#[test]
fn a_merged_write_moves_a_kept_cursor_once() {
    let s = Store::mount(SimFlash::new(), NoData);
    zones(&s, 1);
    for n in [10u16, 20, 30, 40, 50] {
        assert!(s.apply(ChanWrite::Put { ch: ch(n, NO_ZONE), from: None }));
    }
    // the cursor on NO_ZONE at index 2 (channel 30)
    assert_eq!(s.zone_at(NO_ZONE, 2).map(|c| c.num), Some(30));
    s.set_deferred(true);
    // move 10 into zone 0, then a rename of 40, then another plain put of 10 into zone 0: the rename keeps the
    // two channel-10 writes from coalescing, so the first merges the other two
    assert!(s.apply(ChanWrite::Put { ch: ch(10, 0), from: None }));
    assert!(s.apply(ChanWrite::Put { ch: ch(40, NO_ZONE), from: None }));
    assert!(s.apply(ChanWrite::Put { ch: ch(10, 0), from: None }));
    let j = s.next_job().expect("the first write");
    assert!(s.run(j));
    while let Some(j) = s.next_job() {
        s.run(j);
    }
    s.set_deferred(false);
    assert_eq!(s.zone_len(NO_ZONE), 4, "the loose count");
    assert_eq!(s.zone_at(NO_ZONE, 0).map(|c| c.num), Some(20), "the cursor's row");
    assert_eq!(s.zone_at(NO_ZONE, 1).map(|c| c.num), Some(30));
    assert_eq!(s.zone_at(NO_ZONE, 2).map(|c| c.num), Some(40));
    assert_eq!(s.zone_at(NO_ZONE, 3).map(|c| c.num), Some(50));
    assert_eq!(s.zone_len(0), 1);
    assert_eq!(s.get(10).map(|c| c.zone), Some(0));
    assert_eq!(s.get(40).map(|c| c.zone), Some(NO_ZONE));
}
