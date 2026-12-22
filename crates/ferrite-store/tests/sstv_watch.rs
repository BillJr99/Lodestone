//! Background SSTV capture through the App and the deferred NOR storage queue.

use ferrite_app::chan::ChannelStore;
use ferrite_app::data::{DataWrite, NoData};
use ferrite_app::screens::alert::AlertInfo;
use ferrite_app::settings::Settings;
use ferrite_app::sstv::headers;
use ferrite_app::term::cmd::Line;
use ferrite_app::uistate;
use ferrite_app::App;
use ferrite_core::msg::{Device, LiveAll, RadioCmd};
use ferrite_core::sstv::{self, Header, ERASED_CRC, HEADER_LEN, ROW_LEN, SLOT_LEN, WIDTH};
use ferrite_core::usstv::Mode;
use ferrite_store::sim::SimFlash;
use ferrite_store::store::Job;
use ferrite_store::{block, FlashStore, Nor, NorError, Result, SECTOR};

const VIS: u8 = 8;
const FREQ: u32 = 14_230_000;
const SEND_SLOT: u8 = 0;
const ROW: [u16; WIDTH] = {
    let mut row = [0; WIDTH];
    let mut x = 0;
    while x < WIDTH {
        row[x] = (x as u16).wrapping_mul(257).wrapping_add(0x1234);
        x += 1;
    }
    row
};

fn app() -> App {
    let set = Box::leak(Box::new(Settings::DEFAULT));
    set.sstv_watch = true;
    let alert = Box::leak(Box::new(AlertInfo::NONE));
    let mut app = App::new(set, alert);
    app.sstv.set_watch_claimed(true);
    while app.pop_cmd().is_some() {}
    app
}

fn mount() -> FlashStore<SimFlash, NoData> {
    FlashStore::mount(SimFlash::new(), NoData)
}

fn program(addr: u32, bytes: [u8; HEADER_LEN]) -> DataWrite {
    DataWrite::Program { addr, len: HEADER_LEN as u8, bytes }
}

fn seed(st: &impl ChannelStore, slot: u8, seq: u32) -> Header {
    let h = Header {
        kind: if slot == SEND_SLOT { sstv::KIND_SEND } else { sstv::KIND_RX },
        complete: true,
        lines: Some(240),
        ..Header::receiving(VIS, 0, FREQ, seq)
    };
    assert!(st.data().picture_write(program(sstv::slot_addr(slot), h.encode())));
    h
}

fn crc(st: &impl ChannelStore, slot: u8) -> Option<u32> {
    st.data().data_crc(sstv::slot_addr(slot), SLOT_LEN)
}

fn take_job<N: Nor>(st: &FlashStore<N, NoData>) -> Job {
    st.next_job().expect("expected a queued NOR job")
}

fn run_only<N: Nor>(st: &FlashStore<N, NoData>, matches: impl FnOnce(Job) -> bool) {
    let job = take_job(st);
    assert!(matches(job), "wrong NOR job or address");
    assert!(!st.has_jobs(), "unexpected additional NOR job");
    assert!(block(st.run(job)), "NOR job failed");
}

fn start<N: Nor>(st: &FlashStore<N, NoData>, app: &mut App, slot: u8, seq: u32) {
    assert_eq!(crc(st, slot), Some(ERASED_CRC));
    assert!(app.sstv_watch_start(st, VIS, FREQ));
    assert_eq!(app.sstv.rx.unwrap().slot, slot);
    // Even an immediate first row must follow the header in the real queue.
    assert!(app.sstv_watch_line(st, 0, &ROW));
    let header = take_job(st);
    assert!(matches!(header, Job::WatchHeader(DataWrite::Program { addr, .. }) if addr == sstv::slot_addr(slot)));
    assert!(block(st.run(header)));
    assert_eq!(headers(st)[slot as usize], Some(Header::receiving(VIS, 0, FREQ, seq)));
    run_only(st, |job| matches!(job, Job::PicRow { addr, .. } if addr == sstv::row_addr(slot, 0)));
}

fn finish_rows<N: Nor>(st: &FlashStore<N, NoData>, app: &mut App, slot: u8) -> u16 {
    let lines = Mode::by_vis(VIS).unwrap().lines;
    for y in 1..lines {
        assert!(app.sstv_watch_line(st, y, &ROW));
        run_only(st, |job| matches!(job, Job::PicRow { addr, .. } if addr == sstv::row_addr(slot, y)));
        assert!(app.sstv.watch_claimed());
    }
    assert_eq!(app.sstv.rx.unwrap().lines, lines);
    lines
}

fn assert_same_screen_and_no_monitor(app: &mut App, screen: ferrite_app::screens::Screen) {
    // Screen has no PartialEq outside its own crate's tests (ferrite#470), so compare the Debug text.
    assert_eq!(format!("{:?}", app.screen()), format!("{:?}", screen));
    assert!(!std::iter::from_fn(|| app.pop_cmd()).any(|cmd| matches!(cmd, RadioCmd::Monitor { .. })));
}

fn toast(app: &App, st: &impl ChannelStore) -> Option<String> {
    let (device, live) = (Device::default(), LiveAll::default());
    let mut line = Line::new();
    (0..)
        .map_while(|i| {
            uistate::line(app, st, &device, &live, i, &mut line)
                .then(|| String::from_utf8_lossy(line.as_bytes()).into_owned())
        })
        .find(|line| line.starts_with("toast "))
}

#[test]
fn sstv_watch_erases_oldest_at_end_not_during_capture() {
    // The lower sequence wins even when it is in the higher slot. For a tie, the lower slot wins.
    for (first_seq, expected_seq, victim, survivor) in [(80, 81, 3, 1), (10, 11, 1, 3)] {
        let st = mount();
        let before = [
            Some(seed(&st, SEND_SLOT, 400)),
            Some(seed(&st, 1, first_seq)),
            None,
            Some(seed(&st, 3, 10)),
        ];
        let before_crc = [crc(&st, SEND_SLOT), crc(&st, survivor)];
        st.set_deferred(true);
        let mut app = app();
        let screen = app.screen();
        start(&st, &mut app, 2, expected_seq);
        let lines = finish_rows(&st, &mut app, 2);

        assert_eq!(headers(&st)[victim as usize], before[victim as usize]);
        assert!(!app.toast_up());
        app.sstv_hunt_end(&st, true);
        app.sstv_watch_feedback(&st);
        assert!(!app.toast_up(), "the finish is still queued");
        let finish = take_job(&st);
        assert!(matches!(finish, Job::WatchFinish { slot: 2, vis: VIS, whole: true, .. }));
        assert!(block(st.run(finish)));
        app.sstv_watch_feedback(&st);
        assert_eq!(toast(&app, &st).as_deref(), Some(r#"toast "Picture saved" "Robot 36""#));
        assert_same_screen_and_no_monitor(&mut app, screen);
        let h = headers(&st)[2].unwrap();
        assert_eq!((h.kind, h.vis, h.freq, h.seq, h.complete, h.lines), (sstv::KIND_RX, VIS, FREQ, expected_seq, true, Some(lines)));

        // The finish has reached NOR, but the oldest-slot erase is still queued. Another VIS must leave it alone.
        assert!(st.has_jobs());
        let room = st.data().picture_room();
        assert!(!app.sstv_watch_start(&st, VIS, FREQ));
        assert!(!app.sstv_watch_line(&st, 0, &ROW));
        assert_eq!(st.data().picture_room(), room);
        assert_eq!(headers(&st)[victim as usize], before[victim as usize]);
        run_only(&st, |job| matches!(job, Job::WatchErase(slot) if slot == victim));

        let (flash, extra) = st.into_parts();
        let restored = FlashStore::mount(flash, extra);
        let mut expected = before;
        expected[victim as usize] = None;
        expected[2] = Some(h);
        assert_eq!(headers(&restored), expected);
        assert_eq!(crc(&restored, victim), Some(ERASED_CRC));
        assert_eq!([crc(&restored, SEND_SLOT), crc(&restored, survivor)], before_crc);
        let mut row = [0; ROW_LEN];
        assert!(restored.data().data_read(sstv::row_addr(2, lines - 1), &mut row));
        assert!(row.as_chunks::<2>().0.iter().zip(ROW).all(|(pixel, expected)| *pixel == expected.to_le_bytes()));

        let flash = restored.nor();
        let first_sector = (sstv::slot_addr(victim) / SECTOR) as usize;
        let sectors = (SLOT_LEN / SECTOR) as usize;
        assert!(flash.erases[first_sector..first_sector + sectors].iter().all(|&count| count == 1));
        for slot in [SEND_SLOT, 2, survivor] {
            let first_sector = (sstv::slot_addr(slot) / SECTOR) as usize;
            assert!(flash.erases[first_sector..first_sector + sectors].iter().all(|&count| count == 0));
        }
    }
}

#[test]
fn sstv_watch_uses_lowest_of_two_blanks_without_erasing() {
    let st = mount();
    let retained = seed(&st, 3, 10);
    st.set_deferred(true);
    let mut app = app();
    start(&st, &mut app, 1, 11);
    finish_rows(&st, &mut app, 1);
    app.sstv_hunt_end(&st, true);
    run_only(&st, |job| matches!(job, Job::WatchFinish { slot: 1, vis: VIS, whole: true, .. }));
    assert!(headers(&st)[1].unwrap().complete);
    assert_eq!(crc(&st, 2), Some(ERASED_CRC));
    assert_eq!(headers(&st)[3], Some(retained));
}

#[test]
fn sstv_watch_no_blank_refuses_start_until_enable_erases_oldest() {
    let st = mount();
    seed(&st, 1, 90);
    seed(&st, 2, 10);
    seed(&st, 3, 50);
    st.set_deferred(true);
    let mut app = app();
    assert!(!app.sstv_watch_start(&st, VIS, FREQ));
    assert!(!app.sstv_watch_line(&st, 0, &ROW));
    assert!(!st.has_jobs());
    assert!(app.sstv.rx.is_none());

    app.sstv_watch_enable(&st);
    assert!(app.sstv.rx.is_none());
    assert!(!app.sstv_watch_line(&st, 0, &ROW));
    run_only(&st, |job| matches!(job, Job::PicErase(2)));
    assert_eq!(crc(&st, 2), Some(ERASED_CRC));
}

#[test]
fn sstv_watch_refuses_busy_store_at_start() {
    let st = mount();
    seed(&st, 3, 10);
    st.set_deferred(true);
    let mut app = app();
    assert_eq!(crc(&st, 1), Some(ERASED_CRC));
    assert!(st.data().picture_erase(3));
    assert!(!app.sstv_watch_start(&st, VIS, FREQ));
    assert!(!app.sstv_watch_line(&st, 0, &ROW));
    run_only(&st, |job| matches!(job, Job::PicErase(3)));
    assert_eq!(crc(&st, 1), Some(ERASED_CRC));
    assert!(app.sstv.rx.is_none());
}

#[test]
fn sstv_watch_aborts_on_first_rejected_row() {
    let st = mount();
    seed(&st, 1, 90);
    seed(&st, 2, 10);
    let before = headers(&st);
    st.set_deferred(true);
    let mut app = app();
    assert!(app.sstv_watch_start(&st, VIS, FREQ));
    run_only(&st, |job| matches!(job, Job::WatchHeader(DataWrite::Program { addr, .. }) if addr == sstv::slot_addr(3)));

    // Fill the real queue with no-op programs to force a storage rejection of the first contiguous row.
    let count = st.data().picture_room();
    assert!(count > 0);
    let noop = program(sstv::slot_addr(SEND_SLOT), [0xFF; HEADER_LEN]);
    for _ in 0..count {
        assert!(st.data().picture_write(noop));
    }
    assert_eq!(st.data().picture_room(), 0);
    assert!(!app.sstv_watch_line(&st, 0, &ROW));
    assert_eq!(app.sstv.rx.unwrap().lines, 0);
    app.sstv_hunt_end(&st, false);
    assert!(app.sstv.rx.is_none());
    assert!(!app.toast_up());

    for _ in 0..count {
        let job = take_job(&st);
        assert!(matches!(job, Job::Pic(w) if w == noop));
        assert!(block(st.run(job)));
    }
    assert!(!app.sstv_watch_line(&st, 1, &ROW));
    assert!(!st.has_jobs());
    let mut expected = before;
    expected[3] = Some(Header::receiving(VIS, 0, FREQ, 91));
    assert_eq!(headers(&st), expected);
    let mut row = [0; ROW_LEN];
    assert!(st.data().data_read(sstv::row_addr(3, 0), &mut row));
    assert_eq!(row, [0xFF; ROW_LEN]);
}

#[test]
fn sstv_watch_missing_header_with_dirty_pixels_is_not_blank() {
    let st = mount();
    seed(&st, 1, 90);
    seed(&st, 2, 10);
    assert!(st.data().picture_write(program(sstv::row_addr(3, 0), [0xA5; HEADER_LEN])));
    assert!(headers(&st)[3].is_none());
    assert_ne!(crc(&st, 3).unwrap(), ERASED_CRC);
    st.set_deferred(true);
    let mut app = app();
    assert!(!app.sstv_watch_start(&st, VIS, FREQ));
    assert!(!app.sstv_watch_line(&st, 0, &ROW));
    assert!(!st.has_jobs());
}

/// Real NOR storage with a selected read or program failure.
#[derive(Default)]
struct FaultNor {
    flash: SimFlash,
    fail_read: Option<u32>,
    fail_program: Option<u32>,
    failed_program: bool,
    tear_program: bool,
}

impl Nor for FaultNor {
    fn read(&mut self, addr: u32, buf: &mut [u8]) -> Result {
        if self.fail_read == Some(addr) {
            return Err(NorError);
        }
        self.flash.read(addr, buf)
    }

    fn start_program(&mut self, addr: u32, data: &[u8]) -> Result {
        if self.fail_program == Some(addr) {
            self.fail_program = None;
            self.failed_program = true;
            if self.tear_program {
                assert!(data.len() > 1);
                self.flash.start_program(addr, &data[..data.len() - 1])?;
            }
            return Err(NorError);
        }
        self.flash.start_program(addr, data)
    }

    fn start_erase(&mut self, addr: u32) -> Result {
        self.flash.start_erase(addr)
    }

    fn busy(&mut self) -> Result<bool> {
        self.flash.busy()
    }

    async fn pause() {}
}

#[test]
fn sstv_watch_missing_header_with_unreadable_crc_is_not_blank() {
    // The candidate slot's header is readable, but the CRC cannot read its first pixels.
    let nor = FaultNor { fail_read: Some(sstv::row_addr(3, 0)), ..FaultNor::default() };
    let st = FlashStore::mount(nor, NoData);
    seed(&st, 1, 90);
    seed(&st, 2, 10);
    let mut header = [0; HEADER_LEN];
    assert!(st.data().data_read(sstv::slot_addr(3), &mut header));
    assert_eq!(header, [0xFF; HEADER_LEN]);
    assert_eq!(crc(&st, 3), None);
    st.set_deferred(true);
    let mut app = app();
    app.sstv_watch_enable(&st);
    assert!(!st.has_jobs(), "unknown CRC cannot authorize erasing an older picture");
    assert!(!app.sstv_watch_start(&st, VIS, FREQ));
    assert!(!app.sstv_watch_line(&st, 0, &ROW));
    assert!(!st.has_jobs());
}

#[test]
fn sstv_watch_write_failures_preserve_previous_pictures() {
    let new_header = sstv::slot_addr(3);
    let lines = Mode::by_vis(VIS).unwrap().lines;
    let faults = [
        (new_header, false),
        (sstv::row_addr(3, 0), false),
        (new_header + 8, true),
        (new_header + 7, false),
    ];
    for (failed_at, tear_program) in faults {
        let st = FlashStore::mount(FaultNor::default(), NoData);
        let originals = [seed(&st, 1, 90), seed(&st, 2, 10)];
        let original_crcs = [crc(&st, 1), crc(&st, 2)];
        {
            let mut nor = st.nor();
            nor.fail_program = Some(failed_at);
            nor.tear_program = tear_program;
        }
        st.set_deferred(true);

        let mut app = app();
        assert!(app.sstv_watch_start(&st, VIS, FREQ));
        let header = take_job(&st);
        assert!(matches!(header, Job::WatchHeader(_)));
        assert_eq!(block(st.run(header)), failed_at != new_header);
        for y in 0..lines {
            assert!(app.sstv_watch_line(&st, y, &ROW));
            let row = take_job(&st);
            assert!(matches!(row, Job::PicRow { addr, .. } if addr == sstv::row_addr(3, y)));
            let written = block(st.run(row));
            if failed_at == sstv::row_addr(3, y) {
                assert!(!written);
            }
        }
        app.sstv_hunt_end(&st, true);
        while let Some(job) = st.next_job() {
            let ok = block(st.run(job));
            if matches!(job, Job::WatchErase(_)) {
                assert!(!ok);
            }
        }
        app.sstv_watch_feedback(&st);
        assert_eq!(toast(&app, &st).as_deref(), Some(r#"toast "Signal lost" "Robot 36""#));
        assert!(st.nor().failed_program, "physical program fault at {failed_at:#x} was never triggered");
        let (nor, extra) = st.into_parts();
        let restored = FlashStore::mount(nor, extra);
        let actual = headers(&restored);
        assert_eq!([actual[1], actual[2]], originals.map(Some));
        assert_eq!([crc(&restored, 1), crc(&restored, 2)], original_crcs);
        assert!(!actual[3].is_some_and(|header| header.complete));
        if tear_program {
            // The low line-count byte reached NOR. The high byte and commit bit did not.
            let mut bytes = [0; HEADER_LEN];
            assert!(restored.data().data_read(new_header, &mut bytes));
            assert_eq!((bytes[7], bytes[10], bytes[11]), (0xFF, lines.to_le_bytes()[0], 0xFF));
        }
        let first_sector = (sstv::slot_addr(2) / SECTOR) as usize;
        let sectors = (SLOT_LEN / SECTOR) as usize;
        assert!(restored.nor().flash.erases[first_sector..first_sector + sectors].iter().all(|&count| count == 0));
    }
}

#[test]
fn sstv_watch_unreadable_oldest_header_prevents_eviction() {
    let st = FlashStore::mount(FaultNor::default(), NoData);
    let originals = [seed(&st, 1, 90), seed(&st, 2, 10)];
    let original_crcs = [crc(&st, 1), crc(&st, 2)];
    st.set_deferred(true);
    let mut app = app();
    start(&st, &mut app, 3, 91);
    finish_rows(&st, &mut app, 3);

    st.nor().fail_read = Some(sstv::slot_addr(2));
    assert!(headers(&st)[2].is_none());
    app.sstv_hunt_end(&st, true);
    while let Some(job) = st.next_job() {
        assert!(!matches!(job, Job::WatchErase(_) | Job::PicErase(_)));
        assert!(block(st.run(job)));
    }
    st.nor().fail_read = None;
    let actual = headers(&st);
    assert_eq!([actual[1], actual[2]], originals.map(Some));
    assert_eq!([crc(&st, 1), crc(&st, 2)], original_crcs);
}

#[test]
fn unknown_spare_crc_allows_verified_capture_but_never_eviction() {
    for unknown_at_start in [false, true] {
        let st = FlashStore::mount(FaultNor::default(), NoData);
        let original = seed(&st, 1, 14);
        let original_crc = crc(&st, 1);
        let damaged = sstv::row_addr(2, 0);
        assert!(st.data().picture_write(program(damaged, [0; HEADER_LEN])));
        if unknown_at_start { st.nor().fail_read = Some(damaged); }

        st.set_deferred(true);
        let mut app = app();
        start(&st, &mut app, 3, 15);
        finish_rows(&st, &mut app, 3);
        st.nor().fail_read = Some(damaged);
        app.sstv_hunt_end(&st, true);
        run_only(&st, |job| matches!(job, Job::WatchFinish { vis: VIS, .. }));
        st.nor().fail_read = None;
        assert_eq!(headers(&st)[1], Some(original));
        assert_eq!(crc(&st, 1), original_crc);
        assert!(headers(&st)[3].unwrap().complete);
    }
}

#[test]
fn picture_row_queue_preserves_four_distinct_rows_across_reuse() {
    let st = mount();
    st.set_deferred(true);
    let pixels = |y: u16| core::array::from_fn::<_, ROW_LEN, _>(|x| {
        ((x as u8).wrapping_mul(3)).wrapping_add(y as u8)
    });
    for y in 0..4 {
        assert!(st.data().picture_row(sstv::row_addr(1, y), &pixels(y)));
    }
    assert!(!st.data().picture_row(sstv::row_addr(1, 4), &pixels(4)));
    let first = take_job(&st);
    assert!(block(st.run(first)));
    assert!(st.data().picture_row(sstv::row_addr(1, 4), &pixels(4)));
    while let Some(job) = st.next_job() {
        assert!(block(st.run(job)));
    }
    let (flash, extra) = st.into_parts();
    let restored = FlashStore::mount(flash, extra);
    for y in 0..5 {
        let mut actual = [0; ROW_LEN];
        assert!(restored.data().data_read(sstv::row_addr(1, y), &mut actual));
        assert_eq!(actual, pixels(y));
    }
}
