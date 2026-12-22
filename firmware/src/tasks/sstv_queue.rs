//! Eight synchronous notifications from the DSP ISR executor to the UI.
//! The UI already has a wake signal, so this queue needs no async waiters.
use core::cell::RefCell;
use critical_section::Mutex;
use ferrite_core::sstv::{Event, Lease, Owner, RowAccess, WIDTH, ring_row};

struct Queue {
    events: [[u8; 3]; 8],
    head: u8,
    len: u8,
    next: u8,
    picture: u8,
    announced: bool,
    tags: [u8; 4],
    applied: Lease,
    demand: bool,
}

static QUEUE: Mutex<RefCell<Queue>> = Mutex::new(RefCell::new(Queue {
    events: [[0; 3]; 8], head: 0, len: 0, next: 0, picture: 0, announced: false, tags: [0; 4],
    applied: Lease { owner: Owner::Off, generation: 0 }, demand: false,
}));

pub fn applied() -> (Lease, bool) {
    critical_section::with(|cs| { let q = QUEUE.borrow(cs).borrow(); (q.applied, q.demand) })
}

pub fn apply(lease: Lease, demand: bool) {
    let wake = critical_section::with(|cs| {
        let mut q = QUEUE.borrow(cs).borrow_mut();
        let changed = q.applied != lease;
        if changed {
            q.len = 0;
            q.announced = false;
            q.applied = lease;
        }
        let wake = changed || demand != q.demand;
        q.demand = demand;
        wake
    });
    if wake { crate::chan::TERM_WAKE.signal(()); }
}

pub fn empty() -> bool { critical_section::with(|cs| QUEUE.borrow(cs).borrow().len == 0) }

pub fn push(f: ferrite_core::decoders::Found) -> bool {
    critical_section::with(|cs| {
        use ferrite_core::decoders::Found;
        let mut q = QUEUE.borrow(cs).borrow_mut();
        if q.applied.owner == Owner::Off { return false; }
        if matches!(f, Found::SstvStart(_)) {
            q.picture = q.picture.wrapping_add(1) & 15;
            q.announced = q.len < 8;
        }
        if !q.announced || q.len == 8 { return false; }
        let tag = (q.applied.generation << 4) | q.picture;
        let (kind, value) = match f {
            Found::SstvStart(vis) => (16, vis),
            Found::SstvEnd(whole) => { q.announced = false; (17, whole as u8) },
            Found::SstvLine(y, px) => {
                let Ok(y) = u8::try_from(y) else { return false };
                let ticket = q.next;
                let Some(i) = ring_row(&mut q.tags, RowAccess::Place, ticket, tag, ticket) else { return false };
                super::dsp::sstv_write_row(i, px);
                q.next = (ticket + 1) & 15;
                (ticket, y)
            }
            _ => return false,
        };
        let end = usize::from((q.head + q.len) & 7);
        q.events[end] = [tag, kind, value];
        q.len += 1;
        true
    })
}

pub fn take(row: &mut [u16; WIDTH]) -> Option<(u8, Event, bool)> {
    critical_section::with(|cs| {
        let mut q = QUEUE.borrow(cs).borrow_mut();
        if q.len == 0 { return None; }
        let [tag, kind, value] = q.events[usize::from(q.head)];
        q.head = (q.head + 1) & 7;
        q.len -= 1;
        let mut valid = true;
        let ev = match kind {
            16 => Event::Start(value),
            17 => Event::End(value != 0),
            ticket => {
                let next = q.next;
                valid = ring_row(&mut q.tags, RowAccess::Take, ticket, tag, next)
                    .is_some_and(|i| super::dsp::read_sstv_row(i, row));
                Event::Line(u16::from(value), ticket & 3)
            }
        };
        Some((tag, ev, valid))
    })
}
