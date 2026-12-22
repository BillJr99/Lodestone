//! SAME headers (Specific Area Message Encoding; manual chapter 23, WX-4, WX-5): the decoder's text
//! `ZCZC-ORG-EEE-PSSCCC-PSSCCC+TTTT-JJJHHMM-LLLLLLLL-` parsed into fixed fields, small enough to cross the
//! task channel to the UI (which turns it into the alert screen's record). No heap; up to [`AREAS`] location
//! codes are kept, the count of all of them too.

use crate::strtab;

/// Location codes kept: all of them (a header may carry 31).
pub const AREAS: usize = 31;

/// One parsed header.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SameHeader {
    /// Originator: WXR, CIV, EAS, PEP.
    pub org: [u8; 3],
    /// Event code: TOR, SVR, RWT, ...
    pub event: [u8; 3],
    /// The location codes kept, PSSCCC as a number (039173), and how many the header had.
    pub areas: [u32; AREAS],
    pub n_areas: u8,
    /// Valid for this long after issue, minutes (+TTTT).
    pub purge_min: u16,
    /// Issued: day of the year (1-366) and minutes since midnight, UTC (JJJHHMM).
    pub issued_day: u16,
    pub issued_min: u16,
    /// The sender (LLLLLLLL: "KCLE/NWS", "EC/GC/CA"), space padded.
    pub sender: [u8; 8],
}

impl SameHeader {
    /// The location codes kept: never more than [`AREAS`], whatever `n_areas` says.
    pub fn kept(&self) -> &[u32] {
        &self.areas[..(self.n_areas as usize).min(AREAS)]
    }
}

/// A warning for `area` reaches a listener who stored `own` (both PSSCCC numbers, `own`
/// nonzero): area 0 is a national alert and covers everyone; otherwise the state must match,
/// the county must match or be 000 on either side (CCC 000 names the whole state), and the
/// partition must match or be 0 on either side (P 0 names the whole county, 47 CFR 11.31).
pub fn area_matches(area: u32, own: u32) -> bool {
    if area == 0 {
        return true;
    }
    if area / 1000 % 100 != own / 1000 % 100 {
        return false;
    }
    let (ac, oc) = (area % 1000, own % 1000);
    if ac != 0 && oc != 0 && ac != oc {
        return false;
    }
    let (apart, opart) = (area / 100_000, own / 100_000);
    apart == opart || apart == 0 || opart == 0
}

/// A plain loop, no iterator adaptor: the Radio task parses headers from interrupt context, and a generic
/// `Iterator::all` the compiler chose not to inline landed in slow flash on one host's build (slowcheck, Oct 28).
fn digits(b: &[u8]) -> Option<u32> {
    if b.is_empty() {
        return None;
    }
    let mut n = 0u32;
    for &c in b {
        if !c.is_ascii_digit() {
            return None;
        }
        // a run of digits too long for any field (a damaged header) is refused, not wrapped
        n = n.checked_mul(10)?.checked_add((c - b'0') as u32)?;
    }
    Some(n)
}

/// The header's start. A named `static`: the Radio task parses headers, and a short unnamed literal can land in
/// front of a table in the slow flash, where `slowcheck` takes it for a table read from interrupt context.
static ZCZC: [u8; 5] = *b"ZCZC-";

/// Parses a header, with or without the leading `ZCZC-` and the trailing dash. None if it isn't one.
pub fn parse(h: &[u8]) -> Option<SameHeader> {
    let h = h.strip_prefix(&ZCZC[..]).unwrap_or(h);
    let h = h.strip_suffix(b"-").unwrap_or(h);
    // ORG-EEE-areas+TTTT-JJJHHMM-LLLLLLLL
    let plus = h.iter().position(|&c| c == b'+')?;
    let (head, tail) = (&h[..plus], &h[plus + 1..]);
    let mut parts = head.split(|&c| c == b'-');
    let org = parts.next().filter(|o| o.len() == 3)?;
    let event = parts.next().filter(|e| e.len() == 3)?;
    let mut s = SameHeader {
        org: [org[0], org[1], org[2]],
        event: [event[0], event[1], event[2]],
        areas: [0; AREAS],
        n_areas: 0,
        purge_min: 0,
        issued_day: 0,
        issued_min: 0,
        sender: [b' '; 8],
    };
    for a in parts {
        let code = digits(a).filter(|_| a.len() == 6)?;
        if (s.n_areas as usize) < AREAS {
            s.areas[s.n_areas as usize] = code;
        }
        s.n_areas = s.n_areas.saturating_add(1);
    }
    if s.n_areas == 0 {
        return None;
    }
    let mut t = tail.split(|&c| c == b'-');
    let purge = t.next().filter(|p| p.len() == 4)?;
    s.purge_min = (digits(&purge[..2])? * 60 + digits(&purge[2..])?) as u16;
    let issued = t.next().filter(|i| i.len() == 7)?;
    s.issued_day = digits(&issued[..3])? as u16;
    let (hh, mm) = (digits(&issued[3..5])?, digits(&issued[5..])?);
    if hh > 23 || mm > 59 {
        return None;
    }
    s.issued_min = (hh * 60 + mm) as u16;
    let sender = t.next()?;
    let n = sender.len().min(8);
    s.sender[..n].copy_from_slice(&sender[..n]);
    Some(s)
}

/// Common event codes (NWS and Environment Canada), with their names. Codes not here show as the code.
/// Each entry starts with its three ASCII code bytes so the name stays beside its code without pointers.
const EVENTS: &str = concat!(
    "TORTornado warning\0",
    "TOATornado watch\0",
    "SVRSevere thunderstorm warning\0",
    "SVASevere thunderstorm watch\0",
    "FFWFlash flood warning\0",
    "FFAFlash flood watch\0",
    "FLWFlood warning\0",
    "FLAFlood watch\0",
    "WSWWinter storm warning\0",
    "WSAWinter storm watch\0",
    "BZWBlizzard warning\0",
    "HWWHigh wind warning\0",
    "HUWHurricane warning\0",
    "HUAHurricane watch\0",
    "TRWTropical storm warning\0",
    "SMWSpecial marine warning\0",
    "EWWExtreme wind warning\0",
    "TSWTsunami warning\0",
    "TSATsunami watch\0",
    "CEMCivil emergency message\0",
    "EVIEvacuation immediate\0",
    "SPWShelter in place warning\0",
    "CAEChild abduction emergency\0",
    "EANEmergency action notification\0",
    "SVSSevere weather statement\0",
    "SPSSpecial weather statement\0",
    "RWTRequired weekly test\0",
    "RMTRequired monthly test\0",
);

/// The event's name, if it is a common one.
pub fn event_name(code: &[u8; 3]) -> Option<&'static str> {
    strtab::items(EVENTS).find(|entry| entry.as_bytes().starts_with(code))?.get(3..)
}

/// Tests and practice: logged and toasted, never the full-screen alert.
pub fn is_test(code: &[u8; 3]) -> bool {
    matches!(code, b"RWT" | b"RMT" | b"NPT" | b"DMO")
}

/// The originator's short name.
pub fn org_name(org: &[u8; 3]) -> &'static str {
    match org {
        b"WXR" => "Weather service",
        b"CIV" => "Civil authority",
        b"EAS" => "Broadcaster",
        b"PEP" => "Primary entry",
        _ => "Unknown",
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_a_header() {
        let h = parse(b"ZCZC-WXR-TOR-039173-039051-139069+0030-1591829-KCLE/NWS-").unwrap();
        assert_eq!((&h.org, &h.event), (b"WXR", b"TOR"));
        assert_eq!((h.n_areas, h.areas[0], h.areas[2]), (3, 39173, 139069));
        assert_eq!(h.purge_min, 30);
        assert_eq!((h.issued_day, h.issued_min), (159, 18 * 60 + 29));
        assert_eq!(&h.sender, b"KCLE/NWS");
        assert_eq!(event_name(&h.event), Some("Tornado warning"));
        assert!(!is_test(&h.event));
        assert!(is_test(&parse(b"WXR-RWT-000000+0015-0011200-EC/GC/CA").unwrap().event));
    }

    #[test]
    fn refuses_what_isnt_one() {
        for bad in [&b"ZCZC-WXR-TOR+0030-1591829-KCLE/NWS-"[..], b"NNNN", b"ZCZC-WXR-TOR-03917+0030-1591829-X-", b"ZCZC-WXR-TOR-039173+0030-1592599-X-"] {
            assert_eq!(parse(bad), None, "{:?}", core::str::from_utf8(bad));
        }
    }

    /// Every field's own refusals: letters in a number, the wrong lengths, an hour or minute out of range, no
    /// sender; a short originator or event.
    #[test]
    fn refuses_bad_fields() {
        for bad in [
            &b"WXR-TOR-03917A+0030-1591829-X"[..],
            b"WXR-TOR-039173+00A0-1591829-X",
            b"WXR-TOR-039173+003-1591829-X",
            b"WXR-TOR-039173+0030-159182-X",
            b"WXR-TOR-039173+0030-15A1829-X",
            b"WXR-TOR-039173+0030-1592429-X",
            b"WXR-TOR-039173+0030-1591829",
            b"WX-TOR-039173+0030-1591829-X",
            b"WXR-TO-039173+0030-1591829-X",
            b"WXR-TOR--+0030-1591829-X",
        ] {
            assert_eq!(parse(bad), None, "{:?}", core::str::from_utf8(bad));
        }
    }

    /// A location code of more digits than a u32 holds is refused (it overflowed: found by fuzzing).
    #[test]
    fn refuses_a_long_run_of_digits() {
        assert_eq!(parse(b"ZCZC-CIV-CEM-0240310024033-024511-024005+0100-3651430-WBAL/TV -"), None);
        assert_eq!(parse(b"WXR-TOR-99999999999999999999+0030-1591829-X"), None);
        assert_eq!(digits(b"4294967295"), Some(u32::MAX));
        assert_eq!(digits(b"4294967296"), None);
    }

    /// WX-5: five areas are all kept (ferrite#564); the radio never reads past the kept ones.
    #[test]
    fn five_areas_are_all_kept() {
        let h = parse(b"ZCZC-WXR-TOR-024001-024002-024003-024004-024005+0045-2761828-KLWX/NWS-").unwrap();
        assert_eq!(h.n_areas, 5);
        assert_eq!(h.kept(), &[24001u32, 24002, 24003, 24004, 24005][..]);
    }

    /// WX-5: a full 31-area header keeps every code; a 32nd is counted, not kept, and never read.
    #[test]
    fn thirty_one_areas_are_all_kept() {
        let h = parse(b"ZCZC-WXR-TOR-000001-000002-000003-000004-000005-000006-000007-000008-000009-000010-000011-000012-000013-000014-000015-000016-000017-000018-000019-000020-000021-000022-000023-000024-000025-000026-000027-000028-000029-000030-000031+0045-2761828-KLWX/NWS-").unwrap();
        assert_eq!(h.n_areas, 31);
        assert_eq!(h.kept().len(), 31);
        assert_eq!((h.kept()[0], h.kept()[14], h.kept()[30]), (1u32, 15, 31));
        let h = parse(b"ZCZC-WXR-TOR-000001-000002-000003-000004-000005-000006-000007-000008-000009-000010-000011-000012-000013-000014-000015-000016-000017-000018-000019-000020-000021-000022-000023-000024-000025-000026-000027-000028-000029-000030-000031-000032+0045-2761828-KLWX/NWS-").unwrap();
        assert_eq!((h.n_areas, h.kept().len()), (32, 31));
    }

    /// WX-5: more areas than fit in older firmware still count; a sender longer than 8 is cut; no trailing
    /// dash is fine.
    #[test]
    fn many_areas_and_a_long_sender() {
        let h = parse(b"ZCZC-CIV-CEM-000001-000002-000003-000004-000005-000006+0100-0010000-LONGSENDER9").unwrap();
        assert_eq!((h.n_areas, h.kept()), (6, &[1u32, 2, 3, 4, 5, 6][..]));
        assert_eq!((h.purge_min, h.issued_day, h.issued_min), (60, 1, 0));
        assert_eq!(&h.sender, b"LONGSEND");
        assert_eq!(org_name(&h.org), "Civil authority");
        assert_eq!(event_name(&h.event), Some("Civil emergency message"));
    }

    /// WX-5's originator names; an unknown code has none, an unknown event no name.
    #[test]
    fn names() {
        let orgs = [b"WXR", b"CIV", b"EAS", b"PEP", b"XYZ"].map(org_name);
        assert_eq!(orgs, ["Weather service", "Civil authority", "Broadcaster", "Primary entry", "Unknown"]);
        assert_eq!(event_name(b"ZZZ"), None);
        for entry in strtab::items(EVENTS) {
            let (code, name) = entry.split_at(3);
            assert_eq!(event_name(code.as_bytes().try_into().unwrap()), Some(name));
        }
        assert!(is_test(b"NPT") && is_test(b"DMO") && is_test(b"RMT"));
    }

    /// Every common event code's name, pinned here rather than read from the table, independent of order, so
    /// a mapping can't change or drop without this failing. A code not listed (and one that isn't a code) has no
    /// name: the caller's fallback is to show the code itself.
    #[test]
    fn event_codes_have_their_pinned_names() {
        let pinned: [(&[u8; 3], &str); 28] = [
            (b"TOR", "Tornado warning"),
            (b"TOA", "Tornado watch"),
            (b"SVR", "Severe thunderstorm warning"),
            (b"SVA", "Severe thunderstorm watch"),
            (b"FFW", "Flash flood warning"),
            (b"FFA", "Flash flood watch"),
            (b"FLW", "Flood warning"),
            (b"FLA", "Flood watch"),
            (b"WSW", "Winter storm warning"),
            (b"WSA", "Winter storm watch"),
            (b"BZW", "Blizzard warning"),
            (b"HWW", "High wind warning"),
            (b"HUW", "Hurricane warning"),
            (b"HUA", "Hurricane watch"),
            (b"TRW", "Tropical storm warning"),
            (b"SMW", "Special marine warning"),
            (b"EWW", "Extreme wind warning"),
            (b"TSW", "Tsunami warning"),
            (b"TSA", "Tsunami watch"),
            (b"CEM", "Civil emergency message"),
            (b"EVI", "Evacuation immediate"),
            (b"SPW", "Shelter in place warning"),
            (b"CAE", "Child abduction emergency"),
            (b"EAN", "Emergency action notification"),
            (b"SVS", "Severe weather statement"),
            (b"SPS", "Special weather statement"),
            (b"RWT", "Required weekly test"),
            (b"RMT", "Required monthly test"),
        ];
        assert_eq!(strtab::items(EVENTS).count(), pinned.len());
        for (code, name) in pinned {
            assert_eq!(event_name(code), Some(name), "{:?}", core::str::from_utf8(code));
        }
        assert_eq!(event_name(b"ZZZ"), None, "an unknown code has no name");
        assert_eq!(event_name(b"\0\0\0"), None, "a non-code has no name");
    }
}
