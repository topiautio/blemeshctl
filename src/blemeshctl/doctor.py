"""``blemeshctl doctor``: find out why lights cannot be reached.

Each check reports ``ok``, ``warn``, ``FAIL`` or ``skip`` with a short detail,
and a failure carries one concrete fix. Checks run in order and stop at the
first failed prerequisite, because later ones cannot succeed without it. The
probes that touch the system are injectable, so every check can be tested
without Bluetooth hardware. Nothing that changes a light is ever sent: the
login check connects, authenticates, and disconnects.
"""

from __future__ import annotations

import sys
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from .client import BleMeshError, DiscoveredLight, discover_lights, verify_login
from .daemon import DaemonError, request_daemon, socket_path_for_address
from .protocol import DEFAULT_MESH_NAME, DEFAULT_PASSWORD, LoginRejectedError, TelinkProtocolError

OK = "ok"
WARN = "warn"
FAIL = "FAIL"
SKIP = "skip"

# Below this the light is usually still reachable, but connections start to fail.
WEAK_RSSI_DBM = -85

BLUEZ_SERVICE = "org.bluez"
ADAPTER_INTERFACE = "org.bluez.Adapter1"
RFKILL_ROOT = Path("/sys/class/rfkill")


class BluezUnavailableError(RuntimeError):
    """The D-Bus system bus could not be asked about BlueZ."""


@dataclass(frozen=True)
class AdapterState:
    """One BlueZ adapter, from its ``org.bluez.Adapter1`` properties."""

    name: str
    address: str | None
    powered: bool
    power_state: str | None = None


@dataclass(frozen=True)
class BluezState:
    running: bool
    adapters: list[AdapterState] = field(default_factory=list)


@dataclass(frozen=True)
class RfkillState:
    """Whether any Bluetooth radio is blocked in software or by a switch."""

    soft_blocked: bool = False
    hard_blocked: bool = False


@dataclass(frozen=True)
class CheckResult:
    outcome: str
    detail: str
    fix: str | None = None


@dataclass
class DoctorOptions:
    address: str | None = None
    mesh_name: str = DEFAULT_MESH_NAME
    password: str = DEFAULT_PASSWORD
    scan_timeout: float = 8.0
    connect_timeout: float = 20.0


@dataclass
class DoctorProbes:
    """What the checks ask the system; tests replace these."""

    platform: str = sys.platform
    bluez: Callable[[], Awaitable[BluezState]] = field(default=lambda: read_bluez_state())
    rfkill: Callable[[], RfkillState] = field(default=lambda: read_rfkill())
    daemon_status: Callable[[str], Awaitable[dict[str, Any] | None]] = field(
        default=lambda address: keepalive_status(address)
    )
    discover: Callable[[float], Awaitable[list[DiscoveredLight]]] = discover_lights
    login: Callable[[DiscoveredLight, str, str, float], Awaitable[None]] = verify_login


def adapters_from_objects(objects: dict[str, dict[str, dict[str, Any]]]) -> list[AdapterState]:
    """Pick BlueZ adapters out of a ``GetManagedObjects`` reply.

    Property values may be D-Bus variants (with ``.value``) or plain values.
    """

    def plain(value: Any) -> Any:
        return getattr(value, "value", value)

    adapters = []
    for path, interfaces in sorted(objects.items()):
        properties = interfaces.get(ADAPTER_INTERFACE)
        if properties is None:
            continue
        address = plain(properties.get("Address"))
        power_state = plain(properties.get("PowerState"))
        adapters.append(
            AdapterState(
                name=path.rsplit("/", 1)[-1],
                address=str(address) if address is not None else None,
                powered=bool(plain(properties.get("Powered", False))),
                power_state=str(power_state) if power_state is not None else None,
            )
        )
    return adapters


async def read_bluez_state() -> BluezState:
    """Ask the D-Bus system bus whether BlueZ runs, and for its adapters."""

    try:
        from dbus_fast import BusType, Message, MessageType
        from dbus_fast.aio import MessageBus
    except ImportError as exc:  # pragma: no cover - bleak installs dbus-fast on Linux
        raise BluezUnavailableError(f"the dbus-fast package is missing ({exc})") from exc

    try:
        bus = await MessageBus(bus_type=BusType.SYSTEM).connect()
    except Exception as exc:
        raise BluezUnavailableError(str(exc) or exc.__class__.__name__) from exc
    try:
        reply = await bus.call(
            Message(
                destination="org.freedesktop.DBus",
                path="/org/freedesktop/DBus",
                interface="org.freedesktop.DBus",
                member="NameHasOwner",
                signature="s",
                body=[BLUEZ_SERVICE],
            )
        )
        if reply.message_type == MessageType.ERROR:
            raise BluezUnavailableError(f"D-Bus refused NameHasOwner: {reply.error_name}")
        if not reply.body[0]:
            return BluezState(running=False)
        reply = await bus.call(
            Message(
                destination=BLUEZ_SERVICE,
                path="/",
                interface="org.freedesktop.DBus.ObjectManager",
                member="GetManagedObjects",
            )
        )
        if reply.message_type == MessageType.ERROR:
            raise BluezUnavailableError(f"BlueZ refused GetManagedObjects: {reply.error_name}")
        return BluezState(running=True, adapters=adapters_from_objects(reply.body[0]))
    finally:
        bus.disconnect()


def read_rfkill(root: Path = RFKILL_ROOT) -> RfkillState:
    """Read the kernel's rfkill switches for Bluetooth radios; unreadable means unblocked."""

    soft = hard = False
    try:
        entries = sorted(root.iterdir())
    except OSError:
        return RfkillState()
    for entry in entries:
        try:
            if (entry / "type").read_text().strip() != "bluetooth":
                continue
            soft = soft or (entry / "soft").read_text().strip() == "1"
            hard = hard or (entry / "hard").read_text().strip() == "1"
        except OSError:
            continue
    return RfkillState(soft_blocked=soft, hard_blocked=hard)


async def keepalive_status(address: str) -> dict[str, Any] | None:
    """The keepalive daemon's status for ``address``, or None when none runs."""

    try:
        return await request_daemon(
            {"type": "status"}, start_if_needed=False, socket_path=socket_path_for_address(address)
        )
    except DaemonError:
        return None


def _describe_light(light: DiscoveredLight) -> str:
    info = light.info
    rssi = "RSSI unknown" if info.rssi is None else f"RSSI {info.rssi} dBm"
    return f"{info.address} (mesh 0x{info.mesh_address:04x}, {rssi})"


NOT_ADVERTISING_FIX = (
    "Check that the light has power. A light stops advertising while another device is connected "
    "to it, so close the phone app and any other controller. Then move the computer closer and run "
    "doctor again."
)


async def run_doctor(
    options: DoctorOptions,
    probes: DoctorProbes | None = None,
    report: Callable[[CheckResult], None] = lambda result: None,
) -> list[CheckResult]:
    """Run the checks in order and return their results; ``report`` sees each as it finishes."""

    probes = probes or DoctorProbes()
    results: list[CheckResult] = []

    def add(outcome: str, detail: str, fix: str | None = None) -> CheckResult:
        result = CheckResult(outcome, detail, fix)
        results.append(result)
        report(result)
        return result

    if not probes.platform.startswith("linux"):
        add(FAIL, f"blemeshctl needs Linux and BlueZ; this system is {probes.platform}",
            "Run blemeshctl on a Linux computer with a Bluetooth adapter.")
        return results

    try:
        bluez = await probes.bluez()
    except BluezUnavailableError as exc:
        add(FAIL, f"Could not ask the D-Bus system bus about BlueZ: {exc}",
            "Check that D-Bus runs (systemctl status dbus) and that this session can reach the system bus.")
        return results
    if not bluez.running:
        add(FAIL, "BlueZ (bluetoothd) is not running",
            "Install BlueZ and start it: sudo systemctl enable --now bluetooth")
        return results
    add(OK, "BlueZ is running")

    rfkill = probes.rfkill()
    if not bluez.adapters:
        fix = "Plug in or enable a Bluetooth adapter, then check that the kernel found it: dmesg | grep -i bluetooth"
        if rfkill.hard_blocked:
            fix = "A hardware switch or airplane mode blocks Bluetooth; turn Bluetooth on with it."
        add(FAIL, "No Bluetooth adapter was found", fix)
        return results
    powered = [adapter for adapter in bluez.adapters if adapter.powered]
    if not powered:
        adapter = bluez.adapters[0]
        if rfkill.hard_blocked:
            fix = "A hardware switch or airplane mode blocks Bluetooth; turn Bluetooth on with it."
        elif rfkill.soft_blocked or adapter.power_state == "off-blocked":
            fix = "Bluetooth is blocked by rfkill: rfkill unblock bluetooth"
        else:
            fix = "Switch the adapter on: bluetoothctl power on"
        add(FAIL, f"Bluetooth adapter {adapter.name} is off", fix)
        return results
    adapter = powered[0]
    add(OK, f"Bluetooth adapter {adapter.name} ({adapter.address or 'address unknown'}) is on")

    address = options.address.upper() if options.address else None
    if address is not None:
        status = await probes.daemon_status(address)
        if status is not None and status.get("connected"):
            add(OK, f"A keepalive daemon is connected and logged in to {address} "
                f"(mesh 0x{status['mesh_address']:04x})")
            add(SKIP, "Scan and login: a connected light does not advertise",
                f"To test from scratch, stop the daemon first: blemeshctl daemon stop --address {address}")
            return results

    try:
        lights = await probes.discover(options.scan_timeout)
    except Exception as exc:
        add(FAIL, f"Scanning failed: {exc}",
            "Another program may be scanning, or BlueZ is stuck. Retry, or restart it: "
            "sudo systemctl restart bluetooth")
        return results

    if address is not None:
        target = next((light for light in lights if light.info.address.upper() == address), None)
        if target is None:
            others = ", ".join(_describe_light(light) for light in lights)
            detail = f"{address} was not advertising during a {options.scan_timeout:g}s scan"
            if others:
                detail += f"; other compatible lights: {others}"
            add(FAIL, detail, NOT_ADVERTISING_FIX)
            return results
    elif not lights:
        add(FAIL, f"No compatible light was advertising during a {options.scan_timeout:g}s scan",
            NOT_ADVERTISING_FIX)
        return results
    elif len(lights) > 1:
        add(OK, f"Found {len(lights)} compatible lights: " + ", ".join(_describe_light(light) for light in lights))
        add(SKIP, "Login: several lights are visible",
            "Pass --address with one of the addresses above to test the login.")
        return results
    else:
        target = lights[0]

    rssi = target.info.rssi
    if rssi is not None and rssi < WEAK_RSSI_DBM:
        add(WARN, f"{_describe_light(target)} is advertising, but the signal is weak",
            "Move the computer or the adapter closer to the light; connections may fail at this level.")
    else:
        add(OK, f"{_describe_light(target)} is advertising")

    try:
        await probes.login(target, options.mesh_name, options.password, options.connect_timeout)
    except LoginRejectedError:
        add(FAIL, f"{target.info.address} rejected the mesh name or password",
            "Check --mesh-name and --password. The defaults (BleMesh and mesh123) are what the tested light "
            "uses; a light set up with another app may use that app's mesh name and password.")
        return results
    except TelinkProtocolError as exc:
        add(FAIL, f"{target.info.address} answered the login with something unexpected: {exc}",
            "Retry. If it keeps happening, the light may not speak this Telink protocol, or the mesh name "
            "or password may be wrong; check --mesh-name and --password.")
        return results
    except (BleMeshError, Exception) as exc:
        add(FAIL, f"Could not connect to {target.info.address}: {exc}",
            "Make sure no other device is connected to the light and retry. If it keeps failing, clear "
            f"BlueZ's cached entry with: bluetoothctl remove {target.info.address}")
        return results
    add(OK, f"Logged in to {target.info.address} with mesh name '{options.mesh_name}'; nothing was sent to the light")
    return results


def format_result(result: CheckResult) -> str:
    line = f"{result.outcome:<5} {result.detail}"
    if result.fix:
        line += f"\n      Fix: {result.fix}"
    return line


def failed(results: list[CheckResult]) -> bool:
    return any(result.outcome == FAIL for result in results)
