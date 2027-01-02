use super::*;
use crate::screens::transmit::TxRefused;
use crate::sstv::{Hunt, Ownership, Phase};
use ferrite_core::sstv::{Lease, Owner, WatchSample};
use ferrite_core::txplan::{Refusal, Region};

fn sample(id: u8, carrier: bool) -> WatchSample {
    WatchSample((u32::from(id) << 12) | ((1 + u32::from(carrier)) << 20))
}

fn claim(now: u32) -> Hunt {
    let mut h = Hunt::new();
    h.observe(sample(1,true), false, false, now);
    assert_eq!(h.phase, Phase::Pending);
    h.applied(now);
    assert_eq!(h.phase, Phase::Hunting);
    h
}

#[test]
fn hunt_counts_unique_observations() {
    let mut h = claim(20);
    for _ in 0..10 { h.observe(sample(2,false), false, false, 25); }
    assert_eq!(h.phase, Phase::Hunting);
    h.observe(WatchSample(2 << 12), false, false, 30);
    h.observe(sample(3,true), false, false, 35);
    h.observe(sample(4,false), false, false, 40);
    assert_eq!(h.phase, Phase::Hunting);
    h.observe(sample(5,false), false, false, 45);
    assert_eq!(h.phase, Phase::Idle);
}

#[test]
fn hunt_expires_before_vis_after_end_and_on_stall() {
    for (phase, deadline) in [(Phase::Hunting,12000),(Phase::Between,12000),(Phase::Picture,8000),(Phase::Pending,12000)] {
        let mut h = claim(7);
        h.progress(phase,10);
        h.observe(sample(2,true),false,false,9+deadline);
        assert_eq!(h.phase,phase);
        h.observe(sample(2,true),false,false,10+deadline);
        h.applied(10+deadline);
        assert_eq!(h.phase,Phase::Idle);
    }
}

#[test]
fn hunt_yields_to_demand_except_during_picture() {
    for phase in [Phase::Hunting,Phase::Between,Phase::Picture,Phase::Pending] {
        let mut h = claim(10);
        h.progress(phase,10);
        h.observe(sample(2,true),false,true,12);
        assert_eq!(h.phase,if phase == Phase::Picture { Phase::Picture } else { Phase::Idle });
        h.observe(sample(3,true),true,false,13);
        assert_eq!(h.phase,Phase::Idle);
    }
}

#[test]
fn hunt_allows_back_to_back_starts() {
    let mut h = claim(0);
    h.progress(Phase::Picture,10);
    h.progress(Phase::Between,40);
    h.observe(sample(2,true),false,false,12039);
    assert_eq!(h.phase,Phase::Between);
    h.progress(Phase::Picture,12039);
    assert_eq!(h.remaining(12041),Some(7998));
}

#[test]
fn hunt_survives_deadline_rollover() {
    let now = u32::MAX-5;
    let mut h = claim(now);
    h.observe(sample(2,true),false,false,now.wrapping_add(11999));
    assert_eq!(h.phase,Phase::Hunting);
    h.observe(sample(3,true),false,false,now.wrapping_add(12000));
    assert_eq!(h.phase,Phase::Idle);
    h.observe(sample(4,true),false,false,13000);
    assert_eq!(h.phase,Phase::Idle);
    h.observe(sample(5,false),false,false,13005);
    h.observe(sample(6,true),false,false,13010);
    assert_eq!(h.phase,Phase::Pending);
}

#[test]
fn sstv_watch_pending_is_not_applied() {
    let mut owner = Ownership::new();
    let off = Lease::default();
    let mut sent = off;
    owner.want(Owner::Watch);
    owner.synchronize(off, |_| false);
    assert!(!owner.granted(off));
    owner.synchronize(off, |req| { sent = req; true });
    assert!(!owner.granted(off));
    assert!(owner.granted(sent));
    owner.want(Owner::Off);
    assert!(!owner.granted(sent));
    owner.synchronize(off, |_| panic!("one command is still in flight"));
    let stopped = Lease {owner: Owner::Off,generation:sent.generation.wrapping_add(1)};
    owner.synchronize(sent, |req| req == stopped);
    assert!(owner.settled(stopped));
}

#[test]
fn sstv_watch_menu_row_round_trips() {
    use crate::screens::groups::{all_values, change, reset};
    let mut t = T::new();
    let path = [4, 6];
    assert!(all_values().iter().any(|(p,_)| *p == [4,6,0]));
    assert!(!t.app.settings().sstv_watch);
    assert!(change(&mut t.app,&path,1));
    assert!(t.app.settings().sstv_watch);
    reset(&mut t.app,&path);
    assert!(!t.app.settings().sstv_watch);
}

#[test]
fn hunt_refuses_while_keyed_data_keyed_scanning_or_a_mode_owns_the_radio() {
    let mut t = T::new();
    t.app.set.sstv_watch = true;
    assert!(!t.app.sstv_watch_gates(&t.live).0);
    t.app.radio.keyed = Some(0);
    assert!(t.app.sstv_watch_gates(&t.live).0);
    t.app.radio.keyed = None;
    t.live.tx.keyed = true;
    assert!(t.app.sstv_watch_gates(&t.live).0);
    t.live.tx.keyed = false;
    t.app.radio.data_keyed = true;
    assert!(t.app.sstv_watch_gates(&t.live).0);
    t.app.radio.data_keyed = false;
    t.live.slots[0].scanning = true;
    assert!(t.app.sstv_watch_gates(&t.live).0);
    t.live.slots[0].scanning = false;
    t.app.radio.mode = crate::screens::activity::Mode::Sat;
    assert!(t.app.sstv_watch_gates(&t.live).0);
}

#[test]
fn refused_ptt_during_picture_does_not_unkey_or_beep() {
    for (closed, data) in [(true,false),(true,true),(false,true)] {
        let mut t = T::new();
        t.app.radio.tx_built = true; // past the build check, to the SSTV receive refusal
        t.app.set_region(Some(Region::Us), false);
        let a = t.app.active as usize;
        t.app.slots[a].vfo = ferrite_core::freq::mhz(146) + 52_000; // an in-band simplex VFO
        t.app.slots[a].vfo_mode = true;
        t.app.sstv.set_watch_claimed(closed);
        t.app.sstv.open = !closed;
        t.app.sstv.rx = Some(crate::sstv::Rx::default());
        t.app.radio.data_keyed = data;
        t.tap(Key::Ptt(0));
        assert_eq!(t.app.radio.data_keyed,data);
        assert_eq!(t.app.sstv.watch_claimed(),closed);
        assert!(t.app.sstv.send.is_none());
        while let Some(c) = t.app.pop_cmd() {
            assert!(!matches!(c, RadioCmd::Transmit { .. } | RadioCmd::TransmitData { .. } | RadioCmd::TxPlan { .. } | RadioCmd::Beep { .. }));
        }
    }
}

/// SSTV-5.6: the receive refusal lives in the shared gates, so a synthesized PTT (VOX, a remote key)
/// meets it too, and the automatic frames wait. A physical PTT's own test is above.
#[test]
fn a_synthesized_ptt_is_refused_while_a_picture_comes_in() {
    let mut t = T::new();
    t.app.radio.tx_built = true;
    t.app.set_region(Some(Region::Us), false);
    t.app.sstv.rx = Some(crate::sstv::Rx::default());
    assert!(t.app.auto_tx_paused(), "an automatic frame waits too");
    let s = store();
    t.app.virtual_ptt = true; // VOX and a remote key-up go through this flag
    t.app.key_down(Key::PTT, t.t, &s);
    t.app.virtual_ptt = false;
    t.app.key_up(Key::PTT, t.t + 100, &s);
    assert!(
        matches!(t.app.screen(), Screen::TxRefused(TxRefused { why: Refusal::SstvRx, .. })),
        "the virtual key is refused, not keyed: {:?}",
        t.app.screen()
    );
    while let Some(c) = t.app.pop_cmd() {
        assert!(!matches!(c, RadioCmd::Transmit { .. } | RadioCmd::TransmitData { .. } | RadioCmd::TxPlan { .. }));
    }
}

#[test]
fn sstv_watch_emits_no_transmit() {
    let mut t = T::new();
    let st = store();
    t.app.monitor = 1;
    t.app.sstv.set_watch_claimed(true);
    t.app.sstv.rx = Some(crate::sstv::Rx { slot: 1, vis: 8, ..Default::default() });
    t.app.sstv_enter();
    t.app.sstv_prepare(&st);
    assert!(t.app.sstv.prep, "manual preparation waits for watch handoff");
    t.app.sstv_hunt_end(&st, false);
    t.app.sstv.set_watch_claimed(false);
    t.app.sstv_prepare(&st);
    assert!(!t.app.sstv.prep);
    assert_eq!(t.app.monitor, 1);
    assert!(t.app.sstv.send.is_none());
    assert!(t.app.sstv.rx.is_none());
    while let Some(c) = t.app.pop_cmd() {
        assert!(!matches!(c, RadioCmd::Transmit { .. } | RadioCmd::TransmitData { .. } | RadioCmd::TxPlan { .. } | RadioCmd::Monitor { .. }));
    }
}

#[test]
fn closed_active_receiver_rearms_without_granting_a_route() {
    use ferrite_core::sstv::{qualify_watch_sample, RouteFacts};
    use ferrite_core::watch::{Cfg,Watch};
    let cfg = Cfg { set: 1, freq: [14_652_000,44_650_000,14_390_000], ..Cfg::default() };
    let mut watch = Watch::new();
    let mut hunt = Hunt::new();
    let mut previous = WatchSample::ABSENT;
    let mut id = 0;
    for (at, signal) in [(0,false),(100,true),(200,false),(300,true)] {
        let out = watch.turn(at, &cfg, [signal,false],[true,false],false);
        assert_eq!(out.chip[0], Some(0));
        assert_eq!(out.audio.is_some(),signal);
        let chip = out.audio.map(|_| 0);
        let facts = RouteFacts {
            active: 0, audio: out.audio, audio_chip: chip, decode_chip: chip, normal: chip.is_some(),
            exclusive: false, monitor: false, rearm_only: !signal && out.hold.is_none(), carrier: Some(signal),
        };
        previous = qualify_watch_sample(previous, false, id, facts);
        id = previous.id();
        assert_eq!(previous.slot(), if signal {0} else {3});
        hunt.observe(previous, false, false, at);
        if signal {
            assert_eq!(hunt.phase, Phase::Pending);
            hunt.applied(at);
        } else {
            assert_eq!(hunt.phase, Phase::Idle);
        }
    }
}

#[test]
fn quiet_rearm_belongs_to_the_same_slot_and_tuning() {
    use ferrite_core::sstv::{qualify_watch_sample, RouteFacts};
    let normal = RouteFacts {
        active: 0, audio: Some(0), audio_chip: Some(0), decode_chip: Some(0),
        normal: true, monitor: false, exclusive: false, rearm_only: false, carrier: Some(true),
    };
    let open = qualify_watch_sample(WatchSample::ABSENT, false, 0, normal);
    let quiet = qualify_watch_sample(open, false, open.id(), RouteFacts {
        audio: None, audio_chip: None, decode_chip: None, normal: false, rearm_only: true, carrier: Some(false), ..normal
    });
    for (slot, retuned, expected) in [(0,false,Phase::Pending),(1,false,Phase::Idle),(0,true,Phase::Idle)] {
        let mut h = Hunt::new();
        h.observe(open,false,false,1);
        h.applied(2);
        h.observe(quiet,false,false,3);
        h.observe(quiet,false,false,4);
        assert_eq!(h.phase,Phase::Idle);
        let prev = if retuned {quiet.absent()} else {quiet};
        let carrier = qualify_watch_sample(prev, false, quiet.id(), RouteFacts {active:slot,audio:Some(slot),..normal});
        h.observe(carrier,false,false,5);
        assert_eq!(h.phase,expected);
    }
}

#[test]
fn stale_route_or_expired_watch_during_spare_crc_cannot_admit_vis() {
    let h = claim(20);
    let open = sample(2, true);
    assert!(h.admits_start(open, 21));
    assert!(!h.admits_start(open.absent(), 21));
    assert!(!h.admits_start(WatchSample(open.0 + (1 << 4)), 21));
    assert!(!h.admits_start(open, 12_020));
}

#[test]
fn repeated_quiet_id_still_ends_a_claim_without_rearming() {
    let mut hunt = claim(0);
    // The physical receiver stays active, and the ADC audio route is absent.
    let quiet = WatchSample((3 << 2) | (1 << 4) | (1 << 12) | (1 << 20));
    hunt.observe(quiet, false, false, 10);
    assert_eq!(hunt.phase, Phase::Idle);
    hunt.observe(sample(2, true), false, false, 11);
    assert_eq!(hunt.phase, Phase::Idle);
}

/// M4: the capture profile is Auto (0) or one of the modes # can pick, by its VIS.
#[test]
fn sstv_capture_profile_maps_modes_and_defaults_auto() {
    use crate::sstv::{profile_vis, FORCE_MODES, PROFILE_NAMES};
    assert_eq!(profile_vis(0), None);
    assert_eq!(profile_vis(1), Some(8)); // Robot 36
    assert_eq!(profile_vis(2), Some(44)); // Martin M1
    // Profiles 1 through 5 are stored by number on existing radios.
    assert_eq!(profile_vis(3), Some(60)); // Scottie S1
    assert_eq!(profile_vis(4), Some(99)); // PD90
    assert_eq!(profile_vis(5), Some(95)); // PD120
    assert_eq!(profile_vis(6), Some(40)); // Martin M2
    assert_eq!(profile_vis(7), Some(56)); // Scottie S2
    assert_eq!(profile_vis(8), Some(76)); // Scottie DX
    assert_eq!(profile_vis(9), Some(93)); // PD50
    assert_eq!(profile_vis(10), None);
    assert_eq!(profile_vis(255), None);
    // Auto, then the received modes in the order # steps through them.
    assert_eq!(PROFILE_NAMES.get(0), Some("Auto"));
    let names: Vec<&str> = FORCE_MODES.iter().map(|&v| ferrite_core::sstv::mode_name(v)).collect();
    for (k, name) in names.iter().enumerate() {
        assert_eq!(PROFILE_NAMES.get(k + 1), Some(*name), "profile {}", k + 1);
    }
    assert_eq!(PROFILE_NAMES.len(), FORCE_MODES.len() + 1);
    let t = T::new();
    assert_eq!(t.app.sstv_profile_vis(), None);
    t.app.set.sstv_profile = 9;
    assert_eq!(t.app.sstv_profile_vis(), Some(93));
    t.app.set.sstv_profile = 10;
    assert_eq!(t.app.sstv_profile_vis(), None);
}

/// M4: opening the SSTV screen seeds the forced mode from the capture profile.
#[test]
fn sstv_enter_seeds_the_capture_profile() {
    let mut t = T::new();
    t.app.sstv_enter();
    assert_eq!(t.app.sstv.forced_vis(), None);
    assert_eq!(t.app.sstv.force, None);
    let mut t = T::new();
    t.app.set.sstv_profile = 2; // Martin M1
    t.app.sstv_enter();
    assert_eq!(t.app.sstv.forced_vis(), Some(44));
    assert_eq!(t.app.sstv.force, Some(44));
    let mut t = T::new();
    t.app.set.sstv_profile = 8; // Scottie DX
    t.app.sstv_enter();
    assert_eq!(t.app.sstv.forced_vis(), Some(76));
    assert_eq!(t.app.sstv.force, Some(76));
}

/// A pick is App RAM, never persisted (the saved capture profile is the only SSTV record field, and its
/// numbers are append-only). Closing and reopening the screen starts from that profile, not from a leftover
/// pick, whatever bit layout an older image used.
#[test]
fn a_pick_does_not_survive_reopening_the_screen() {
    let st = store();
    let mut t = T::new();
    t.app.set.sstv_profile = 2; // Martin M1
    t.app.sstv_open(&st);
    assert_eq!(t.app.sstv.forced_vis(), Some(44));
    t.app.sstv_force_next(); // Scottie S1, then close and reopen
    assert_eq!(t.app.sstv.forced_vis(), Some(60));
    assert!(t.app.sstv.picked());
    t.app.sstv_close(&st);
    t.app.sstv_open(&st);
    assert_eq!(t.app.sstv.forced_vis(), Some(44), "the saved profile, not the old pick");
    assert_eq!(t.app.sstv.force, Some(44));
}

/// M4: the capture profile is a row of group 4 (0 4 1), stepping and resetting to Auto.
#[test]
fn sstv_capture_profile_menu_row_round_trips() {
    use crate::screens::groups::{all_values, change, reset};
    let mut t = T::new();
    let path = [4, 1];
    assert!(all_values().iter().any(|(p, _)| *p == [4, 1, 0]));
    assert_eq!(t.app.settings().sstv_profile, 0);
    assert!(change(&mut t.app, &path, 1));
    assert_eq!(t.app.settings().sstv_profile, 1);
    reset(&mut t.app, &path);
    assert_eq!(t.app.settings().sstv_profile, 0);
}

/// M4: while the SSTV screen is open the watch is paused (SSTV-1); the screen's last line says so.
#[test]
fn sstv_screen_says_the_watch_is_paused() {
    use crate::screens::sstv::Sstv;
    use ferrite_ui::text::Buf;
    let mut t = T::new();
    let (mut l1, mut l2, mut l3) = (Buf::<40>::new(), Buf::<40>::new(), Buf::<40>::new());
    Sstv::info(&t.app, &store(), None, &mut l1, &mut l2, &mut l3);
    assert!(l3.as_bytes().starts_with(b"Listening on"), "watch off: {:?}", l3.as_bytes());
    t.app.set.sstv_watch = true;
    let (mut l1, mut l2, mut l3) = (Buf::<40>::new(), Buf::<40>::new(), Buf::<40>::new());
    Sstv::info(&t.app, &store(), None, &mut l1, &mut l2, &mut l3);
    assert_eq!(l3.as_bytes(), b"Watch paused");
    t.app.set.sstv_profile = 1; // Robot 36
    t.app.sstv_enter();
    let (mut l1, mut l2, mut l3) = (Buf::<40>::new(), Buf::<40>::new(), Buf::<40>::new());
    Sstv::info(&t.app, &store(), None, &mut l1, &mut l2, &mut l3);
    assert_eq!(l3.as_bytes(), b"Mode: Robot 36, watch paused");
}
