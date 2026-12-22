//! Replays tests/vectors/conn.txt: recorded connected-mode frames (hex plus meaning) and session scenarios.
//! The file is shared with the Companion's Kotlin session, so both ports must produce the same bytes.

use uaprs::ax25::Address;
use uaprs::conn::{CommandResponse, Ctrl, Event, RawFrame, Reason, Session};

const VECTORS: &str = include_str!("vectors/conn.txt");

fn unhex(text: &str) -> Vec<u8> {
    assert!(text.len().is_multiple_of(2), "odd hex: {text}");
    (0..text.len()).step_by(2).map(|i| u8::from_str_radix(&text[i..i + 2], 16).unwrap()).collect()
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn addr(text: &str) -> Address {
    Address::from_text(text.as_bytes()).unwrap()
}

/// The meaning column: KIND cmd|rsp pf=n SRC>DEST [via D1[*],D2[*]] [info=HEX].
fn describe(bytes: &[u8]) -> String {
    let f = RawFrame::parse(bytes).expect("a valid frame");
    let kind = match f.ctrl {
        Ctrl::I { ns, nr } => format!("I {ns} {nr}"),
        Ctrl::Rr { nr } => format!("RR {nr}"),
        Ctrl::Rnr { nr } => format!("RNR {nr}"),
        Ctrl::Rej { nr } => format!("REJ {nr}"),
        Ctrl::Sabm => "SABM".into(),
        Ctrl::Ua => "UA".into(),
        Ctrl::Disc => "DISC".into(),
        Ctrl::Dm => "DM".into(),
        Ctrl::Frmr => "FRMR".into(),
        Ctrl::Ui => "UI".into(),
        Ctrl::Other(c) => panic!("unnamed control {c:#x}"),
    };
    let cr = match f.cr {
        CommandResponse::Command => "cmd",
        CommandResponse::Response => "rsp",
        CommandResponse::Legacy { .. } => panic!("legacy frame"),
    };
    let mut out = format!("{kind} {cr} pf={} {}>{}", u8::from(f.poll_final), f.src, f.dest);
    if !f.digis().is_empty() {
        let via: Vec<String> =
            f.digis().iter().map(|d| format!("{d}{}", if d.repeated { "*" } else { "" })).collect();
        out += &format!(" via {}", via.join(","));
    }
    if !f.info.is_empty() {
        out += &format!(" info={}", hex(f.info));
    }
    out
}

fn event_text(event: &Event) -> String {
    match event {
        Event::Connected => "connected".into(),
        Event::Reset { lost } => format!("reset lost={lost}"),
        Event::Disconnected(why) => format!(
            "disconnected {}",
            match why {
                Reason::LocalRelease => "local-release",
                Reason::PeerRelease => "peer-release",
                Reason::Refused => "refused",
                Reason::ProtocolError => "protocol-error",
                Reason::Timeout => "timeout",
            }
        ),
        Event::Data(d) => format!("data {}", hex(d)),
        Event::SendBytes(_) => "frame".into(),
    }
}

fn word<'a>(line: &'a str, key: &str) -> Option<&'a str> {
    line.split_whitespace().find_map(|w| w.strip_prefix(key))
}

#[test]
fn conn_vectors_frames_parse_and_reencode() {
    let mut count = 0;
    for line in VECTORS.lines().filter(|l| l.starts_with("frame ")) {
        let (head, meaning) = line.split_once(" | ").expect("frame NAME HEX | MEANING");
        let mut parts = head.split_whitespace().skip(1);
        let (name, bytes) = (parts.next().unwrap(), unhex(parts.next().unwrap()));
        assert_eq!(describe(&bytes), meaning, "{name}");
        let f = RawFrame::parse(&bytes).unwrap();
        let mut out = [0u8; 128];
        let n = f.write(&mut out).unwrap();
        assert_eq!(&out[..n], &bytes[..], "{name}: re-encoded bytes");
        count += 1;
    }
    assert!(count >= 16, "the file holds its frame vectors");
}

#[test]
fn conn_vectors_scenarios_replay() {
    let mut session: Option<Session> = None;
    let mut name = "";
    let mut scenarios = 0;
    let mut steps = 0;
    for (at, line) in VECTORS.lines().enumerate() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') || line.starts_with("frame ") {
            continue;
        }
        let here = format!("{name} (line {})", at + 1);
        let mut words = line.split_whitespace();
        let verb = words.next().unwrap();
        if verb == "scenario" {
            name = words.next().unwrap();
            let via: Vec<Address> =
                word(line, "via=").map(|v| v.split(',').map(addr).collect()).unwrap_or_default();
            session = Some(
                Session::new_with_path(addr(word(line, "ours=").unwrap()), addr(word(line, "theirs=").unwrap()), &via)
                    .unwrap(),
            );
            scenarios += 1;
            continue;
        }
        let s = session.as_mut().expect("a scenario line comes first");
        steps += 1;
        match verb {
            "connect" => s.connect(words.next().unwrap().parse().unwrap()),
            "disconnect" => s.disconnect(words.next().unwrap().parse().unwrap()),
            "tick" => s.tick(words.next().unwrap().parse().unwrap()),
            "send" => {
                let now = words.next().unwrap().parse().unwrap();
                s.send(&unhex(words.next().unwrap()), now).unwrap();
            }
            "rx" => {
                let now = words.next().unwrap().parse().unwrap();
                s.feed(&unhex(words.next().unwrap()), now);
            }
            "tx" => {
                let want = words.next().unwrap();
                let Some(Event::SendBytes(f)) = s.poll() else { panic!("{here}: a frame was expected") };
                let mut out = [0u8; 128];
                let n = f.write(&mut out).unwrap();
                assert_eq!(hex(&out[..n]), want, "{here}: {}", describe(&out[..n]));
            }
            "ev" => {
                let want = line.strip_prefix("ev ").unwrap();
                let event = s.poll();
                let got = event.as_ref().map_or("nothing".to_string(), event_text);
                assert_eq!(got, want, "{here}");
            }
            "idle" => assert!(s.poll().is_none(), "{here}: nothing was expected"),
            other => panic!("{here}: unknown step {other}"),
        }
    }
    assert!(scenarios >= 7 && steps >= 40, "{scenarios} scenarios, {steps} steps");
}
