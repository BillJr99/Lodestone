//! The boot logo's SPI part (decision 335, UPD-23), kept so the SPI layout and the `.ffw` parts stay as Ferrite has
//! them. Ferrite's part held its logo's two masks; Lodestone's boot screen is plain text (M14 slim slice 6) and a
//! changed build must leave Ferrite's logo off (TRADEMARKS.md), so the part's body is now empty: the two mask
//! lengths, both zero.
//!
//! Body: ring length u16, windings length u16 (both 0).

use ferrite_core::part;

/// The part's body (host builds: the packer writes it): two zero lengths, no artwork.
#[cfg(feature = "std")]
pub fn body() -> std::vec::Vec<u8> {
    std::vec![0, 0, 0, 0]
}

/// Whether the logo part is there (a host with no reader set counts it as there).
pub fn present() -> bool {
    (cfg!(not(target_os = "none")) && !part::has_reader()) || part::ok(&part::LOGO)
}

#[cfg(all(test, feature = "std"))]
mod tests {
    /// The part carries no artwork: Ferrite's logo is not in a Lodestone build.
    #[test]
    fn the_part_is_empty() {
        assert_eq!(super::body(), [0, 0, 0, 0]);
    }
}
