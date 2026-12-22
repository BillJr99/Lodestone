//! System, the self-test, the calibration and mailbox pages (chapters 35, 36, 38) with a healthy radio; PTT
//! from them.

use super::*;
use crate::screens::info::{Info, Page};
use ferrite_core::msg::CalState;

fn page(t: &mut T, page: Page) -> String {
    t.app.screen = Screen::Info(Info { page });
    t.draw();
    t.texts()
}

fn healthy(t: &mut T) {
    let s = &mut t.dev.selftest;
    (s.idcode, s.mcu_ok, s.flash_id, s.flash_mb, s.chips, s.si4732, s.cal) = (0x7003_0242, true, 0xEF_4017, 8, 3, true, CalState::Ok);
    t.dev.mcu_temp = Some(31);
}

/// SELF-9, BOOT-11, SBAR-20: a healthy radio: the MCU's temperature in °C and °F, every check OK, the calibration
/// matching.
#[test]
fn healthy_radio() {
    let mut t = T::ready();
    healthy(&mut t);
    let s = page(&mut t, Page::System);
    assert!(s.contains("31 \u{b0}C"), "{s}");
    t.app.set.units = 1;
    let s = page(&mut t, Page::System);
    assert!(s.contains("87 \u{b0}F"), "{s}");
    let s = page(&mut t, Page::Checks);
    assert!(s.contains("OK"), "{s}");
    let s = page(&mut t, Page::Calibration);
    assert!(s.contains("Matches"), "{s}");
}

/// Chapter 38: the mailbox's SSID is the callsign's, without one typed into it, -1.
#[test]
fn mailbox_ssid() {
    let mut t = T::new();
    t.app.set.set_callsign(b"VA7FER-9");
    let s = page(&mut t, Page::Mailbox);
    assert!(s.contains("VA7FER-1"), "{s}");
}

/// KEY-14, PWR-17: PTT transmits from System; never from the power-off page.
#[test]
fn ptt_from_info() {
    let mut t = T::ready();
    page(&mut t, Page::System);
    t.ptt(true);
    assert!(matches!(t.screen(), Screen::Transmit(_)), "{}", t.name());
    t.ptt(false);
    page(&mut t, Page::PowerOff);
    t.ptt(true);
    assert!(matches!(t.screen(), Screen::Info(_)), "{}", t.name());
    t.wait(500); // the bar moves
    t.ptt(false);
}

/// CAL-20.1, CAL-20.2 (issue #40): a calibration changed since install shows "Changed" (not "Valid"), and the
/// Calibration page's OK asks to use it as it is; OK there sends the request to the store and says it is
/// checking. Without the change, OK does nothing.
#[test]
fn accepting_a_changed_calibration() {
    use crate::screens::confirm::{Ask, Confirm};
    let mut t = T::ready();
    healthy(&mut t);
    page(&mut t, Page::Calibration);
    t.tap(Key::Menu);
    assert!(matches!(t.app.screen, Screen::Info(_)), "nothing to accept");
    t.dev.selftest.cal = CalState::CrcMismatch;
    let s = page(&mut t, Page::Calibration);
    assert!(s.contains("Changed: TX locked"), "{s}");
    t.tap(Key::Menu);
    assert!(matches!(t.app.screen, Screen::Confirm(Confirm { ask: Ask::AcceptCal, .. })));
    t.draw();
    t.shows("Use the calibration as it is?");
    t.tap(Key::Menu);
    assert!(matches!(t.app.screen, Screen::Info(Info { page: Page::Calibration })), "back on Calibrate");
    assert_eq!(t.toast(), "Calibration / checking");
}

/// CAL-20.4: the Calibration page names the check that failed and where; a CRC that couldn't be checked reads
/// "Not checked", not "Changed", and offers no OK for it.
#[test]
fn calibration_page_names_the_check() {
    use ferrite_core::msg::CalFault;
    let mut t = T::ready();
    healthy(&mut t);
    assert!(page(&mut t, Page::Calibration).contains("Passed"));
    t.dev.selftest.cal = CalState::Invalid;
    for (f, at, text) in [
        (CalFault::LevelOrder, [1, 5, 0], "Power order: VHF 5"),
        (CalFault::PaCurve, [3, 3, 0], "Power byte: HF 3, Low"),
        (CalFault::Windows, [0; 3], "TX windows"),
        (CalFault::Trim, [0; 3], "Crystal trim"),
        (CalFault::ToneGain, [0; 3], "Sub-tone gain"),
    ] {
        (t.dev.selftest.cal_fault, t.dev.selftest.cal_at) = (f, at);
        let s = page(&mut t, Page::Calibration);
        assert!(s.contains(text), "{f:?}: {s}");
    }
    // CAL-6.1: a band's curve fault: the sector Valid, that band locked
    (t.dev.selftest.cal, t.dev.selftest.cal_fault, t.dev.selftest.cal_at) = (CalState::Ok, CalFault::LevelOrder, [3, 1, 0]);
    let s = page(&mut t, Page::Calibration);
    assert!(s.contains("HF TX locked") && s.contains("Power order: HF 1"), "{s}");
    (t.dev.selftest.cal, t.dev.selftest.cal_fault) = (CalState::CrcMismatch, CalFault::Unchecked);
    let s = page(&mut t, Page::Calibration);
    assert!(s.contains("Store not ready") && !s.contains("Changed"), "{s}");
    assert!(!t.app.cal_changed, "nothing to accept");
}

#[test]
fn audio_dma_status_and_readback() {
    let mut t = T::ready();
    healthy(&mut t);
    let s = page(&mut t, Page::System);
    assert!(!s.contains("Audio DMA"), "healthy system keeps 7-row golden: {s}");
    t.dev.decode[7] = 1;
    t.reads("dma_fails=0 dma_recovered=0 dma_wedged=0");
    t.dev.decode[7] = 0;

    t.dev.audio_dma_fails = 2;
    t.dev.audio_dma_recovered = 2;
    t.dev.audio_dma_wedged = false;
    let s = page(&mut t, Page::System);
    assert!(s.contains("Audio DMA") && s.contains("Recovered 2"), "{s}");
    t.reads("dma_fails=2 dma_recovered=2 dma_wedged=0");

    t.dev.audio_dma_fails = 3;
    t.dev.audio_dma_wedged = true;
    let s = page(&mut t, Page::System);
    assert!(s.contains("Audio DMA") && s.contains("Wedged (3)"), "{s}");
    t.reads("dma_fails=3 dma_recovered=2 dma_wedged=1");
}
