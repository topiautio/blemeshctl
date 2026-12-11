"""Audio-reactive DSP, rate-limited light mapper, and desktop PCM capture."""

from __future__ import annotations

import asyncio
import math
import shutil
import struct
import subprocess
import time
from collections.abc import Awaitable, Callable, Sequence
from dataclasses import dataclass

SAMPLE_RATE = 16_000
FRAME_SAMPLES = 800  # 50 ms at 16 kHz mono PCM16
DEFAULT_AUDIO_INTERVAL_SECONDS = 0.2
MIN_AUDIO_INTERVAL_SECONDS = 0.08
DEFAULT_SILENCE_THRESHOLD = 0.005
VALID_AUDIO_MODES = ("bands", "drift", "pulse")
VALID_AUDIO_BACKENDS = ("auto", "parec", "pw-record")


class AudioError(RuntimeError):
    """Raised when audio capture fails or audio-reactive options are invalid."""


@dataclass(frozen=True)
class AudioFrame:
    """Normalized overall and 3-band RMS loudness extracted from a PCM16 chunk."""

    rms: float
    bass: float
    mid: float
    treble: float


@dataclass(frozen=True)
class AudioCommand:
    """RGB colour and brightness produced for BLE delivery."""

    red: int
    green: int
    blue: int
    brightness: int


@dataclass(frozen=True)
class RateStats:
    """Measured cadence and BLE send latency over an audio-reactive session."""

    frames_analyzed: int
    commands_sent: int
    skipped_rate_limit: int
    skipped_deadband: int
    duration_seconds: float
    effective_hz: float
    min_send_ms: float | None
    avg_send_ms: float | None
    max_send_ms: float | None


@dataclass(frozen=True)
class AudioStats:
    """Full summary of a CLI audio-reactive run."""

    backend: str
    source: str
    mode: str
    frames_analyzed: int
    commands_sent: int
    skipped_rate_limit: int
    skipped_deadband: int
    duration_seconds: float
    effective_hz: float
    min_send_ms: float | None
    avg_send_ms: float | None
    max_send_ms: float | None
    last_command: AudioCommand | None


def bytes_to_pcm16_samples(data: bytes) -> tuple[int, ...]:
    """Decode little-endian signed 16-bit PCM bytes into integer samples."""

    usable = len(data) - (len(data) % 2)
    if usable <= 0:
        return ()
    count = usable // 2
    return struct.unpack(f"<{count}h", data[:usable])


def analyze_pcm16(samples: Sequence[int] | bytes, sample_rate: int = SAMPLE_RATE) -> AudioFrame:
    """Split signed 16-bit PCM samples into bass (<250 Hz), mid, and treble (>2 kHz) RMS bands."""

    pcm = bytes_to_pcm16_samples(samples) if isinstance(samples, (bytes, bytearray, memoryview)) else samples
    n = len(pcm)
    if n == 0 or sample_rate <= 0:
        return AudioFrame(0.0, 0.0, 0.0, 0.0)

    dt = 1.0 / sample_rate
    rc_lp = 1.0 / (2.0 * math.pi * 250.0)
    alpha_lp = dt / (rc_lp + dt)
    rc_hp = 1.0 / (2.0 * math.pi * 2000.0)
    alpha_hp = rc_hp / (rc_hp + dt)

    lp = 0.0
    hp = 0.0
    prev_x = 0.0
    sum_sq = 0.0
    sum_bass = 0.0
    sum_mid = 0.0
    sum_treble = 0.0

    for raw in pcm:
        x = raw / 32768.0
        lp = lp + alpha_lp * (x - lp)
        hp = alpha_hp * (hp + x - prev_x)
        mid = x - lp - hp
        prev_x = x
        sum_sq += x * x
        sum_bass += lp * lp
        sum_mid += mid * mid
        sum_treble += hp * hp

    return AudioFrame(
        rms=min(1.0, math.sqrt(sum_sq / n)),
        bass=min(1.0, math.sqrt(sum_bass / n)),
        mid=min(1.0, math.sqrt(sum_mid / n)),
        treble=min(1.0, math.sqrt(sum_treble / n)),
    )


def _hsv_to_rgb_floats(hue_deg: float) -> tuple[float, float, float]:
    h = (hue_deg % 360.0) / 60.0
    sector = int(h) % 6
    f = h - int(h)
    if sector == 0:
        r, g, b = 1.0, f, 0.0
    elif sector == 1:
        r, g, b = 1.0 - f, 1.0, 0.0
    elif sector == 2:
        r, g, b = 0.0, 1.0, f
    elif sector == 3:
        r, g, b = 0.0, 1.0 - f, 1.0
    elif sector == 4:
        r, g, b = f, 0.0, 1.0
    else:
        r, g, b = 1.0, 0.0, 1.0 - f
    return r * 255.0, g * 255.0, b * 255.0


class AudioLightMapper:
    """Rate-limited audio envelope/band mapper shared across Python CLI and Android."""

    def __init__(
        self,
        *,
        mode: str = "bands",
        base_color: tuple[int, int, int] = (255, 136, 0),
        min_brightness: int = 5,
        max_brightness: int = 100,
        smoothing: float = 0.5,
        min_interval: float = DEFAULT_AUDIO_INTERVAL_SECONDS,
        min_change: int = 6,
        silence_threshold: float = DEFAULT_SILENCE_THRESHOLD,
    ) -> None:
        if mode not in VALID_AUDIO_MODES:
            raise AudioError(f"audio mode must be one of {', '.join(VALID_AUDIO_MODES)}")
        if any(not 0 <= c <= 255 for c in base_color):
            raise AudioError("base_color channels must be between 0 and 255")
        if not (1 <= min_brightness <= max_brightness <= 100):
            raise AudioError("brightness bounds must satisfy 1 <= min_brightness <= max_brightness <= 100")
        if not 0.0 <= smoothing <= 0.95:
            raise AudioError("smoothing must be between 0.0 and 0.95")
        if min_interval < MIN_AUDIO_INTERVAL_SECONDS:
            raise AudioError(f"interval must be at least {MIN_AUDIO_INTERVAL_SECONDS:g}s")
        if not 0 <= min_change <= 255:
            raise AudioError("min_change must be between 0 and 255")

        self.mode = mode
        self.base_color = base_color
        self.min_brightness = min_brightness
        self.max_brightness = max_brightness
        self.smoothing = float(smoothing)
        self.min_interval = float(min_interval)
        self.min_change = int(min_change)
        self.silence_threshold = float(silence_threshold)

        self.peak = 0.05
        self.hue_deg = 0.0
        self._ema_rgb: tuple[float, float, float] | None = None
        self._ema_brightness: float | None = None
        self._last_sent_time: float | None = None
        self._last_sent: AudioCommand | None = None

        self.frames_analyzed = 0
        self.commands_sent = 0
        self.skipped_rate_limit = 0
        self.skipped_deadband = 0
        self._first_time: float | None = None
        self._last_time: float | None = None
        self._latencies_ms: list[float] = []

    def feed(self, frame: AudioFrame, now_seconds: float) -> AudioCommand | None:
        """Process one audio frame and emit a BLE colour command if outside rate limit & deadband."""

        self.frames_analyzed += 1
        if self._first_time is None:
            self._first_time = now_seconds
        self._last_time = now_seconds

        self.peak = max(0.05, max(frame.rms, self.peak * 0.96))
        level = 0.0 if frame.rms < self.silence_threshold else min(1.0, frame.rms / self.peak)
        target_brightness = self.min_brightness + level * (self.max_brightness - self.min_brightness)

        if level == 0.0:
            raw_rgb = self._ema_rgb or (
                float(self.base_color[0]),
                float(self.base_color[1]),
                float(self.base_color[2]),
            )
        elif self.mode == "pulse":
            raw_rgb = (float(self.base_color[0]), float(self.base_color[1]), float(self.base_color[2]))
        elif self.mode == "bands":
            band_peak = max(frame.bass, frame.mid, frame.treble, 1e-6)
            raw_rgb = (
                min(255.0, (frame.bass / band_peak) * 255.0),
                min(255.0, (frame.mid / band_peak) * 255.0),
                min(255.0, (frame.treble / band_peak) * 255.0),
            )
        else:  # drift
            self.hue_deg = (self.hue_deg + 8.0 + 28.0 * level) % 360.0
            raw_rgb = _hsv_to_rgb_floats(self.hue_deg)

        if self._ema_rgb is None or self._ema_brightness is None:
            self._ema_rgb = raw_rgb
            self._ema_brightness = float(target_brightness)
        else:
            alpha = 1.0 - self.smoothing
            self._ema_rgb = (
                alpha * raw_rgb[0] + self.smoothing * self._ema_rgb[0],
                alpha * raw_rgb[1] + self.smoothing * self._ema_rgb[1],
                alpha * raw_rgb[2] + self.smoothing * self._ema_rgb[2],
            )
            self._ema_brightness = alpha * target_brightness + self.smoothing * self._ema_brightness

        qr = min(255, max(0, int(self._ema_rgb[0] + 0.5)))
        qg = min(255, max(0, int(self._ema_rgb[1] + 0.5)))
        qb = min(255, max(0, int(self._ema_rgb[2] + 0.5)))
        qbright = min(self.max_brightness, max(self.min_brightness, int(self._ema_brightness + 0.5)))
        candidate = AudioCommand(qr, qg, qb, qbright)

        if self._last_sent_time is not None and (now_seconds - self._last_sent_time) + 1e-9 < self.min_interval:
            self.skipped_rate_limit += 1
            return None

        if self._last_sent is not None:
            delta = max(
                abs(candidate.red - self._last_sent.red),
                abs(candidate.green - self._last_sent.green),
                abs(candidate.blue - self._last_sent.blue),
                abs(candidate.brightness - self._last_sent.brightness),
            )
            if delta < self.min_change:
                self.skipped_deadband += 1
                return None

        self._last_sent_time = now_seconds
        self._last_sent = candidate
        self.commands_sent += 1
        return candidate

    def record_send(self, latency_ms: float) -> None:
        self._latencies_ms.append(float(latency_ms))

    def stats(self, *, duration_seconds: float | None = None) -> RateStats:
        if duration_seconds is not None:
            duration = max(0.0, float(duration_seconds))
        elif self._first_time is not None and self._last_time is not None:
            duration = max(0.0, self._last_time - self._first_time)
        else:
            duration = 0.0
        sent = len(self._latencies_ms) if self._latencies_ms else self.commands_sent
        hz = (sent / duration) if duration > 0 and sent > 0 else 0.0
        return RateStats(
            frames_analyzed=self.frames_analyzed,
            commands_sent=self.commands_sent,
            skipped_rate_limit=self.skipped_rate_limit,
            skipped_deadband=self.skipped_deadband,
            duration_seconds=duration,
            effective_hz=hz,
            min_send_ms=min(self._latencies_ms) if self._latencies_ms else None,
            avg_send_ms=(sum(self._latencies_ms) / len(self._latencies_ms)) if self._latencies_ms else None,
            max_send_ms=max(self._latencies_ms) if self._latencies_ms else None,
        )


def detect_audio_backend(
    backend: str = "auto",
    *,
    which: Callable[[str], str | None] = shutil.which,
) -> str:
    """Choose ``parec`` or ``pw-record`` for PCM audio capture."""

    if backend not in VALID_AUDIO_BACKENDS:
        raise AudioError(f"unsupported audio capture backend {backend!r}")
    available = {
        "parec": lambda: which("parec") is not None,
        "pw-record": lambda: which("pw-record") is not None,
    }
    if backend != "auto":
        if not available[backend]():
            raise AudioError(f"audio capture tool '{backend}' was not found in PATH")
        return backend
    for candidate in ("parec", "pw-record"):
        if available[candidate]():
            return candidate
    raise AudioError(
        "no desktop audio capture tool found (install 'parec' from pulseaudio-utils "
        "or 'pw-record' from pipewire)"
    )


def build_capture_command(
    backend: str,
    *,
    source: str = "monitor",
    sample_rate: int = SAMPLE_RATE,
    which: Callable[[str], str | None] = shutil.which,
    runner: Callable[..., subprocess.CompletedProcess[str]] = subprocess.run,
) -> list[str]:
    """Construct the command line for streaming mono S16LE PCM to stdout."""

    if backend == "parec":
        if source == "monitor":
            device = "@DEFAULT_MONITOR@"
            pactl = which("pactl")
            if pactl is not None:
                proc = runner([pactl, "get-default-sink"], capture_output=True, text=True, check=False)
                sink = proc.stdout.strip()
                if proc.returncode == 0 and sink:
                    device = f"{sink}.monitor"
        elif source == "mic":
            device = "@DEFAULT_SOURCE@"
        else:
            device = source
        return [
            "parec",
            "--raw",
            "--format=s16le",
            f"--rate={sample_rate}",
            "--channels=1",
            "--latency-msec=40",
            "-d",
            device,
        ]

    if backend == "pw-record":
        cmd = [
            "pw-record",
            "--raw",
            f"--rate={sample_rate}",
            "--channels=1",
            "--format=s16",
            "--latency=40ms",
        ]
        if source == "monitor":
            cmd.extend(["-P", "stream.capture.sink=true"])
        elif source != "mic":
            cmd.extend(["--target", source])
        cmd.append("-")
        return cmd

    raise AudioError(f"unsupported audio capture backend {backend!r}")


async def _spawn_pcm_stream(cmd: list[str]) -> asyncio.subprocess.Process:
    return await asyncio.create_subprocess_exec(
        *cmd,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )


async def run_audio(
    *,
    backend: str,
    source: str = "monitor",
    mode: str = "bands",
    base_color: tuple[int, int, int] = (255, 136, 0),
    interval: float = DEFAULT_AUDIO_INTERVAL_SECONDS,
    smoothing: float = 0.5,
    min_change: int = 6,
    min_brightness: int = 5,
    max_brightness: int = 100,
    duration: float | None = None,
    dry_run: bool = False,
    frame_iter: Callable[[], asyncio.Future[bytes] | Awaitable[bytes]] | None = None,
    send_color: Callable[[int, int, int, int], Awaitable[None]] | None = None,
    on_command: Callable[[AudioFrame, AudioCommand, float | None], None] | None = None,
    monotonic: Callable[[], float] | None = None,
    which: Callable[[str], str | None] = shutil.which,
    runner: Callable[..., subprocess.CompletedProcess[str]] = subprocess.run,
) -> AudioStats:
    """Read PCM16 chunks, analyze bands/envelope, and stream rate-limited BLE colours."""

    if duration is not None and duration <= 0:
        raise AudioError("--duration must be positive")
    if not dry_run and send_color is None:
        raise AudioError("send_color callback is required when not in --dry-run mode")

    mapper = AudioLightMapper(
        mode=mode,
        base_color=base_color,
        min_brightness=min_brightness,
        max_brightness=max_brightness,
        smoothing=smoothing,
        min_interval=interval,
        min_change=min_change,
    )
    mono = time.monotonic if monotonic is None else monotonic
    chunk_bytes = FRAME_SAMPLES * 2
    process: asyncio.subprocess.Process | None = None
    last_command: AudioCommand | None = None

    if frame_iter is None:
        cmd = build_capture_command(backend, source=source, which=which, runner=runner)
        process = await _spawn_pcm_stream(cmd)
        if process.stdout is None:
            raise AudioError(f"{backend} failed to open stdout PCM stream")

        async def read_chunk() -> bytes:
            assert process is not None and process.stdout is not None
            try:
                return await process.stdout.readexactly(chunk_bytes)
            except asyncio.IncompleteReadError as exc:
                return exc.partial
    else:
        read_chunk = frame_iter

    started_at = mono()
    try:
        while True:
            elapsed = mono() - started_at
            if duration is not None and elapsed >= duration:
                break
            raw = await read_chunk()
            if not raw:
                if process is not None and process.returncode not in (None, 0):
                    err = ""
                    if process.stderr is not None:
                        err = (await process.stderr.read()).decode(errors="replace").strip()
                    raise AudioError(f"{backend} audio capture exited unexpectedly: {err or process.returncode}")
                break
            now = mono()
            frame = analyze_pcm16(raw, SAMPLE_RATE)
            cmd_out = mapper.feed(frame, now)
            if cmd_out is None:
                continue
            last_command = cmd_out
            send_ms: float | None = None
            if not dry_run:
                assert send_color is not None
                t0 = mono()
                await send_color(cmd_out.red, cmd_out.green, cmd_out.blue, cmd_out.brightness)
                send_ms = (mono() - t0) * 1000.0
                mapper.record_send(send_ms)
            if on_command is not None:
                on_command(frame, cmd_out, send_ms)
    finally:
        if process is not None and process.returncode is None:
            process.terminate()
            try:
                await asyncio.wait_for(process.wait(), timeout=2.0)
            except asyncio.TimeoutError:
                process.kill()
                await process.wait()

    total_duration = max(0.0, mono() - started_at)
    rate_stats = mapper.stats(duration_seconds=total_duration)
    return AudioStats(
        backend=backend,
        source=source,
        mode=mode,
        frames_analyzed=rate_stats.frames_analyzed,
        commands_sent=rate_stats.commands_sent,
        skipped_rate_limit=rate_stats.skipped_rate_limit,
        skipped_deadband=rate_stats.skipped_deadband,
        duration_seconds=rate_stats.duration_seconds,
        effective_hz=rate_stats.effective_hz,
        min_send_ms=rate_stats.min_send_ms,
        avg_send_ms=rate_stats.avg_send_ms,
        max_send_ms=rate_stats.max_send_ms,
        last_command=last_command,
    )
