from __future__ import annotations

import argparse
import asyncio
import io
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from typing import Any
from unittest.mock import patch

from blemeshctl import doctor
from blemeshctl.cli import _run_doctor, build_parser
from blemeshctl.client import BleMeshError, DiscoveredLight, InitialConnectionError
from blemeshctl.doctor import (
    FAIL,
    OK,
    SKIP,
    WARN,
    AdapterState,
    BluezState,
    BluezUnavailableError,
    DoctorOptions,
    DoctorProbes,
    RfkillState,
    adapters_from_objects,
    read_rfkill,
    run_doctor,
)
from blemeshctl.protocol import AdvertisementInfo, LoginRejectedError, TelinkProtocolError

DESK = "A4:C1:38:93:1B:72"
SHELF = "00:11:22:33:44:55"
POWERED = BluezState(running=True, adapters=[AdapterState("hci0", "14:13:33:84:36:F8", True, "on")])


def light(address: str = DESK, rssi: int | None = -60) -> DiscoveredLight:
    info = AdvertisementInfo(
        address=address,
        name="BleMesh",
        mesh_uuid=0x0211,
        product_uuid=0x0004,
        status=0x01,
        mesh_address=0x0067,
        rssi=rssi,
    )
    return DiscoveredLight(device=object(), info=info)


class FakeProbes:
    """Answers for every probe; record the login calls."""

    def __init__(
        self,
        *,
        platform: str = "linux",
        bluez: BluezState | Exception = POWERED,
        rfkill: RfkillState = RfkillState(),
        daemon: dict[str, Any] | None = None,
        lights: list[DiscoveredLight] | Exception | None = None,
        login_error: Exception | None = None,
    ) -> None:
        self.bluez_state = bluez
        self.rfkill_state = rfkill
        self.daemon = daemon
        self.lights = [light()] if lights is None else lights
        self.login_error = login_error
        self.logins: list[tuple[str, str, str, float]] = []
        self.scans: list[float] = []
        self.probes = DoctorProbes(
            platform=platform,
            bluez=self._bluez,
            rfkill=lambda: self.rfkill_state,
            daemon_status=self._daemon,
            discover=self._discover,
            login=self._login,
        )

    async def _bluez(self) -> BluezState:
        if isinstance(self.bluez_state, Exception):
            raise self.bluez_state
        return self.bluez_state

    async def _daemon(self, address: str) -> dict[str, Any] | None:
        return self.daemon

    async def _discover(self, timeout: float) -> list[DiscoveredLight]:
        self.scans.append(timeout)
        if isinstance(self.lights, Exception):
            raise self.lights
        return self.lights

    async def _login(self, target: DiscoveredLight, mesh_name: str, password: str, timeout: float) -> None:
        self.logins.append((target.info.address, mesh_name, password, timeout))
        if self.login_error is not None:
            raise self.login_error


def check(fake: FakeProbes, **options: Any) -> list[doctor.CheckResult]:
    return asyncio.run(run_doctor(DoctorOptions(**options), fake.probes))


class DoctorCheckTests(unittest.TestCase):
    def outcomes(self, results: list[doctor.CheckResult]) -> list[str]:
        return [result.outcome for result in results]

    def test_everything_passes_for_one_visible_light(self) -> None:
        fake = FakeProbes()
        results = check(fake, mesh_name="MyMesh", password="secret", scan_timeout=4.0, connect_timeout=9.0)
        self.assertEqual(self.outcomes(results), [OK, OK, OK, OK])
        self.assertIn("RSSI -60 dBm", results[2].detail)
        self.assertEqual(fake.scans, [4.0])
        self.assertEqual(fake.logins, [(DESK, "MyMesh", "secret", 9.0)])
        self.assertFalse(doctor.failed(results))
        self.assertTrue(all("secret" not in result.detail for result in results))

    def test_other_platforms_stop_at_once(self) -> None:
        fake = FakeProbes(platform="darwin")
        results = check(fake)
        self.assertEqual(self.outcomes(results), [FAIL])
        self.assertIn("Linux", results[0].fix)
        self.assertEqual(fake.scans, [])

    def test_unreachable_system_bus(self) -> None:
        results = check(FakeProbes(bluez=BluezUnavailableError("no socket")))
        self.assertEqual(self.outcomes(results), [FAIL])
        self.assertIn("no socket", results[0].detail)
        self.assertIn("systemctl status dbus", results[0].fix)

    def test_bluez_not_running(self) -> None:
        fake = FakeProbes(bluez=BluezState(running=False))
        results = check(fake)
        self.assertEqual(self.outcomes(results), [FAIL])
        self.assertIn("systemctl enable --now bluetooth", results[0].fix)
        self.assertEqual(fake.scans, [])

    def test_no_adapter(self) -> None:
        results = check(FakeProbes(bluez=BluezState(running=True)))
        self.assertEqual(self.outcomes(results), [OK, FAIL])
        self.assertIn("No Bluetooth adapter", results[1].detail)
        self.assertIn("dmesg", results[1].fix)

    def test_no_adapter_with_a_hardware_block(self) -> None:
        results = check(FakeProbes(bluez=BluezState(running=True), rfkill=RfkillState(hard_blocked=True)))
        self.assertIn("hardware switch", results[1].fix)

    def test_adapter_off(self) -> None:
        off = BluezState(running=True, adapters=[AdapterState("hci0", None, False, "off")])
        fake = FakeProbes(bluez=off)
        results = check(fake)
        self.assertEqual(self.outcomes(results), [OK, FAIL])
        self.assertEqual(results[1].fix, "Switch the adapter on: bluetoothctl power on")
        self.assertEqual(fake.scans, [])

    def test_adapter_blocked_by_rfkill(self) -> None:
        blocked = BluezState(running=True, adapters=[AdapterState("hci0", None, False, "off-blocked")])
        self.assertIn("rfkill unblock bluetooth", check(FakeProbes(bluez=blocked))[1].fix)
        off = BluezState(running=True, adapters=[AdapterState("hci0", None, False, None)])
        self.assertIn("rfkill unblock bluetooth", check(FakeProbes(bluez=off, rfkill=RfkillState(soft_blocked=True)))[1].fix)
        self.assertIn("hardware switch", check(FakeProbes(bluez=off, rfkill=RfkillState(hard_blocked=True)))[1].fix)

    def test_a_powered_second_adapter_is_enough(self) -> None:
        two = BluezState(
            running=True,
            adapters=[AdapterState("hci0", None, False, "off"), AdapterState("hci1", "AA:BB:CC:DD:EE:FF", True)],
        )
        results = check(FakeProbes(bluez=two))
        self.assertIn("hci1", results[1].detail)
        self.assertFalse(doctor.failed(results))

    def test_scan_error(self) -> None:
        results = check(FakeProbes(lights=BleMeshError("org.bluez.Error.InProgress")))
        self.assertEqual(self.outcomes(results), [OK, OK, FAIL])
        self.assertIn("InProgress", results[2].detail)
        self.assertIn("systemctl restart bluetooth", results[2].fix)

    def test_no_light_advertising(self) -> None:
        fake = FakeProbes(lights=[])
        results = check(fake, scan_timeout=8.0)
        self.assertEqual(self.outcomes(results), [OK, OK, FAIL])
        self.assertIn("8s scan", results[2].detail)
        self.assertIn("close the phone app", results[2].fix)
        self.assertEqual(fake.logins, [])

    def test_chosen_light_not_advertising_lists_the_others(self) -> None:
        fake = FakeProbes(lights=[light(SHELF, -70)])
        results = check(fake, address=DESK.lower())
        self.assertEqual(results[-1].outcome, FAIL)
        self.assertIn(f"{DESK} was not advertising", results[-1].detail)
        self.assertIn(SHELF, results[-1].detail)
        self.assertEqual(fake.logins, [])

    def test_chosen_light_among_several(self) -> None:
        fake = FakeProbes(lights=[light(SHELF, -70), light(DESK, -50)])
        results = check(fake, address=DESK)
        self.assertEqual(self.outcomes(results), [OK, OK, OK, OK])
        self.assertEqual([login[0] for login in fake.logins], [DESK])

    def test_several_lights_skip_the_login(self) -> None:
        fake = FakeProbes(lights=[light(SHELF), light(DESK)])
        results = check(fake)
        self.assertEqual(self.outcomes(results), [OK, OK, OK, SKIP])
        self.assertIn("2 compatible lights", results[2].detail)
        self.assertIn("--address", results[3].fix)
        self.assertEqual(fake.logins, [])
        self.assertFalse(doctor.failed(results))

    def test_weak_signal_warns_but_still_logs_in(self) -> None:
        fake = FakeProbes(lights=[light(rssi=-91)])
        results = check(fake)
        self.assertEqual(self.outcomes(results), [OK, OK, WARN, OK])
        self.assertIn("weak", results[2].detail)
        self.assertEqual(len(fake.logins), 1)

    def test_unknown_rssi_is_not_a_warning(self) -> None:
        results = check(FakeProbes(lights=[light(rssi=None)]))
        self.assertEqual(results[2].outcome, OK)
        self.assertIn("RSSI unknown", results[2].detail)

    def test_rejected_login(self) -> None:
        results = check(FakeProbes(login_error=LoginRejectedError("the light rejected the mesh name or password")))
        self.assertEqual(self.outcomes(results), [OK, OK, OK, FAIL])
        self.assertIn("rejected the mesh name or password", results[3].detail)
        self.assertIn("--mesh-name and --password", results[3].fix)

    def test_unexpected_login_reply(self) -> None:
        results = check(FakeProbes(login_error=TelinkProtocolError("unexpected Telink pairing response")))
        self.assertEqual(results[3].outcome, FAIL)
        self.assertIn("unexpected Telink pairing response", results[3].detail)

    def test_connection_failure(self) -> None:
        error = InitialConnectionError("Bluetooth connection attempt failed: le-connection-abort-by-local")
        results = check(FakeProbes(login_error=error))
        self.assertEqual(results[3].outcome, FAIL)
        self.assertIn("le-connection-abort-by-local", results[3].detail)
        self.assertIn(f"bluetoothctl remove {DESK}", results[3].fix)

    def test_daemon_connection_skips_scan_and_login(self) -> None:
        fake = FakeProbes(daemon={"connected": True, "address": DESK, "mesh_address": 0x67})
        results = check(fake, address=DESK)
        self.assertEqual(self.outcomes(results), [OK, OK, OK, SKIP])
        self.assertIn("keepalive daemon", results[2].detail)
        self.assertIn(f"daemon stop --address {DESK}", results[3].fix)
        self.assertEqual(fake.scans, [])
        self.assertEqual(fake.logins, [])

    def test_daemon_still_connecting_does_not_skip(self) -> None:
        fake = FakeProbes(daemon={"connected": False})
        results = check(fake, address=DESK)
        self.assertEqual(self.outcomes(results), [OK, OK, OK, OK])
        self.assertEqual(len(fake.logins), 1)

    def test_report_sees_each_result_in_order(self) -> None:
        seen: list[doctor.CheckResult] = []
        results = asyncio.run(run_doctor(DoctorOptions(), FakeProbes().probes, report=seen.append))
        self.assertEqual(seen, results)

    def test_format(self) -> None:
        self.assertEqual(doctor.format_result(doctor.CheckResult(OK, "BlueZ is running")), "ok    BlueZ is running")
        self.assertEqual(
            doctor.format_result(doctor.CheckResult(FAIL, "off", "power on")),
            "FAIL  off\n      Fix: power on",
        )


class Variant:
    def __init__(self, value: Any) -> None:
        self.value = value


class SystemProbeTests(unittest.TestCase):
    def test_adapters_from_managed_objects(self) -> None:
        objects = {
            "/org/bluez": {"org.bluez.AgentManager1": {}},
            "/org/bluez/hci1": {
                "org.bluez.Adapter1": {"Address": Variant("AA:BB:CC:DD:EE:FF"), "Powered": Variant(False)}
            },
            "/org/bluez/hci0": {
                "org.bluez.Adapter1": {
                    "Address": Variant("14:13:33:84:36:F8"),
                    "Powered": Variant(True),
                    "PowerState": Variant("on"),
                }
            },
            "/org/bluez/hci0/dev_A4_C1_38_93_1B_72": {"org.bluez.Device1": {"Address": Variant(DESK)}},
        }
        self.assertEqual(
            adapters_from_objects(objects),
            [
                AdapterState("hci0", "14:13:33:84:36:F8", True, "on"),
                AdapterState("hci1", "AA:BB:CC:DD:EE:FF", False, None),
            ],
        )

    def test_rfkill_reads_bluetooth_switches_only(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name, kind, soft, hard in (("rfkill0", "wlan", "1", "1"), ("rfkill1", "bluetooth", "1", "0")):
                entry = root / name
                entry.mkdir()
                (entry / "type").write_text(kind + "\n")
                (entry / "soft").write_text(soft + "\n")
                (entry / "hard").write_text(hard + "\n")
            self.assertEqual(read_rfkill(root), RfkillState(soft_blocked=True, hard_blocked=False))
            self.assertEqual(read_rfkill(root / "missing"), RfkillState())


class DoctorCliTests(unittest.TestCase):
    def run_cli(self, *argv: str, fake: FakeProbes) -> tuple[int, str]:
        arguments = build_parser().parse_args(["doctor", *argv])
        output = io.StringIO()
        with redirect_stdout(output):
            code = asyncio.run(_run_doctor(arguments, fake.probes))
        return code, output.getvalue()

    def test_parser_defaults(self) -> None:
        arguments = build_parser().parse_args(["doctor"])
        self.assertEqual((arguments.timeout, arguments.connect_timeout), (8.0, 20.0))
        self.assertEqual((arguments.mesh_name, arguments.password), ("BleMesh", "mesh123"))

    def test_success_exits_zero(self) -> None:
        code, output = self.run_cli("--address", DESK, fake=FakeProbes())
        self.assertEqual(code, 0)
        self.assertIn("ok    BlueZ is running", output)
        self.assertTrue(output.endswith("No problems found.\n"))

    def test_failure_exits_one(self) -> None:
        code, output = self.run_cli(fake=FakeProbes(lights=[]))
        self.assertEqual(code, 1)
        self.assertIn("FAIL  No compatible light", output)
        self.assertIn("      Fix: ", output)

    def test_light_alias_resolves_to_its_address(self) -> None:
        fake = FakeProbes(lights=[light(SHELF), light(DESK)])
        with tempfile.TemporaryDirectory() as directory, patch.dict("os.environ", {"XDG_CONFIG_HOME": directory}):
            from blemeshctl import config

            config.add_alias("desk", DESK)
            config.add_group("office", ["desk", SHELF])
            code, _ = self.run_cli("--light", "desk", fake=fake)
            self.assertEqual(code, 0)
            self.assertEqual([login[0] for login in fake.logins], [DESK])
            with self.assertRaisesRegex(BleMeshError, "one light"):
                self.run_cli("--light", "office", fake=fake)

    def test_bad_timeout(self) -> None:
        with self.assertRaisesRegex(BleMeshError, "--timeout"):
            self.run_cli("--timeout", "0", fake=FakeProbes())


if __name__ == "__main__":
    unittest.main()
