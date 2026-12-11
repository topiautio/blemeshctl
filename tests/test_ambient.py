"""Unit tests for desktop screen ambient sync."""

from __future__ import annotations

import asyncio
import contextlib
import io
import json
import subprocess
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from blemeshctl import ambient, cli


def _make_ppm(width: int, height: int, rgb: tuple[int, int, int]) -> bytes:
    header = f"P6\n{width} {height}\n255\n".encode("ascii")
    return header + bytes(rgb) * (width * height)


class AmbientMathTests(unittest.TestCase):
    def test_luminance_brightness_scales_rec709_range(self) -> None:
        self.assertEqual(ambient.luminance_brightness(0, 0, 0, min_brightness=15, max_brightness=95), 15)
        self.assertEqual(ambient.luminance_brightness(255, 255, 255, min_brightness=15, max_brightness=95), 95)
        mid = ambient.luminance_brightness(0, 255, 0, min_brightness=10, max_brightness=100)
        # Green contributes 0.7152 -> ~74
        self.assertEqual(mid, 74)

    def test_smoother_ema_and_deadband_suppression(self) -> None:
        smoother = ambient.AmbientSmoother(smoothing=0.5, min_change=10)
        self.assertEqual(smoother.update((100, 100, 100), 50), ((100, 100, 100), 50))
        # Small delta -> EMA produces 104, delta 4 < 10 -> suppressed
        self.assertIsNone(smoother.update((108, 108, 108), 50))
        # Large jump -> crosses deadband
        updated = smoother.update((200, 100, 100), 80)
        self.assertIsNotNone(updated)
        assert updated is not None
        self.assertEqual(updated[0][0], 152)
        self.assertEqual(updated[1], 65)

    def test_invalid_smoother_or_brightness_args_raise(self) -> None:
        with self.assertRaises(ambient.AmbientError):
            ambient.AmbientSmoother(smoothing=0.99)
        with self.assertRaises(ambient.AmbientError):
            ambient.AmbientSmoother(min_change=-1)
        with self.assertRaises(ambient.AmbientError):
            ambient.luminance_brightness(0, 0, 0, min_brightness=60, max_brightness=50)


class BackendDetectionAndCaptureTests(unittest.TestCase):
    def test_prefers_wayland_tools_in_wayland_session(self) -> None:
        env = {"WAYLAND_DISPLAY": "wayland-0"}
        self.assertEqual(
            ambient.detect_capture_backend(
                "auto",
                env=env,
                which=lambda cmd: f"/usr/bin/{cmd}" if cmd in {"grim", "ffmpeg"} else None,
                has_mss=lambda: True,
            ),
            "grim",
        )
        self.assertEqual(
            ambient.detect_capture_backend(
                "auto",
                env={"XDG_SESSION_TYPE": "wayland"},
                which=lambda cmd: f"/usr/bin/{cmd}" if cmd == "spectacle" else None,
                has_mss=lambda: True,
            ),
            "spectacle",
        )

    def test_prefers_x11_backends_outside_wayland(self) -> None:
        env = {"DISPLAY": ":0", "XDG_SESSION_TYPE": "x11"}
        self.assertEqual(
            ambient.detect_capture_backend("auto", env=env, which=lambda _: None, has_mss=lambda: True),
            "mss",
        )
        self.assertEqual(
            ambient.detect_capture_backend(
                "auto",
                env=env,
                which=lambda cmd: "/usr/bin/ffmpeg" if cmd == "ffmpeg" else None,
                has_mss=lambda: False,
            ),
            "ffmpeg",
        )
        self.assertEqual(
            ambient.detect_capture_backend(
                "auto",
                env=env,
                which=lambda cmd: "/usr/bin/import" if cmd == "import" else None,
                has_mss=lambda: False,
            ),
            "import",
        )

    def test_missing_backends_raise_actionable_error(self) -> None:
        with self.assertRaises(ambient.AmbientError) as ctx:
            ambient.detect_capture_backend("auto", env={"WAYLAND_DISPLAY": "wayland-1"}, which=lambda _: None, has_mss=lambda: False)
        self.assertIn("grim", str(ctx.exception))

        with self.assertRaises(ambient.AmbientError) as x_ctx:
            ambient.detect_capture_backend("mss", env={}, which=lambda _: None, has_mss=lambda: False)
        self.assertIn("blemeshctl[ambient]", str(x_ctx.exception))

    def test_capture_backends_decode_ppm_png_and_mss(self) -> None:
        ppm_orange = _make_ppm(4, 4, (255, 136, 0))
        commands_seen: list[list[str]] = []

        def fake_run(cmd: list[str], capture_output: bool, check: bool) -> subprocess.CompletedProcess[bytes]:
            commands_seen.append(cmd)
            if cmd[0] == "spectacle":
                out_file = Path(cmd[cmd.index("-o") + 1])
                out_file.write_bytes(ppm_orange)
                return subprocess.CompletedProcess(cmd, 0, b"", b"")
            return subprocess.CompletedProcess(cmd, 0, ppm_orange, b"")

        for backend in ("grim", "spectacle", "ffmpeg", "import"):
            self.assertEqual(
                ambient.capture_screen_rgb(backend, mode="average", env={"DISPLAY": ":1"}, runner=fake_run),
                (255, 136, 0),
            )
        self.assertEqual(commands_seen[0], ["grim", "-t", "ppm", "-"])
        self.assertIn(":1", commands_seen[2])
        self.assertEqual(
            ambient.capture_screen_rgb(
                "mss",
                mode="dominant",
                mss_grabber=lambda: (2, 2, bytes([10, 200, 30] * 4)),
            ),
            (10, 200, 30),
        )


class AmbientLoopAndCliTests(unittest.IsolatedAsyncioTestCase):
    async def test_run_ambient_enforces_min_interval_and_tracks_stats(self) -> None:
        with self.assertRaises(ambient.AmbientError):
            await ambient.run_ambient(backend="grim", interval=0.05, dry_run=True)

        frames = iter([(200, 40, 20), (202, 41, 20), (20, 220, 60)])
        sent: list[tuple[int, int, int, int]] = []
        now = 0.0

        def fake_mono() -> float:
            return now

        async def fake_sleep(seconds: float) -> None:
            nonlocal now
            now += seconds

        async def fake_send(r: int, g: int, b: int, brightness: int) -> None:
            nonlocal now
            now += 0.02
            sent.append((r, g, b, brightness))

        stats = await ambient.run_ambient(
            backend="grim",
            mode="dominant",
            interval=0.25,
            smoothing=0.0,
            min_change=10,
            brightness=90,
            auto_brightness=True,
            min_brightness=20,
            count=3,
            dry_run=False,
            capture_fn=lambda: next(frames),
            send_color=fake_send,
            monotonic=fake_mono,
            sleep_fn=fake_sleep,
        )
        self.assertEqual(stats.frames_sampled, 3)
        self.assertEqual(stats.commands_sent, 2)
        self.assertEqual(stats.skipped_deadband, 1)
        self.assertEqual(len(sent), 2)
        self.assertAlmostEqual(stats.duration_seconds, 0.52, places=6)
        self.assertEqual(sent[0][:3], (200, 40, 20))
        self.assertEqual(sent[1][:3], (20, 220, 60))

    async def test_cli_ambient_dry_run_json_and_streaming_connection(self) -> None:
        parser = cli.build_parser()
        args = parser.parse_args(
            ["ambient", "--backend", "grim", "--interval", "200ms", "--count", "2", "--dry-run", "--json"]
        )
        fake_frames = iter([(120, 40, 200), (120, 40, 200)])
        buf = io.StringIO()
        with (
            patch.object(ambient, "detect_capture_backend", return_value="grim"),
            patch.object(ambient, "capture_screen_rgb", side_effect=lambda *a, **kw: next(fake_frames)),
            patch("asyncio.sleep", return_value=None),
            contextlib.redirect_stdout(buf),
        ):
            code = await cli.run(args)
        self.assertEqual(code, cli.EXIT_OK)
        payload = json.loads(buf.getvalue())
        self.assertEqual(payload["backend"], "grim")
        self.assertTrue(payload["dry_run"])
        self.assertEqual(payload["frames_sampled"], 2)
        self.assertEqual(payload["commands_sent"], 0)
        self.assertEqual(payload["skipped_deadband"], 1)
        self.assertEqual(payload["last_rgb"], "#7828c8")

    async def test_cli_ambient_reuses_single_daemon_connection(self) -> None:
        parser = cli.build_parser()
        args = parser.parse_args(
            [
                "ambient",
                "--address",
                "AA:BB:CC:DD:EE:01",
                "--backend",
                "grim",
                "--interval",
                "0.1s",
                "--min-change",
                "0",
                "--count",
                "2",
                "--keepalive-seconds",
                "0",
            ]
        )
        requests: list[dict[str, object]] = []

        async def fake_request_daemon(req: dict[str, object], **_kw: object) -> dict[str, object]:
            requests.append(req)
            return {
                "address": "AA:BB:CC:DD:EE:01",
                "mesh_address": 0x0001,
                "reused": len(requests) > 1,
                "idle_timeout": req.get("idle_timeout", 10.0),
            }

        frames = iter([(255, 0, 0), (0, 255, 0)])
        with (
            patch.object(ambient, "detect_capture_backend", return_value="grim"),
            patch.object(ambient, "capture_screen_rgb", side_effect=lambda *a, **kw: next(frames)),
            patch.object(cli, "request_daemon", side_effect=fake_request_daemon),
            patch("asyncio.sleep", return_value=None),
            contextlib.redirect_stdout(io.StringIO()),
        ):
            code = await cli.run(args)
        self.assertEqual(code, cli.EXIT_OK)
        # Two RGB command requests using keepalive >= 10s, followed by explicit stop because --keepalive-seconds 0
        self.assertEqual([r["type"] for r in requests], ["command", "command", "stop"])
        self.assertGreaterEqual(float(requests[0]["idle_timeout"]), 10.0)


if __name__ == "__main__":
    unittest.main()
