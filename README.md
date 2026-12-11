# blemeshctl

`blemeshctl` controls legacy Telink BleMesh lights from the Linux command line.
It was built and verified against a Briloner Control-compatible light that
advertises as `BleMesh`.

It supports discovery, on, off, solid RGB colour, white light, and simple
animation scripts. It intentionally does not support provisioning, factory
reset, or OTA firmware updates. An [Android app](#android-app) with the same
controls and script language lives in `android/`.

## Install

Every install method needs a working BlueZ Bluetooth stack and adapter. Check
that Bluetooth is enabled before you start:

```bash
bluetoothctl show
```

### Standalone executable

Each tagged GitHub Release includes a standalone executable for 64-bit Linux.
It bundles Python and the required packages, so it does not need a Python
installation:

```bash
curl --fail --location \
  --output blemeshctl \
  https://github.com/topiautio/blemeshctl/releases/latest/download/blemeshctl-linux-x86_64
chmod +x blemeshctl
./blemeshctl --help
```

It is built and tested on Ubuntu 22.04 and should run on newer glibc-based
x86_64 systems.

### From source

Installing from source needs Python 3.10 or newer. Clone the repository first:

```bash
git clone https://github.com/topiautio/blemeshctl.git
cd blemeshctl
```

The recommended way to install is `pipx`. It isolates the Python dependencies
but puts `blemeshctl` on your normal `PATH`, so you don't need to activate a
virtual environment. Install `pipx` from your distribution; on Arch-based
systems such as CachyOS:

```bash
sudo pacman -S python-pipx
pipx ensurepath
```

Then install the CLI from the checkout:

```bash
pipx install --editable .
blemeshctl scan
```

Open a new shell if `blemeshctl` is not found right after `pipx ensurepath`.
After changing dependencies, run `pipx reinstall blemeshctl`.

To use a plain virtual environment instead:

```bash
python -m venv .venv
.venv/bin/pip install -e .
.venv/bin/blemeshctl scan
```

## Usage

`scan` lists nearby compatible lights with their Bluetooth MAC address,
advertised Telink mesh address, product ID, and raw status byte:

```bash
blemeshctl scan
blemeshctl scan --json
```

`rssi` is the signal strength in dBm; below about -85 dBm connections start to
fail. `--json` prints a JSON array of discovered lights (`[]` with exit status 1
when none are found). If a command fails or no light shows up, run
`blemeshctl doctor` (see [Troubleshooting](#troubleshooting)).

Control a light by its MAC address:

```bash
blemeshctl on --address A4:C1:38:93:1B:72
blemeshctl color 00ff00 --address A4:C1:38:93:1B:72
blemeshctl color '#00ff00' --brightness 65 --address A4:C1:38:93:1B:72
blemeshctl color --from-image sunset.png --address A4:C1:38:93:1B:72
blemeshctl white --address A4:C1:38:93:1B:72
blemeshctl off --address A4:C1:38:93:1B:72
```

`--from-image PATH` extracts a saturated dominant RGB colour using built-in
PNG, BMP, and PNM decoders (install Pillow via `pip install 'blemeshctl[images]'`,
or have `ffmpeg`/`magick` on `PATH`, for JPEG and WebP).
`--brightness` takes a value from 1 through 100. If exactly one compatible
light is advertising, `--address` may be omitted. The mesh address is read
from the light's current advertisement, so it doesn't need to be configured.

The default mesh credentials are `BleMesh` and `mesh123`, which the tested
Briloner-compatible light uses. Override them for another mesh:

```bash
blemeshctl on \
  --address A4:C1:38:93:1B:72 \
  --mesh-name MyMesh \
  --password MyPassword
```

### White light

`white` sends the white-LED command that
[telinkpp](https://github.com/vpaeder/telinkpp) documents from its analysis of
the Briloner Control app. It sets the red, green, and blue channels to zero and
turns on the white LEDs instead, so it is a different command from `color
ffffff`, which mixes white from the RGB LEDs:

```bash
blemeshctl white --address A4:C1:38:93:1B:72
blemeshctl white --brightness 60 --address A4:C1:38:93:1B:72
```

There is no colour temperature. telinkpp describes separate warm and cold white
channels, but on the tested strip, with someone watching it, the warm channel
gave no light. A warm-only command was ignored altogether, and the previous
colour stayed on. Lowering the cold channel only dimmed the same cool white.
`white` therefore drives the one white channel at full and leaves brightness to
`--brightness`. See [docs/state-readback.md](docs/state-readback.md) for the
observations.

### Retained connections

The first command has to wait for the light to advertise, connect, and
authenticate. After that, `blemeshctl` keeps the authenticated connection open
for 60 seconds after the last command. Another `on`, `off`, `color`, or `white`
command for the same address reuses it and resets the timer, so repeated
commands are fast:

```bash
blemeshctl color ff0000 --address A4:C1:38:93:1B:72
blemeshctl color 00ff00 --address A4:C1:38:93:1B:72
blemeshctl color 0000ff --address A4:C1:38:93:1B:72
```

The connection is held by a small per-user daemon behind a private Unix socket
under `$XDG_RUNTIME_DIR`. It exits on its own when idle. To inspect or close it
explicitly:

```bash
blemeshctl daemon status --address A4:C1:38:93:1B:72
blemeshctl daemon status --address A4:C1:38:93:1B:72 --json
blemeshctl daemon stop --address A4:C1:38:93:1B:72
```

`daemon status --json` prints a JSON object with `running`, `connected`,
`address`, `mesh_address`, `idle_timeout`, and `socket_path` (exiting 1 when no
daemon is running). `--keepalive-seconds` sets the idle time, up to one hour.
Use `--keepalive-seconds 0` to close the connection right after the command.

### Reading a light's state

`state` asks one light for its status and prints what it reports:

```bash
blemeshctl state --address A4:C1:38:93:1B:72
```

```text
A4:C1:38:93:1B:72 (mesh 0x0067): on, brightness 70, rgb #123456, white 0
```

It prints `off` for a light that is off, and `unknown` (exit status 1) when no
reply arrives within `--seconds` (5 by default). It never guesses from what was
sent. `white` is the level of the light's white channel.
`probe-state` is the diagnostic behind it: it prints every status notification
as raw and decrypted hex, and `--no-query` only listens.

Both commands send nothing that changes the light, and both need Linux. The
light never answers a standard notification subscription, so these two
commands talk to it over a raw Bluetooth LE socket instead of BlueZ's GATT
client. A light held by a keepalive daemon is not advertising, so stop the
daemon first:

```bash
blemeshctl daemon stop --address A4:C1:38:93:1B:72
```

See [docs/state-readback.md](docs/state-readback.md) for the protocol details
and the captures they are based on.

### Waiting for an unavailable light

By default, `on`, `off`, and `color` fail at once if the light is not
advertising or the initial Bluetooth connection fails. Add
`--wait-for-connection` together with `--address` to keep retrying instead;
press `Ctrl-C` to stop waiting. Scripts wait by default when given an
`--address`; use `--no-wait-for-connection` to make them fail fast.

If the link drops after a command was sent, that command is not retried,
because its outcome is unknown.

### Notification flashes

`flash` pulses a colour for shell notifications such as a finished build:

```bash
make; blemeshctl flash red
blemeshctl flash green --light desk --count 3 --duration 250ms
blemeshctl flash '#ff8800' --brightness 60 --no-restore --address A4:C1:38:93:1B:72
```

The colour accepts a name (`red`, `green`, `blue`, `yellow`, `orange`, `cyan`,
`magenta`, `purple`, `pink`, `white`) or six hex digits. Options:

- `--brightness N` — brightness 1–100 (default `100`)
- `--count N` — number of flashes (default `2`)
- `--duration DURATION` — length of each flash and gap, such as `250ms` or `0.4s` (default `0.4s`)
- `--state-timeout SECONDS` — how long to wait for the light's reported state (default `3`)
- `--no-restore` — skip reading the previous state and do not restore afterwards

For a single light when no keepalive daemon holds the connection, `flash` reads
the light's state first (the same mechanism as `state`) and restores the
previous state (`off`, RGB colour, or white) afterwards **only if the light
reported it**. If no reply arrives, a keepalive daemon holds the connection,
`--no-restore` is passed, or `--light` names a group, `flash` does not guess
and leaves the light on the flash colour. When no daemon was running beforehand,
`flash` closes its connection as soon as it finishes (`--keepalive-seconds 0` by
default) so repeated flashes and the phone app are not blocked.

### Shell completions

`blemeshctl completions` prints completion scripts for `bash`, `zsh`, and `fish`:

```bash
# bash (add to ~/.bashrc, or save under ~/.local/share/bash-completion/completions/blemeshctl)
source <(blemeshctl completions bash)

# zsh (add to ~/.zshrc, or save as _blemeshctl in a directory on $fpath)
source <(blemeshctl completions zsh)

# fish
blemeshctl completions fish > ~/.config/fish/completions/blemeshctl.fish
```

### Exit codes

`blemeshctl` uses stable exit codes (unchanged when `--json` is passed):

| Code | Meaning |
| --- | --- |
| `0` | Success. |
| `1` | Command ran cleanly, but the expected result was absent, incomplete, or failed a check: `scan` found no lights, `daemon status` found no running daemon, `state` received no reply (`unknown`), `probe-state` received no notifications, `doctor` failed a check, `timers cancel` targeted an already-finished timer, or a group command failed on one or more members. |
| `2` | Usage error, invalid argument or flag, invalid configuration or script, protocol/daemon error, or Bluetooth connection/command failure. |
| `130` | Interrupted with `Ctrl-C` (`SIGINT`). |

## Scripts

For animations or repeatable scenes, put light controls in a text file and run
it with `blemeshctl script`. The bundled
[red, green, blue example](examples/rgb-cycle.blemesh) and
[saturated rainbow example](examples/rainbow.blemesh) both loop until
interrupted with `Ctrl-C`:

```bash
blemeshctl script examples/rgb-cycle.blemesh --address A4:C1:38:93:1B:72
blemeshctl script examples/rainbow.blemesh --address A4:C1:38:93:1B:72
```

Mesh credentials, timeouts, and keepalive settings stay command-line options,
so script files are portable and contain no passwords.

Scripts are a small declarative format, not shell or Python. The whole file is
validated before the first command is sent. Blank lines and lines beginning
with `#` are ignored, and blocks are indented with spaces:

```text
on
loop:
  color ff0000
  wait 1s
  color 00ff00 65
  wait 250ms
  color 0000ff
  wait 1s
```

| Instruction | Effect |
| --- | --- |
| `on`, `off` | Turn the light on or off |
| `color RRGGBB [brightness]` | Set a solid colour (or `--from-image` on `color` CLI), optionally with brightness 1–100 |
| `white [brightness]` | Switch to the white LEDs, for example `white` or `white 60` |
| `wait duration` | Pause (also accepts `$var` or `random 200ms..1s`) |
| `wait until HH:MM` | Wait until the next local occurrence of `HH:MM` (supports midnight wraparound) |
| `fade ... over DURATION` | Interpolate RGB colour (`RRGGBB [B] to RRGGBB [B]`), `white [B] to B`, `brightness B`, or to `off` (minimum 200 ms per step, capped at 300 intervals) |
| `rainbow duration` | Sweep through the saturated colour wheel, holding each step for `duration` |
| `set NAME = EXPR` | Bind or update an integer/duration/colour variable (`$var`, `+`, `-`, `*`, `/`, `%`, `random`, `random A..B`) |
| `repeat N:` | Run the indented block `N` times (`N` may be `$var`, capped at 1,000,000) |
| `loop:` | Run the indented block forever |

Add `--max-runtime DURATION` to `blemeshctl script` to abort looping scripts
automatically after a wall-clock limit (checked before every step and used to cap
pending `wait` delays). Bundled gallery examples include
[candle flicker](examples/candle-flicker.blemesh),
[thunderstorm](examples/thunderstorm.blemesh),
[police lights](examples/police-lights.blemesh),
[breathing](examples/breathing.blemesh), and
[sunrise](examples/sunrise.blemesh).

A duration is a positive number of seconds, optionally ending in `ms`, `s`, or
`m`; for example `0.5`, `250ms`, `1s`, or `2m`.

Older scripts and saved scenes may give `white` a temperature such as
`white 4600K 60`. It must still be whole kelvin ending in `K`, but it is
ignored, because the tested light has no usable warm white channel.

`rainbow` steps through all 1,530 distinct fully saturated 8-bit RGB hues, from
red around the colour wheel and back to red, without white or pastels. One
`rainbow 100ms` sweep takes at least 153 seconds. The wait starts after each
command finishes, so the duration is a minimum dwell time, not a guaranteed
update rate.

Every action reuses the retained connection. If a `wait` is at least as long
as `--keepalive-seconds`, the next action reconnects; raise that option for
longer pauses.

## Light names and groups

Give lights short names instead of repeating MAC addresses, and group them
to control several lights at once:

```bash
blemeshctl alias add desk A4:C1:38:93:1B:72
blemeshctl alias add shelf 00:11:22:33:44:55
blemeshctl group add office desk shelf
blemeshctl alias list
blemeshctl group list

blemeshctl on --light desk
blemeshctl color ff8800 --brightness 40 --light office
blemeshctl script examples/rgb-cycle.blemesh --light office
```

`--light` accepts an alias, a group, or a MAC address and replaces
`--address`. You can't give both. Names use letters, digits, `_` and `-`.
Group members are MAC addresses or aliases; groups can't contain other
groups. Redefining an existing alias or group needs `--force`, and an alias
can't be removed while a group uses it.

Names are stored in `lights.json` under `$XDG_CONFIG_HOME/blemeshctl`
(default `~/.config/blemeshctl`). The directory is private (mode 0700) and
the file holds only names and MAC addresses. Mesh names and passwords stay
command-line options.

A group uses one Bluetooth connection, because some Bluetooth adapters drop
the first light when a second connection opens. Before the first command,
`blemeshctl` scans for the full `--scan-timeout` (20 seconds by default; lower
it to make group commands faster) to find each member's mesh address. It then
connects to one member, the gateway, and the mesh relays commands to the other
members by their mesh addresses. The gateway is a member that already has a
retained connection, or else the member with the strongest signal. The
"connected through" line names it, and `daemon status` and `daemon stop` take
that gateway's `--address`. If the gateway can't be connected, the next member
is tried; this happens only before anything has been sent. Each command, or each
script step, goes to every member before the next one, so the lights stay in
step. Unlike a single `--address`, a group doesn't wait for unavailable lights
unless you pass `--wait-for-connection`. If you do, it waits until every member
is advertising and one accepts a connection.

A member that isn't advertising during the scan can't be addressed: its error
is printed, it gets no commands, and the others carry on. Only the gateway
acknowledges writes, so the "sent to N lights ... via GATEWAY" line means the
commands reached the gateway's connection; relayed members are not individually
acknowledged, and none of this means a light was seen to change. If a write
through the gateway fails, its outcome is unknown and the connection is gone, so
the whole group stops. `blemeshctl` reports which lights got the failed step,
which didn't, and how many earlier steps everyone got. The command exits with
status 1 if any member failed or the group stopped. Relaying was checked on two
lights in the same mesh; members must be in radio range of each other.

## Scenes

A scene is a named, saved script in the same `.blemesh` syntax:

```bash
blemeshctl scene save evening --color ff8800 --brightness 40
blemeshctl scene save reading --white --brightness 60
blemeshctl scene save night --off
blemeshctl scene save party --from-file examples/rainbow.blemesh
blemeshctl scene apply evening --light office
blemeshctl scene list
blemeshctl scene show evening
blemeshctl scene delete night
```

`--on`, `--off`, `--color` and `--white` each save a one-line scene; use
`--from-file PATH` (or `-` for standard input) for anything longer. The text
is fully validated before it is saved. Saving over an existing scene needs
`--force`. Scenes are stored as `scenes/NAME.blemesh` in the same
configuration directory. `scene apply` runs a scene exactly like
`blemeshctl script`, on one light or a group. A light's current state can't
be read, so there is no way to save a scene from a light. A `color` or `white`
scene does not add an `on`; whether those commands power on a light that is off
has not been checked on a device, so add an `on` line with `--from-file` if
you need it.

## Timers and fades

Add `--in DURATION` to `on`, `off`, `color`, `white`, `script`, or `scene apply`
to send the command later:

```bash
blemeshctl off --light bedroom --in 30m
blemeshctl scene apply night --light room --in 1h30m
```

DURATION is a number with units such as `30s`, `20m`, `2h`, or `1h30m` (1 second
to 24 hours). The command is checked immediately, and a background process of
your login session waits until the time arrives. Nothing connects to the light
before then, and the connection is released shortly after the last step so your
phone app is not blocked. Timers do not survive a reboot or logout. A timer that
fires late, for example after the computer was asleep, still runs and notes how
late it was in its outcome.

`fade` dims a light gradually:

```bash
blemeshctl fade --color ff8800 --over 20m --light bedroom --in 1h
blemeshctl fade --white --from 60 --to 10 --over 15m --light bedroom
```

Lights cannot report their state, so you must tell `fade` which colour to dim
with `--color` or `--white`; it assumes the light is already on (no `on` is
sent). `--from` defaults to 100 and `--to` to `off`, which dims to brightness 1
and then turns the light off. A fade sends at most one step every 2 seconds.
During a fade the light stays connected between steps, which blocks other
devices such as the phone app. Between steps more than 2 minutes apart, the
connection is released and reopened for the next step.

Unattended runs do not stop at the first error: a step whose write fails is
skipped and the later steps are still sent, and a final `off` is retried up to
three times. The result is `done` only if every step was acknowledged, `partial`
if some steps failed, or `failed` if nothing was delivered. For a group, a step
that reached only some of the members counts as partial, and relayed members are
not individually acknowledged. None of this means a light was seen to change.

```bash
blemeshctl timers                # list scheduled, running, and finished timers
blemeshctl timers cancel ID      # stop one (or --all)
blemeshctl timers clear          # remove finished records
```

A cancelled fade leaves the light at its last brightness. Mesh names and
passwords are never written to timer records.

### Sunrise alarm

`blemeshctl sunrise` schedules a gradual wake-up light: a ramp from deep red
through orange to a warm white that ends at full brightness at the wake time.

```bash
blemeshctl sunrise --at 07:00 --light bedroom            # 30-minute ramp ending at 07:00
blemeshctl sunrise --at 06:45 --over 45m --address A4:C1:38:93:1B:72
blemeshctl sunrise --in 8h --over 20m --light bedroom    # ramp starts in 8 hours
```

`--at HH:MM` is the wake time (24-hour local time, the next occurrence), so the
ramp ends then and starts `--over` earlier (default 30m, from 1m to 6h). If you
schedule after the ramp should already have started, it is shortened to the time
that remains (at least 1 minute) and the output says so. `--in DURATION` instead
starts the ramp after that delay. The output prints the timer id and the wake
time, for example `Wake time: Sun 15 Nov 07:00`.

The ramp uses RGB colour commands only. A colour command turns a light that is
off on by itself, and the white LEDs are avoided because the tested strip has
no usable warm white. The end colour `ffb060` was
chosen on that strip, where the RGB white `ffd6aa` looked bluish; edit
`SUNRISE_KEYFRAMES` in `src/blemeshctl/timers.py` to change it. The light stays
on at full brightness afterwards. Brightness has only 100 levels, so very short
ramps show visible steps at the start; a 30-minute ramp sends about 250
commands.

It runs unattended in the background timer runner of your login session, so it
is lost on reboot or logout, and the computer must stay awake and in Bluetooth
range of the lights at the start time. List or cancel it with
`blemeshctl timers` and `blemeshctl timers cancel ID`. During the ramp the
runner holds the light's Bluetooth connection, so the phone app cannot control
that light until the ramp ends. `examples/sunrise.blemesh` is a 2-minute demo of
the same ramp that you can run with `blemeshctl script`.

### Circadian colour temperature

`blemeshctl circadian` computes a warm-to-daylight Kelvin curve and applies its
interpolated RGB colour (or switches to `--white-above KELVIN` white mode above a
daylight threshold):

```bash
blemeshctl circadian --dry-run --json
blemeshctl circadian --lat 60.17 --lon 24.94 --light bedroom --watch --interval 5m
blemeshctl circadian --at 21:30 --sunrise 06:30 --sunset 20:30 --address A4:C1:38:93:1B:72
```

### Desktop screen ambient sync

`blemeshctl ambient` samples the desktop screen and streams smoothed,
deadband-filtered colours over a persistent connection (`--mode dominant|average`,
`--interval >= 100ms`, `--smoothing`, `--min-change`, `--auto-brightness`):

```bash
blemeshctl ambient --light desk --interval 250ms --auto-brightness
```

Wayland sessions prefer `grim` (wlroots/Sway/Hyprland) or `spectacle` (KDE);
X11 sessions prefer `mss` (`pip install 'blemeshctl[ambient]'`), `ffmpeg`, or
ImageMagick `import`. Force a backend explicitly with `--backend`.

### Audio-reactive mode

`blemeshctl audio` captures live 16 kHz mono PCM from desktop playback (`monitor`)
or a microphone (`mic`) via `parec` or `pw-record`, splits bass (<250 Hz), mid,
and treble (>2 kHz) energy bands, and rate-limits BLE commands (`--interval`
minimum 80 ms, default 200 ms) while reporting effective Hz and send latency:

```bash
blemeshctl audio --light desk --mode bands --interval 200ms
blemeshctl audio --mode pulse --color ff8800 --source mic --duration 30s
```

### Local HTTP and MQTT bridge

`blemeshctl serve` exposes the retained-connection daemon over a local HTTP REST
API (`127.0.0.1:8765` by default) and/or an MQTT broker with optional Home
Assistant MQTT Light discovery (`--ha-discovery`):

```bash
blemeshctl serve                                          # HTTP on localhost (127.0.0.1:8765)
blemeshctl serve --host 0.0.0.0 --token "$BRIDGE_TOKEN"   # LAN access requires a bearer token
blemeshctl serve --mqtt-broker 127.0.0.1 --ha-discovery   # Home Assistant MQTT discovery
```

Security and state defaults:
- Binding HTTP to any non-loopback address without `--token` / `BLEMESHCTL_SERVE_TOKEN`
  is refused at startup; all token comparisons are constant-time.
- Mesh credentials (`--mesh-name`, `--password`) and tokens are never returned in
  HTTP JSON responses or MQTT discovery payloads.
- HTTP `/state` and MQTT `/state` publish **only** confirmed `0xDB` readback state
  (`optimistic: false` in Home Assistant discovery). Write acknowledgements are
  kept separate from physical state (`/ack`).

## Android app

The `android/` directory holds a native Android app that uses the same Telink
protocol, `.blemesh` script language, and safety limits as the CLI. The
interface is in Finnish and follows the system dark theme on Android 10 and
newer; **Asetukset** (the slider icon on the home screen) holds the mesh name
and password, can switch the dark theme to pure black for AMOLED screens, and
opens **Diagnostiikka** (see [Troubleshooting](#troubleshooting)).

The home screen, **Valot**, shows groups and lights as cards. On first start
the app scans for 8 seconds once Bluetooth is on and the app has the Bluetooth
permission, which a banner asks for while it is missing; the search icon scans
again. Each card has **Päälle** and **Pois** buttons that send at once, and
shows the connection and what this session sent last, with whether the write
was acknowledged. Neither says what the light is actually showing; for that,
use **Lue tila** on a light's screen (below). The app remembers the last light used and
connects to it ahead of time. That one connection moves to whichever light you
send to next, and the card shows **Yhdistetään…** while it does.

Tap a card to open the light's or group's own screen: **Päälle** and **Pois**,
**Väri** (a colour wheel) or **Valkoinen** (neutral white, the same white-LED
command as the CLI's `white`), brightness, scenes, and actions. A colour is
sent when you lift your finger from the wheel and the brightness when you
release the slider. The colour code next to the wheel can also be typed as six
hex digits such as `FF8800`: a complete code moves the wheel at once and is
sent when you press Done or stop typing for a moment. **Katkaise yhteys** in
the ⋮ menu closes the app's connections without changing the lights.

**Lue tila** on a light's screen asks the light for its status and shows what
it reports, with the time it asked, for example *Valo ilmoitti klo 14.32:
päällä · kirkkaus 70 · väri #123456*. If the light does not answer within 5
seconds, the screen says its state is unknown. The report is cleared when the
app next sends that light a command. Timers, the CLI, or another phone can
also change the light, so treat the report as true only at the time shown.
This uses the same status reply that `blemeshctl state` reads.

Tap **Nimeä valo…** on a light's screen to give it a name such as `Olohuone`.
Names start with a letter or digit and may contain A–Z, digits, spaces, `_` and
`-` (up to 32 characters, case-insensitive). A light and a group cannot share a
name.

Create a group with **Uusi ryhmä…** on the home screen and tick the lights you
have scanned or named; **Muokkaa ryhmää…** and **Poista ryhmä…** are on the
group's screen. Commands, scripts and scenes for a group run once for the whole
group: each command is written to every member before the next command or wait,
so members stay in step. A member that cannot be reached, or whose write is
interrupted, is reported at the bottom of the screen and receives no further
commands; the others continue. "Written" means Android received a GATT
acknowledgement, not that the light was seen to change.

A scene is a named `.blemesh` script. On a light's or group's screen, the
**Tallenna** chip after the scenes saves the current colour and brightness,
neutral white and brightness, on, off, or the editor's script; the editor's
**Tallenna kohtauksena…** saves its script too. The script is validated before
it is saved. Tap a scene to apply it; long-press it to rename, delete, or open
it in the editor.

Names, groups and scenes are stored only in the app's private storage, are
excluded from backups, and never contain the mesh name or password. All group
members must use the app's mesh credentials, and Android supports only a
limited number of simultaneous connections (typically about seven lights).
The CLI and the app keep separate name and scene stores. The app opens one
connection per member; that worked on a phone with two lights, whereas the CLI
relays through one connection.

**Automaatiot**, at the bottom of the home screen, holds the automations, the
timers and the scripts. **Oma skripti** opens the script editor with your own
script, and the two bundled examples and **Avaa tiedosto…** (a text file of up
to 262,144 characters) open in it too; the editor asks before replacing a
script of your own. Choose a light or group and tap **Aja skripti**: the whole
script is validated before the first command is sent. A running script or scene
is shown at the bottom of every screen with **Pysäytä**. It keeps running while
you move between screens and stops when you close the app's last screen;
scripts are not kept running in the background, so use a timer or an
automation for that.

The editor opens on **Lohkot**, where a script is built from blocks instead of
typed. **Lisää toiminto** lists the blocks (Päälle, Pois, Väri, Valkoinen,
Odota, Toista, Toista ikuisesti, Sateenkaari and Muistiinpano), each with a line
on what it does. Tap a value such as a colour, brightness, duration or repeat
count to change it. Drag a block by its handle, or use its ⋮ menu to add a
block below it or to move, copy or delete it; **Kumoa** undoes any change. What
would stop the script from running, such as a repeat with nothing inside, is
shown in Finnish on the block. **Teksti** shows the same `.blemesh` text, with a
row of buttons that insert a ready-made line below the cursor, **Ohje** for the
syntax, and the failing line selected after an error. Blocks are read from and
written back to that text, so the script language is unchanged, but blank lines
and the ignored kelvin value of `white 4600K` do not survive a round trip
through **Lohkot**.

**Uusi automaatio** in Automaatiot runs an action at a time of day, once or on
chosen weekdays: **Kerran**, **Joka päivä**, **Arkisin**, **Viikonloppuisin**,
or any days ticked under **Toista**. For example, a warm colour on weekdays at
19:00, or a sunrise every morning. The actions are **Päälle**, **Pois**,
**Väri** or **Valkoinen** at a chosen brightness, a saved **Kohtaus**,
**Himmennys** and **Auringonnousu** (both below). Each automation is a card
with its time, action, days, target and next run, and a switch that turns it
on or off; tap the card to edit or delete it. An automation set to **Kerran**
turns itself off after it has run.

Automations are kept in the app's private storage and survive a restart. One
alarm wakes the app for the next run, and it is set again after a restart, an
app update, or a change of clock or time zone. When the time comes, the run is
an ordinary timer in the background service described below, so it appears
among the timers; it posts a result notification only if it did not finish
cleanly, for example when a light could not be reached. A scene or group
deleted since the automation was saved is reported in a notification instead.

Automations need exact alarms, **Herätykset ja muistutukset** in Android's
settings. Android 12 and newer let you refuse them, and on Android 14 and newer
a new install has them off until you allow them; Automaatiot and the form then
show a note with a button to the setting. Without exact alarms Android may run
an automation late, or refuse to start it while the app is closed; the app then
posts a notification. A run more than an hour late is skipped. Force-stopping
the app cancels its alarm until the app is opened again; a run less than an hour
late is then made at once.

**Uusi ajastin** in Automaatiot, or **Ajasta…** on a light's or group's screen,
opens the same form with **Viiveen jälkeen** chosen: the action runs once after
a delay, and **Kellonaikana** turns the form into a new automation. A timer has
the same actions as an automation except **Auringonnousu**, which ends at a time
of day. **Väri** and **Valkoinen** switch the light on first, like a saved
scene. **Himmennys** is a brightness fade that ends with the light switched off,
or at a chosen percentage. Pick a delay of 15 or 30 minutes, 1 or 2 hours, or
choose **Muu…** and enter it as `30s`, `20m`, `2h` or `1h30m` (1 second to 24
hours); a fade's length is picked the same way. A fade needs a colour source
because lights cannot report their current state: a colour picked with the
wheel, or the white LEDs. The generated fade matches the CLI's `fade`, step for
step.

**Auringonnousu** is a wake-up ramp like the CLI's `sunrise`, saved as an
automation: its time is the wake time, and the ramp of 15, 30 (the default), 45
or 60 minutes, or 1 minute to 6 hours with **Muu…**, starts that much earlier.
If the ramp starts late, for example because the automation was saved during
it, it is shortened to end at the wake time; with under a minute left it is
skipped. The light stays on afterwards at the warm RGB colour `ffb060`. The
program matches the CLI's `sunrise` exactly (checked against shared test
vectors). Keep a backup alarm: the app cannot see whether the light really
came on.

Automaatiot shows each timer, and each automation's run, as a card with its
state (odottaa, käynnissä, valmis, osittain, epäonnistui or peruttu), its
progress while it runs, and **Peruuta** while it is active; **Tyhjennä
valmiit** removes the finished ones.
Timers run in a foreground service, so they continue with the app closed and
the screen off. The ongoing notification shows the number of active timers and
a **Peruuta kaikki** action; each finished timer posts a result notification,
including the first error when something failed. Tapping a notification opens
Automaatiot. Like the CLI, an unattended run skips a failed step and still
tries the later ones, and retries the final `off` up to three times. A result
of done means the lights accepted the writes; the app does not confirm the
physical state.

Timers, including an automation's run once it has started, are kept in memory
only: they are lost if the phone restarts or the app is force-stopped. A light
accepts one Bluetooth connection at a time, so while a timer targets a light the
app releases its own connection to it, does not reconnect until the timer has
finished, and marks the light's card as in use by a timer. Commands sent by hand
to that light in the meantime may interfere with the timer. Timers were checked
with the screen off and with the phone forced into deep idle while on USB power;
a long wait on battery, where the CPU can truly suspend, may fire late.
Automations, and the colour and white actions, are so far covered only by unit
tests, not by a run on a phone.

### Quick-settings tile and home-screen widget

The **BleMesh-valo** tile in Android's quick settings toggles one light without
opening the app. A tap asks the light for its state, sends the opposite (`Pois`
if it reported on, otherwise `Päälle`), and asks again. If the light does not
report its state, nothing is sent and the tile says the state is unknown. The
tile is drawn as on only when the light itself reported on after the tap. Its
subtitle tells what happened and when, for example *Pois, luettu klo 20.09*.
Anything may have changed the light since then.
The tile uses the light chosen under **Pika-asetusruutu** in **Asetukset**, or
the last light the app used; a long press on the tile opens Asetukset.

The **BleMesh-valo** widget has **Päälle** and **Pois** buttons for a light or a
group, and optionally a third button for a saved scene. Its settings open when
it is added, or with a tap on its title. Only scenes that end by themselves can
be chosen. The widget says whether the light acknowledged the last command,
for example *Päälle kuitattu klo 20.15*, never what the light shows.

Both run the command in a short foreground service, with a notification while
it runs. They use the same connection as the app, so an open app connection to
the light is reused. Without an open app screen, the connection is closed as
soon as the command ends, freeing the light for other devices. A light or group
held by a timer is left alone. A failure, an unknown state, or a refusal posts
a notification. Bluetooth must be on and the app must have the Bluetooth
permission.

If Bluetooth is off, the tile or widget sends nothing and says *Bluetooth on
pois tai lupa puuttuu*. GrapheneOS can turn Bluetooth off by itself after a
while with nothing connected (its Bluetooth timeout setting), so this message
may appear after an idle period; turn Bluetooth on and tap again.

The tile and widget were tested on a Pixel 9a with GrapheneOS (Android 17, API
37): tile taps toggled a light both ways and the tile redrew from the light's
report, the widget's Päälle and Pois were acknowledged and changed the light,
and a press with Bluetooth off sent nothing. On that phone Android allowed the
foreground service from both a tile tap and a widget button. Other Android
versions are covered only by the unit tests; the tile falls back to a brief
invisible activity if a version refuses the service.

The app needs Android 8.0 or newer with Bluetooth LE. Android 12 and newer ask
for the Nearby devices permission; older versions ask for location instead,
which Android requires for Bluetooth scanning. Timers add the foreground-service
permissions (`FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_CONNECTED_DEVICE`),
`POST_NOTIFICATIONS` on Android 13 and newer for the timer notifications (timers
still run if you decline), and `WAKE_LOCK`, which keeps the CPU awake only while
a timer is sending commands and for a few seconds after an automation's alarm.
Automations add `SCHEDULE_EXACT_ALARM` (see above) and `RECEIVE_BOOT_COMPLETED`,
which sets their alarm again after a restart.

The light screen also provides **Väri kuvasta…** (pick a photo or take a picture
to extract its dominant colour), **Päivänvalo** (apply the current circadian
colour temperature), and **Ääniohjaus…** (`RECORD_AUDIO`, requested only after
showing an in-app privacy notice; microphone audio is analysed solely in RAM to
drive colour/brightness bands and is never recorded, saved, or uploaded).

External automation intents (Tasker broadcasts such as
`io.github.topiautio.blemeshctl.action.TURN_ON` and NFC/deep-link URIs such as
`blemeshctl://color?target=Tyopoyta&color=ff8800&brightness=80&token=…`) are
disabled by default. Turn on **Ulkoiset komennot (Tasker / NFC)** in
**Asetukset**, copy the generated secret token, and include it as extra `token`
or query parameter `token`; mesh credentials are never accepted or exposed by
external intents.

Signed APKs are attached to GitHub Releases whose tags start with `android-v`,
for example `android-v0.5.0`. These releases are not marked as latest, so the
Linux download link above keeps pointing at the CLI. Download the APK on the
phone from the repository's Releases page and open it.

Android only updates an installed app with a build signed by the same key. If
a build signed with a different key is installed, such as a local debug build,
uninstall it first. That also clears its remembered lights, names, groups,
scenes, mesh credentials, and script.

## Troubleshooting

`doctor` checks, in order, everything a command needs and stops at the first
problem with a fix for it:

```bash
blemeshctl doctor
blemeshctl doctor --address A4:C1:38:93:1B:72
blemeshctl doctor --light desk --mesh-name MyMesh --password MyPassword
```

```text
ok    BlueZ is running
ok    Bluetooth adapter hci0 (14:13:33:84:36:F8) is on
ok    A4:C1:38:93:1B:72 (mesh 0x0067, RSSI -52 dBm) is advertising
ok    Logged in to A4:C1:38:93:1B:72 with mesh name 'BleMesh'; nothing was sent to the light
No problems found.
```

The login check connects, authenticates, and disconnects; it sends nothing that
changes the light. `doctor` exits with status 1 if a check failed. It takes the
same `--mesh-name` and `--password` as the other commands and never prints the
password. `--timeout` sets the scan time (8 seconds by default).

| Message | Cause and fix |
| --- | --- |
| `blemeshctl needs Linux and BlueZ` | The CLI only works with BlueZ on Linux. |
| `Could not ask the D-Bus system bus about BlueZ` | D-Bus is not running or not reachable from this session. Check `systemctl status dbus`. |
| `BlueZ (bluetoothd) is not running` | Install BlueZ and start it: `sudo systemctl enable --now bluetooth`. |
| `No Bluetooth adapter was found` | Plug in or enable an adapter, and check that the kernel found it: `dmesg \| grep -i bluetooth`. If a hardware switch or airplane mode blocks Bluetooth, the fix says so. |
| `Bluetooth adapter hci0 is off` | `bluetoothctl power on`, or `rfkill unblock bluetooth` when rfkill blocks it. A hardware block needs the switch or airplane mode turned off. |
| `Scanning failed: ...` | Another program may be scanning, or BlueZ is stuck. Retry, or `sudo systemctl restart bluetooth`. |
| `No compatible light was advertising` or `ADDRESS was not advertising` | The light has no power, is out of range, or another device is connected to it. A connected light stops advertising, so close the phone app and other controllers. Other compatible lights that were seen are listed. |
| `... is advertising, but the signal is weak` (`warn`) | Below -85 dBm. Move the computer or adapter closer. The login is still tried. |
| `Found N compatible lights` then `skip  Login` | Several lights are visible. Pass `--address` to check one. |
| `A keepalive daemon is connected ...` then `skip` | The daemon already holds a logged-in connection, so the light is not advertising. Run `blemeshctl daemon stop --address ...` to check from scratch. |
| `ADDRESS rejected the mesh name or password` | The light answered the login with `0e`, its refusal. Check `--mesh-name` and `--password`; the defaults are `BleMesh` and `mesh123`. |
| `... answered the login with something unexpected` | The reply was neither a login nor a refusal. Retry; the light may not use this protocol. |
| `Could not connect to ADDRESS` | The connection itself failed. Make sure no other device is connected and retry; `bluetoothctl remove ADDRESS` clears a stale BlueZ entry. |

The refusal byte `0e` was captured from the tested light, for both a wrong
password and a wrong mesh name. Commands report the same `rejected the mesh name
or password` error.

On Android, **Diagnostiikka** in **Asetukset** shows the same facts for the
app: whether the phone has a Bluetooth adapter, the permission, and Bluetooth
switched on; each known light's connection, its signal strength in the latest
scan (marked weak below -85 dBm) and mesh address; what was last sent and what
the light last reported; and the latest error with its time. **Skannaa**
updates the signal strengths and sends nothing to the lights. A connected light
does not advertise, so its signal is from the scan before it connected.
**Kopioi raportti** copies the report for a bug report. It never contains the
mesh name or password.

## How it works

This is a legacy proprietary Telink mesh protocol, not Bluetooth SIG Mesh. The
light does not need Bluetooth pairing, but it does require an
application-level AES challenge/response login. `blemeshctl` performs that
login when it connects, derives a session key, and sends encrypted vendor
commands to the mesh address the light advertises.

The command encryption is implemented in Python, and again in Kotlin for the
Android app. Both are tested against the same known output vector from
Telink's native library, and neither needs the vendor's APK or Android shared
library at runtime. Status replies are decrypted and parsed by both, tested
against the same captures from a real light.

## Safety notes

- `BleMesh` is a generic device name. Use `scan`, check the MAC address and
  signal level, and pass `--address` whenever more than one light may be
  nearby. This matters most for endless script animations.
- The advertised status byte is reported verbatim. Treat it as a diagnostic
  hint, not a reliable readback of colour or power state; use `state` for that.
- Provisioning and firmware-update workflows are untested and deliberately not
  implemented.

## Development

### Tests

```bash
python -m unittest discover -s tests -v
```

The unit tests cover advertisement parsing, authentication key derivation,
the command-frame layout, the Telink command-encryption test vector, script
parsing and execution, retained GATT sessions, and the daemon's socket and
idle-timeout lifecycle, and each `doctor` check with faked BlueZ, scan, and login
results. They need no Bluetooth hardware.

### Standalone executable

Build and smoke-test the same one-file executable that GitHub Actions
produces:

```bash
.venv/bin/pip install -e '.[standalone]'
.venv/bin/python -m PyInstaller --clean --noconfirm blemeshctl.spec
scripts/smoke-standalone.sh dist/blemeshctl
```

### Android app

Building needs JDK 17 or newer and Android SDK platform 37
(`platforms;android-37.0`):

```bash
cd android
./gradlew testDebugUnitTest lintDebug assembleDebug
```

The debug APK is written to `android/app/build/outputs/apk/debug/`. The unit
tests reuse the Python protocol test vectors and parse the scripts in
`examples/`.

### Releases

See [RELEASING.md](RELEASING.md) for publishing the Linux executable and the
signed Android APK, including the one-time signing-key setup.
