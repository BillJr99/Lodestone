# Reading a radio over the network (M16)

The Companion reads a radio today over a cable or a Bluetooth link, and both go through one interface. This page says
where a network transport fits, which messages are reads, and how the link is kept to localhost.

The Companion test `loadsAprsMessagesAndHeardStationsOverLoopback` connects
`RadioSession` to a simulated radio on 127.0.0.1 through `LocalTransport`.
It checks an incoming APRS message and a heard station. Only the test peer
speaks binary frames over that socket. The production terminal bridge
accepts text commands and cannot return APRS message traffic.

## What the Companion sends the radio today

Two transports, one `RadioTransport` (`companion/app/src/main/java/dev/lodestone/companion/transport/`):

| transport | file | carries |
| --- | --- | --- |
| Bluetooth | `transport/BleTransport.kt`, handed to `RadioSession` (`session/RadioSession.kt`), which reads `transport/RadioTransport.kt` | RFCOMM bytes, framed as the radio's command frames |

There is no USB path in the Companion today: nothing under `companion/app/src/main/java/` opens `UsbManager` or
carries `usb-serial-for-android`, and the manifest declares no USB-device intent filter. A network transport is the
first carrier that could reach a radio not on the phone's own bus, so this design describes adding one behind
`RadioTransport` rather than renaming an existing cable one.

Both end at `RadioSession` (`session/RadioSession.kt`), which sends the message vocabulary in
`protocol/Messages.kt`: `HELLO`, `AUTH`, `INFO`, `SLOT`, `BAUD`, then the reads (`READ`, `READ_MANY`, `USED`,
`LOG_READ`, `STATE`, `MSGS`, `HEARD`, `UI`) and the writes (`WRITE`, `WRITE_MANY`, `BEGIN`, `END`, `KEY`, `TUNE`,
`BEACON`, `MSG_SEND`, `RAD950_CAL_SET`).

On the radio side the same commands arrive as **terminal lines**: the firmware's line parser is
`crates/ferrite-app/src/term/cmd.rs` (one table, `CMDS`), with the answer rendering in `term/pages.rs` and
`term/tpl.rs`. `term/tests.rs` and `term/tests/` hold its tests, including `parity.rs`, which compares the phone's
frames against the terminal's.

## Which commands are reads

A command is a read when it answers without changing the radio's state. The terminal table names them:

| reads | writes or actions |
| --- | --- |
| `help`, `?`, `dump`, `bench`, `sat`, `gps`, `ui`, `ui keys`, `ui status`, `ui radio`, `get ...` | everything else, including `sat add`, `sat del N`, `gps query`, `gps nmea off|on`, `gps standby N` and `load` (which opens the settings upload) |

Three of those first words are not enough on their own, because they take an argument that writes: `sat add`
pastes a TLE, `sat del N` deletes a satellite, `gps query|nmea|standby` send to the GPS module, and `load` opens
the settings upload. The server allows whole forms, not words. `get` is safe at any depth: `term/cmd.rs`'s
`value(app, dev, path, ...)` only reads and formats, calls no setter and sends nothing to the radio, so no path
through it writes. `bench` takes no argument (`bench info` does not exist; a numbered bench drives hardware).

`bench` needs care: `bench info` reports, while the numbered benches drive hardware (and `txtest` is a bench that
transmits). A network link therefore allows `bench` only for its `info` form, never an index.

At the message layer the reads are `READ`, `READ_MANY`, `USED`, `LOG_READ`, `STATE`, `MSGS`, `HEARD`, `UI`, `INFO`
and `MORE`; `SUBSCRIBE` is allowed only for the `HEARD` and `MSGS` bits (the radio pushes those). Everything else,
including `WRITE`, `WRITE_MANY`, `BEGIN`, `END`, `KEY`, `TUNE`, `BEACON`, `MSG_SEND`, `MSG_DELETE` and
`RAD950_CAL_*`, is refused.

## Where a network transport fits

The server is a thin hop between a serial port on the computer and a socket on that same computer. It is not part of
the radio's firmware and not part of the Companion's screen.

```mermaid
flowchart LR
  P[radio] -->|USB serial| S[lode-remote server]
  S -->|127.0.0.1 only| T[ssh tunnel or VPN]
  T --> C[Companion over RadioTransport]
```

`tools/lodestone/remote/` holds it: one Python file, standard library only, opening the port and listening on a
localhost socket. It accepts one line at a time and passes only the reads above; every other line is answered with
a refusal and nothing reaches the port. A command is on the allow list because someone wrote it there; a new command
on the radio is refused until someone adds it.

The Companion side needs no new screen in this slice: a transport behind the existing `RadioTransport` interface,
so the app's own bytes are unchanged and only the carrier differs.

## Threats

**Anyone on the network.** The simplest safe answer is to have no listener at all beyond the machine: bind to
`127.0.0.1` only and let the user carry the connection with an SSH tunnel or a VPN. There is no port open to the
internet, no authentication scheme of our own, and no home-made encryption. An SSH tunnel gives confidentiality,
integrity and a real login; a VPN puts the phone on the same private network. Either way the server itself has no
crypto to get wrong, and anyone who can reach the port is already trusted by the transport that brought them.

**A stolen phone.** The phone holds only the app and its settings. The server refuses writes, so a stolen phone can
read and cannot change channels, settings, power limits or RF configuration. It can also read anything the radio
holds, which is what a backup is; that data is on the computer anyway.

**Replay.** A recorded read is harmless: re-reading is a read. A recorded write is useless because the server
refuses every write. The server does not authenticate the client beyond the transport, so a client that reaches the
port can issue any allowed read at any time; a session nonce would not change that and would add a crypto path we do
not need. If a later slice ever passes a write, replay becomes worth defending and the design must be revised then.
