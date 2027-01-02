//! # ferrite-core
//!
//! Everything in Ferrite that is plain logic: what the tasks say to each other ([`msg`]), frequencies ([`freq`]),
//! keys ([`keys`]), the SPI flash map with its protected ranges ([`layout`]), the one decoder slot all decoders
//! share ([`decoders`]), and chip identification ([`chipid`]). No registers, no async runtime: it all builds and
//! tests on the PC.

#![no_std]

#[cfg(test)]
extern crate std;

pub mod acc;
pub mod inplace;
pub mod audio;
pub mod battery;
pub mod cat;
pub mod chipid;
pub mod clocktree;
pub mod cmdq;
pub mod cw;
pub mod cw_input;
pub mod cw_tx;
pub mod cw_tx_render;
pub mod mcw;
pub mod ringcfg;
pub mod rxagc;
pub mod screenpwm;
pub mod sha256;
pub mod ssb;
pub mod strtab;
pub mod stuck;
pub mod dcs;
pub mod decoders;
pub mod dtmfrx;
#[cfg(feature = "bench")]
pub mod fskbench;
pub mod foxhunt;
pub mod freq;
// FT8 transmit planning (M16 slice 2a): sums and rules only. In the transmit image and the host tests; the
// receive image does not compile it, so its flash and RAM delta is 0.
#[cfg(any(feature = "tx", test))]
pub mod ft8tx;
pub mod gps;
pub mod gpspower;
pub mod hangmark;
pub mod keys;
pub mod layout;
pub mod lease;
pub mod link;
pub mod linkz;
pub mod linkz_data;
#[cfg(test)]
mod linkz_vectors;
pub mod liveview;
pub mod mcutemp;
#[cfg(feature = "bench")]
pub mod memmap;
pub mod msg;
pub mod name;
pub mod pacal;
pub mod part;
pub mod path;
pub mod rawaudio;
pub mod rxmeter;
#[cfg(feature = "bench")]
pub mod synthfsk;
pub mod reader;
pub mod restore;
pub mod rxaudio;
pub mod rxlevel;
pub mod rxroute;
pub mod rxsleep;
pub mod same;
pub mod same_rx;
pub mod sat;
pub mod scan;
pub mod settle;
pub mod softsq;
pub mod sstv;
/// The SSTV codec, for the App and the firmware.
pub use usstv;
pub mod aprssq;
pub mod sqcal;
pub mod sweephold;
pub mod threadloop;
pub mod tonegen;
pub mod tonehint;
pub mod tonesearch;
pub mod ssbtx;
pub mod txcal;
pub mod txeq;
pub mod txfilters;
pub mod txplan;
pub mod txseq;
#[cfg(feature = "bench")]
pub mod txsuite;
#[cfg(feature = "bench")]
pub mod txtest;
pub mod uid;
pub mod voicebridge;
pub mod voiceframe;
pub mod vox;
pub mod wakehush;
pub mod watch;
pub mod xb;

/// Shown on the boot screen and in the link's hello.
pub const VERSION: &str = concat!("v", env!("CARGO_PKG_VERSION"));

/// Lodestone's version (LODESTONE_VERSION at the repository root, build.rs): the boot screen, the APRS status
/// and the version replies. [`VERSION`] stays Ferrite's, the base this build comes from (the link's hello).
pub const LODESTONE_VERSION: &str = concat!("v", env!("LODESTONE_VERSION"));

/// The product's name on the radio (TRADEMARKS.md: a changed build has its own name).
pub const PRODUCT: &str = "Lodestone";

/// The build (SELF-5): the git commit, short, "+" when built from uncommitted changes (build.rs).
pub const BUILD: &str = env!("FERRITE_BUILD");

/// SELF-5.1 (decision 466): built by FerriteFW's release workflow, the only build that sets `FERRITE_OFFICIAL=1`
/// (build.rs). Everything else (a local build, a bench build, a fork's) says "Unofficial" on the boot screen, in `ui radio`
/// and in the link's build byte ([`link::build::UNOFFICIAL`]). A marker, not a lock: the names policy
/// (TRADEMARKS.md) is what keeps a modified build from passing as Ferrite.
pub const OFFICIAL: bool = cfg!(ferrite_official);

/// Set by the simulators' screenshot tests, so pictures don't change with every commit: [`build`] then reads
/// "0000000".
pub static BUILD_FIXED: core::sync::atomic::AtomicBool = core::sync::atomic::AtomicBool::new(false);

/// The build ID to show (SELF-5).
pub fn build() -> &'static str {
    if BUILD_FIXED.load(core::sync::atomic::Ordering::Relaxed) { "0000000" } else { BUILD }
}

#[cfg(test)]
mod build_tests {
    use core::sync::atomic::Ordering::Relaxed;

    /// SELF-5: the commit, or the fixed ID the screenshot tests set (nothing else in this crate reads it).
    #[test]
    fn build_id_or_fixed() {
        assert_eq!(super::build(), super::BUILD);
        super::BUILD_FIXED.store(true, Relaxed);
        assert_eq!(super::build(), "0000000");
        super::BUILD_FIXED.store(false, Relaxed);
        assert_eq!(super::build(), super::BUILD);
    }
}
