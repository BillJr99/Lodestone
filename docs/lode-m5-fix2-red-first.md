# M5 slice 2b fix2: stored red-first evidence for the four-byte drain test

Branch `lodestone/lode-m5-s2b`, tested revision `081ea722f8ec`. Written 2026-12-17.

This note records the red-first reproduction showing that
`oversize_outbound_frame_does_not_stop_event_drain` fails when the `drain` fix is reverted and passes when it is
restored. Raw test logs are stored alongside the lane review artifacts as `red-oversize-drain.log` and
`green-oversize-drain.log`.

## The test

`crates/ferrite-app/src/packet.rs`, `oversize_outbound_frame_does_not_stop_event_drain`. It feeds the engine two
in-sequence I frames with no drain between them, so the session holds `[RNR control, Data]`; draining into a 4-byte
buffer fails the RNR write, and the test asserts the `Data` behind it still reaches the scrollback ring ("one").

## The revert

In a disposable checkout of `081ea722f8ec`, the fix in `drain` was replaced with the pre-fix early return:

```rust
// fixed (081ea722f8ec)
Some(uaprs::conn::Event::SendBytes(f)) => match f.write(outbound) {
    Some(len) => return Some(len),
    None => continue,
},
// reverted
Some(uaprs::conn::Event::SendBytes(f)) => {
    let len = f.write(outbound)?;
    return Some(len);
}
```

## The red run

Command (in the repo's build image):

```
cargo test -p ferrite-app --lib oversize_outbound_frame_does_not_stop_event_drain
```

Result: exit 101, `test result: FAILED. 0 passed; 1 failed`, with:

```
thread 'packet::tests::oversize_outbound_frame_does_not_stop_event_drain' panicked at
crates/ferrite-app/src/packet.rs:377:9:
assertion `left == right` failed: Data behind a failed frame write was abandoned
  left: []
 right: [111, 110, 101]
```

`[111, 110, 101]` is `"one"`: the data behind the failed control write was dropped, which is the regression the fix
removes.

## The restored run

Same command against the committed `081ea722f8ec` tree (clean checkout):

```
cargo test -p ferrite-app --lib oversize_outbound_frame_does_not_stop_event_drain
```

Result: `test packet::tests::oversize_outbound_frame_does_not_stop_event_drain ... ok`,
`test result: ok. 1 passed; 0 failed`.

## What this does and does not show

- It shows the four-byte test fails without the `continue` and passes with it on the tested revision.
- Full release-gate verification runs on the merge train; this note covers only the isolated drain regression test.
- The disposable checkout was removed after capturing the logs; the branch itself was not modified for the revert.
