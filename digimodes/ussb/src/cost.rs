//! Cost per modulator step: a rough operation count, so a step rate can be judged against
//! the radio's M4F budget rather than guessed.

/// The arithmetic one [`super::Modulator::step_6k`] does, as a plain operation count.
///
/// Not a cycle count: the M4F's FPU, its single-cycle multiply and its branch cost differ.
/// It is the count to compare one step rate against another.
pub const OPS_PER_STEP: u32 = 1 /* push */ + 4 /* Hilbert taps: 2 loads, 1 sub, 1 mul-add */
    + 6 /* magnitude: 2 mul, 1 add, 1 sqrt */ + 4 /* atan2: 2 abs, 2 div */
    + 4 /* phase: 2 mul-add */ + 3 /* envelope: 1 mul, 1 clamp, 1 cast */;
