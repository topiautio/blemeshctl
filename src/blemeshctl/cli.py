"""Command-line interface for ``blemeshctl``."""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
import time
from collections.abc import Awaitable, Callable, Sequence
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, NoReturn

from . import ambient, audio, bridge, circadian, completions, config, doctor, imaging, mqtt, timers
from .ambient import AmbientError
from .audio import AudioError
from .bridge import BridgeError, BridgeOptions, MeshBridge
from .circadian import CircadianError
from .imaging import ImageError
from .mqtt import MqttError
from .client import (
    BROADCAST_MESH_ADDRESS,
    DEFAULT_CONNECTION_SCAN_TIMEOUT,
    BleMeshError,
    CapturedNotification,
    InitialConnectionError,
    StatusCapture,
    StatusReadError,
    capture_status,
    discover_lights,
)
from .config import ConfigError, ResolvedLight
from .daemon import MAX_IDLE_TIMEOUT, DaemonError, request_daemon, socket_path_for_address
from .protocol import (
    COMMAND_ON_OFF,
    COMMAND_RGB,
    COMMAND_WHITE,
    DEFAULT_MESH_NAME,
    DEFAULT_PASSWORD,
    NAMED_COLORS,
    LightStatus,
    TelinkProtocolError,
    describe_notification,
    off_parameters,
    on_parameters,
    parse_color,
    parse_rgb,
    rgb_parameters,
    white_parameters,
)
from .script import (
    Delay,
    LightCommand,
    ScriptError,
    ScriptStep,
    execute_script,
    load_script,
    parse_duration,
    parse_script,
)

EXIT_OK = 0
EXIT_FAILURE = 1
EXIT_ERROR = 2
EXIT_INTERRUPTED = 130
GROUP_FAILURE_EXIT_CODE = EXIT_FAILURE
DEFAULT_FLASH_COUNT = 2
DEFAULT_FLASH_DURATION = 0.4
DEFAULT_FLASH_STATE_TIMEOUT = 3.0

# Sends one command: opcode, parameters, description, and whether to report it.
CommandDispatcher = Callable[[int, bytes, str, bool], Awaitable[None]]


class _WaitForConnectionAction(argparse.BooleanOptionalAction):
    """Record that the user chose --[no-]wait-for-connection explicitly."""

    def __call__(
        self,
        parser: argparse.ArgumentParser,
        namespace: argparse.Namespace,
        values: Any,
        option_string: str | None = None,
    ) -> None:
        super().__call__(parser, namespace, values, option_string)
        namespace.wait_for_connection_explicit = True


def _add_connection_options(
    parser: argparse.ArgumentParser,
    *,
    wait_for_connection_default: bool = False,
    keepalive_default: float | None = 60.0,
) -> None:
    target = parser.add_mutually_exclusive_group()
    target.add_argument("--address", help="Bluetooth MAC address; required when multiple lights are visible")
    target.add_argument(
        "--light",
        metavar="NAME",
        help="alias, group, or MAC address (see 'alias' and 'group'); a group sends to every member",
    )
    parser.add_argument("--mesh-name", default=DEFAULT_MESH_NAME, help=f"mesh name (default: {DEFAULT_MESH_NAME})")
    parser.add_argument("--password", default=DEFAULT_PASSWORD, help="mesh password")
    parser.add_argument(
        "--scan-timeout",
        type=float,
        default=DEFAULT_CONNECTION_SCAN_TIMEOUT,
        help="maximum advertising scan time in seconds; a group always scans for this long to find its members",
    )
    parser.add_argument("--connect-timeout", type=float, default=20.0, help="GATT connection timeout in seconds")
    parser.add_argument(
        "--wait-for-connection",
        action=_WaitForConnectionAction,
        default=wait_for_connection_default,
        help=(
            "retry a known --address's discovery and initial connection (Ctrl-C stops waiting); "
            "groups wait only when this is given explicitly, and then one unavailable member holds back every step"
        ),
    )
    parser.set_defaults(wait_for_connection_explicit=False)
    keepalive_help = (
        "keep the authenticated Bluetooth connection open after the command (default: 60)"
        if keepalive_default is not None
        else "keep the authenticated Bluetooth connection open after the command (default: 0, or keep an existing daemon)"
    )
    parser.add_argument(
        "--keepalive-seconds",
        type=float,
        default=keepalive_default,
        help=keepalive_help,
    )


def _flash_duration(value: str) -> float:
    """Parse a positive flash phase duration such as ``250ms`` or ``0.4s``."""

    try:
        return parse_duration(value)
    except ScriptError as exc:
        raise argparse.ArgumentTypeError(str(exc)) from None


def _fade_target(value: str) -> int | None:
    """Parse ``--to``: a brightness from 1 through 100, or ``off`` (returned as None)."""

    if value.lower() == "off":
        return None
    try:
        return int(value)
    except ValueError:
        raise argparse.ArgumentTypeError("--to must be a brightness from 1 through 100, or 'off'") from None


def _add_delay_option(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "--in",
        dest="delay_seconds",
        type=timers.duration_argument,
        metavar="DURATION",
        help=(
            "do it later, such as 30s, 20m, 2h, or 1h30m (1s to 24h): a background process of this login "
            "session waits, then sends it; nothing connects before then. List or cancel with 'timers'"
        ),
    )


_CONFIG_LOCATION = "$XDG_CONFIG_HOME/blemeshctl (default ~/.config/blemeshctl)"


def _add_alias_parser(subcommands: argparse._SubParsersAction) -> None:
    alias = subcommands.add_parser(
        "alias",
        help="name lights by MAC address",
        description=(
            "Name lights so --light NAME can replace --address. Stored without mesh credentials in "
            f"lights.json under {_CONFIG_LOCATION}."
        ),
    )
    actions = alias.add_subparsers(dest="alias_action", required=True)
    add = actions.add_parser("add", help="define an alias", description="Define an alias for a MAC address.")
    add.add_argument("name", help="letters, digits, '_' or '-', starting with a letter or digit")
    add.add_argument("mac", help="Bluetooth MAC address such as A4:C1:38:93:1B:72")
    add.add_argument("--force", action="store_true", help="replace the address of an existing alias")
    remove = actions.add_parser(
        "remove", help="remove an alias", description="Remove an alias that no group refers to."
    )
    remove.add_argument("name")
    actions.add_parser("list", help="list aliases")


def _add_group_parser(subcommands: argparse._SubParsersAction) -> None:
    group = subcommands.add_parser(
        "group",
        help="name a set of lights",
        description=(
            "Name a set of lights so --light NAME sends every command to each member. A group "
            "connects to one advertising member and relays to the others by their advertised mesh "
            f"addresses. Stored in lights.json under {_CONFIG_LOCATION}."
        ),
    )
    actions = group.add_subparsers(dest="group_action", required=True)
    add = actions.add_parser(
        "add",
        help="define a group",
        description=(
            "Define a group of MAC addresses and aliases. Groups cannot contain other groups. "
            "Adding an existing group is an error unless --force replaces its members."
        ),
    )
    add.add_argument("name", help="letters, digits, '_' or '-', starting with a letter or digit")
    add.add_argument("members", nargs="+", metavar="MEMBER", help="MAC address or alias")
    add.add_argument("--force", action="store_true", help="replace the members of an existing group")
    remove = actions.add_parser("remove", help="remove a group (its aliases are kept)")
    remove.add_argument("name")
    actions.add_parser("list", help="list groups")


def _add_scene_parser(subcommands: argparse._SubParsersAction) -> None:
    scene = subcommands.add_parser(
        "scene",
        help="save and apply named scenes",
        description=(
            "A scene is a small light-control script saved as scenes/NAME.blemesh under "
            f"{_CONFIG_LOCATION}. It uses the same syntax as 'blemeshctl script'."
        ),
    )
    actions = scene.add_subparsers(dest="scene_action", required=True)

    save = actions.add_parser(
        "save",
        help="save a scene",
        description=(
            "Save a one-instruction scene from --on, --off, --color, or --white, or any script with "
            "--from-file. The text is validated before it is saved. The current state of a light "
            "cannot be read, so a scene cannot be captured from a light."
        ),
    )
    save.add_argument("name", help="letters, digits, '_' or '-', starting with a letter or digit")
    content = save.add_mutually_exclusive_group(required=True)
    content.add_argument("--on", action="store_true", help="turn the light on")
    content.add_argument("--off", action="store_true", help="turn the light off")
    content.add_argument("--color", metavar="RGB", help="solid RGB colour such as 00ff00")
    content.add_argument("--white", action="store_true", help="the white LEDs")
    content.add_argument(
        "--from-file", metavar="PATH", help="script file to validate and save, or '-' for standard input"
    )
    save.add_argument("--brightness", type=int, help="brightness from 1 through 100 for --color or --white")
    save.add_argument("--force", action="store_true", help="replace an existing scene")

    apply = actions.add_parser(
        "apply",
        help="run a saved scene",
        description="Run a saved scene like 'blemeshctl script', on one light or every member of a group.",
    )
    apply.add_argument("name")
    _add_connection_options(apply, wait_for_connection_default=True)
    _add_delay_option(apply)

    actions.add_parser("list", help="list saved scenes")
    show = actions.add_parser("show", help="print a scene's script text")
    show.add_argument("name")
    delete = actions.add_parser("delete", help="delete a saved scene")
    delete.add_argument("name")


def _add_status_options(parser: argparse.ArgumentParser, *, default_seconds: float, seconds_help: str) -> None:
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--address", help="Bluetooth MAC address of the light")
    target.add_argument("--light", metavar="NAME", help="alias or MAC address of one light")
    parser.add_argument("--mesh-name", default=DEFAULT_MESH_NAME, help=f"mesh name (default: {DEFAULT_MESH_NAME})")
    parser.add_argument("--password", default=DEFAULT_PASSWORD, help="mesh password")
    parser.add_argument(
        "--scan-timeout",
        type=float,
        default=DEFAULT_CONNECTION_SCAN_TIMEOUT,
        help="maximum advertising scan time in seconds",
    )
    parser.add_argument("--connect-timeout", type=float, default=20.0, help="connection timeout in seconds")
    parser.add_argument("--seconds", type=float, default=default_seconds, help=seconds_help)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="blemeshctl", description="Control legacy Telink BleMesh lights"
    )
    subcommands = parser.add_subparsers(dest="command", required=True)

    scan = subcommands.add_parser("scan", help="list compatible Telink advertisements")
    scan.add_argument("--timeout", type=float, default=8.0, help="scan time in seconds")
    scan.add_argument("--json", action="store_true", help="print discovered lights as JSON")

    for name, help_text in (("on", "turn a light on"), ("off", "turn a light off")):
        command = subcommands.add_parser(name, help=help_text)
        _add_connection_options(command)
        _add_delay_option(command)

    color = subcommands.add_parser("color", help="set a solid RGB colour")
    color.add_argument("rgb", nargs="?", help="six hexadecimal digits, for example 00ff00")
    color.add_argument(
        "--from-image",
        type=Path,
        metavar="PATH",
        help="extract the dominant colour from a photo (PNG, BMP, PPM; JPEG/WebP with Pillow or ffmpeg)",
    )
    color.add_argument("--brightness", type=int, default=100, help="brightness from 1 through 100")
    _add_connection_options(color)
    _add_delay_option(color)

    circadian_parser = subcommands.add_parser(
        "circadian",
        help="set white colour temperature and brightness from time of day",
        description=(
            "Evaluate a smooth circadian curve from warm evening orange-white to cool daytime "
            "and send it as an RGB colour (or white LEDs above --white-above). Uses RGB because "
            "the tested light has no usable warm-white LED channel."
        ),
    )
    circadian_parser.add_argument(
        "--at",
        dest="circadian_at",
        type=timers.time_of_day_argument,
        metavar="HH:MM",
        help="evaluate at local time HH:MM instead of the current clock",
    )
    circadian_parser.add_argument(
        "--sunrise",
        type=timers.time_of_day_argument,
        metavar="HH:MM",
        help="override sunrise time (default: 06:30)",
    )
    circadian_parser.add_argument(
        "--sunset",
        type=timers.time_of_day_argument,
        metavar="HH:MM",
        help="override sunset time (default: 19:30)",
    )
    circadian_parser.add_argument("--lat", type=float, help="latitude in degrees (-90..90) for solar calculation")
    circadian_parser.add_argument("--lon", type=float, help="longitude in degrees (-180..180) for solar calculation")
    circadian_parser.add_argument("--min-kelvin", type=int, default=2200, help="minimum night colour temperature (default: 2200)")
    circadian_parser.add_argument("--max-kelvin", type=int, default=6000, help="maximum daytime colour temperature (default: 6000)")
    circadian_parser.add_argument("--min-brightness", type=int, default=25, help="minimum night brightness 1-100 (default: 25)")
    circadian_parser.add_argument("--max-brightness", type=int, default=100, help="maximum daytime brightness 1-100 (default: 100)")
    circadian_parser.add_argument(
        "--white-above",
        type=int,
        default=None,
        metavar="KELVIN",
        help="switch to the white LEDs instead of RGB when temperature >= KELVIN",
    )
    circadian_parser.add_argument("--watch", action="store_true", help="keep updating the light at --interval until Ctrl-C")
    circadian_parser.add_argument(
        "--interval",
        type=timers.duration_argument,
        default=None,
        metavar="DURATION",
        help="update interval with --watch (default: 5m)",
    )
    circadian_parser.add_argument("--dry-run", action="store_true", help="compute the target without connecting to a light")
    circadian_parser.add_argument("--json", action="store_true", help="print the evaluated circadian state as JSON")
    _add_connection_options(circadian_parser)

    white = subcommands.add_parser("white", help="switch to the white LEDs instead of an RGB colour")
    white.add_argument("--brightness", type=int, default=100, help="brightness from 1 through 100")
    _add_connection_options(white)
    _add_delay_option(white)

    flash = subcommands.add_parser(
        "flash",
        help="flash a colour for notifications, restoring the previous state only if known",
        description=(
            "Flash a named colour or six-digit RGB code for notifications (for example, 'make; blemeshctl flash red'). "
            "For a single light without an active keepalive daemon, blemeshctl first reads the light's reported state "
            "and restores it afterwards only if a reply arrived. If the state is unknown, --no-restore is set, a "
            "keepalive daemon holds the connection, or --light names a group, the light is flashed without restoring."
        ),
    )
    flash.add_argument(
        "color",
        help=f"colour name ({', '.join(NAMED_COLORS)}) or six hexadecimal digits such as ff0000",
    )
    flash.add_argument("--brightness", type=int, default=100, help="brightness from 1 through 100")
    flash.add_argument(
        "--count",
        type=int,
        default=DEFAULT_FLASH_COUNT,
        help=f"number of flashes (default: {DEFAULT_FLASH_COUNT})",
    )
    flash.add_argument(
        "--duration",
        type=_flash_duration,
        default=DEFAULT_FLASH_DURATION,
        metavar="DURATION",
        help=f"length of each flash and gap, such as 250ms or 0.4s (default: {DEFAULT_FLASH_DURATION:g}s)",
    )
    flash.add_argument(
        "--state-timeout",
        type=float,
        default=DEFAULT_FLASH_STATE_TIMEOUT,
        help=f"how long to wait for the light's current state reply in seconds (default: {DEFAULT_FLASH_STATE_TIMEOUT:g})",
    )
    flash.add_argument(
        "--no-restore",
        action="store_true",
        help="skip reading the current state and do not restore afterwards",
    )
    _add_connection_options(flash, keepalive_default=None)

    script = subcommands.add_parser("script", help="run a light-control script file")
    script.add_argument("script", type=Path, help="path to a script file")
    script.add_argument(
        "--max-runtime",
        type=_flash_duration,
        default=None,
        metavar="DURATION",
        help="stop a running script cleanly after DURATION, such as 30s or 5m",
    )
    _add_connection_options(script, wait_for_connection_default=True)
    _add_delay_option(script)

    fade = subcommands.add_parser(
        "fade",
        help="gradually dim a light, optionally turning it off at the end",
        description=(
            "Dim a light from --from to --to over --over by sending a series of colour or white commands "
            "(at most one step per 2 seconds). Lights cannot report their state, so you must say which "
            "colour to dim with --color or --white. No 'on' is sent first; a fade assumes the light is "
            "already on at --from, and --to off (the default) dims to brightness 1 and then sends 'off'. "
            "With --in, a background process runs the fade later (see 'timers')."
        ),
    )
    fade_colour = fade.add_mutually_exclusive_group()
    fade_colour.add_argument("--color", metavar="RGB", help="colour to dim, such as ff8800")
    fade_colour.add_argument("--white", action="store_true", help="dim the white LEDs")
    fade.add_argument("--from", dest="fade_from", type=int, default=100, metavar="N", help="starting brightness 1-100 (default 100)")
    fade.add_argument(
        "--to", dest="fade_to", type=_fade_target, default=None, metavar="N|off",
        help="final brightness 1-100, or off (default) to dim to 1 and then turn off",
    )
    fade.add_argument("--over", dest="fade_over", type=timers.duration_argument, required=True, metavar="DURATION", help="how long the fade lasts, such as 20m (1s to 24h)")
    _add_connection_options(fade, wait_for_connection_default=True)
    _add_delay_option(fade)
    sunrise = subcommands.add_parser(
        "sunrise",
        help="schedule a gradual wake-up light",
        description=(
            "Schedule a ramp from deep red through orange to a warm white that ends at full brightness. "
            "--at HH:MM is the wake time, when the ramp ends; --in DURATION instead starts the ramp after "
            "that delay. A background process of this login session runs it (see 'timers'; lost on "
            "reboot or logout). The ramp uses RGB colour commands only, which turn the light on by "
            "themselves. The runner holds the light's Bluetooth connection for the whole ramp, so the phone "
            "app cannot control the light until it ends. The light stays on at full brightness afterwards."
        ),
    )
    sunrise_when = sunrise.add_mutually_exclusive_group(required=True)
    sunrise_when.add_argument(
        "--at", dest="sunrise_at", type=timers.time_of_day_argument, metavar="HH:MM",
        help=(
            "wake time in 24-hour local time, such as 07:00: the next occurrence, when the ramp ends. If "
            "the ramp would already have started, it is shortened to the time left (at least 1m)"
        ),
    )
    sunrise_when.add_argument(
        "--in", dest="delay_seconds", type=timers.duration_argument, metavar="DURATION",
        help="start the ramp after this delay, such as 30s, 8h, or 1h30m (1s to 24h)",
    )
    sunrise.add_argument(
        "--over", dest="sunrise_over", type=timers.sunrise_over_argument,
        default=timers.SUNRISE_DEFAULT_SECONDS, metavar="DURATION",
        help="ramp length, 1m to 6h (default 30m)",
    )
    _add_connection_options(sunrise, wait_for_connection_default=True)
    _add_alias_parser(subcommands)
    _add_group_parser(subcommands)
    _add_scene_parser(subcommands)
    timers.add_timers_parser(subcommands)

    state = subcommands.add_parser(
        "state",
        help="read a light's reported power, brightness, and colour",
        description=(
            "Connect to one light, ask for its status, and print what it reports. "
            "Nothing that changes the light is sent. Prints 'unknown' if no reply arrives. "
            "Needs Linux; stop any keepalive daemon for the light first."
        ),
    )
    _add_status_options(state, default_seconds=5.0, seconds_help="how long to wait for the reply (default: 5)")

    probe = subcommands.add_parser(
        "probe-state",
        help="diagnostic: print raw status notifications from one light",
        description=(
            "Connect to one light, enable Telink status notifications, optionally send one "
            "0xDA status query, and print every notification as raw and decrypted hex. "
            "Nothing that changes the light is sent. Stop any keepalive daemon for the light first."
        ),
    )
    _add_status_options(probe, default_seconds=5.0, seconds_help="how long to listen (default: 5)")
    probe.add_argument(
        "--no-query",
        dest="query",
        action="store_false",
        help="only enable notifications; do not send the 0xDA status query",
    )

    doctor_parser = subcommands.add_parser(
        "doctor",
        help="check BlueZ, the adapter, scanning, and the login, with a fix for each failure",
        description=(
            "Check, in order, that BlueZ is running, that a Bluetooth adapter exists and is on, that a "
            "compatible light is advertising, and that the mesh name and password log in to it. It stops "
            "at the first failure and prints a fix. The login check connects, authenticates, and "
            "disconnects; nothing that changes a light is sent. Exits 1 if a check failed."
        ),
    )
    doctor_target = doctor_parser.add_mutually_exclusive_group()
    doctor_target.add_argument("--address", help="Bluetooth MAC address of the light to check")
    doctor_target.add_argument("--light", metavar="NAME", help="alias or MAC address of the light to check")
    doctor_parser.add_argument("--mesh-name", default=DEFAULT_MESH_NAME, help=f"mesh name (default: {DEFAULT_MESH_NAME})")
    doctor_parser.add_argument("--password", default=DEFAULT_PASSWORD, help="mesh password")
    doctor_parser.add_argument("--timeout", type=float, default=8.0, help="scan time in seconds (default: 8)")
    doctor_parser.add_argument("--connect-timeout", type=float, default=20.0, help="connection timeout in seconds")

    daemon = subcommands.add_parser("daemon", help="inspect or stop a local keepalive connection")
    daemon_actions = daemon.add_subparsers(dest="action", required=True)
    daemon_status = daemon_actions.add_parser("status", help="show keepalive daemon status")
    daemon_status.add_argument("--address", help="Bluetooth MAC address for the retained connection")
    daemon_status.add_argument("--json", action="store_true", help="print daemon status as JSON")
    daemon_stop = daemon_actions.add_parser("stop", help="stop the keepalive daemon")
    daemon_stop.add_argument("--address", help="Bluetooth MAC address for the retained connection")

    completions_parser = subcommands.add_parser(
        "completions",
        help="print shell completion script for bash, zsh, or fish",
        description="Print a shell completion script to standard output for bash, zsh, or fish.",
    )
    completions_parser.add_argument("shell", choices=completions.SUPPORTED_SHELLS, help="target shell")

    serve_parser = subcommands.add_parser(
        "serve",
        help="run a local HTTP/MQTT bridge for Home Assistant, scripts, and NFC",
        description=(
            "Expose the retained-connection daemon over a local HTTP REST API and/or MQTT broker. "
            "Binds to 127.0.0.1 by default; binding to any non-loopback address requires --token "
            "or BLEMESHCTL_SERVE_TOKEN. Never exposes mesh credentials, and reports only confirmed "
            "0xDB readback state."
        ),
    )
    serve_parser.add_argument(
        "--host",
        default=bridge.DEFAULT_HTTP_HOST,
        help=f"HTTP bind host (default: {bridge.DEFAULT_HTTP_HOST}; non-loopback requires --token)",
    )
    serve_parser.add_argument(
        "--port",
        type=int,
        default=bridge.DEFAULT_HTTP_PORT,
        help=f"HTTP bind port (default: {bridge.DEFAULT_HTTP_PORT})",
    )
    serve_parser.add_argument(
        "--token",
        default=None,
        help="bearer token for HTTP requests (or set BLEMESHCTL_SERVE_TOKEN)",
    )
    serve_parser.add_argument("--no-http", action="store_true", help="disable the HTTP REST server (MQTT only)")
    serve_parser.add_argument("--mqtt-broker", default=None, help="MQTT broker hostname or IP")
    serve_parser.add_argument(
        "--mqtt-port",
        type=int,
        default=bridge.DEFAULT_MQTT_PORT,
        help=f"MQTT broker port (default: {bridge.DEFAULT_MQTT_PORT})",
    )
    serve_parser.add_argument("--mqtt-username", default=None, help="MQTT broker username")
    serve_parser.add_argument(
        "--mqtt-password",
        default=None,
        help="MQTT broker password (or set BLEMESHCTL_MQTT_PASSWORD)",
    )
    serve_parser.add_argument("--mqtt-tls", action="store_true", help="connect to the MQTT broker using TLS")
    serve_parser.add_argument(
        "--mqtt-prefix",
        default=bridge.DEFAULT_MQTT_PREFIX,
        help=f"MQTT topic prefix (default: {bridge.DEFAULT_MQTT_PREFIX})",
    )
    serve_parser.add_argument(
        "--ha-discovery",
        action="store_true",
        help="publish Home Assistant MQTT light discovery configs on connect",
    )
    serve_parser.add_argument(
        "--ha-discovery-prefix",
        default=bridge.DEFAULT_HA_DISCOVERY_PREFIX,
        help=f"Home Assistant MQTT discovery prefix (default: {bridge.DEFAULT_HA_DISCOVERY_PREFIX})",
    )
    serve_parser.add_argument("--mesh-name", default=DEFAULT_MESH_NAME, help=f"mesh name (default: {DEFAULT_MESH_NAME})")
    serve_parser.add_argument("--password", default=DEFAULT_PASSWORD, help="mesh password")
    serve_parser.add_argument(
        "--scan-timeout",
        type=float,
        default=DEFAULT_CONNECTION_SCAN_TIMEOUT,
        help="maximum advertising scan time in seconds",
    )
    serve_parser.add_argument("--connect-timeout", type=float, default=20.0, help="GATT connection timeout in seconds")
    serve_parser.add_argument(
        "--keepalive-seconds",
        type=float,
        default=60.0,
        help="keep the authenticated Bluetooth connection open after each command (default: 60)",
    )

    ambient_parser = subcommands.add_parser(
        "ambient",
        help="mirror desktop screen colours onto a light or group in real time",
    )
    ambient_parser.add_argument(
        "--mode",
        choices=ambient.VALID_MODES,
        default="dominant",
        help="screen colour extraction method: saturated dominant or average (default: dominant)",
    )
    ambient_parser.add_argument(
        "--interval",
        type=_flash_duration,
        default=0.5,
        metavar="DURATION",
        help="screen sampling interval such as 250ms or 0.5s (minimum 100ms, default: 0.5s)",
    )
    ambient_parser.add_argument(
        "--smoothing",
        type=float,
        default=0.6,
        help="EMA colour smoothing factor 0.0–0.95 (default: 0.6)",
    )
    ambient_parser.add_argument(
        "--min-change",
        type=int,
        default=8,
        help="minimum RGB/brightness delta required before sending (default: 8)",
    )
    ambient_parser.add_argument(
        "--brightness",
        type=int,
        default=100,
        help="target brightness from 1 through 100, or upper bound for --auto-brightness (default: 100)",
    )
    ambient_parser.add_argument(
        "--auto-brightness",
        action="store_true",
        help="scale light brightness from screen relative luminance between --min-brightness and --brightness",
    )
    ambient_parser.add_argument(
        "--min-brightness",
        type=int,
        default=10,
        help="minimum brightness floor when --auto-brightness is enabled (default: 10)",
    )
    ambient_parser.add_argument(
        "--backend",
        choices=ambient.VALID_BACKENDS,
        default="auto",
        help="screen capture backend (default: auto-detect Wayland/X11)",
    )
    ambient_parser.add_argument(
        "--count",
        type=int,
        default=None,
        help="stop after sampling N frames instead of running until Ctrl-C",
    )
    ambient_parser.add_argument(
        "--dry-run",
        action="store_true",
        help="sample and smooth screen colours without opening a Bluetooth connection",
    )
    ambient_parser.add_argument(
        "--json",
        action="store_true",
        help="output final ambient sync summary as JSON",
    )
    _add_connection_options(ambient_parser)

    audio_parser = subcommands.add_parser(
        "audio",
        help="drive lights from system audio or microphone loudness/spectrum",
    )
    audio_parser.add_argument(
        "--source",
        default="monitor",
        help="audio input: 'monitor' (default playback), 'mic' (default input), or PulseAudio/PipeWire device name (default: monitor)",
    )
    audio_parser.add_argument(
        "--backend",
        choices=audio.VALID_AUDIO_BACKENDS,
        default="auto",
        help="desktop audio capture backend (default: auto-detect parec/pw-record)",
    )
    audio_parser.add_argument(
        "--mode",
        choices=audio.VALID_AUDIO_MODES,
        default="bands",
        help="light mapping mode: 3-band RGB ('bands'), hue drift ('drift'), or fixed-hue brightness pulse ('pulse')",
    )
    audio_parser.add_argument(
        "--color",
        default="ff8800",
        help="base colour (hex RRGGBB or named colour) used in 'pulse' mode (default: ff8800)",
    )
    audio_parser.add_argument(
        "--interval",
        type=_flash_duration,
        default=audio.DEFAULT_AUDIO_INTERVAL_SECONDS,
        metavar="DURATION",
        help="minimum interval between BLE colour commands (minimum 80ms, default: 200ms)",
    )
    audio_parser.add_argument(
        "--smoothing",
        type=float,
        default=0.5,
        help="EMA smoothing factor 0.0–0.95 (default: 0.5)",
    )
    audio_parser.add_argument(
        "--min-change",
        type=int,
        default=6,
        help="minimum RGB/brightness delta required before sending (default: 6)",
    )
    audio_parser.add_argument(
        "--min-brightness",
        type=int,
        default=5,
        help="brightness floor in percent 1–100 (default: 5)",
    )
    audio_parser.add_argument(
        "--max-brightness",
        type=int,
        default=100,
        help="brightness ceiling in percent 1–100 (default: 100)",
    )
    audio_parser.add_argument(
        "--duration",
        type=_flash_duration,
        default=None,
        metavar="DURATION",
        help="stop automatically after DURATION (e.g. 30s) instead of waiting for Ctrl-C",
    )
    audio_parser.add_argument(
        "--dry-run",
        action="store_true",
        help="analyze audio frames without opening a Bluetooth connection",
    )
    audio_parser.add_argument(
        "--json",
        action="store_true",
        help="output measured audio cadence and latency summary as JSON",
    )
    _add_connection_options(audio_parser)
    return parser


def _format_light(light: object, aliases: Sequence[str] = ()) -> str:
    info = light.info
    rssi = "?" if info.rssi is None else str(info.rssi)
    line = (
        f"{info.address}  name={info.name or '-'}  mesh=0x{info.mesh_address:04x}  "
        f"product=0x{info.product_uuid:04x}  status=0x{info.status:02x}  rssi={rssi}"
    )
    if aliases:
        line += f"  alias={','.join(aliases)}"
    return line


def _light_to_dict(light: object, aliases: Sequence[str] = ()) -> dict[str, Any]:
    info = light.info
    return {
        "address": info.address,
        "name": info.name,
        "mesh_uuid": info.mesh_uuid,
        "mesh_address": info.mesh_address,
        "product_uuid": info.product_uuid,
        "status": info.status,
        "rssi": info.rssi,
        "aliases": list(aliases),
    }


def _daemon_status_dict(response: dict[str, Any] | None, socket_path: Path) -> dict[str, Any]:
    if response is None:
        return {
            "running": False,
            "connected": False,
            "address": None,
            "mesh_address": None,
            "idle_timeout": None,
            "socket_path": str(socket_path),
        }
    return {
        "running": True,
        "connected": bool(response.get("connected")),
        "address": response.get("address"),
        "mesh_address": response.get("mesh_address"),
        "idle_timeout": response.get("idle_timeout"),
        "socket_path": str(socket_path),
    }


def _format_notification(notification: CapturedNotification) -> str:
    line = f"{notification.elapsed:7.3f}s  raw={notification.raw.hex()}"
    if notification.decrypted is None:
        return f"{line}  undecryptable ({notification.error})"
    return f"{line}  decrypted={notification.decrypted.hex()}  ({describe_notification(notification.decrypted)})"


def _format_status(capture: StatusCapture) -> str:
    info = capture.info
    prefix = f"{info.address} (mesh 0x{info.mesh_address:04x}):"
    status = capture.status
    if status is None:
        return f"{prefix} unknown"
    if not status.is_on:
        return f"{prefix} off"
    return (
        f"{prefix} on, brightness {status.brightness}, "
        f"rgb #{status.red:02x}{status.green:02x}{status.blue:02x}, white {status.white}"
    )


async def _capture_for(arguments: argparse.Namespace, *, query: bool, stop_at_status: bool) -> StatusCapture:
    """Resolve one light, refuse if a daemon holds it, and capture its reports."""

    if arguments.seconds <= 0:
        raise BleMeshError("--seconds must be positive")
    address = arguments.address
    if arguments.light is not None:
        registry = config.LightRegistry() if config.is_address(arguments.light) else config.load_lights()
        light = config.resolve_light(registry, arguments.light)
        if light.is_group:
            raise BleMeshError(f"{arguments.command} reads one light; name a single alias or MAC address")
        address = light.addresses[0]
    try:
        await request_daemon(
            {"type": "status"}, start_if_needed=False, socket_path=socket_path_for_address(address)
        )
    except DaemonError:
        pass
    else:
        raise BleMeshError(
            f"a keepalive daemon holds the connection to {address}; "
            f"run 'blemeshctl daemon stop --address {address}' first"
        )
    return await capture_status(
        address,
        mesh_name=arguments.mesh_name,
        password=arguments.password,
        scan_timeout=arguments.scan_timeout,
        connect_timeout=arguments.connect_timeout,
        listen_seconds=arguments.seconds,
        query=query,
        stop_at_status=stop_at_status,
    )


async def _run_state(arguments: argparse.Namespace) -> int:
    capture = await _capture_for(arguments, query=True, stop_at_status=True)
    print(_format_status(capture))
    if capture.status is None:
        print(f"No status reply arrived within {arguments.seconds:g}s.", file=sys.stderr)
        return 1
    return 0


async def _run_probe_state(arguments: argparse.Namespace) -> int:
    """Print every status notification over a direct, short-lived connection."""

    capture = await _capture_for(arguments, query=arguments.query, stop_at_status=False)
    info = capture.info
    query_text = "after one 0xDA status query" if arguments.query else "without a status query"
    print(f"Listened to {info.address} (mesh 0x{info.mesh_address:04x}) for {arguments.seconds:g}s {query_text}.")
    if not capture.notifications:
        print("No notifications were received.")
        return 1
    for notification in capture.notifications:
        print(_format_notification(notification))
    return 0


async def _run_doctor(arguments: argparse.Namespace, probes: doctor.DoctorProbes | None = None) -> int:
    address = arguments.address
    if arguments.light is not None:
        registry = config.LightRegistry() if config.is_address(arguments.light) else config.load_lights()
        light = config.resolve_light(registry, arguments.light)
        if light.is_group:
            raise BleMeshError("doctor checks one light; name a single alias or MAC address")
        address = light.addresses[0]
    if arguments.timeout <= 0:
        raise BleMeshError("--timeout must be positive")
    options = doctor.DoctorOptions(
        address=address,
        mesh_name=arguments.mesh_name,
        password=arguments.password,
        scan_timeout=arguments.timeout,
        connect_timeout=arguments.connect_timeout,
    )
    results = await doctor.run_doctor(
        options, probes, report=lambda result: print(doctor.format_result(result), flush=True)
    )
    if doctor.failed(results):
        print("A check failed; see the fix above.")
        return 1
    print("No problems found.")
    return 0


def _aliases_by_address() -> dict[str, list[str]]:
    """Return alias names per MAC address; a broken config must not break ``scan``."""

    try:
        registry = config.load_lights()
    except ConfigError as exc:
        print(f"blemeshctl: warning: {exc}", file=sys.stderr)
        return {}
    by_address: dict[str, list[str]] = {}
    for name, address in sorted(registry.aliases.items()):
        by_address.setdefault(address, []).append(name)
    return by_address


def _run_alias_command(arguments: argparse.Namespace) -> int:
    if arguments.alias_action == "add":
        address = config.add_alias(arguments.name, arguments.mac, force=arguments.force)
        print(f"Alias {arguments.name} -> {address}")
    elif arguments.alias_action == "remove":
        config.remove_alias(arguments.name)
        print(f"Alias {arguments.name} removed.")
    else:
        aliases = config.load_lights().aliases
        if not aliases:
            print("No aliases defined.")
        for name, address in sorted(aliases.items()):
            print(f"{name}  {address}")
    return 0


def _run_group_command(arguments: argparse.Namespace) -> int:
    if arguments.group_action == "add":
        addresses = config.add_group(arguments.name, arguments.members, force=arguments.force)
        print(f"Group {arguments.name} -> {', '.join(addresses)}")
    elif arguments.group_action == "remove":
        config.remove_group(arguments.name)
        print(f"Group {arguments.name} removed.")
    else:
        groups = config.load_lights().groups
        if not groups:
            print("No groups defined.")
        for name, members in sorted(groups.items()):
            print(f"{name}  {' '.join(members)}")
    return 0


def _read_scene_input(path: str) -> tuple[str, str]:
    """Return scene text and its source label from ``path`` or standard input."""

    if path == "-":
        return sys.stdin.read(), "<stdin>"
    try:
        return Path(path).read_text(encoding="utf-8"), path
    except (OSError, UnicodeError) as exc:
        raise ScriptError(f"{path}: could not read script: {exc}") from exc


def _run_scene_command(arguments: argparse.Namespace) -> int:
    """Handle every scene action except ``apply``, which needs a light."""

    action = arguments.scene_action
    if action == "save":
        if arguments.from_file is not None:
            if arguments.brightness is not None:
                raise ConfigError("--brightness cannot be combined with --from-file")
            text, source = _read_scene_input(arguments.from_file)
            # Report syntax errors against the input the user actually wrote.
            config.validate_name(arguments.name, "scene name")
            parse_script(text, source)
        else:
            text = config.scene_text(
                on=arguments.on,
                off=arguments.off,
                color=arguments.color,
                white=arguments.white,
                brightness=arguments.brightness,
            )
        path = config.save_scene(arguments.name, text, force=arguments.force)
        print(f"Scene {arguments.name} saved to {path}")
    elif action == "list":
        names = config.list_scenes()
        if not names:
            print("No scenes saved.")
        for name in names:
            print(name)
    elif action == "show":
        sys.stdout.write(config.read_scene(arguments.name))
    elif action == "delete":
        config.delete_scene(arguments.name)
        print(f"Scene {arguments.name} deleted.")
    else:
        raise AssertionError(f"unhandled scene action {action!r}")
    return 0


async def _send_command(
    arguments: argparse.Namespace,
    socket_path: Path,
    opcode: int,
    parameters: bytes,
    description: str,
    *,
    report: bool = True,
) -> dict[str, Any]:
    request = {
        "type": "command",
        "opcode": opcode,
        "parameters": parameters.hex(),
        "address": arguments.address,
        "mesh_name": arguments.mesh_name,
        "password": arguments.password,
        "scan_timeout": arguments.scan_timeout,
        "connect_timeout": arguments.connect_timeout,
        "idle_timeout": arguments.keepalive_seconds,
    }
    waiting_reported = False
    while True:
        try:
            response = await request_daemon(request, socket_path=socket_path)
            break
        except DaemonError as exc:
            if not arguments.wait_for_connection or not exc.retryable:
                raise
            if not waiting_reported:
                target = arguments.address or "a compatible Telink light"
                print(f"Waiting for {target} to advertise and accept a Bluetooth connection; press Ctrl-C to stop.")
                waiting_reported = True
            await asyncio.sleep(1.0)

    if report:
        connection = "reused" if response["reused"] else "opened"
        print(
            f"{description} command sent to {response['address']} "
            f"(mesh 0x{response['mesh_address']:04x}; connection {connection}, "
            f"kept for {response['idle_timeout']:g}s after the last command)"
        )
    return response


def _describe_error(exc: BaseException) -> str:
    return str(exc) or type(exc).__name__


def _single_light_dispatcher(arguments: argparse.Namespace, socket_path: Path) -> CommandDispatcher:
    async def dispatch(opcode: int, parameters: bytes, description: str, report: bool) -> None:
        await _send_command(arguments, socket_path, opcode, parameters, description, report=report)

    return dispatch


@dataclass(frozen=True)
class _GroupMember:
    """A group member whose mesh address is known for this run."""

    address: str
    mesh_address: int
    rssi: int | None
    connected: bool


@dataclass
class _GroupPlan:
    """Which members can be addressed, and why the others cannot."""

    addressable: dict[str, _GroupMember] = field(default_factory=dict)
    unaddressable: dict[str, str] = field(default_factory=dict)
    permanent: set[str] = field(default_factory=set)


async def _connected_mesh_address(address: str) -> int | None:
    """Return the mesh address of a member its own daemon is connected to.

    A connected light may stop advertising, so a scan alone would miss it.
    """

    try:
        response = await request_daemon(
            {"type": "status"}, start_if_needed=False, socket_path=socket_path_for_address(address)
        )
    except (DaemonError, OSError, asyncio.TimeoutError):
        return None
    mesh_address = response.get("mesh_address")
    if (
        response.get("connected") is not True
        or str(response.get("address", "")).upper() != address
        or isinstance(mesh_address, bool)
        or not isinstance(mesh_address, int)
    ):
        return None
    return mesh_address


async def _plan_group(arguments: argparse.Namespace, light: ResolvedLight) -> _GroupPlan:
    """Find each member's mesh address with one scan plus daemon status queries."""

    connected = {address: await _connected_mesh_address(address) for address in light.addresses}
    try:
        lights = await discover_lights(arguments.scan_timeout)
    except Exception as exc:
        raise _GroupScanFailed(_describe_error(exc)) from exc
    seen = {found.info.address.upper(): found.info for found in lights}

    plan = _GroupPlan()
    for address in light.addresses:
        mesh_address = connected[address]
        if mesh_address is not None:
            member = _GroupMember(address, mesh_address, None, connected=True)
        elif address in seen:
            info = seen[address]
            member = _GroupMember(address, info.mesh_address, info.rssi, connected=False)
        else:
            plan.unaddressable[address] = (
                f"not seen advertising during the {arguments.scan_timeout:g}s scan, "
                "so its mesh address is unknown"
            )
            continue
        if member.mesh_address == BROADCAST_MESH_ADDRESS:
            plan.unaddressable[address] = f"advertises the broadcast mesh address 0x{BROADCAST_MESH_ADDRESS:04x}"
            plan.permanent.add(address)
            continue
        plan.addressable[address] = member

    for address, member in plan.addressable.items():
        sharing = [
            other
            for other, info in seen.items()
            if other != address and info.mesh_address == member.mesh_address
        ]
        if sharing:
            print(
                f"blemeshctl: warning: {address} shares mesh 0x{member.mesh_address:04x} with "
                f"{', '.join(sharing)}; commands to it also reach those lights",
                file=sys.stderr,
            )
    return plan


def _gateway_order(plan: _GroupPlan, light: ResolvedLight) -> list[str]:
    """Prefer an already-connected member, then the strongest signal."""

    position = {address: index for index, address in enumerate(light.addresses)}

    def key(member: _GroupMember) -> tuple[int, int, int, int]:
        return (
            0 if member.connected else 1,
            0 if member.rssi is not None else 1,
            -(member.rssi or 0),
            position[member.address],
        )

    return [member.address for member in sorted(plan.addressable.values(), key=key)]


class _GroupScanFailed(Exception):
    """The Bluetooth scan that locates group members failed."""


class _GroupStopped(Exception):
    """The group run cannot continue; the details were already reported."""


class _GroupRelay:
    """Send every step through one gateway connection, relayed by mesh address.

    Only the write to the gateway is acknowledged. A failed write has an
    unknown outcome and loses the connection, so the whole group stops: there
    is no retry and no change of gateway once a command has been delivered.
    """

    def __init__(
        self, arguments: argparse.Namespace, light: ResolvedLight, plan: _GroupPlan, *, wait: bool
    ) -> None:
        self.arguments = arguments
        self.light = light
        self.plan = plan
        self.wait = wait
        self.gateway: str | None = None
        self.steps_completed = 0
        self.stopped = False
        self.failed: set[str] = set(plan.unaddressable)
        self._candidates = _gateway_order(plan, light)

    def _request(self, gateway: str, opcode: int, parameters: bytes, target: int | None) -> dict[str, Any]:
        request: dict[str, Any] = {
            "type": "command",
            "opcode": opcode,
            "parameters": parameters.hex(),
            "address": gateway,
            "mesh_name": self.arguments.mesh_name,
            "password": self.arguments.password,
            "scan_timeout": self.arguments.scan_timeout,
            "connect_timeout": self.arguments.connect_timeout,
            "idle_timeout": self.arguments.keepalive_seconds,
        }
        # The gateway's own command keeps the daemon's default destination.
        if target is not None:
            request["target_mesh_address"] = target
        return request

    def _relayed(self, gateway: str) -> list[_GroupMember]:
        return [member for address, member in self.plan.addressable.items() if address != gateway]

    async def _open_gateway(self, opcode: int, parameters: bytes, description: str) -> None:
        """Deliver the first command to a gateway's own light, failing over before any delivery."""

        waiting_reported = False
        while True:
            for index, candidate in enumerate(self._candidates):
                try:
                    response = await request_daemon(
                        self._request(candidate, opcode, parameters, None),
                        socket_path=socket_path_for_address(candidate),
                    )
                except Exception as exc:
                    if not isinstance(exc, DaemonError) or not exc.retryable:
                        unsent = [member.address for member in self._relayed(candidate)]
                        self._stop(candidate, exc, candidate, description, sent=[], unsent=unsent)
                    # While waiting, report each candidate's error only once.
                    if not waiting_reported:
                        remaining = self._candidates[index + 1 :]
                        hint = f"; trying {remaining[0]} as the gateway" if remaining else ""
                        print(f"blemeshctl: error: {candidate}: {_describe_error(exc)}{hint}", file=sys.stderr)
                    continue
                self.gateway = candidate
                self._report_gateway(response)
                return
            if not self.wait:
                print(
                    f"blemeshctl: group {self.light.name}: no member accepted a Bluetooth connection; "
                    "nothing was sent",
                    file=sys.stderr,
                )
                self.failed.update(self.light.addresses)
                raise _GroupStopped
            if not waiting_reported:
                print(
                    f"Waiting for a member of group {self.light.name} to accept a Bluetooth connection; "
                    "press Ctrl-C to stop."
                )
                waiting_reported = True
            await asyncio.sleep(1.0)

    def _report_gateway(self, response: dict[str, Any]) -> None:
        connection = "reused" if response["reused"] else "opened"
        line = (
            f"Group {self.light.name}: connected through {response['address']} "
            f"(mesh 0x{response['mesh_address']:04x}; connection {connection}, "
            f"kept for {response['idle_timeout']:g}s after the last command)"
        )
        relayed = self._relayed(response["address"])
        if relayed:
            line += "; relaying to " + ", ".join(
                f"{member.address} (mesh 0x{member.mesh_address:04x})" for member in relayed
            )
        print(line)

    def _stop(
        self,
        target: str,
        error: BaseException,
        gateway: str,
        description: str,
        *,
        sent: list[str],
        unsent: list[str],
    ) -> NoReturn:
        """Report a write with an unknown outcome and stop the whole group."""

        # The failure belongs to the gateway link, even when relaying to another light.
        culprit = target if target == gateway else f"{target} via {gateway}"
        print(f"blemeshctl: error: {culprit}: {_describe_error(error)}", file=sys.stderr)
        details = [f"sent to {', '.join(sent)}"] if sent else []
        details.append(f"outcome unknown for {target}")
        if unsent:
            details.append(f"not sent to {', '.join(unsent)}")
        if self.steps_completed:
            steps = "step was" if self.steps_completed == 1 else "steps were"
            details.append(f"{self.steps_completed} earlier {steps} sent to every addressed light")
        print(
            f"blemeshctl: group {self.light.name} stopped because the write through {gateway} failed; "
            f"no further commands will be sent. {description}: {'; '.join(details)}",
            file=sys.stderr,
        )
        self.stopped = True
        self.failed.add(target)
        self.failed.update(unsent)
        raise _GroupStopped from error

    async def send(self, opcode: int, parameters: bytes, description: str, report: bool) -> None:
        """Send one step to every addressable member before the program continues."""

        sent: list[str] = []
        if self.gateway is None:
            await self._open_gateway(opcode, parameters, description)
            assert self.gateway is not None
            sent.append(self.gateway)
        gateway = self.gateway
        relayed = self._relayed(gateway)
        targets: list[tuple[str, int | None]] = [] if sent else [(gateway, None)]
        targets += [(member.address, member.mesh_address) for member in relayed]
        for index, (address, target) in enumerate(targets):
            try:
                await request_daemon(
                    self._request(gateway, opcode, parameters, target),
                    socket_path=socket_path_for_address(gateway),
                )
            except Exception as exc:
                unsent = [later for later, _ in targets[index + 1 :]]
                self._stop(address, exc, gateway, description, sent=sent, unsent=unsent)
            sent.append(address)
        self.steps_completed += 1
        if report:
            lights = "light" if len(sent) == 1 else "lights"
            line = f"{description} command sent to {len(sent)} {lights} in group {self.light.name} via {gateway}"
            if relayed:
                line += " (relayed members are not individually acknowledged)"
            print(line)


async def _run_program(
    source: str,
    program: Sequence[ScriptStep],
    dispatch: CommandDispatcher,
    *,
    max_runtime_seconds: float | None = None,
) -> None:
    async def send_command(command: LightCommand) -> None:
        await dispatch(
            command.opcode,
            command.parameters,
            f"{source}:{command.line}: {command.description}",
            command.report,
        )

    async def wait(delay: Delay) -> None:
        if delay.report:
            print(f"{source}:{delay.line}: waiting {delay.seconds:g}s")
        await asyncio.sleep(delay.seconds)

    await execute_script(
        program,
        send_command=send_command,
        wait=wait,
        max_runtime_seconds=max_runtime_seconds,
    )


def _resolve_color_rgb(arguments: argparse.Namespace) -> tuple[int, int, int]:
    """Return the RGB tuple for ``color`` from either hex text or ``--from-image``."""

    cached = getattr(arguments, "_resolved_rgb", None)
    if cached is not None:
        return cached
    has_rgb = getattr(arguments, "rgb", None) is not None
    has_image = getattr(arguments, "from_image", None) is not None
    if has_rgb and has_image:
        raise BleMeshError("choose either RGB or --from-image, not both")
    if not has_rgb and not has_image:
        raise BleMeshError("color requires RRGGBB or --from-image PATH")
    if has_image:
        rgb = imaging.extract_dominant_color(arguments.from_image)
        print(f"Extracted colour #{rgb[0]:02x}{rgb[1]:02x}{rgb[2]:02x} from {arguments.from_image}")
    else:
        rgb = parse_rgb(arguments.rgb)
    arguments._resolved_rgb = rgb
    return rgb


def _one_shot_command(arguments: argparse.Namespace) -> tuple[int, bytes, str]:
    """Return the opcode, parameters, and description for on/off/color/white."""

    if arguments.command == "on":
        return COMMAND_ON_OFF, on_parameters(), "on"
    if arguments.command == "off":
        return COMMAND_ON_OFF, off_parameters(), "off"
    if arguments.command == "white":
        parameters = white_parameters(arguments.brightness)
        return COMMAND_WHITE, parameters, f"white, brightness {arguments.brightness}"
    if arguments.command == "color":
        red, green, blue = _resolve_color_rgb(arguments)
        parameters = rgb_parameters(red, green, blue, arguments.brightness)
        return (
            COMMAND_RGB,
            parameters,
            f"colour rgb #{red:02x}{green:02x}{blue:02x}, brightness {arguments.brightness}",
        )
    raise AssertionError(f"unhandled command {arguments.command!r}")


async def _run_group(
    arguments: argparse.Namespace,
    light: ResolvedLight,
    source: str | None,
    program: Sequence[ScriptStep] | None,
) -> int:
    """Run one command or one program on every member through one connection."""

    command = _one_shot_command(arguments) if program is None else None
    # Unlike a single --address, a group waits only when asked explicitly:
    # one unavailable member would otherwise stall every other member.
    wait = arguments.wait_for_connection if arguments.wait_for_connection_explicit else False
    waiting_reported = False
    while True:
        try:
            plan = await _plan_group(arguments, light)
        except _GroupScanFailed as exc:
            print(f"blemeshctl: error: group {light.name}: Bluetooth scan failed: {exc}", file=sys.stderr)
            return GROUP_FAILURE_EXIT_CODE
        missing = [address for address in plan.unaddressable if address not in plan.permanent]
        if not wait or not missing:
            break
        if not waiting_reported:
            print(f"Waiting for {', '.join(missing)} in group {light.name} to advertise; press Ctrl-C to stop.")
            waiting_reported = True
        await asyncio.sleep(1.0)

    for address, reason in plan.unaddressable.items():
        print(f"blemeshctl: error: {address}: {reason}; no commands will be sent to it", file=sys.stderr)
    relay = _GroupRelay(arguments, light, plan, wait=wait)
    if plan.addressable:
        try:
            if command is not None:
                await relay.send(*command, True)
            else:
                assert source is not None and program is not None
                max_runtime = getattr(arguments, "max_runtime", None)
                await _run_program(source, program, relay.send, max_runtime_seconds=max_runtime)
        except _GroupStopped:
            pass
    if relay.stopped and program is not None:
        # Later steps were never sent, so no member can be reported as complete.
        line = (
            f"blemeshctl: group {light.name} stopped before the program finished, "
            "so no light in it received every step"
        )
        never = [address for address in light.addresses if address in plan.unaddressable]
        if never:
            line += f"; never addressed: {', '.join(never)}"
        print(line, file=sys.stderr)
        return GROUP_FAILURE_EXIT_CODE
    if relay.failed:
        failed = [address for address in light.addresses if address in relay.failed]
        print(
            f"blemeshctl: {len(failed)} of {len(light.addresses)} lights in group "
            f"{light.name} failed: {', '.join(failed)}",
            file=sys.stderr,
        )
        return GROUP_FAILURE_EXIT_CODE
    return 0


class _TimerBackend:
    """Deliver one timer step through the single-light or group send path.

    A group's relay is rebuilt (rescan, new gateway) after any failure, because
    a failed write loses the gateway connection and its outcome is unknown.
    """

    def __init__(self, record: dict[str, Any], credentials: dict[str, str]) -> None:
        connection = record["connection"]
        addresses = tuple(record["addresses"])
        self.light = ResolvedLight(record["target"], addresses, True) if record["is_group"] else None
        self.arguments = argparse.Namespace(
            address=None if self.light or not addresses else addresses[0],
            mesh_name=credentials["mesh_name"],
            password=credentials["password"],
            scan_timeout=connection["scan_timeout"],
            connect_timeout=connection["connect_timeout"],
            keepalive_seconds=60.0,
            # An unattended step must not stall the steps after it.
            wait_for_connection=False,
            wait_for_connection_explicit=False,
        )
        self.relay: _GroupRelay | None = None

    async def send(self, opcode: int, parameters: bytes, description: str, keepalive: float) -> None:
        self.arguments.keepalive_seconds = keepalive
        if self.light is None:
            try:
                await _send_command(
                    self.arguments,
                    socket_path_for_address(self.arguments.address),
                    opcode,
                    parameters,
                    description,
                    report=False,
                )
            except Exception as exc:
                raise timers.StepError(_describe_error(exc)) from exc
            return
        await self._send_group(opcode, parameters, description)

    async def _send_group(self, opcode: int, parameters: bytes, description: str) -> None:
        assert self.light is not None
        if self.relay is None:
            try:
                plan = await _plan_group(self.arguments, self.light)
            except Exception as exc:
                raise timers.StepError(f"group {self.light.name}: Bluetooth scan failed: {_describe_error(exc)}") from exc
            if not plan.addressable:
                raise timers.StepError(f"group {self.light.name}: no member was seen advertising")
            self.relay = _GroupRelay(self.arguments, self.light, plan, wait=False)
        relay = self.relay
        try:
            await relay.send(opcode, parameters, description, False)
        except Exception as exc:
            self.relay = None
            # _GroupStopped only says the details were printed; the cause has them.
            cause = exc.__cause__ if isinstance(exc, _GroupStopped) else exc
            reason = _describe_error(cause) if cause is not None else "no member accepted a Bluetooth connection"
            raise timers.StepError(f"group {self.light.name}: {reason}") from exc
        if relay.failed:
            missing = [address for address in self.light.addresses if address in relay.failed]
            raise timers.StepError(f"not delivered to {', '.join(missing)}", partial=True)


def timer_backend(record: dict[str, Any], credentials: dict[str, str]) -> timers.StepBackend:
    """Backend factory used by the background timer runner."""

    return _TimerBackend(record, credentials)


def _scheduled_program(arguments: argparse.Namespace) -> tuple[str, str, str]:
    """Return program text, a short description, and an error-message source label."""

    command = arguments.command
    if command in ("on", "off"):
        text, description, source = f"{command}\n", command, command
    elif command == "color":
        red, green, blue = _resolve_color_rgb(arguments)
        text = config.scene_text(color=f"{red:02x}{green:02x}{blue:02x}", brightness=arguments.brightness)
        description, source = text.strip(), "color"
    elif command == "white":
        text = config.scene_text(white=True, brightness=arguments.brightness)
        description, source = text.strip(), "white"
    elif command == "script":
        source = str(arguments.script)
        try:
            text = arguments.script.read_text(encoding="utf-8")
        except (OSError, UnicodeError) as exc:
            raise ScriptError(f"{source}: could not read script: {exc}") from exc
        description = f"script {arguments.script.name}"
    elif command == "scene":
        text = config.read_scene(arguments.name)
        source, description = config.scene_source(arguments.name), f"scene {arguments.name}"
    elif command == "fade":
        text, description = _fade_text(arguments)
        source = "fade"
    else:
        raise AssertionError(f"unhandled command {command!r}")
    parse_script(text, source)
    return text, description, source


def _fade_text(arguments: argparse.Namespace) -> tuple[str, str]:
    fields = dict(
        color=arguments.color,
        white=arguments.white,
        start=arguments.fade_from,
        end=arguments.fade_to,
        over_seconds=arguments.fade_over,
    )
    return timers.fade_program_text(**fields), timers.fade_description(**fields)


def _now() -> float:
    return time.time()


def _sunrise_plan(arguments: argparse.Namespace) -> tuple[str, str, int, list[str]]:
    """Return program text, description, start delay, and extra output lines for ``sunrise``."""

    now = _now()
    notes: list[str] = []
    over = arguments.sunrise_over
    if arguments.sunrise_at is not None:
        plan = timers.plan_sunrise_at(*arguments.sunrise_at, over, now)
        over, wake_at = plan.over_seconds, plan.wake_at
        delay = max(0, round(plan.start_at - now))
        if plan.compressed:
            notes.append(
                f"The wake time is only {timers.format_duration(over)} away, so the ramp is shortened "
                f"from {timers.format_duration(arguments.sunrise_over)} to {timers.format_duration(over)} "
                "and starts now."
            )
    else:
        delay = arguments.delay_seconds
        wake_at = now + delay + over
    wake_clock = time.strftime("%H:%M", time.localtime(wake_at))
    description = timers.sunrise_description(over, wake_clock)
    text = timers.sunrise_program_text(over, description=description)
    notes.append(f"Wake time: {timers.format_wake_time(wake_at)}")
    return text, description, delay, notes


def _schedule_command(arguments: argparse.Namespace) -> int:
    """Compile the command, store a timer record, and start its background runner."""

    notes: list[str] = []
    if arguments.command == "sunrise":
        text, description, delay_seconds, notes = _sunrise_plan(arguments)
        parse_script(text, "sunrise")
    else:
        text, description, _ = _scheduled_program(arguments)
        delay_seconds = arguments.delay_seconds
    light_name = getattr(arguments, "light", None)
    if light_name is not None:
        registry = config.LightRegistry() if config.is_address(light_name) else config.load_lights()
        light = config.resolve_light(registry, light_name)
        target, addresses, is_group = light_name, list(light.addresses), light.is_group
    elif arguments.address is not None:
        target, addresses, is_group = arguments.address, [arguments.address], False
    else:
        target, addresses, is_group = "(any light)", [], False
    record = timers.schedule_timer(
        program_text=text,
        description=description,
        target=target,
        addresses=addresses,
        is_group=is_group,
        delay_seconds=delay_seconds,
        connection={"scan_timeout": arguments.scan_timeout, "connect_timeout": arguments.connect_timeout},
        credentials={"mesh_name": arguments.mesh_name, "password": arguments.password},
        clock=_now,
    )
    fires = time.strftime("%H:%M:%S", time.localtime(record["fire_at"]))
    when = f"in {timers.format_duration(delay_seconds)}" if delay_seconds else "now"
    print(f"Scheduled {record['id']}: {description} at {fires} ({when})")
    for note in notes:
        print(note)
    return 0


async def _daemon_status(socket_path: Path) -> dict[str, Any] | None:
    """Return the running daemon's status payload, or ``None`` if no daemon is running."""

    try:
        return await request_daemon({"type": "status"}, start_if_needed=False, socket_path=socket_path)
    except DaemonError:
        return None


def _restore_command_for_status(status: LightStatus) -> tuple[int, bytes, str] | None:
    """Translate a known ``0xDB`` status report into the command that restores it."""

    if not status.is_on:
        return COMMAND_ON_OFF, off_parameters(), "off"
    if not 1 <= status.brightness <= 100:
        return None
    if (status.red, status.green, status.blue) != (0, 0, 0):
        return (
            COMMAND_RGB,
            rgb_parameters(status.red, status.green, status.blue, status.brightness),
            f"rgb #{status.red:02x}{status.green:02x}{status.blue:02x}, brightness {status.brightness}",
        )
    if status.white > 0:
        return (
            COMMAND_WHITE,
            white_parameters(status.brightness),
            f"white, brightness {status.brightness}",
        )
    return None


async def _capture_flash_status(arguments: argparse.Namespace) -> StatusCapture:
    """Read a light's reported status before flashing, honoring ``--wait-for-connection``."""

    waiting_reported = False
    while True:
        try:
            return await capture_status(
                arguments.address,
                mesh_name=arguments.mesh_name,
                password=arguments.password,
                scan_timeout=arguments.scan_timeout,
                connect_timeout=arguments.connect_timeout,
                listen_seconds=arguments.state_timeout,
                query=True,
                stop_at_status=True,
            )
        except InitialConnectionError:
            if not arguments.wait_for_connection or arguments.address is None:
                raise
            if not waiting_reported:
                print(
                    f"Waiting for {arguments.address} to advertise and accept a Bluetooth connection; "
                    "press Ctrl-C to stop."
                )
                waiting_reported = True
            await asyncio.sleep(1.0)


def _flash_group_program(
    flash_params: bytes, flash_desc: str, count: int, duration: float
) -> tuple[ScriptStep, ...]:
    """Build the flash steps for a group (without restore, as group state is unknown)."""

    steps: list[ScriptStep] = []
    line = 1
    for index in range(count):
        if index > 0:
            steps.append(LightCommand(line, "off", COMMAND_ON_OFF, off_parameters(), report=False))
            line += 1
            steps.append(Delay(line, duration, report=False))
            line += 1
        steps.append(LightCommand(line, flash_desc, COMMAND_RGB, flash_params, report=False))
        line += 1
        if index + 1 < count:
            steps.append(Delay(line, duration, report=False))
            line += 1
    return tuple(steps)


async def _run_flash(arguments: argparse.Namespace) -> int:
    """Flash a colour for notifications, restoring the previous state only if known."""

    red, green, blue = parse_color(arguments.color)
    flash_params = rgb_parameters(red, green, blue, arguments.brightness)
    if arguments.count < 1:
        raise BleMeshError("--count must be at least 1")
    if arguments.state_timeout <= 0:
        raise BleMeshError("--state-timeout must be positive")
    if arguments.keepalive_seconds is not None and not 0 <= arguments.keepalive_seconds <= MAX_IDLE_TIMEOUT:
        raise DaemonError(f"keepalive timeout must be from 0 through {MAX_IDLE_TIMEOUT:g} seconds")

    flash_desc = f"colour rgb #{red:02x}{green:02x}{blue:02x}, brightness {arguments.brightness}"
    light_name = getattr(arguments, "light", None)
    if light_name is not None:
        registry = config.LightRegistry() if config.is_address(light_name) else config.load_lights()
        light = config.resolve_light(registry, light_name)
        if light.is_group:
            if not arguments.no_restore:
                print(f"Group {light.name}: previous state is unknown; flashing without restoring.")
            if arguments.keepalive_seconds is None:
                arguments.keepalive_seconds = min(MAX_IDLE_TIMEOUT, max(10.0, arguments.duration + 10.0))
            program = _flash_group_program(flash_params, flash_desc, arguments.count, arguments.duration)
            result = await _run_group(arguments, light, "flash", program)
            if result == EXIT_OK:
                flashes = "1 flash" if arguments.count == 1 else f"{arguments.count} flashes"
                print(f"Flashed {flash_desc} ({flashes}) on group {light.name}.")
            return result
        arguments.address = light.addresses[0]

    socket_path = socket_path_for_address(arguments.address)
    daemon_status = await _daemon_status(socket_path)
    if arguments.keepalive_seconds is not None:
        final_keepalive = arguments.keepalive_seconds
    elif daemon_status is not None:
        final_keepalive = float(daemon_status.get("idle_timeout", 60.0))
    else:
        final_keepalive = 0.0

    restore_command: tuple[int, bytes, str] | None = None
    if not arguments.no_restore:
        if daemon_status is not None:
            print("Previous state is unknown while a keepalive daemon holds the connection; flashing without restoring.")
        else:
            try:
                capture = await _capture_flash_status(arguments)
            except StatusReadError:
                print("Previous state could not be read; flashing without restoring.")
            else:
                if arguments.address is None:
                    arguments.address = capture.info.address
                    socket_path = socket_path_for_address(arguments.address)
                if capture.status is None:
                    print("Previous state is unknown (no status reply); flashing without restoring.")
                else:
                    restore_command = _restore_command_for_status(capture.status)
                    if restore_command is None:
                        print("Previous state is unknown; flashing without restoring.")

    actions: list[tuple[int, bytes, str, float]] = []
    for index in range(arguments.count):
        if index > 0:
            actions.append((COMMAND_ON_OFF, off_parameters(), "off", arguments.duration))
        needs_delay = (index + 1 < arguments.count) or (restore_command is not None)
        actions.append((COMMAND_RGB, flash_params, flash_desc, arguments.duration if needs_delay else 0.0))
    if restore_command is not None:
        actions.append((*restore_command, 0.0))

    last_response: dict[str, Any] = {}
    for index, (opcode, parameters, description, delay) in enumerate(actions):
        is_last = index + 1 == len(actions)
        arguments.keepalive_seconds = (
            final_keepalive if is_last else min(MAX_IDLE_TIMEOUT, max(final_keepalive, delay + 10.0))
        )
        last_response = await _send_command(arguments, socket_path, opcode, parameters, description, report=False)
        if delay > 0:
            await asyncio.sleep(delay)

    target_label = str(last_response.get("address") or arguments.address or "light")
    flashes = "1 flash" if arguments.count == 1 else f"{arguments.count} flashes"
    if restore_command is not None:
        print(f"Flashed {flash_desc} ({flashes}) on {target_label} and restored previous state ({restore_command[2]}).")
    else:
        print(f"Flashed {flash_desc} ({flashes}) on {target_label}.")
    return EXIT_OK


def _format_minutes(total_minutes: int) -> str:
    clamped = min(24 * 60, max(0, total_minutes))
    hours, minutes = divmod(clamped, 60)
    return f"{hours:02d}:{minutes:02d}"


def _evaluate_circadian_now(arguments: argparse.Namespace, now_ts: float) -> circadian.CircadianState:
    from datetime import datetime

    moment = datetime.fromtimestamp(now_ts).astimezone()
    if arguments.circadian_at is not None:
        minute_of_day = arguments.circadian_at[0] * 60.0 + arguments.circadian_at[1]
    else:
        minute_of_day = moment.hour * 60.0 + moment.minute + moment.second / 60.0

    if arguments.lat is not None and arguments.lon is not None:
        offset = moment.utcoffset()
        offset_minutes = int(offset.total_seconds() // 60) if offset is not None else 0
        sunrise_min, sunset_min = circadian.solar_times(
            moment.year, moment.month, moment.day, arguments.lat, arguments.lon, offset_minutes
        )
    else:
        sunrise_min = (
            arguments.sunrise[0] * 60 + arguments.sunrise[1] if arguments.sunrise is not None else 390
        )
        sunset_min = (
            arguments.sunset[0] * 60 + arguments.sunset[1] if arguments.sunset is not None else 1170
        )

    return circadian.evaluate_circadian(
        minute_of_day,
        sunrise_min=sunrise_min,
        sunset_min=sunset_min,
        min_kelvin=arguments.min_kelvin,
        max_kelvin=arguments.max_kelvin,
        min_brightness=arguments.min_brightness,
        max_brightness=arguments.max_brightness,
    )


async def _run_circadian(arguments: argparse.Namespace) -> int:
    if (arguments.lat is None) != (arguments.lon is None):
        raise CircadianError("--lat and --lon must be given together")
    if arguments.lat is not None and (arguments.sunrise is not None or arguments.sunset is not None):
        raise CircadianError("--lat/--lon cannot be combined with --sunrise or --sunset")
    if arguments.circadian_at is not None and arguments.watch:
        raise CircadianError("--at cannot be combined with --watch")
    if arguments.interval is not None and not arguments.watch:
        raise CircadianError("--interval requires --watch")
    if arguments.white_above is not None and arguments.white_above <= 0:
        raise CircadianError("--white-above must be a positive Kelvin value")
    interval = 300 if arguments.interval is None else arguments.interval

    light_name = getattr(arguments, "light", None)
    group_light: ResolvedLight | None = None
    if not arguments.dry_run and light_name is not None:
        registry = config.LightRegistry() if config.is_address(light_name) else config.load_lights()
        light = config.resolve_light(registry, light_name)
        if light.is_group:
            group_light = light
        else:
            arguments.address = light.addresses[0]

    async def apply_once() -> int:
        evaluated = _evaluate_circadian_now(arguments, _now())
        use_white = arguments.white_above is not None and evaluated.kelvin >= arguments.white_above
        mode = "white" if use_white else "rgb"
        hex_rgb = f"#{evaluated.rgb[0]:02x}{evaluated.rgb[1]:02x}{evaluated.rgb[2]:02x}"
        payload = {
            "kelvin": evaluated.kelvin,
            "rgb": hex_rgb,
            "brightness": evaluated.brightness,
            "phase": evaluated.phase,
            "sunrise": _format_minutes(evaluated.sunrise_minute),
            "sunset": _format_minutes(evaluated.sunset_minute),
            "mode": mode,
        }
        if arguments.json:
            print(json.dumps(payload, indent=2), flush=True)
        else:
            print(
                f"Circadian ({evaluated.phase}): {evaluated.kelvin}K ({hex_rgb}), "
                f"brightness {evaluated.brightness}, mode {mode} "
                f"(sunrise {payload['sunrise']}, sunset {payload['sunset']})",
                flush=True,
            )
        if arguments.dry_run:
            return EXIT_OK

        if use_white:
            opcode = COMMAND_WHITE
            params = white_parameters(evaluated.brightness)
            desc = f"circadian white {evaluated.kelvin}K, brightness {evaluated.brightness}"
        else:
            opcode = COMMAND_RGB
            params = rgb_parameters(*evaluated.rgb, evaluated.brightness)
            desc = f"circadian {evaluated.kelvin}K rgb {hex_rgb}, brightness {evaluated.brightness}"

        if arguments.watch and interval > 120:
            arguments.keepalive_seconds = 0.0

        if group_light is not None:
            saved_cmd = arguments.command
            try:
                if use_white:
                    arguments.command = "white"
                else:
                    arguments.command = "color"
                    arguments._resolved_rgb = evaluated.rgb
                return await _run_group(arguments, group_light, None, None)
            finally:
                arguments.command = saved_cmd
        socket_path = socket_path_for_address(arguments.address)
        await _send_command(arguments, socket_path, opcode, params, desc, report=not arguments.json)
        return EXIT_OK

    if not arguments.watch:
        return await apply_once()

    while True:
        code = await apply_once()
        if code != EXIT_OK:
            return code
        await asyncio.sleep(interval)


async def _run_serve(arguments: argparse.Namespace) -> int:
    token = arguments.token or os.environ.get("BLEMESHCTL_SERVE_TOKEN") or None
    mqtt_password = arguments.mqtt_password or os.environ.get("BLEMESHCTL_MQTT_PASSWORD") or None
    options = BridgeOptions(
        http_host=arguments.host,
        http_port=arguments.port,
        token=token,
        enable_http=not arguments.no_http,
        mesh_name=arguments.mesh_name,
        password=arguments.password,
        scan_timeout=arguments.scan_timeout,
        connect_timeout=arguments.connect_timeout,
        idle_timeout=arguments.keepalive_seconds,
        mqtt_broker=arguments.mqtt_broker,
        mqtt_port=arguments.mqtt_port,
        mqtt_username=arguments.mqtt_username,
        mqtt_password=mqtt_password,
        mqtt_tls=arguments.mqtt_tls,
        mqtt_prefix=arguments.mqtt_prefix,
        ha_discovery=arguments.ha_discovery,
        ha_discovery_prefix=arguments.ha_discovery_prefix,
    )
    server = MeshBridge(options)
    if options.enable_http:
        auth_note = "bearer token required" if options.token else "localhost only, no token"
        print(f"HTTP bridge listening on http://{options.http_host}:{options.http_port} ({auth_note})", flush=True)
    if options.mqtt_broker:
        print(f"MQTT bridge connecting to {options.mqtt_broker}:{options.mqtt_port} (prefix {options.mqtt_prefix})", flush=True)
    await server.serve_forever()
    return EXIT_OK


async def _open_color_stream_sender(
    arguments: argparse.Namespace,
) -> tuple[Callable[[int, int, int, int], Awaitable[None]], Callable[[], Awaitable[None]]]:
    """Build a persistent single-light or group RGB colour sender for live streaming."""

    orig_keepalive = float(getattr(arguments, "keepalive_seconds", 60.0) or 0.0)
    stream_args = argparse.Namespace(**vars(arguments))
    stream_args.keepalive_seconds = max(orig_keepalive, 10.0)

    light_name = getattr(arguments, "light", None)
    if light_name is not None:
        registry = config.LightRegistry() if config.is_address(light_name) else config.load_lights()
        light = config.resolve_light(registry, light_name)
        if light.is_group:
            wait = stream_args.wait_for_connection if stream_args.wait_for_connection_explicit else False
            plan = await _plan_group(stream_args, light)
            if not plan.addressable:
                raise BleMeshError(f"group {light.name} has no addressable lights")
            relay = _GroupRelay(stream_args, light, plan, wait=wait)

            async def send_group(red: int, green: int, blue: int, brightness: int) -> None:
                params = rgb_parameters(red, green, blue, brightness)
                await relay.send(COMMAND_RGB, params, f"rgb #{red:02x}{green:02x}{blue:02x}", False)

            async def close_group() -> None:
                if orig_keepalive == 0.0 and relay.gateway is not None:
                    try:
                        await request_daemon(
                            {"type": "stop"},
                            start_if_needed=False,
                            socket_path=socket_path_for_address(relay.gateway),
                        )
                    except (DaemonError, OSError):
                        pass

            return send_group, close_group
        stream_args.address = light.addresses[0]

    socket_path = socket_path_for_address(stream_args.address)
    sent_any = False

    async def send_single(red: int, green: int, blue: int, brightness: int) -> None:
        nonlocal sent_any
        params = rgb_parameters(red, green, blue, brightness)
        await _send_command(
            stream_args,
            socket_path,
            COMMAND_RGB,
            params,
            f"rgb #{red:02x}{green:02x}{blue:02x}",
            report=False,
        )
        sent_any = True

    async def close_single() -> None:
        if orig_keepalive == 0.0 and sent_any:
            try:
                await request_daemon({"type": "stop"}, start_if_needed=False, socket_path=socket_path)
            except (DaemonError, OSError):
                pass

    return send_single, close_single


async def _run_ambient(arguments: argparse.Namespace) -> int:
    backend = ambient.detect_capture_backend(arguments.backend)
    send_fn: Callable[[int, int, int, int], Awaitable[None]] | None = None
    close_fn: Callable[[], Awaitable[None]] | None = None
    if not arguments.dry_run:
        send_fn, close_fn = await _open_color_stream_sender(arguments)

    if not arguments.json:
        action = "dry-run" if arguments.dry_run else "streaming"
        print(
            f"Ambient {action} ({backend}, mode={arguments.mode}, interval={arguments.interval:g}s)",
            flush=True,
        )

    def on_sample(sample: ambient.AmbientSample) -> None:
        if arguments.json or sample.skipped_deadband:
            return
        hex_rgb = f"#{sample.rgb[0]:02x}{sample.rgb[1]:02x}{sample.rgb[2]:02x}"
        suffix = f" ({sample.send_ms:.1f} ms)" if sample.send_ms is not None else " (dry-run)"
        print(f"#{sample.frame}: {hex_rgb} brightness {sample.brightness}{suffix}", flush=True)

    try:
        stats = await ambient.run_ambient(
            backend=backend,
            mode=arguments.mode,
            interval=arguments.interval,
            smoothing=arguments.smoothing,
            min_change=arguments.min_change,
            brightness=arguments.brightness,
            auto_brightness=arguments.auto_brightness,
            min_brightness=arguments.min_brightness,
            count=arguments.count,
            dry_run=arguments.dry_run,
            send_color=send_fn,
            on_sample=on_sample,
        )
    finally:
        if close_fn is not None:
            await close_fn()

    last_hex = (
        f"#{stats.last_rgb[0]:02x}{stats.last_rgb[1]:02x}{stats.last_rgb[2]:02x}"
        if stats.last_rgb is not None
        else None
    )
    if arguments.json:
        payload = {
            "backend": stats.backend,
            "mode": stats.mode,
            "dry_run": bool(arguments.dry_run),
            "frames_sampled": stats.frames_sampled,
            "commands_sent": stats.commands_sent,
            "skipped_deadband": stats.skipped_deadband,
            "duration_seconds": round(stats.duration_seconds, 3),
            "effective_hz": round(stats.effective_hz, 2),
            "avg_send_ms": round(stats.avg_send_ms, 2) if stats.avg_send_ms is not None else None,
            "last_rgb": last_hex,
            "last_brightness": stats.last_brightness,
        }
        print(json.dumps(payload, indent=2), flush=True)
    else:
        print(
            f"Ambient stopped: sampled {stats.frames_sampled} frames, "
            f"sent {stats.commands_sent} ({stats.effective_hz:.2f} Hz), "
            f"skipped {stats.skipped_deadband} inside deadband.",
            flush=True,
        )
    return EXIT_OK


def _parse_audio_base_color(value: str) -> tuple[int, int, int]:
    lowered = value.strip().lower()
    if lowered in NAMED_COLORS:
        return NAMED_COLORS[lowered]
    return parse_rgb(value)


async def _run_audio(arguments: argparse.Namespace) -> int:
    backend = audio.detect_audio_backend(arguments.backend)
    base_color = _parse_audio_base_color(arguments.color)
    send_fn: Callable[[int, int, int, int], Awaitable[None]] | None = None
    close_fn: Callable[[], Awaitable[None]] | None = None
    if not arguments.dry_run:
        send_fn, close_fn = await _open_color_stream_sender(arguments)

    if not arguments.json:
        action = "dry-run" if arguments.dry_run else "streaming"
        print(
            f"Audio {action} ({backend}, source={arguments.source}, mode={arguments.mode}, "
            f"min-interval={arguments.interval:g}s)",
            flush=True,
        )

    def on_command(frame: audio.AudioFrame, cmd: audio.AudioCommand, send_ms: float | None) -> None:
        if arguments.json:
            return
        hex_rgb = f"#{cmd.red:02x}{cmd.green:02x}{cmd.blue:02x}"
        suffix = f" ({send_ms:.1f} ms)" if send_ms is not None else " (dry-run)"
        print(f"rms={frame.rms:.3f} -> {hex_rgb} brightness {cmd.brightness}{suffix}", flush=True)

    try:
        stats = await audio.run_audio(
            backend=backend,
            source=arguments.source,
            mode=arguments.mode,
            base_color=base_color,
            interval=arguments.interval,
            smoothing=arguments.smoothing,
            min_change=arguments.min_change,
            min_brightness=arguments.min_brightness,
            max_brightness=arguments.max_brightness,
            duration=arguments.duration,
            dry_run=arguments.dry_run,
            send_color=send_fn,
            on_command=on_command,
        )
    finally:
        if close_fn is not None:
            await close_fn()

    last_hex = (
        f"#{stats.last_command.red:02x}{stats.last_command.green:02x}{stats.last_command.blue:02x}"
        if stats.last_command is not None
        else None
    )
    if arguments.json:
        payload = {
            "backend": stats.backend,
            "source": stats.source,
            "mode": stats.mode,
            "dry_run": bool(arguments.dry_run),
            "frames_analyzed": stats.frames_analyzed,
            "commands_sent": stats.commands_sent,
            "skipped_rate_limit": stats.skipped_rate_limit,
            "skipped_deadband": stats.skipped_deadband,
            "duration_seconds": round(stats.duration_seconds, 3),
            "effective_hz": round(stats.effective_hz, 2),
            "min_send_ms": round(stats.min_send_ms, 2) if stats.min_send_ms is not None else None,
            "avg_send_ms": round(stats.avg_send_ms, 2) if stats.avg_send_ms is not None else None,
            "max_send_ms": round(stats.max_send_ms, 2) if stats.max_send_ms is not None else None,
            "last_rgb": last_hex,
            "last_brightness": stats.last_command.brightness if stats.last_command is not None else None,
        }
        print(json.dumps(payload, indent=2), flush=True)
    else:
        latency_part = ""
        if stats.avg_send_ms is not None and stats.min_send_ms is not None and stats.max_send_ms is not None:
            latency_part = (
                f", latency avg {stats.avg_send_ms:.1f} ms "
                f"(min {stats.min_send_ms:.1f}, max {stats.max_send_ms:.1f})"
            )
        print(
            f"Audio stopped: analyzed {stats.frames_analyzed} frames, sent {stats.commands_sent} "
            f"({stats.effective_hz:.2f} Hz{latency_part}; "
            f"skipped {stats.skipped_rate_limit} rate-limit, {stats.skipped_deadband} deadband).",
            flush=True,
        )
    return EXIT_OK


async def run(arguments: argparse.Namespace) -> int:
    if arguments.command == "scan":
        if arguments.timeout <= 0:
            raise BleMeshError("--timeout must be positive")
        lights = await discover_lights(arguments.timeout)
        aliases = _aliases_by_address()
        if arguments.json:
            payload = [_light_to_dict(light, aliases.get(light.info.address.upper(), ())) for light in lights]
            print(json.dumps(payload, indent=2))
            return EXIT_OK if lights else EXIT_FAILURE
        if not lights:
            print("No compatible Telink lights found.")
            return EXIT_FAILURE
        for light in lights:
            print(_format_light(light, aliases.get(light.info.address.upper(), ())))
        return EXIT_OK
    if arguments.command == "completions":
        sys.stdout.write(completions.render_completions(arguments.shell, build_parser()))
        return EXIT_OK
    if arguments.command == "flash":
        return await _run_flash(arguments)
    if arguments.command == "circadian":
        return await _run_circadian(arguments)
    if arguments.command == "serve":
        return await _run_serve(arguments)
    if arguments.command == "ambient":
        return await _run_ambient(arguments)
    if arguments.command == "audio":
        return await _run_audio(arguments)
    if arguments.command == "state":
        return await _run_state(arguments)
    if arguments.command == "doctor":
        return await _run_doctor(arguments)
    if arguments.command == "probe-state":
        return await _run_probe_state(arguments)
    if arguments.command == "alias":
        return _run_alias_command(arguments)
    if arguments.command == "group":
        return _run_group_command(arguments)
    if arguments.command == "scene" and arguments.scene_action != "apply":
        return _run_scene_command(arguments)
    if arguments.command == "timers":
        return timers.run_timers_command(arguments)
    if arguments.command == "sunrise" or getattr(arguments, "delay_seconds", None) is not None:
        return _schedule_command(arguments)

    # Compile before locating or starting the daemon, so a bad final line
    # cannot result in earlier valid lines being sent to a light.
    if arguments.command == "script":
        source: str | None = str(arguments.script)
        program = load_script(arguments.script)
    elif arguments.command == "scene":
        source = config.scene_source(arguments.name)
        program = config.load_scene(arguments.name)
    elif arguments.command == "fade":
        source = "fade"
        program = parse_script(_fade_text(arguments)[0], source)
    else:
        source, program = None, None

    # Resolve --light to MAC addresses before any socket path or request
    # address is derived from it. Each MAC has its own daemon socket.
    light_name = getattr(arguments, "light", None)
    if light_name is not None:
        # A raw MAC needs no stored names, so a broken lights.json cannot block it.
        registry = config.LightRegistry() if config.is_address(light_name) else config.load_lights()
        light = config.resolve_light(registry, light_name)
        if light.is_group:
            return await _run_group(arguments, light, source, program)
        arguments.address = light.addresses[0]

    socket_path = socket_path_for_address(arguments.address)
    if arguments.command == "daemon":
        as_json = bool(getattr(arguments, "json", False))
        try:
            response = await request_daemon(
                {"type": arguments.action},
                start_if_needed=False,
                socket_path=socket_path,
            )
        except DaemonError:
            if arguments.action == "status":
                if as_json:
                    print(json.dumps(_daemon_status_dict(None, socket_path), indent=2))
                else:
                    print("No keepalive daemon is running.")
                return EXIT_FAILURE
            print("No keepalive daemon was running.")
            return EXIT_OK
        if arguments.action == "stop":
            print("Keepalive daemon stopped.")
        elif as_json:
            print(json.dumps(_daemon_status_dict(response, socket_path), indent=2))
        elif response["connected"]:
            print(
                f"Keepalive daemon connected to {response['address']} "
                f"(mesh 0x{response['mesh_address']:04x}; "
                f"expires after {response['idle_timeout']:g}s of inactivity)."
            )
        else:
            print("Keepalive daemon is starting a Bluetooth connection.")
        return EXIT_OK

    if program is not None:
        assert source is not None
        max_runtime = getattr(arguments, "max_runtime", None)
        await _run_program(
            source,
            program,
            _single_light_dispatcher(arguments, socket_path),
            max_runtime_seconds=max_runtime,
        )
        return EXIT_OK

    opcode, parameters, description = _one_shot_command(arguments)
    await _send_command(arguments, socket_path, opcode, parameters, description)
    return EXIT_OK


def main() -> None:
    parser = build_parser()
    arguments = parser.parse_args()
    try:
        raise SystemExit(asyncio.run(run(arguments)))
    except (
        AmbientError,
        AudioError,
        BleMeshError,
        BridgeError,
        CircadianError,
        ConfigError,
        DaemonError,
        ImageError,
        MqttError,
        ScriptError,
        TelinkProtocolError,
        timers.TimerError,
    ) as exc:
        parser.exit(EXIT_ERROR, f"blemeshctl: error: {exc}\n")
    except KeyboardInterrupt:
        parser.exit(EXIT_INTERRUPTED, "blemeshctl: interrupted\n")


if __name__ == "__main__":
    main()
