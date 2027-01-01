# APRSLink (WLNK-1)

The Companion tests this exchange with a simulated gateway. The screen (`More, APRSLink email`) and the radio gateway (`SessionAprsMailGateway`) are in the app; the host tests use a simulated gateway (`SessionAprsMailGatewayTest`). Source: <https://winlink.org/APRSLink>,
read 2026-12-24. What follows is our own summary of that page; the page governs.

## The service

APRSLink is a CMS-hosted gateway between APRS and the Winlink global radio email system.
It watches APRS traffic gated to the internet worldwide and answers commands sent as APRS
messages to the callsign **WLNK-1**. Replies come back to you through your iGate, so the
iGate must gate messages from the internet back to RF.

You are registered in Winlink automatically the first time you send a message through the
system. You cannot create the account with APRSLink: the Winlink account has to exist
first. Your station must also have sent at least one APRS position report (beacon) before
the service will talk to you, so it can learn your callsign, location and station type.

Reading and sending is limited to short messages: "Reading large messages (over a few
lines) is not appropriate, and APRSLink limits the number of APRS messages it will send
back."

## Login

The page documents a login challenge, so it is part of this exchange:

1. Send any characters to WLNK-1 to start a login. The CMS answers with a challenge:
   three digits naming positions inside your password.
2. Answer with **RESP** followed by six characters: the three password characters at the
   named positions, plus three more of your choosing in any order. The page's example:
   password `AbC123`, challenge `425`, valid answers `1b2Qz5` or `AbZ21t` (both carry the
   4th, 2nd and 5th characters, `1`, `b`, `2`).
3. `LOGOFF`, or the command `B` / `BYE`, ends the session early. A session expires on its
   own after about two hours.

Your password is never stored: it is typed for each exchange. It must not be written to a
log, a preference, a message or a test fixture.

## Commands

Every command is one APRS message whose text is the command, addressed to WLNK-1.

| Command | Meaning |
|---|---|
| `H` or `?` | Brief help. Help also comes back whenever APRSLink does not understand a command. `?X` gives detail for one command. |
| `L` | List pending messages: at most five, numbered. Other commands work on those numbers. |
| `R#` | Read message number `#`, for example `R2`. |
| `Y#` | Reply to message number `#`, for example `Y2`. |
| `SP <address> <subject>` | Start composing. Replacement for the deprecated `W`. Everything you send next, except `/EX` or `P`, becomes body lines. |
| `/EX` | Finish and send the composed message. A confirmation comes back. |
| `P` | Playback: repeat the lines composed so far. |
| `SMS <address> <message>` | One-line message, no subject. |
| `A <alias>=<address>` | Create or update an alias. `A <alias>=` deletes it. `AL` lists them. |
| `F# <address>` | Forward message number `#` (1 to 5). |
| `K#` | Kill (mark deleted) message number `#`. |
| `G#` | Closest active RMS Packet gateway; `#` says how many, default 1. |
| `I` | Information about APRSLink. |

On the keypads of the Kenwood radios the page supports, any letter stands for the digit on
that key: `Rd` reads message 3, `Rj` reads message 5.

## Line limits

The page states the display limits of the supported Kenwood radios, which bound what the
gateway will send back: **48 characters per APRS message on a TH-D7** and **64 on a
TM-D700/TM-D710**. The 67-character limit in Lodestone's own transmit path
(`RadioSession.sendMessage`) is the APRS message limit, and it applies here as well:
every line we send to WLNK-1 is one APRS message, so it must be at most 67 characters.

## Compose protocol

`SP <to> <subject>` opens a compose. Each following message is one body line, in order.
`/EX` completes and sends it. A reject, or no acknowledgement after the retry limit, stops
the exchange at the line that failed. `P` replays the lines so far.

The page does not spell out an ack handshake for `SP`; the documented confirmation is the
reply to `/EX`. Lodestone therefore treats each line as delivered when the gateway acks it,
and waits for that ack before sending the next line, as it does for every other APRS
message.

## How the Companion handles replies

The gateway must return the message number assigned by the radio for each send.
The Companion accepts an acknowledgement or rejection only for that number from
the gateway. The radio handles retries. After the last try the radio waits 240 seconds,
and the Companion allows 30 more seconds for the reply. If the user cancels, the
radio rejects the message or the wait expires, the Companion asks the radio to stop
by station and text. The link requires both fields. This local stop request does
not send another APRS message.

The login challenge has a single 30-second deadline after the prompt acknowledgement.
Only replies to the latest `L` request supply list numbers. The reply to `R5` remains
the body of message 5 even if its first character is a different digit.

## Notifications

Put `WINLINK` anywhere in your station's position comment or status text and APRSLink sends
one APRS message when you have unread mail: once a day while the station is online, reset
each time you read mail with the service.
