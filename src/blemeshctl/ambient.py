"""Desktop screen ambient lighting sync for Wayland and X11."""

from __future__ import annotations

import asyncio
import os
import shutil
import subprocess
import tempfile
import time
from collections.abc import Awaitable, Callable, Mapping
from dataclasses import dataclass
from pathlib import Path

from blemeshctl.imaging import ImageError, average_color, decode_image_bytes, dominant_color

MIN_AMBIENT_INTERVAL_SECONDS = 0.1
VALID_MODES = ("dominant", "average")
VALID_BACKENDS = ("auto", "grim", "spectacle", "mss", "ffmpeg", "import")


class AmbientError(RuntimeError):
    """Raised when screen capture fails or ambient sync arguments are invalid."""


@dataclass(frozen=True)
class AmbientSample:
    """One captured and smoothed ambient update."""

    frame: int
    raw_rgb: tuple[int, int, int]
    rgb: tuple[int, int, int]
    brightness: int
    sent: bool
    skipped_deadband: bool
    send_ms: float | None = None


@dataclass(frozen=True)
class AmbientStats:
    """Summary metrics recorded over an ambient sync run."""

    backend: str
    mode: str
    frames_sampled: int
    commands_sent: int
    skipped_deadband: int
    duration_seconds: float
    effective_hz: float
    avg_send_ms: float | None
    last_rgb: tuple[int, int, int] | None
    last_brightness: int | None


def luminance_brightness(
    red: int,
    green: int,
    blue: int,
    *,
    min_brightness: int = 10,
    max_brightness: int = 100,
) -> int:
    """Map Rec.709 relative luminance onto ``min_brightness..max_brightness``."""

    if not (1 <= min_brightness <= max_brightness <= 100):
        raise AmbientError("brightness bounds must satisfy 1 <= min_brightness <= max_brightness <= 100")
    luminance = (0.2126 * red + 0.7152 * green + 0.0722 * blue) / 255.0
    scaled = int(min_brightness + luminance * (max_brightness - min_brightness) + 0.5)
    return min(100, max(1, scaled))


class AmbientSmoother:
    """Exponential moving average smoother with RGB/brightness deadband filtering."""

    def __init__(self, *, smoothing: float = 0.6, min_change: int = 8) -> None:
        if not 0.0 <= smoothing <= 0.95:
            raise AmbientError("smoothing must be between 0.0 and 0.95")
        if not 0 <= min_change <= 255:
            raise AmbientError("min_change must be between 0 and 255")
        self.smoothing = float(smoothing)
        self.min_change = int(min_change)
        self._rgb: tuple[float, float, float] | None = None
        self._brightness: float | None = None
        self._last_sent: tuple[tuple[int, int, int], int] | None = None

    def update(
        self,
        rgb: tuple[int, int, int],
        brightness: int,
    ) -> tuple[tuple[int, int, int], int] | None:
        """Feed one raw frame and return a smoothed command if outside the deadband."""

        red, green, blue = rgb
        if self._rgb is None or self._brightness is None:
            self._rgb = (float(red), float(green), float(blue))
            self._brightness = float(brightness)
        else:
            alpha = 1.0 - self.smoothing
            pr, pg, pb = self._rgb
            self._rgb = (
                alpha * red + self.smoothing * pr,
                alpha * green + self.smoothing * pg,
                alpha * blue + self.smoothing * pb,
            )
            self._brightness = alpha * brightness + self.smoothing * self._brightness

        qr = min(255, max(0, int(self._rgb[0] + 0.5)))
        qg = min(255, max(0, int(self._rgb[1] + 0.5)))
        qb = min(255, max(0, int(self._rgb[2] + 0.5)))
        qbright = min(100, max(1, int(self._brightness + 0.5)))
        candidate = ((qr, qg, qb), qbright)

        if self._last_sent is None:
            self._last_sent = candidate
            return candidate

        (lr, lg, lb), lbright = self._last_sent
        delta = max(abs(qr - lr), abs(qg - lg), abs(qb - lb), abs(qbright - lbright))
        if delta < self.min_change:
            return None

        self._last_sent = candidate
        return candidate


def _has_mss() -> bool:
    try:
        import mss  # type: ignore[import-not-found]  # noqa: F401
    except ImportError:
        return False
    return True


def _is_wayland(env: Mapping[str, str]) -> bool:
    if env.get("WAYLAND_DISPLAY"):
        return True
    return env.get("XDG_SESSION_TYPE", "").strip().lower() == "wayland"


def detect_capture_backend(
    backend: str = "auto",
    *,
    env: Mapping[str, str] | None = None,
    which: Callable[[str], str | None] = shutil.which,
    has_mss: Callable[[], bool] = _has_mss,
) -> str:
    """Choose a screen-capture backend for the active desktop session."""

    active_env = os.environ if env is None else env
    if backend not in VALID_BACKENDS:
        raise AmbientError(f"unsupported capture backend {backend!r}")

    available = {
        "grim": lambda: which("grim") is not None,
        "spectacle": lambda: which("spectacle") is not None,
        "mss": has_mss,
        "ffmpeg": lambda: which("ffmpeg") is not None,
        "import": lambda: which("import") is not None,
    }

    if backend != "auto":
        if not available[backend]():
            if backend == "mss":
                raise AmbientError(
                    "capture backend 'mss' is not installed (install via \"pip install 'blemeshctl[ambient]'\")"
                )
            raise AmbientError(f"capture backend '{backend}' was not found in PATH")
        return backend

    wayland = _is_wayland(active_env)
    candidates = ("grim", "spectacle") if wayland else ("mss", "ffmpeg", "import")
    for candidate in candidates:
        if available[candidate]():
            return candidate

    if wayland:
        raise AmbientError(
            "no supported Wayland screen-capture tool found (install 'grim' for wlroots/Sway/Hyprland "
            "or 'spectacle' for KDE, or force an XWayland backend with --backend)"
        )
    raise AmbientError(
        "no supported X11 screen-capture backend found (install 'blemeshctl[ambient]' for mss, "
        "'ffmpeg', or ImageMagick 'import')"
    )


def _capture_mss() -> tuple[int, int, bytes]:
    try:
        import mss  # type: ignore[import-not-found]
    except ImportError as exc:
        raise AmbientError("mss is not installed") from exc
    with mss.mss() as sct:
        monitors = sct.monitors
        monitor = monitors[1] if len(monitors) > 1 else monitors[0]
        shot = sct.grab(monitor)
        return int(shot.width), int(shot.height), bytes(shot.rgb)


def _capture_subprocess(
    command: list[str],
    *,
    source: str,
    runner: Callable[..., subprocess.CompletedProcess[bytes]] = subprocess.run,
) -> tuple[int, int, bytes]:
    proc = runner(command, capture_output=True, check=False)
    if proc.returncode != 0:
        detail = proc.stderr.decode(errors="replace").strip() or f"exit status {proc.returncode}"
        raise AmbientError(f"{source} screen capture failed: {detail}")
    try:
        return decode_image_bytes(proc.stdout, source)
    except ImageError as exc:
        raise AmbientError(f"{source} produced unreadable image data: {exc}") from exc


def capture_screen_rgb(
    backend: str,
    *,
    mode: str = "dominant",
    env: Mapping[str, str] | None = None,
    runner: Callable[..., subprocess.CompletedProcess[bytes]] = subprocess.run,
    mss_grabber: Callable[[], tuple[int, int, bytes]] = _capture_mss,
) -> tuple[int, int, int]:
    """Capture one screen frame and extract its target RGB colour."""

    if mode not in VALID_MODES:
        raise AmbientError(f"ambient mode must be one of {', '.join(VALID_MODES)}")
    active_env = os.environ if env is None else env

    if backend == "mss":
        width, height, rgb_bytes = mss_grabber()
    elif backend == "grim":
        width, height, rgb_bytes = _capture_subprocess(["grim", "-t", "ppm", "-"], source="grim", runner=runner)
    elif backend == "spectacle":
        with tempfile.TemporaryDirectory(prefix="blemeshctl-ambient-") as tmp_dir:
            output_path = Path(tmp_dir) / "frame.png"
            proc = runner(
                ["spectacle", "-b", "-n", "-o", str(output_path)],
                capture_output=True,
                check=False,
            )
            if proc.returncode != 0 or not output_path.is_file():
                detail = proc.stderr.decode(errors="replace").strip() or f"exit status {proc.returncode}"
                raise AmbientError(f"spectacle screen capture failed: {detail}")
            try:
                width, height, rgb_bytes = decode_image_bytes(output_path.read_bytes(), "spectacle")
            except ImageError as exc:
                raise AmbientError(f"spectacle produced unreadable image data: {exc}") from exc
    elif backend == "ffmpeg":
        display = active_env.get("DISPLAY") or ":0"
        width, height, rgb_bytes = _capture_subprocess(
            [
                "ffmpeg",
                "-v",
                "error",
                "-f",
                "x11grab",
                "-i",
                display,
                "-frames:v",
                "1",
                "-f",
                "image2pipe",
                "-vcodec",
                "ppm",
                "-",
            ],
            source="ffmpeg",
            runner=runner,
        )
    elif backend == "import":
        width, height, rgb_bytes = _capture_subprocess(
            ["import", "-window", "root", "ppm:-"],
            source="import",
            runner=runner,
        )
    else:
        raise AmbientError(f"unsupported capture backend {backend!r}")

    if mode == "average":
        return average_color(width, height, rgb_bytes)
    return dominant_color(width, height, rgb_bytes)


async def run_ambient(
    *,
    backend: str,
    mode: str = "dominant",
    interval: float = 0.5,
    smoothing: float = 0.6,
    min_change: int = 8,
    brightness: int = 100,
    auto_brightness: bool = False,
    min_brightness: int = 10,
    count: int | None = None,
    dry_run: bool = False,
    capture_fn: Callable[[], tuple[int, int, int]] | None = None,
    send_color: Callable[[int, int, int, int], Awaitable[None]] | None = None,
    on_sample: Callable[[AmbientSample], None] | None = None,
    monotonic: Callable[[], float] | None = None,
    sleep_fn: Callable[[float], Awaitable[None]] | None = None,
) -> AmbientStats:
    """Continuously sample the screen and stream rate-limited colours to a light."""

    if interval < MIN_AMBIENT_INTERVAL_SECONDS:
        raise AmbientError(
            f"--interval must be at least {MIN_AMBIENT_INTERVAL_SECONDS:g}s (got {interval:g}s)"
        )
    if not (1 <= brightness <= 100):
        raise AmbientError("--brightness must be between 1 and 100")
    if not (1 <= min_brightness <= 100):
        raise AmbientError("--min-brightness must be between 1 and 100")
    if count is not None and count <= 0:
        raise AmbientError("--count must be positive")
    if mode not in VALID_MODES:
        raise AmbientError(f"--mode must be one of {', '.join(VALID_MODES)}")
    if not dry_run and send_color is None:
        raise AmbientError("send_color callback is required when not in --dry-run mode")

    mono = time.monotonic if monotonic is None else monotonic
    sleeper = asyncio.sleep if sleep_fn is None else sleep_fn
    grab = capture_fn or (lambda: capture_screen_rgb(backend, mode=mode))
    smoother = AmbientSmoother(smoothing=smoothing, min_change=min_change)

    started_at = mono()
    frames = 0
    commands_sent = 0
    skipped_deadband = 0
    send_times_ms: list[float] = []
    last_rgb: tuple[int, int, int] | None = None
    last_brightness: int | None = None

    while count is None or frames < count:
        tick_start = mono()
        raw_rgb = await asyncio.to_thread(grab)
        target_brightness = (
            luminance_brightness(
                *raw_rgb,
                min_brightness=min_brightness,
                max_brightness=brightness,
            )
            if auto_brightness
            else brightness
        )
        frames += 1
        updated = smoother.update(raw_rgb, target_brightness)
        if updated is None:
            skipped_deadband += 1
            if on_sample is not None and last_rgb is not None and last_brightness is not None:
                on_sample(
                    AmbientSample(
                        frame=frames,
                        raw_rgb=raw_rgb,
                        rgb=last_rgb,
                        brightness=last_brightness,
                        sent=False,
                        skipped_deadband=True,
                    )
                )
        else:
            last_rgb, last_brightness = updated
            send_ms: float | None = None
            sent = False
            if not dry_run:
                assert send_color is not None
                t0 = mono()
                await send_color(last_rgb[0], last_rgb[1], last_rgb[2], last_brightness)
                send_ms = (mono() - t0) * 1000.0
                send_times_ms.append(send_ms)
                commands_sent += 1
                sent = True
            if on_sample is not None:
                on_sample(
                    AmbientSample(
                        frame=frames,
                        raw_rgb=raw_rgb,
                        rgb=last_rgb,
                        brightness=last_brightness,
                        sent=sent,
                        skipped_deadband=False,
                        send_ms=send_ms,
                    )
                )

        if count is not None and frames >= count:
            break
        remaining = interval - (mono() - tick_start)
        if remaining > 0:
            await sleeper(remaining)

    duration = max(0.0, mono() - started_at)
    effective_hz = (commands_sent / duration) if duration > 0 and commands_sent > 0 else 0.0
    avg_send_ms = (sum(send_times_ms) / len(send_times_ms)) if send_times_ms else None
    return AmbientStats(
        backend=backend,
        mode=mode,
        frames_sampled=frames,
        commands_sent=commands_sent,
        skipped_deadband=skipped_deadband,
        duration_seconds=duration,
        effective_hz=effective_hz,
        avg_send_ms=avg_send_ms,
        last_rgb=last_rgb,
        last_brightness=last_brightness,
    )
