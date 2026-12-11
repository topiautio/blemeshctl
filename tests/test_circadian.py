from __future__ import annotations

import asyncio
import io
import json
import os
import tempfile
import unittest
from contextlib import redirect_stdout
from datetime import datetime
from pathlib import Path
from unittest.mock import AsyncMock, patch

from blemeshctl.circadian import CircadianError, evaluate_circadian, kelvin_to_rgb, solar_times
from blemeshctl.cli import build_parser, run
from blemeshctl.protocol import COMMAND_RGB, COMMAND_WHITE, rgb_parameters, white_parameters


class CircadianMathTests(unittest.TestCase):
    def test_kelvin_to_rgb_golden_vectors_shared_with_android(self) -> None:
        # Shared with android/.../color/CircadianCurveTest.kt
        vectors = {
            1500: (255, 108, 0),
            2200: (255, 146, 39),
            2700: (255, 167, 87),
            4000: (255, 206, 166),
            6000: (255, 246, 237),
            6500: (255, 254, 250),
            8000: (221, 230, 255),
        }
        for kelvin, expected in vectors.items():
            with self.subTest(kelvin=kelvin):
                self.assertEqual(kelvin_to_rgb(kelvin), expected)

    def test_circadian_curve_follows_day_cycle_and_clamps_bounds(self) -> None:
        # Night (02:00 = 120m): min kelvin, min brightness
        night = evaluate_circadian(120.0)
        self.assertEqual((night.kelvin, night.brightness, night.phase), (2200, 25, "night"))

        # Sunrise (06:30 = 390m): midpoint of dawn_start(360)..morning_end(480) -> t=0.25 -> (1-cos(pi/4))/2
        sunrise = evaluate_circadian(390.0)
        self.assertEqual(sunrise.phase, "morning")
        self.assertGreater(sunrise.kelvin, 2200)
        self.assertLess(sunrise.kelvin, 4100)

        # Midday (13:00 = 780m): max kelvin, max brightness
        day = evaluate_circadian(780.0)
        self.assertEqual((day.kelvin, day.brightness, day.phase), (6000, 100, "day"))

        # Evening (20:30 = 1230m): midway down between dusk_start(1080) and evening_end(1290)
        evening = evaluate_circadian(1230.0)
        self.assertEqual(evening.phase, "evening")
        self.assertGreater(evening.kelvin, 2200)
        self.assertLess(evening.kelvin, 6000)

        # Late night (22:30 = 1350m)
        late = evaluate_circadian(1350.0)
        self.assertEqual((late.kelvin, late.brightness, late.phase), (2200, 25, "night"))

    def test_solar_times_for_mid_latitude_and_polar_extremes(self) -> None:
        # Helsinki 2026-06-21 (UTC+180m): summer long day
        sr_sum, ss_sum = solar_times(2026, 6, 21, 60.1699, 24.9384, 180)
        self.assertTrue(200 <= sr_sum <= 260)
        self.assertTrue(1340 <= ss_sum <= 1410)

        # Tromsø polar day in June & polar night in December
        self.assertEqual(solar_times(2026, 6, 21, 69.6492, 18.9553, 120), (0, 1440))
        self.assertEqual(solar_times(2026, 12, 21, 69.6492, 18.9553, 60), (720, 720))

        # Verify evaluate_circadian handles polar day and polar night cleanly without division by zero
        self.assertEqual(evaluate_circadian(720.0, sunrise_min=0, sunset_min=1440).phase, "day")
        self.assertEqual(evaluate_circadian(720.0, sunrise_min=720, sunset_min=720).brightness, 100)


class CircadianCliTests(unittest.TestCase):
    def test_circadian_dry_run_json_uses_fake_clock(self) -> None:
        fake_now = datetime(2026, 6, 15, 13, 0).timestamp()
        args = build_parser().parse_args(["circadian", "--dry-run", "--json"])
        stdout = io.StringIO()
        request = AsyncMock()
        with (
            patch("blemeshctl.cli._now", return_value=fake_now),
            patch("blemeshctl.cli.request_daemon", new=request),
            redirect_stdout(stdout),
        ):
            code = asyncio.run(run(args))

        self.assertEqual(code, 0)
        request.assert_not_awaited()
        data = json.loads(stdout.getvalue())
        self.assertEqual(data["kelvin"], 6000)
        self.assertEqual(data["brightness"], 100)
        self.assertEqual(data["phase"], "day")
        self.assertEqual(data["mode"], "rgb")
        self.assertEqual(data["rgb"], "#fff6ed")

    def test_circadian_at_sends_rgb_and_white_above_switches_to_white(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            socket_path = Path(tmp) / "desk.sock"
            request = AsyncMock(
                return_value={"address": "A4:C1:38:93:1B:72", "mesh_address": 0x67, "reused": False, "idle_timeout": 60.0}
            )
            with (
                patch.dict(os.environ, {"XDG_RUNTIME_DIR": tmp}),
                patch("blemeshctl.cli.socket_path_for_address", return_value=socket_path),
                patch("blemeshctl.cli.request_daemon", new=request),
                redirect_stdout(io.StringIO()),
            ):
                code1 = asyncio.run(
                    run(build_parser().parse_args(["circadian", "--at", "23:00", "--address", "A4:C1:38:93:1B:72"]))
                )
                code2 = asyncio.run(
                    run(
                        build_parser().parse_args(
                            ["circadian", "--at", "13:00", "--white-above", "5000", "--address", "A4:C1:38:93:1B:72"]
                        )
                    )
                )

            self.assertEqual((code1, code2), (0, 0))
            p1, p2 = request.await_args_list[0].args[0], request.await_args_list[1].args[0]
            self.assertEqual(p1["opcode"], COMMAND_RGB)
            self.assertEqual(p1["parameters"], rgb_parameters(255, 146, 39, 25).hex())
            self.assertEqual(p2["opcode"], COMMAND_WHITE)
            self.assertEqual(p2["parameters"], white_parameters(100).hex())

    def test_circadian_watch_loop_updates_and_releases_when_interval_exceeds_two_minutes(self) -> None:
        class StopLoop(BaseException):
            pass

        ticks = iter([datetime(2026, 6, 15, 7, 0).timestamp(), datetime(2026, 6, 15, 13, 0).timestamp()])
        request = AsyncMock(
            return_value={"address": "A4:C1:38:93:1B:72", "mesh_address": 0x67, "reused": False, "idle_timeout": 0.0}
        )
        sleep_calls: list[float] = []

        async def fake_sleep(secs: float) -> None:
            sleep_calls.append(secs)
            if len(sleep_calls) >= 2:
                raise StopLoop

        with tempfile.TemporaryDirectory() as tmp:
            with (
                patch.dict(os.environ, {"XDG_RUNTIME_DIR": tmp}),
                patch("blemeshctl.cli._now", side_effect=lambda: next(ticks)),
                patch("blemeshctl.cli.request_daemon", new=request),
                patch("blemeshctl.cli.asyncio.sleep", side_effect=fake_sleep),
                redirect_stdout(io.StringIO()),
            ):
                with self.assertRaises(StopLoop):
                    asyncio.run(
                        run(
                            build_parser().parse_args(
                                ["circadian", "--watch", "--interval", "5m", "--address", "A4:C1:38:93:1B:72"]
                            )
                        )
                    )

        self.assertEqual(sleep_calls, [300, 300])
        self.assertEqual(request.await_count, 2)
        self.assertEqual(request.await_args_list[0].args[0]["idle_timeout"], 0.0)

    def test_circadian_rejects_conflicting_flags(self) -> None:
        with self.assertRaises(CircadianError):
            asyncio.run(run(build_parser().parse_args(["circadian", "--lat", "60.1"])))
        with self.assertRaises(CircadianError):
            asyncio.run(
                run(build_parser().parse_args(["circadian", "--lat", "60.1", "--lon", "24.9", "--sunrise", "06:00"]))
            )
        with self.assertRaises(CircadianError):
            asyncio.run(run(build_parser().parse_args(["circadian", "--at", "12:00", "--watch"])))
        with self.assertRaises(CircadianError):
            asyncio.run(run(build_parser().parse_args(["circadian", "--interval", "1m"])))


if __name__ == "__main__":
    unittest.main()
