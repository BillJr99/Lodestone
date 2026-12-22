//! End-to-end FT-817 CAT tests through `SimCore` on Cable and Bluetooth.

use ferrite_app::cat::CatPort;
use ferrite_core::freq::mhz;
use ferrite_sim::simcore::SimCore;

fn feed_cable(sim: &mut SimCore, bytes: &[u8]) -> Vec<u8> {
    sim.term_take();
    sim.term_feed(bytes);
    let mut t = sim.now_ms();
    for _ in 0..4 {
        t += 20;
        sim.step(t);
    }
    sim.term_take()
}

fn feed_bt(sim: &mut SimCore, bytes: &[u8]) -> Vec<u8> {
    sim.bt_take();
    sim.bt_feed(bytes);
    let mut t = sim.now_ms();
    for _ in 0..4 {
        t += 20;
        sim.step(t);
    }
    sim.bt_take()
}

#[test]
fn cat_sim_cable_freq_mode_ab_rx_tx_and_ptt_rejection() {
    let mut sim = SimCore::new(1, false);
    assert_eq!(sim.app().cat_port(), CatPort::Off, "CAT starts off at boot");

    sim.enable_test_cat(CatPort::Cable, mhz(146) + 52_000, mhz(446)).unwrap();

    // Seed RX signal and check E7 with open vs closed squelch.
    sim.set_test_rx(0, -73, true); // S9, squelch open
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0xE7]), vec![0x09]);
    sim.set_test_rx(0, -103, false); // S4, squelch closed
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0xE7]), vec![0x84]);

    // Write 145.500 MHz FM on VFO A and verify readback + VFO B preserved.
    assert_eq!(feed_cable(&mut sim, &[0x14, 0x55, 0x00, 0x00, 0x01]), vec![0x00]);
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x03]), vec![0x14, 0x55, 0x00, 0x00, 0x08]);
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x55, 0x00, 0x00, 0xBB]), vec![0x00, 0x00]);

    // Toggle to VFO B, inspect 446.000 MHz FM, toggle back to VFO A.
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x81]), vec![0x00]);
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x55, 0x00, 0x00, 0xBB]), vec![0x01, 0x00]);
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x03]), vec![0x44, 0x60, 0x00, 0x00, 0x08]);
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x81]), vec![0x00]);
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x03]), vec![0x14, 0x55, 0x00, 0x00, 0x08]);

    // Idle TX status FF, PTT opcodes 08/88 ignored cleanly.
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0xF7]), vec![0xFF]);
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x08]), Vec::<u8>::new());
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x88]), Vec::<u8>::new());
    assert!(!sim.radio().live.tx.keyed);

    // Local simulated PTT keys radio; F7 reads 0x00 and CAT mutations are refused.
    sim.set_test_ptt(true);
    assert!(sim.radio().live.tx.keyed);
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0xF7]), vec![0x00]);
    assert_eq!(feed_cable(&mut sim, &[0x14, 0x65, 0x20, 0x00, 0x01]), vec![0xF0]);
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x88]), Vec::<u8>::new());
    assert!(sim.radio().live.tx.keyed, "CAT PTT off must not affect local PTT");
    sim.set_test_ptt(false);
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0xF7]), vec![0xFF]);
}

#[test]
fn cat_sim_bluetooth_roundtrip_and_pin_release() {
    let mut sim = SimCore::new(1, false);
    sim.enable_test_cat(CatPort::Bt, mhz(146) + 52_000, mhz(446)).unwrap();

    // Bluetooth CAT updates VFO A, reads VFO B, and leaves Cable silent.
    assert_eq!(feed_bt(&mut sim, &[0x14, 0x55, 0x00, 0x00, 0x01]), vec![0x00]);
    assert!(sim.term_take().is_empty());
    assert_eq!(feed_bt(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x03]), vec![0x14, 0x55, 0x00, 0x00, 0x08]);

    // Enabling PIN lock immediately revokes Bluetooth CAT on the next step.
    sim.app_mut().settings_mut().pin_mode = 1;
    sim.app_mut().settings_mut().pin_len = 4;
    let t = sim.now_ms() + 20;
    sim.step(t);
    assert_eq!(sim.app().cat_port(), CatPort::Off);
    assert!(sim.bt_take().is_empty());
}

#[test]
fn cat_sim_cable_transition_gates_and_flushes_pending_io() {
    use ferrite_app::cat::CatPort;

    let mut sim = SimCore::new(1, false);
    sim.enable_test_cat(CatPort::Cable, mhz(146) + 52_000, mhz(446)).unwrap();
    // Switch back to Off cleanly first so Cable starts in native mode.
    sim.app_mut().set_cat_port(CatPort::Off).unwrap();
    let t = sim.now_ms() + 20;
    sim.step(t);
    sim.term_take();

    // Finding 1 (entry Off -> Cable): hold Link ack while stale native RX/TX bytes sit in the rings,
    // plus a CAT SetFreq byte stream queued behind it. Until Link acks, neither RX nor TX moves.
    sim.queue_test_cable_io(&[0x14, 0x55, 0x00, 0x00, 0x01], b"NATIVE-STALE");
    sim.set_test_cable_ack_hold(true);
    sim.app_mut().set_cat_port(CatPort::Cable).unwrap();
    let t = sim.now_ms() + 20;
    sim.step(t);
    assert_eq!(sim.app().tuned_freq(0), mhz(146) + 52_000, "queued RX must not reach CAT before ack");
    assert_eq!(sim.term_pending(), b"NATIVE-STALE", "pending TX must not mix while switching");

    // Once Link acks, stale RX/TX are discarded and fresh CAT commands execute cleanly.
    sim.ack_test_cable_cat();
    assert!(sim.term_pending().is_empty());
    assert_eq!(feed_cable(&mut sim, &[0x14, 0x55, 0x00, 0x00, 0x01]), vec![0x00]);
    assert_eq!(sim.app().tuned_freq(0), mhz(145) + 50_000);

    // Finding 1 (exit Cable -> Off): queue pending CAT bytes & TX output while Link ack is held.
    sim.queue_test_cable_io(&[0x00, 0x00, 0x00, 0x00, 0x81], b"CAT-STALE");
    sim.set_test_cable_ack_hold(true);
    sim.app_mut().set_cat_port(CatPort::Off).unwrap();
    let t = sim.now_ms() + 20;
    sim.step(t);
    assert_eq!(sim.app().active(), 0, "queued CAT toggle must not run during exit switch");
    assert_eq!(sim.term_pending(), b"CAT-STALE");

    // After ack flushes both rings, native terminal bytes no longer hit CAT and CAT state is reset.
    sim.ack_test_cable_cat();
    assert!(sim.term_pending().is_empty());
    assert!(!feed_cable(&mut sim, b"\r").is_empty(), "native terminal should respond once back in Off");
    let _ = feed_cable(&mut sim, &[0x14, 0x65, 0x20, 0x00, 0x01]);
    assert_eq!(sim.app().tuned_freq(0), mhz(145) + 50_000, "CAT frame must not mutate after Off ack");
    assert_eq!(sim.cat_pending_bytes(), 0);
}

#[test]
fn cat_sim_ble_lease_revoked_by_lpm_power_cycle() {
    let mut sim = SimCore::new(1, false);
    sim.enable_test_cat(CatPort::Bt, mhz(146) + 52_000, mhz(446)).unwrap();

    // Feed a partial 2-byte CAT prefix over BLE before Low Power Mode cuts BT module power.
    assert!(feed_bt(&mut sim, &[0x14, 0x55]).is_empty());
    assert_eq!(sim.cat_pending_bytes(), 2);

    // Finding 2: entering LPM revokes BLE CAT lease immediately, clears parser + rings, and blocks re-enable.
    sim.set_test_lpm(true);
    assert!(sim.app().low_power());
    assert!(!sim.app().bt_on());
    assert_eq!(sim.app().cat_port(), CatPort::Off);
    assert_eq!(sim.cat_pending_bytes(), 0);
    assert_eq!(sim.app_mut().set_cat_port(CatPort::Bt), Err("Low Power Mode"));

    // Leaving LPM well before 120 s inactivity timeout never restores BLE CAT without local reactivation.
    sim.set_test_lpm(false);
    assert_eq!(sim.app().cat_port(), CatPort::Off);
    assert!(feed_bt(&mut sim, &[0x04, 0x00, 0x00, 0x00, 0x07]).is_empty());
    assert_eq!(sim.app().slot(0).cfg().mode, 0);
}

#[test]
fn cat_sim_malformed_truncated_stream_and_uart_error_recovery() {
    use ferrite_app::ports::Port;

    let mut sim = SimCore::new(1, false);
    sim.enable_test_cat(CatPort::Cable, mhz(146) + 52_000, mhz(446)).unwrap();

    // Finding 3: truncated request followed closely (< 200 ms) by a mutating SetMode + SetFreq.
    let r = feed_cable(&mut sim, &[0x14, 0x55, 0x04, 0x00, 0x00, 0x00, 0x07, 0x14, 0x55, 0x00, 0x00, 0x01]);
    assert!(r.is_empty(), "malformed burst must not emit an ACK or mutate: {r:?}");
    assert!(sim.cat_desynced());
    assert_eq!(sim.app().tuned_freq(0), mhz(146) + 52_000);
    assert_eq!(sim.app().slot(0).cfg().mode, 0);

    // Invalid parameter bytes (non-zero padding on ToggleVfo/SetMode/GetFreqMode) never mutate.
    let t = sim.now_ms() + 300;
    sim.step(t);
    assert!(!sim.cat_desynced());
    assert!(feed_cable(&mut sim, &[0x01, 0x00, 0x00, 0x00, 0x81]).is_empty());
    assert_eq!(sim.app().active(), 0);
    assert!(sim.cat_desynced());

    let t = sim.now_ms() + 300;
    sim.step(t);
    assert!(!sim.cat_desynced());

    // UART framing/overrun error clears partial frame immediately without waiting 200 ms.
    assert!(feed_cable(&mut sim, &[0x14, 0x55]).is_empty());
    assert_eq!(sim.cat_pending_bytes(), 2);
    sim.inject_test_uart_error(Port::Cable);
    assert_eq!(sim.cat_pending_bytes(), 0);
    assert!(!sim.cat_desynced());
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x03]), vec![0x14, 0x65, 0x20, 0x00, 0x08]);

    // Safety check: while keyed locally, CAT cannot key or mutate frequency/mode/VFO.
    sim.set_test_ptt(true);
    assert_eq!(feed_cable(&mut sim, &[0x14, 0x55, 0x00, 0x00, 0x01]), vec![0xF0]);
    assert_eq!(feed_cable(&mut sim, &[0x04, 0x00, 0x00, 0x00, 0x07]), vec![0xF0]);
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x81]), vec![0xF0]);
    sim.set_test_ptt(false);
}

#[test]
fn cat_sim_supported_ab_modes_and_wfm_declined() {
    use ferrite_app::slot::{NAM, WFM};

    let mut sim = SimCore::new(1, false);
    sim.enable_test_cat(CatPort::Cable, mhz(145) + 50_000, mhz(446)).unwrap();

    // Finding 4: FM (0), NFM (1), AM (2), NAM (7) on A and B report truthful FT-817 modes.
    sim.set_test_slot_mode(0, 1); // NFM -> FM
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x03]), vec![0x14, 0x55, 0x00, 0x00, 0x08]);
    sim.set_test_slot_mode(0, NAM); // NAM -> AM
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x03]), vec![0x14, 0x55, 0x00, 0x00, 0x04]);
    sim.set_test_slot_mode(0, 0); // FM -> FM
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x03]), vec![0x14, 0x55, 0x00, 0x00, 0x08]);

    // Selecting broadcast WFM (6) via Modulation picker/slot declines GetFreqMode rather than aliasing to FM.
    sim.set_test_slot_mode(0, WFM);
    assert!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x03]).is_empty());

    // VFO B mode reporting stays independent and truthful when WFM is on VFO A.
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x81]), vec![0x00]);
    sim.set_test_slot_mode(1, 2); // VFO B AM
    assert_eq!(feed_cable(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x03]), vec![0x44, 0x60, 0x00, 0x00, 0x04]);
}

#[test]
fn cat_sim_cable_timeout_mid_drain_stops_and_flushes_before_native() {
    use ferrite_app::cat::CAT_IDLE_MS;

    let mut sim = SimCore::new(1, false);
    sim.enable_test_cat(CatPort::Cable, mhz(146) + 52_000, mhz(446)).unwrap();
    let last_cat_ms = sim.now_ms();
    sim.term_feed(&[0x00, 0x00, 0x00, 0x00, 0x03]);
    assert_eq!(sim.term_take(), vec![0x14, 0x65, 0x20, 0x00, 0x08]);

    // Queue a byte that arrives at the inactivity deadline followed immediately by native terminal bytes
    // in the same cable RX ring, while Link has not flushed or acknowledged exit to Off yet.
    let deadline = last_cat_ms + CAT_IDLE_MS;
    sim.queue_test_cable_io(&[0x14, b'\r', b'v', b'f', b'o', b'\r'], &[]);
    sim.set_test_cable_ack_hold(true);
    sim.set_test_clock(deadline - 1);
    sim.pump_test_ports_mid_drain(deadline);

    assert_eq!(sim.app().cat_port(), CatPort::Off, "first byte at timeout must release CAT lease");
    assert_eq!(sim.term_in_pending(), b"\rvfo\r", "remaining cable bytes must stay gated until flush/ack");
    assert!(sim.term_pending().is_empty(), "cable TX must remain gated while ACK is held");

    // Even across subsequent steps while Link ACK is held, queued cable bytes never enter native routing.
    sim.step(deadline + 20);
    assert_eq!(sim.term_in_pending(), b"\rvfo\r");
    assert!(sim.term_pending().is_empty());

    // Once Link flushes UART4 RX + TERM_IN and acknowledges CABLE_CAT_ACK == false, native terminal resumes.
    sim.ack_test_cable_cat();
    assert!(sim.term_in_pending().is_empty());
    assert!(sim.term_pending().is_empty());
    assert!(!feed_cable(&mut sim, b"\r").is_empty(), "native terminal should respond after flush/ack");
    let _ = feed_cable(&mut sim, &[0x14, 0x55, 0x00, 0x00, 0x01]);
    assert_eq!(sim.app().tuned_freq(0), mhz(146) + 52_000, "CAT SetFreq must not apply after exit");
}

#[test]
fn cat_sim_ble_error_and_baud_recovery_flushes_buffered_bytes() {
    let mut sim = SimCore::new(1, false);
    sim.enable_test_cat(CatPort::Bt, mhz(146) + 52_000, mhz(446)).unwrap();
    assert_eq!(sim.bt_rate(), ferrite_core::link::BT_BAUD);

    // Seed a partial 2-byte CAT prefix, then leave mutating bytes buffered in BOTH BT_IN and USART1 RX
    // when a framing error + baud swap happens (old-speed trailing data must never survive recovery).
    assert!(feed_bt(&mut sim, &[0x14, 0x55]).is_empty());
    assert_eq!(sim.cat_pending_bytes(), 2);
    sim.queue_test_bt_rx(&[0x00, 0x00, 0x00, 0x00, 0x81], &[0x14, 0x55, 0x00, 0x00, 0x01]);
    sim.set_test_bt_recovery_hold(true);
    sim.inject_test_bt_framing_error();

    assert_eq!(sim.bt_rate(), ferrite_core::link::BT_FAST, "framing error swaps BT UART rate");
    assert!(sim.bt_uart_rx_pending().is_empty(), "USART1 RX must be discarded on BLE fault");
    assert!(sim.bt_in_pending().is_empty(), "BT_IN must be discarded alongside USART1 RX");

    // Additional bytes arriving while UI recovery ACK is pending stay gated.
    sim.queue_test_bt_rx(&[0x04, 0x00, 0x00, 0x00, 0x07], &[0x14, 0x55, 0x00, 0x00, 0x01]);
    let t = sim.now_ms() + 20;
    sim.step(t);
    assert!(sim.bt_uart_rx_pending().is_empty());
    assert!(sim.bt_in_pending().is_empty());
    assert_eq!(sim.app().tuned_freq(0), mhz(146) + 52_000);
    assert_eq!(sim.app().active(), 0);
    assert!(sim.bt_take().is_empty());

    // Release UI recovery ACK: parser is clean, old partial/buffered frames never execute, fresh read works.
    sim.set_test_bt_recovery_hold(false);
    let t = sim.now_ms() + 20;
    sim.step(t);
    assert_eq!(sim.cat_pending_bytes(), 0);
    assert!(!sim.cat_desynced());
    assert_eq!(sim.app().tuned_freq(0), mhz(146) + 52_000);
    assert_eq!(sim.app().slot(0).cfg().mode, 0);
    assert_eq!(sim.app().active(), 0);
    assert_eq!(feed_bt(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x03]), vec![0x14, 0x65, 0x20, 0x00, 0x08]);

    // Overrun recovery keeps the current baud rate, flushes both queues, and resets the partial parser.
    assert!(feed_bt(&mut sim, &[0x04, 0x00]).is_empty());
    assert_eq!(sim.cat_pending_bytes(), 2);
    sim.queue_test_bt_rx(&[0x00, 0x00, 0x00, 0x00, 0x81], &[0x00, 0x00, 0x07]);
    sim.inject_test_bt_overrun_error();
    assert_eq!(sim.bt_rate(), ferrite_core::link::BT_FAST);
    assert!(sim.bt_uart_rx_pending().is_empty());
    assert!(sim.bt_in_pending().is_empty());
    assert_eq!(sim.cat_pending_bytes(), 0);
    assert_eq!(sim.app().slot(0).cfg().mode, 0);
    assert_eq!(sim.app().active(), 0);
    assert_eq!(feed_bt(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x03]), vec![0x14, 0x65, 0x20, 0x00, 0x08]);

    // Radio safety check on BLE CAT: while locally keyed, SetFreq/SetMode/ToggleVfo return 0xF0 and PTT opcodes never key/unkey.
    sim.set_test_ptt(true);
    assert_eq!(feed_bt(&mut sim, &[0x14, 0x55, 0x00, 0x00, 0x01]), vec![0xF0]);
    assert_eq!(feed_bt(&mut sim, &[0x04, 0x00, 0x00, 0x00, 0x07]), vec![0xF0]);
    assert_eq!(feed_bt(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x81]), vec![0xF0]);
    assert!(feed_bt(&mut sim, &[0x00, 0x00, 0x00, 0x00, 0x88]).is_empty());
    assert!(sim.radio().live.tx.keyed);
    sim.set_test_ptt(false);
}

fn native_link_ptt_sequence() -> Vec<u8> {
    use ferrite_core::link::{self as wire, msg, Ptt, MAX_WIRE, PROTOCOL};

    let mut out = Vec::new();
    let mut w = [0u8; MAX_WIRE];
    let n = wire::build(msg::HELLO, 1, &[PROTOCOL, 0, 0, 0, 0, 0, 0, 0, 0], &mut w).unwrap();
    out.push(0);
    out.extend_from_slice(&w[..n]);

    let mut ptt = [0u8; 3];
    let pn = Ptt::On(0).encode(&mut ptt);
    let n = wire::build(msg::KEY, 2, &ptt[..pn], &mut w).unwrap();
    out.push(0);
    out.extend_from_slice(&w[..n]);
    out.extend_from_slice(b"\rvfo\r");
    out
}

#[test]
fn cat_sim_ble_timeout_before_ingress_fences_and_flushes_both_queues() {
    use ferrite_app::cat::CAT_IDLE_MS;

    let mut sim = SimCore::new(1, false);
    sim.enable_test_cat(CatPort::Bt, mhz(146) + 52_000, mhz(446)).unwrap();
    // Switch back to Off cleanly first so we can verify Off -> Bt entry fence as well.
    sim.app_mut().set_cat_port(CatPort::Off).unwrap();
    let t = sim.now_ms() + 20;
    sim.step(t);
    sim.bt_take();

    // Entry Off -> Bt: stale bytes in USART1 RX, BT_IN, and BT_OUT stay gated until Link acknowledges.
    sim.queue_test_bt_io(&[0x14, 0x55], &[0x00, 0x00, 0x01], b"BT-NATIVE-STALE");
    sim.set_test_bt_ack_hold(true);
    sim.app_mut().set_cat_port(CatPort::Bt).unwrap();
    let t = sim.now_ms() + 20;
    sim.step(t);
    assert_eq!(sim.app().tuned_freq(0), mhz(146) + 52_000, "queued BT RX must not reach CAT before ack");
    assert_eq!(sim.bt_pending(), b"BT-NATIVE-STALE", "pending BT TX must not flush while switching");

    sim.ack_test_bt_cat();
    assert!(sim.bt_uart_rx_pending().is_empty());
    assert!(sim.bt_in_pending().is_empty());
    assert!(sim.bt_pending().is_empty());

    // Enable tx_built so any native Link KEY PTT leak would visibly key the simulated radio.
    sim.set_test_ptt(false);
    assert!(!sim.radio().live.tx.keyed);
    let last_cat_ms = sim.now_ms();
    sim.bt_feed(&[0x00, 0x00, 0x00, 0x00, 0x03]);
    assert_eq!(sim.bt_take(), vec![0x14, 0x65, 0x20, 0x00, 0x08]);

    // Populate BOTH USART1 RX and full 64-byte BT_IN with native Link HELLO + KEY PTT + terminal bytes,
    // plus stale BT_OUT, while holding Link ACK across pre-ingress inactivity expiry.
    let native = native_link_ptt_sequence();
    let mut ring_64 = native.clone();
    ring_64.resize(64, b' ');
    let deadline = last_cat_ms + CAT_IDLE_MS;
    sim.queue_test_bt_io(&native, &ring_64, b"BT-CAT-STALE");
    sim.set_test_bt_ack_hold(true);
    sim.step(deadline);
    sim.step(deadline + 20);

    assert_eq!(sim.app().cat_port(), CatPort::Off, "pre-ingress timeout must release BT CAT lease");
    assert_eq!(sim.bt_in_pending(), ring_64, "all 64 bytes in BT_IN must stay fenced before ACK");
    assert_eq!(sim.bt_uart_rx_pending(), native, "USART1 RX must stay fenced before ACK");
    assert_eq!(sim.bt_pending(), b"BT-CAT-STALE", "BT TX must remain gated while ACK is held");
    assert!(!sim.radio().live.tx.keyed, "fenced Link KEY PTT must never key the radio");
    assert_eq!(sim.app().tuned_freq(0), mhz(146) + 52_000);
    assert_eq!(sim.app().slot(0).cfg().mode, 0);

    // Once Link flushes USART1 RX + BT_IN + BT_OUT and ACKs, both queues are gone and native terminal works.
    sim.ack_test_bt_cat();
    assert!(sim.bt_uart_rx_pending().is_empty());
    assert!(sim.bt_in_pending().is_empty());
    assert!(sim.bt_pending().is_empty());
    assert!(!sim.radio().live.tx.keyed);
    assert!(!feed_bt(&mut sim, b"\r").is_empty(), "native BT terminal should respond after flush/ack");
    let _ = feed_bt(&mut sim, &[0x14, 0x55, 0x00, 0x00, 0x01]);
    assert_eq!(sim.app().tuned_freq(0), mhz(146) + 52_000, "CAT SetFreq must not apply after BT exit");
}

#[test]
fn cat_sim_ble_timeout_mid_drain_stops_and_flushes_both_queues() {
    use ferrite_app::cat::CAT_IDLE_MS;

    let mut sim = SimCore::new(1, false);
    sim.enable_test_cat(CatPort::Bt, mhz(146) + 52_000, mhz(446)).unwrap();
    sim.set_test_ptt(false);
    assert!(!sim.radio().live.tx.keyed);

    let last_cat_ms = sim.now_ms();
    sim.bt_feed(&[0x00, 0x00, 0x00, 0x00, 0x03]);
    assert_eq!(sim.bt_take(), vec![0x14, 0x65, 0x20, 0x00, 0x08]);

    // Populate BT_IN with 64 bytes: leading CAT byte at expiry followed by native Link HELLO + KEY PTT + terminal,
    // AND populate USART1 RX with another native Link HELLO + KEY PTT + terminal burst.
    let native = native_link_ptt_sequence();
    let mut ring_64 = Vec::with_capacity(64);
    ring_64.push(0x14);
    ring_64.extend_from_slice(&native);
    ring_64.resize(64, b' ');
    let expected_remaining = ring_64[1..].to_vec();

    let deadline = last_cat_ms + CAT_IDLE_MS;
    sim.queue_test_bt_io(&native, &ring_64, &[]);
    sim.set_test_bt_ack_hold(true);
    sim.set_test_clock(deadline - 1);
    sim.pump_test_ports_mid_drain(deadline);

    assert_eq!(sim.app().cat_port(), CatPort::Off, "first BT byte at timeout must release CAT lease");
    assert_eq!(sim.bt_in_pending(), expected_remaining, "remaining 63 BT_IN bytes must stay gated until flush/ack");
    assert_eq!(sim.bt_uart_rx_pending(), native, "USART1 RX must stay un-pumped and intact until flush/ack");
    assert!(sim.bt_pending().is_empty());
    assert!(!sim.radio().live.tx.keyed, "trailing Link KEY PTT must not key the radio mid-drain");
    assert_eq!(sim.app().tuned_freq(0), mhz(146) + 52_000);

    // Even across subsequent steps while Link ACK is held, neither queue drains into native routing.
    sim.step(deadline + 20);
    assert_eq!(sim.bt_in_pending(), expected_remaining);
    assert_eq!(sim.bt_uart_rx_pending(), native);
    assert!(sim.bt_pending().is_empty());
    assert!(!sim.radio().live.tx.keyed);

    // Once Link flushes USART1 RX + BT_IN + BT_OUT and acknowledges BT_CAT_ACK == false, native routing resumes cleanly.
    sim.ack_test_bt_cat();
    assert!(sim.bt_in_pending().is_empty());
    assert!(sim.bt_uart_rx_pending().is_empty());
    assert!(sim.bt_pending().is_empty());
    assert!(!sim.radio().live.tx.keyed);
    assert!(!feed_bt(&mut sim, b"\r").is_empty(), "native BT terminal should respond after flush/ack");
    let _ = feed_bt(&mut sim, &[0x14, 0x55, 0x00, 0x00, 0x01]);
    assert_eq!(sim.app().tuned_freq(0), mhz(146) + 52_000, "CAT SetFreq must not apply after BT exit");
}
