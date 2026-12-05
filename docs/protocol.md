# The Scream wire format

One UDP packet is a **5-byte header followed by up to 1152 bytes of little-endian PCM**. That is
the whole protocol. There is no handshake, no sequence number, no timestamp and no retransmission.

| byte | meaning |
|---|---|
| `[0]` | sample rate. **bit 7 selects the base** (0 → 48000, 1 → 44100); the low 7 bits are the multiplier ⇒ `rate = (b0 >= 128 ? 44100 : 48000) * (b0 % 128)` |
| `[1]` | sample width in bits: 16, 24 or 32 |
| `[2]` | channel count |
| `[3..4]` | `dwChannelMask` from `WAVEFORMATEXTENSIBLE`, low byte first |

## What follows from it

- **1152 divides by the frame size of the layouts that occur** — 1, 2, 3, 4, 6 and 8 channels, at
  any of the three sample widths — so a payload never ends mid-frame and a receiver can treat each
  payload as whole frames with no remainder carried between packets.
  🔴 Not *every* count: 1152 = 2⁷ × 9, so 5 and 7 channels would leave a partial frame. No sender
  produces those layouts in practice, but do not write the assumption down as universal.
- **The format can change from one packet to the next.** If the five header bytes differ from the
  previous packet, reopen the output device.
- **Loss and reordering cannot be detected**, because nothing in the packet is numbered. Absorbing
  jitter is entirely the receiver's buffer, and a gap stays a gap.
- **Silence suppression** on the sending side stops the packets altogether while nothing is
  playing. A receiver therefore **cannot tell "silence" from "not arriving"**, and everything it
  says to the user about an idle stream has to be true of both.

## Channel mask

Windows `SPEAKER_*` and Android `CHANNEL_OUT_*` list the same speakers in the same order; the
values differ by a two-bit shift. So `androidMask = winMask shl 2`.

## The sender used here

A PipeWire module (<https://github.com/zirize/pipewire-scream>) mixes several local sources into
one virtual sink and sends that single stream. On the wire it is `48000 Hz · 16-bit · 2 ch ·
mask 0x3`, header bytes `01 10 02 03 00`, with silence suppression on.

## Control protocol (unicast button, auto output)

A **separate** protocol on a separate UDP port (4009 by default; module key `discovery.port`).
The audio packets above do not change. The sender answers only when the feature is enabled
(`discovery.port` non-zero); with it off, nothing listens and nothing changes.

What it does:

- **Unicast button.** The sender normally sends to its configured address (a multicast group, so
  every phone hears it). A phone can ask one sender to send to **that phone only**, and ask it to
  go back. The sender also goes back by itself when its module restarts or its sink stops being
  the default output.
- **Auto output (optional).** A phone can tell the sender it has connected; the sender remembers
  the current default output and makes its own sink the default. When the last connected phone
  says it is leaving, the sender restores the remembered output. Needs `discovery.auto.output =
  true` on the sender and the matching switch in the app.

### Transport

- The phone sends from **one** UDP socket on an ephemeral port and receives the answers and
  notices on that same socket.
- A *query* without a known sender goes to `255.255.255.255` **and** the directed broadcast of the
  phone's Wi-Fi subnet. Everything else goes unicast to the sender's address — the source address
  of its answer.
- The **source address** of a *take* is where the audio goes. No payload carries an IP address.
- All integers are little-endian. Names are UTF-8, at most 32 bytes, with a length byte in front.
- Unknown magic, unknown type or a short packet ⇒ silently ignored.

Every packet starts with:

| bytes | field |
|---|---|
| `0..7` | magic `SCRMDRD1` (ASCII; the final `1` is the protocol version) |
| `8` | type |

### Phone → sender

| type | name | fields after the header | sender does |
|---|---|---|---|
| `1` | query | `9..12` request id | nothing; answers |
| `2` | take | `9..12` request id · `13..14` audio port the phone listens on · `15` name length n · `16..` device name | sends audio to the packet's source address at that port; the previous phone, if any, gets a *notice* (reason 1); answers |
| `3` | release | `9..12` request id | back to the configured address, if this phone is the unicast target; answers |
| `6` | connect | `9..12` request id · `13..16` instance id · `17` name length n · `18..` device name | auto output: adds the phone (a repeat only updates its address); makes the sink the default if it is not, remembering the previous default; answers |
| `7` | disconnect | `9..12` request id · `13..16` instance id | auto output: removes the phone; the last one restores the remembered default; answers |
| `8` | keepalive | `9..12` request id · `13..16` instance id | reserved for a later version; ignored now, no answer |

- **request id**: random per user action; the answer copies it, so a late answer to an older
  action can be dropped.
- **instance id**: random per start of the phone's receiver service; it names the phone in the
  connected set even if its address changes.
- *disconnect* is sent three times, 100 ms apart. Repeats are harmless. The phone sends it when it
  lets go of a PC it connected (the unicast button pressed again), when auto output is switched
  off, and when its receiver service stops.

### Sender → phone

| type | name | fields after the header |
|---|---|---|
| `4` | answer | `9..12` request id · `13..16` sender id · `17` mode · `18` sending now · `19` auto output · `20` name length n · `21..` sender nickname |
| `5` | notice | `9..12` sender id · `13` reason · `14` name length n · `15..` sender nickname |

- **sender id**: random per module load; a new value means the sender restarted.
- **mode**: `0` configured address (multicast), `1` unicast to you, `2` unicast to another phone.
  "You" means the answer's destination address equals the unicast target's address.
- **sending now**: `1` if the sender put an audio packet on the wire in the last second.
- **auto output**: `0` off on the sender, `1` on and the sink is not the default, `2` on and the
  sink is the default.
- **nickname**: module key `discovery.name`, default the host name.
- **notice reasons**: `1` another phone took the unicast, `2` the sink stopped being the default
  output (the sender went back to the configured address).

The sender answers every query, take, release, connect and disconnect it accepts. It does not
answer an address outside `discovery.allow`, and never answers a keepalive.

### Sender-side rules

- A *take* replaces the previous target (last one wins).
- The sink stops being the default output ⇒ back to the configured address, *notice* reason 2.
- Module restart ⇒ the state is gone: configured address, nobody connected.
- Auto output: if the default output moves away from the sink while phones are connected, the
  user chose it — the sender forgets the remembered output and will not restore it.
- Two instances on one host: only the first binds the control port; the second runs with the
  feature off.
