"""Unit tests for audio-reactive DSP, mapper, desktop capture, and CLI integration."""

from __future__ import annotations

import asyncio
import contextlib
import io
import json
import math
import struct
import subprocess
import unittest
from unittest.mock import patch

from blemeshctl import audio, cli


def _sine_pcm16(freq_hz: float, *, amplitude: int = 16000, samples: int = 800, rate: int = 16000) -> list[int]:
    return [int(amplitude * math.sin(2.0 * math.pi * freq_hz * i / rate)) for i in range(samples)]


class AudioDspAndMapperTests(unittest.TestCase):
    def test_analyze_pcm16_shared_golden_vectors(self) -> None:
        silence = audio.analyze_pcm16([0] * 800, 16000)
        self.assertEqual(silence, audio.AudioFrame(0.0, 0.0, 0.0, 0.0))

        bass = audio.analyze_pcm16(_sine_pcm16(120), 16000)
        self.assertAlmostEqual(bass.rms, 0.34525373, places=6)
        self.assertAlmostEqual(bass.bass, 0.30885225, places=6)
        self.assertAlmostEqual(bass.mid, 0.12679875, places=6)
        self.assertAlmostEqual(bass.treble, 0.02056779, places=6)
        self.assertGreater(bass.bass, bass.mid)
        self.assertGreater(bass.mid, bass.treble)

        mid = audio.analyze_pcm16(_sine_pcm16(1000), 16000)
        self.assertAlmostEqual(mid.rms, 0.34525699, places=6)
        self.assertAlmostEqual(mid.bass, 0.08109356, places=6)
        self.assertAlmostEqual(mid.mid, 0.23336539, places=6)
        self.assertAlmostEqual(mid.treble, 0.14253368, places=6)
        self.assertGreater(mid.mid, mid.bass)
        self.assertGreater(mid.mid, mid.treble)

        treble = audio.analyze_pcm16(_sine_pcm16(4000), 16000)
        self.assertAlmostEqual(treble.rms, 0.34526698, places=6)
        self.assertAlmostEqual(treble.bass, 0.02289757, places=6)
        self.assertAlmostEqual(treble.mid, 0.11044087, places=6)
        self.assertAlmostEqual(treble.treble, 0.23854014, places=6)
        self.assertGreater(treble.treble, treble.mid)
        self.assertGreater(treble.mid, treble.bass)

        # Packed bytes decode identically to integer list
        raw_bytes = struct.pack("<800h", *_sine_pcm16(120))
        self.assertEqual(audio.analyze_pcm16(raw_bytes, 16000), bass)

    def test_mapper_bands_rate_limit_deadband_and_silence_shared_vectors(self) -> None:
        mapper = audio.AudioLightMapper(
            mode="bands",
            min_brightness=5,
            max_brightness=100,
            smoothing=0.5,
            min_interval=0.2,
            min_change=6,
        )
        bass = audio.analyze_pcm16(_sine_pcm16(120), 16000)
        treble = audio.analyze_pcm16(_sine_pcm16(4000), 16000)
        silent = audio.analyze_pcm16([0] * 800, 16000)

        self.assertEqual(mapper.feed(bass, 0.0), audio.AudioCommand(255, 105, 17, 100))
        self.assertIsNone(mapper.feed(treble, 0.1))  # inside 200ms rate limit
        self.assertEqual(mapper.feed(treble, 0.2), audio.AudioCommand(82, 115, 195, 100))
        self.assertEqual(mapper.feed(silent, 0.4), audio.AudioCommand(82, 115, 195, 53))

        # Tiny jitter below deadband at 0.6s
        quiet_same = audio.AudioFrame(rms=0.001, bass=0.001, mid=0.001, treble=0.001)
        mapper2 = audio.AudioLightMapper(mode="pulse", base_color=(200, 100, 50), smoothing=0.0, min_interval=0.2, min_change=6)
        first = mapper2.feed(quiet_same, 0.0)
        second = mapper2.feed(quiet_same, 0.3)
        self.assertIsNotNone(first)
        self.assertIsNone(second)
        self.assertEqual(mapper2.skipped_deadband, 1)

        stats = mapper.stats()
        self.assertEqual(stats.frames_analyzed, 4)
        self.assertEqual(stats.commands_sent, 3)
        self.assertEqual(stats.skipped_rate_limit, 1)
        self.assertEqual(stats.skipped_deadband, 0)
        self.assertAlmostEqual(stats.effective_hz, 7.5, places=6)

    def test_mapper_drift_and_pulse_modes_and_validation(self) -> None:
        drift = audio.AudioLightMapper(mode="drift", smoothing=0.0, min_interval=0.2, min_change=1)
        c1 = drift.feed(audio.AudioFrame(0.2, 0.2, 0.1, 0.05), 0.0)
        c2 = drift.feed(audio.AudioFrame(0.2, 0.2, 0.1, 0.05), 0.2)
        self.assertIsNotNone(c1)
        self.assertIsNotNone(c2)
        self.assertNotEqual(c1, c2)

        pulse = audio.AudioLightMapper(mode="pulse", base_color=(255, 80, 10), smoothing=0.0, min_interval=0.2, min_change=1)
        p1 = pulse.feed(audio.AudioFrame(0.3, 0.1, 0.2, 0.2), 0.0)
        assert p1 is not None
        self.assertEqual((p1.red, p1.green, p1.blue), (255, 80, 10))
        self.assertEqual(p1.brightness, 100)

        with self.assertRaises(audio.AudioError):
            audio.AudioLightMapper(min_interval=0.02)
        with self.assertRaises(audio.AudioError):
            audio.AudioLightMapper(smoothing=0.99)


class AudioCaptureAndCliTests(unittest.IsolatedAsyncioTestCase):
    def test_backend_detection_and_source_commands(self) -> None:
        self.assertEqual(
            audio.detect_audio_backend("auto", which=lambda c: f"/usr/bin/{c}" if c in {"parec", "pw-record"} else None),
            "parec",
        )
        self.assertEqual(
            audio.detect_audio_backend("auto", which=lambda c: "/usr/bin/pw-record" if c == "pw-record" else None),
            "pw-record",
        )
        with self.assertRaises(audio.AudioError):
            audio.detect_audio_backend("auto", which=lambda _: None)

        parec_cmd = audio.build_capture_command(
            "parec",
            source="monitor",
            which=lambda c: "/usr/bin/pactl" if c == "pactl" else None,
            runner=lambda *a, **kw: subprocess.CompletedProcess([], 0, "alsa_output.pci.analog-stereo\n", ""),
        )
        self.assertIn("-d", parec_cmd)
        self.assertIn("alsa_output.pci.analog-stereo.monitor", parec_cmd)

        pw_cmd = audio.build_capture_command("pw-record", source="monitor")
        self.assertIn("-P", pw_cmd)
        self.assertIn("stream.capture.sink=true", pw_cmd)

    async def test_run_audio_and_cli_json_summary(self) -> None:
        bass_bytes = struct.pack("<800h", *_sine_pcm16(120))
        treble_bytes = struct.pack("<800h", *_sine_pcm16(4000))
        chunks = iter([(0.0, bass_bytes), (0.05, treble_bytes), (0.25, treble_bytes)])
        now = 0.0
        sent: list[tuple[int, int, int, int]] = []

        def fake_mono() -> float:
            return now

        async def next_chunk() -> bytes:
            nonlocal now
            item = next(chunks, None)
            if item is None:
                now = 0.40
                return b""
            now, data = item
            return data

        async def fake_send(r: int, g: int, b: int, brightness: int) -> None:
            nonlocal now
            now += 0.02
            sent.append((r, g, b, brightness))

        stats = await audio.run_audio(
            backend="parec",
            source="monitor",
            mode="bands",
            interval=0.2,
            smoothing=0.5,
            min_change=6,
            frame_iter=next_chunk,
            send_color=fake_send,
            monotonic=fake_mono,
        )
        self.assertEqual(stats.frames_analyzed, 3)
        self.assertEqual(stats.commands_sent, 2)
        self.assertEqual(stats.skipped_rate_limit, 1)
        self.assertEqual(len(sent), 2)
        self.assertIsNotNone(stats.avg_send_ms)

        parser = cli.build_parser()
        args = parser.parse_args(
            ["audio", "--backend", "parec", "--interval", "200ms", "--dry-run", "--json"]
        )
        cli_chunks = iter([bass_bytes, b""])

        async def fake_run_audio(**_kw: object) -> audio.AudioStats:
            await cli_chunks.__next__() if False else None
            return audio.AudioStats(
                backend="parec",
                source="monitor",
                mode="bands",
                frames_analyzed=2,
                commands_sent=2,
                skipped_rate_limit=0,
                skipped_deadband=0,
                duration_seconds=0.4,
                effective_hz=5.0,
                min_send_ms=None,
                avg_send_ms=None,
                max_send_ms=None,
                last_command=audio.AudioCommand(255, 105, 17, 100),
            )

        buf = io.StringIO()
        with (
            patch.object(audio, "detect_audio_backend", return_value="parec"),
            patch.object(audio, "run_audio", side_effect=fake_run_audio),
            contextlib.redirect_stdout(buf),
        ):
            code = await cli.run(args)
        self.assertEqual(code, cli.EXIT_OK)
        payload = json.loads(buf.getvalue())
        self.assertEqual(payload["backend"], "parec")
        self.assertEqual(payload["effective_hz"], 5.0)
        self.assertEqual(payload["last_rgb"], "#ff6911")


if __name__ == "__main__":
    unittest.main()
