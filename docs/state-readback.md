# Reading back light state (issue #21)

The tested Briloner-compatible light reports its power, brightness, and colour
when asked. `blemeshctl state` shows that report, verified on the light, and
the Android app's **Lue tila** button does the same, also verified on a
phone. Both show the state as unknown when no reply arrives. They never infer
state from the commands they sent.

## Protocol

The transport matches two open-source Telink implementations,
[telinkpp](https://github.com/vpaeder/telinkpp) and
[python-dimond](https://github.com/google/python-dimond). It is confirmed on
the tested light:

| Item | Value |
| --- | --- |
| Status characteristic | `00010203-0405-0607-0809-0a0b0c0d1911` |
| Enabling reports | write `0x01` to the characteristic value |
| Status query | opcode `0xDA`, parameters `10`, sent to the light's own mesh address |
| Status reply | opcode `0xDB` |
| Online-status report | opcode `0xDC`, sent unprompted after reports are enabled |

**Do not write the notification descriptor (0x2902).** The light never answers
that ATT write request, so the link stalls and drops. BlueZ always writes it
when subscribing, and Bleak's `start_notify` fails with "Unlikely Error"
followed by a disconnect. The light pushes notifications anyway once `0x01`
is written to the value:

- On Linux, `blemeshctl` speaks ATT itself over an LE L2CAP socket on the
  fixed channel (CID 4), as bluepy does, for `state` and `probe-state` only
  (`src/blemeshctl/att.py`). `bind` and `connect` go through libc, because
  many Python builds, including python.org and uv builds, lack Bluetooth
  socket support.
- On Android, `setCharacteristicNotification` registers locally without
  writing the descriptor, followed by the same `0x01` value write. That is
  enough: on a Pixel 9a (Android 17), the app read the light's reports.

Notifications are decrypted with one AES keystream block. Its counter is
`0x00`, the first three little-endian MAC bytes, then packet bytes 0-4. Bytes
7 onward are XORed with it, and bytes 0-6 stay in clear text.

### `0xDB` status reply

Decrypted, a reply looks like `seq(3) source(2) mic(2) db 11 02` followed by
ten parameter bytes. `source` is the replying light's mesh address.

| Byte | Meaning |
| --- | --- |
| 10 | brightness 1-100; `0` while off (all colour bytes are then `0` too) |
| 11-13 | red, green, blue |
| 14 | unknown; `ff` only after a payload with bytes 4 and 6 both `ff`, otherwise `0` |
| 15 | white: followed the cold white channel |
| 16-19 | unknown; always `0` so far |

### `0xDC` online-status report

The first entry was `mesh-address(1) varying(1) brightness(1) flags(1)`.
`flags` was `0x40` while on and `0x41` while off, and brightness kept its last
value while off. A second entry (`db 00 64 40`) never changed. The tools do
not use this report.

## Capture log

On 2026-12-04, one light (mesh `0x0067`, product `0x0004`) was captured with
the raw-ATT probe after each command below. Every `0xDB` reply follows the
command, and the light was returned to its original state at the end. Nobody
watched the light during the run, so these are protocol observations, not
visual confirmations.

| Command sent | `0xDB` bytes 10-15 | `0xDC` brightness, flags |
| --- | --- | --- |
| (initial state) | `64 00 01 ff 00 00` | `64 40` |
| `off` | `00 00 00 00 00 00` | `64 41`, then `1e 41` |
| `color ff0000 --brightness 100` | `64 ff 00 00 00 00` | `64 40` |
| `color 123456 --brightness 70` | `46 12 34 56 00 00` | `46 40` |
| `color ff0000 --brightness 30` | `1e ff 00 00 00 00` | `1e 40` |
| `on` (after `off`) | `1e ff 00 00 00 00` | `1e 40` |
| `white --temperature 2700 --brightness 100` | `64 ff 00 00 00 00` | `64 40` |
| `white --temperature 6500 --brightness 50` | `32 00 00 00 00 ff` | `32 40` |
| `white --temperature 4600 --brightness 80` | `50 00 00 00 00 ff` | `50 40` |
| `color 0001ff --brightness 100` (restore) | `64 00 01 ff 00 00` | `64 40` |

After `white --temperature 2700`, which sends warm `ff` and cold `00`, the
reply kept the previous red colour and changed only the brightness. The
observed run below settles what that means.

### Warm white, observed (2026-12-04)

The same light was tested again with the user watching it. Each command was
sent with `--keepalive-seconds 0`, and `state` or `probe-state` read the reply
afterwards. Raw payloads are the `0xF1` parameters, sent exactly as listed (the
two marked † were 9 bytes long by mistake).

| Command or raw `0xF1` payload | Reply | User saw |
| --- | --- | --- |
| `color 00ff00 --brightness 100` | rgb `00ff00`, white 0 | green |
| `white --temperature 2700 --brightness 100` (`64 00 00 00 ff 00 00 00`) | unchanged: rgb `00ff00`, white 0 | still green |
| `white --temperature 3500 --brightness 100` (`64 00 00 00 ff 6b 00 00`) | rgb `000000`, white `6b` | dim cool white |
| `white --temperature 6500 --brightness 100` (`64 00 00 00 00 ff 00 00`) | rgb `000000`, white `ff` | brighter, same tint |
| `color 00ff00`, then `64 00 00 00 00 00 00 ff 00` † | unchanged: rgb `00ff00` | still green |
| `64 00 00 00 00 00 00 00 ff` † | unchanged: rgb `00ff00` | not checked on its own |
| `64 00 00 00 00 00 ff 00` | bytes 10-15 `64 00 00 00 00 00` | dark |
| `64 00 00 00 ff 00 ff 00` | bytes 10-15 `64 00 00 00 ff 00` | dark |
| `64 00 ff 00 00 ff ff 00` | bytes 10-15 `64 00 ff 00 00 ff` | green only |
| `color 0001ff --brightness 100` (restore) | rgb `0001ff`, white 0 | not asked |

Findings:

- **The light ignores a `0xF1` command whose RGB and cold bytes are all zero**
  unless byte 6 is non-zero. `white --temperature 2700` is that payload, so it
  silently does nothing: the previous colour stays on.
- **Byte 4 (warm) produces no light.** At 3500 K, warm `ff` with cold `6b`
  showed a dim cool white; at 6500 K, warm `00` with cold `ff` showed the same
  tint, only brighter. With byte 6 set, warm `ff` alone left the light dark.
  Byte 6 does not blank the output on its own, because green with byte 6 set
  still showed. Either this strip has no warm LEDs, or they are driven by a
  command other than `0xF1`.
- **Temperature only scales the one white channel.** Below 4600 K,
  `white_channels` lowered the cold byte, which looked dimmer, not warmer.
  Between 4600 K and 6500 K only the warm byte changes, so nothing visible
  should change; that range was not watched.
- **RGB wins over white.** Green with cold `ff` showed plain green.
- Reply byte 14 was `ff` only after the payload with bytes 4 and 6 both `ff`.
  It stayed `0` otherwise, including the 4600 K capture whose byte 4 was `ff`.
  Its meaning is unknown.

On the same day, the Android app (a debug build installed alongside the
release app) read the light from a Pixel 9a. Over its own connection, it
showed `päällä · kirkkaus 100 · väri #0001ff`. After **Pois**, the report was
cleared and the next read showed `pois päältä`. After **Päälle**, it showed
the original state again. The user confirmed the light looked blue at full
brightness, matching what `#0001ff` at brightness 100 should show.

The captures above are test vectors in `tests/test_protocol.py` and the
Android `TelinkProtocolTest.kt`.

## Reproducing

```bash
blemeshctl daemon stop --address AA:BB:CC:DD:EE:FF
blemeshctl state --address AA:BB:CC:DD:EE:FF
blemeshctl probe-state --address AA:BB:CC:DD:EE:FF --seconds 5
```

Send each test command with `--keepalive-seconds 0` and then run `daemon
stop`. Otherwise the keepalive daemon keeps the light connected, and it stops
advertising.
