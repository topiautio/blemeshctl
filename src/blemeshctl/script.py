"""Parser and executor for small declarative light-control scripts.

The format intentionally exposes only ordinary on, off, RGB, and white controls.  It
never evaluates Python, shell commands, raw Telink packets, or other arbitrary
input from a script file.
"""

from __future__ import annotations

import math
import re
import secrets
import time
from collections.abc import Awaitable, Callable, Sequence
from dataclasses import dataclass
from datetime import datetime, timedelta
from datetime import time as dt_time
from enum import Enum, auto
from pathlib import Path

from .protocol import (
    COMMAND_ON_OFF,
    COMMAND_RGB,
    COMMAND_WHITE,
    TelinkProtocolError,
    off_parameters,
    on_parameters,
    parse_rgb,
    rgb_parameters,
    white_parameters,
)

MAX_NESTING_DEPTH = 16
MAX_VARIABLES = 64
MAX_REPEAT_COUNT = 1_000_000
FADE_MIN_STEP_MS = 200
FADE_MAX_INTERVALS = 300
_WAIT_UNTIL_CHUNK_SECONDS = 30.0
_IDENT_PATTERN = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")
_INT_PATTERN = re.compile(r"-?[0-9]+")
_TIME_OF_DAY_PATTERN = re.compile(r"([0-9]{1,2}):([0-9]{2})")
_RESERVED_NAMES = frozenset(
    {
        "on",
        "off",
        "color",
        "white",
        "wait",
        "until",
        "rainbow",
        "repeat",
        "loop",
        "set",
        "fade",
        "random",
        "to",
        "over",
        "brightness",
    }
)
_ARITH_OPS = ("+", "-", "*", "/", "%")


class ScriptError(ValueError):
    """Raised when a light-control script cannot be read or validated."""


class ScriptRandom:
    """Deterministic 32-bit LCG PRNG shared with the Android script engine for tests."""

    def __init__(self, seed: int = 1) -> None:
        self.state = seed & 0xFFFFFFFF

    def next_int(self, bound: int) -> int:
        if bound <= 0:
            raise ValueError("bound must be positive")
        self.state = (self.state * 1664525 + 1013904223) & 0xFFFFFFFF
        return (self.state * bound) >> 32


class VarType(Enum):
    INT = auto()
    COLOR = auto()
    DURATION = auto()


@dataclass(frozen=True)
class IntLiteral:
    value: int


@dataclass(frozen=True)
class ColorLiteral:
    rgb: tuple[int, int, int]


@dataclass(frozen=True)
class DurationLiteral:
    milliseconds: int


@dataclass(frozen=True)
class VarRef:
    name: str


@dataclass(frozen=True)
class RandomRainbowColor:
    pass


@dataclass(frozen=True)
class RandomIntRange:
    low: int
    high: int


@dataclass(frozen=True)
class RandomColorRange:
    low: tuple[int, int, int]
    high: tuple[int, int, int]


@dataclass(frozen=True)
class RandomDurationRange:
    low_ms: int
    high_ms: int


@dataclass(frozen=True)
class BinaryOp:
    left: IntLiteral | VarRef
    operator: str
    right: IntLiteral | VarRef


ValueExpr = (
    IntLiteral
    | ColorLiteral
    | DurationLiteral
    | VarRef
    | RandomRainbowColor
    | RandomIntRange
    | RandomColorRange
    | RandomDurationRange
    | BinaryOp
)


@dataclass(frozen=True)
class LightCommand:
    """One validated normal light command with its source line."""

    line: int
    description: str
    opcode: int
    parameters: bytes
    report: bool = True


@dataclass(frozen=True)
class Delay:
    """One positive script delay with its source line."""

    line: int
    seconds: float
    report: bool = True


@dataclass(frozen=True)
class Rainbow:
    """One complete, fully saturated RGB hue sweep with a dwell per colour."""

    line: int
    seconds: float


@dataclass(frozen=True)
class Loop:
    """A finite or endless block of script steps."""

    line: int
    count: int | None
    body: tuple["ScriptStep", ...]


@dataclass(frozen=True)
class SetVar:
    """Assign an expression result to a script variable."""

    line: int
    name: str
    expr: ValueExpr


@dataclass(frozen=True)
class DynamicColor:
    """An RGB colour command whose colour or brightness comes from a variable or random."""

    line: int
    color_expr: ColorLiteral | VarRef | RandomRainbowColor | RandomColorRange
    brightness_expr: IntLiteral | VarRef | RandomIntRange


@dataclass(frozen=True)
class DynamicWhite:
    """A white-LED command whose brightness comes from a variable or random."""

    line: int
    brightness_expr: IntLiteral | VarRef | RandomIntRange


@dataclass(frozen=True)
class DynamicWait:
    """A wait whose duration comes from a variable or random range."""

    line: int
    duration_expr: DurationLiteral | VarRef | RandomDurationRange


@dataclass(frozen=True)
class DynamicRainbow:
    """A rainbow sweep whose per-colour dwell comes from a variable or random range."""

    line: int
    duration_expr: DurationLiteral | VarRef | RandomDurationRange


@dataclass(frozen=True)
class WaitUntil:
    """Wait until the next local wall-clock occurrence of ``hour:minute``."""

    line: int
    hour: int
    minute: int


@dataclass(frozen=True)
class Fade:
    """Smooth colour or white transition over a duration."""

    line: int
    mode: str  # "color", "white", or "brightness"
    start_color: ColorLiteral | VarRef | RandomRainbowColor | RandomColorRange | None
    start_brightness: IntLiteral | VarRef | RandomIntRange | None
    end_color: ColorLiteral | VarRef | RandomRainbowColor | RandomColorRange | None
    end_brightness: IntLiteral | VarRef | RandomIntRange | None
    to_off: bool
    duration_expr: DurationLiteral | VarRef | RandomDurationRange
    implicit_start: bool


@dataclass(frozen=True)
class DynamicRepeat:
    """A repeat block whose iteration count comes from an integer variable."""

    line: int
    count_var: str
    body: tuple["ScriptStep", ...]


ScriptStep = (
    LightCommand
    | Delay
    | Rainbow
    | Loop
    | SetVar
    | DynamicColor
    | DynamicWhite
    | DynamicWait
    | DynamicRainbow
    | WaitUntil
    | Fade
    | DynamicRepeat
)
CommandSender = Callable[[LightCommand], Awaitable[None]]
DelayWaiter = Callable[[Delay], Awaitable[None]]


@dataclass(frozen=True)
class _SourceLine:
    number: int
    indentation: int
    text: str


def _build_rainbow_colors() -> tuple[tuple[int, int, int], ...]:
    """Return every distinct fully saturated 8-bit RGB hue in wheel order."""

    return tuple(
        [(255, value, 0) for value in range(255)]
        + [(255 - value, 255, 0) for value in range(255)]
        + [(0, 255, value) for value in range(255)]
        + [(0, 255 - value, 255) for value in range(255)]
        + [(value, 0, 255) for value in range(255)]
        + [(255, 0, 255 - value) for value in range(255)]
    )


RAINBOW_COLORS = _build_rainbow_colors()


def _error(source: str, line: _SourceLine, message: str) -> ScriptError:
    return ScriptError(f"{source}:{line.number}: {message}")


def _source_lines(text: str, source: str) -> tuple[_SourceLine, ...]:
    lines: list[_SourceLine] = []
    for number, raw in enumerate(text.splitlines(), start=1):
        uncommented = raw.lstrip(" \t")
        if not uncommented or uncommented.startswith("#"):
            continue

        indentation_text = raw[: len(raw) - len(uncommented)]
        if "\t" in indentation_text:
            line = _SourceLine(number, 0, uncommented.rstrip())
            raise _error(source, line, "tabs are not supported for indentation")
        lines.append(_SourceLine(number, len(indentation_text), uncommented.rstrip()))
    return tuple(lines)


def parse_duration(value: str) -> float:
    """Parse a positive duration such as ``250ms``, ``0.5s``, ``1s``, or ``2m``."""

    lowered = value.lower()
    multiplier = 1.0
    for suffix, suffix_multiplier in (("ms", 0.001), ("s", 1.0), ("m", 60.0)):
        if lowered.endswith(suffix):
            lowered = lowered[: -len(suffix)]
            multiplier = suffix_multiplier
            break
    try:
        seconds = float(lowered) * multiplier
    except ValueError as exc:
        raise ScriptError("duration must be a positive value such as 250ms, 1s, or 2m") from exc
    if not math.isfinite(seconds) or seconds <= 0:
        raise ScriptError("duration must be a positive, finite value")
    return seconds


def _duration_millis(value: str, source: str, line: _SourceLine) -> int:
    seconds = _parse_duration(value, source, line)
    return max(1, math.ceil(seconds * 1000.0))


def _has_duration_suffix(value: str) -> bool:
    lowered = value.lower()
    return lowered.endswith(("ms", "s", "m"))


def _parse_duration(value: str, source: str, line: _SourceLine) -> float:
    try:
        return parse_duration(value)
    except ScriptError as exc:
        message = str(exc)
        if "finite" in message:
            raise _error(source, line, "wait must be a positive, finite duration") from exc
        raise _error(source, line, "wait must be a positive duration such as 250ms, 1s, or 2m") from exc


def next_local_time(hour: int, minute: int, now: float) -> float:
    """Return the first instant after ``now`` at which the local clock reads hour:minute."""

    today = datetime.fromtimestamp(now).date()
    for offset in range(3):
        day = today + timedelta(days=offset)
        candidates = []
        for fold in (0, 1):
            naive = datetime.combine(day, dt_time(hour, minute, fold=fold))
            stamp = naive.timestamp()
            seen = datetime.fromtimestamp(stamp)
            if (seen.hour, seen.minute) == (hour, minute):
                candidates.append(stamp)
        if not candidates:
            candidates.append(datetime.combine(day, dt_time(hour, minute)).timestamp())
        future = [stamp for stamp in candidates if stamp > now]
        if future:
            return min(future)
    raise ScriptError(f"could not find the next {hour:02d}:{minute:02d}")


def _parse_var_name(name: str, source: str, line: _SourceLine, *, for_set: bool = False) -> str:
    if for_set and name.startswith("$"):
        raise _error(source, line, "variable name in 'set' must not start with '$'")
    if len(name) > 32 or _IDENT_PATTERN.fullmatch(name) is None:
        raise _error(source, line, f"invalid variable name {name!r}")
    if name in _RESERVED_NAMES:
        raise _error(source, line, f"variable name {name!r} is reserved")
    return name


def _parse_var_ref(
    token: str, env: dict[str, VarType], source: str, line: _SourceLine, *, expected: VarType | None = None
) -> tuple[VarRef, VarType]:
    name = _parse_var_name(token[1:], source, line)
    if name not in env:
        raise _error(source, line, f"unknown variable '${name}'")
    var_type = env[name]
    if expected is not None and var_type != expected:
        raise _error(
            source,
            line,
            f"variable '${name}' has type {var_type.name.lower()}, expected {expected.name.lower()}",
        )
    return VarRef(name), var_type


def _is_hex_color_token(token: str) -> bool:
    if token.startswith("#"):
        return True
    return len(token) == 6 and any(ch in "abcdefABCDEF" for ch in token)


def _parse_random_range(spec: str, source: str, line: _SourceLine) -> tuple[ValueExpr, VarType]:
    if ".." not in spec or spec.count("..") != 1:
        raise _error(source, line, "random range must be written as 'random LOW..HIGH'")
    low_str, high_str = spec.split("..", 1)
    if not low_str or not high_str:
        raise _error(source, line, "random range must be written as 'random LOW..HIGH'")

    if _is_hex_color_token(low_str) or _is_hex_color_token(high_str):
        if _has_duration_suffix(low_str) or _has_duration_suffix(high_str):
            raise _error(source, line, "random range endpoints must have the same type")
        try:
            low_rgb = parse_rgb(low_str)
            high_rgb = parse_rgb(high_str)
        except TelinkProtocolError as exc:
            raise _error(source, line, str(exc)) from exc
        return RandomColorRange(low_rgb, high_rgb), VarType.COLOR

    if _has_duration_suffix(low_str) and _has_duration_suffix(high_str):
        low_ms = _duration_millis(low_str, source, line)
        high_ms = _duration_millis(high_str, source, line)
        if low_ms > high_ms:
            raise _error(source, line, "random duration range minimum must not exceed maximum")
        return RandomDurationRange(low_ms, high_ms), VarType.DURATION

    if _INT_PATTERN.fullmatch(low_str) and _INT_PATTERN.fullmatch(high_str):
        low_val = int(low_str)
        high_val = int(high_str)
        if low_val > high_val:
            raise _error(source, line, "random integer range minimum must not exceed maximum")
        return RandomIntRange(low_val, high_val), VarType.INT

    raise _error(source, line, f"invalid random range {spec!r}; use INT..INT, DURATION..DURATION, or RGB..RGB")


def _parse_color_expr(
    tokens: Sequence[str], index: int, env: dict[str, VarType], source: str, line: _SourceLine
) -> tuple[ColorLiteral | VarRef | RandomRainbowColor | RandomColorRange, int]:
    if index >= len(tokens):
        raise _error(source, line, "expected RGB colour, $variable, or 'random'")
    token = tokens[index]
    if token.startswith("$"):
        ref, _ = _parse_var_ref(token, env, source, line, expected=VarType.COLOR)
        return ref, index + 1
    if token == "random":
        if index + 1 < len(tokens) and ".." in tokens[index + 1]:
            expr, kind = _parse_random_range(tokens[index + 1], source, line)
            if kind != VarType.COLOR:
                raise _error(source, line, "colour 'random' range must use RGB..RGB")
            assert isinstance(expr, RandomColorRange)
            return expr, index + 2
        return RandomRainbowColor(), index + 1
    try:
        return ColorLiteral(parse_rgb(token)), index + 1
    except TelinkProtocolError as exc:
        raise _error(source, line, str(exc)) from exc


def _parse_brightness_expr(
    tokens: Sequence[str], index: int, env: dict[str, VarType], source: str, line: _SourceLine
) -> tuple[IntLiteral | VarRef | RandomIntRange, int]:
    if index >= len(tokens):
        raise _error(source, line, "expected brightness from 1 through 100")
    token = tokens[index]
    if token.startswith("$"):
        ref, _ = _parse_var_ref(token, env, source, line, expected=VarType.INT)
        return ref, index + 1
    if token == "random":
        if index + 1 >= len(tokens) or ".." not in tokens[index + 1]:
            raise _error(source, line, "brightness 'random' requires a range such as random 20..80")
        expr, kind = _parse_random_range(tokens[index + 1], source, line)
        if kind != VarType.INT:
            raise _error(source, line, "brightness 'random' range must use integers 1..100")
        assert isinstance(expr, RandomIntRange)
        if expr.low < 1 or expr.high > 100:
            raise _error(source, line, "brightness must be from 1 through 100")
        return expr, index + 2
    try:
        value = int(token)
    except ValueError as exc:
        raise _error(source, line, "brightness must be an integer from 1 through 100") from exc
    if not 1 <= value <= 100:
        raise _error(source, line, "brightness must be from 1 through 100")
    return IntLiteral(value), index + 1


def _parse_duration_expr(
    tokens: Sequence[str], index: int, env: dict[str, VarType], source: str, line: _SourceLine
) -> tuple[DurationLiteral | VarRef | RandomDurationRange, int]:
    if index >= len(tokens):
        raise _error(source, line, "expected a positive duration")
    token = tokens[index]
    if token.startswith("$"):
        ref, _ = _parse_var_ref(token, env, source, line, expected=VarType.DURATION)
        return ref, index + 1
    if token == "random":
        if index + 1 >= len(tokens) or ".." not in tokens[index + 1]:
            raise _error(source, line, "duration 'random' requires a range such as random 200ms..1s")
        expr, kind = _parse_random_range(tokens[index + 1], source, line)
        if kind != VarType.DURATION:
            raise _error(source, line, "duration 'random' range must use duration endpoints such as 200ms..1s")
        assert isinstance(expr, RandomDurationRange)
        return expr, index + 2
    return DurationLiteral(_duration_millis(token, source, line)), index + 1


def _parse_set_atom(
    token: str, env: dict[str, VarType], source: str, line: _SourceLine
) -> tuple[IntLiteral | ColorLiteral | DurationLiteral | VarRef, VarType]:
    if token.startswith("$"):
        return _parse_var_ref(token, env, source, line)
    if token.startswith("#"):
        try:
            return ColorLiteral(parse_rgb(token)), VarType.COLOR
        except TelinkProtocolError as exc:
            raise _error(source, line, str(exc)) from exc
    if _INT_PATTERN.fullmatch(token):
        return IntLiteral(int(token)), VarType.INT
    if _has_duration_suffix(token):
        return DurationLiteral(_duration_millis(token, source, line)), VarType.DURATION
    if _is_hex_color_token(token):
        try:
            return ColorLiteral(parse_rgb(token)), VarType.COLOR
        except TelinkProtocolError as exc:
            raise _error(source, line, str(exc)) from exc
    raise _error(source, line, f"invalid value {token!r} in 'set'")


def _parse_set(words: Sequence[str], env: dict[str, VarType], source: str, line: _SourceLine) -> SetVar:
    if len(words) < 4 or words[2] != "=":
        raise _error(source, line, "set must be written as 'set NAME = EXPR'")
    name = _parse_var_name(words[1], source, line, for_set=True)
    if name not in env and len(env) >= MAX_VARIABLES:
        raise _error(source, line, f"at most {MAX_VARIABLES} variables are allowed")
    rhs = words[3:]
    if rhs[0] == "random":
        if len(rhs) == 1:
            expr: ValueExpr = RandomRainbowColor()
            var_type = VarType.COLOR
        elif len(rhs) == 2:
            expr, var_type = _parse_random_range(rhs[1], source, line)
        else:
            raise _error(source, line, "invalid 'random' expression in 'set'")
    elif len(rhs) == 1:
        expr, var_type = _parse_set_atom(rhs[0], env, source, line)
    elif len(rhs) == 3 and rhs[1] in _ARITH_OPS:
        left_atom, left_type = _parse_set_atom(rhs[0], env, source, line)
        right_atom, right_type = _parse_set_atom(rhs[2], env, source, line)
        if left_type != VarType.INT or right_type != VarType.INT:
            raise _error(source, line, "arithmetic requires integer values or integer variables")
        assert isinstance(left_atom, (IntLiteral, VarRef))
        assert isinstance(right_atom, (IntLiteral, VarRef))
        if rhs[1] in ("/", "%") and isinstance(right_atom, IntLiteral) and right_atom.value == 0:
            raise _error(source, line, "division by zero")
        expr = BinaryOp(left_atom, rhs[1], right_atom)
        var_type = VarType.INT
    else:
        raise _error(source, line, "invalid expression in 'set'")
    env[name] = var_type
    return SetVar(line.number, name, expr)


def _parse_white(
    words: Sequence[str], env: dict[str, VarType], source: str, line: _SourceLine
) -> LightCommand | DynamicWhite:
    arguments = list(words[1:])
    usage = "white takes an optional brightness from 1 through 100"
    if arguments and arguments[0][-1:] in ("K", "k"):
        # Older scripts and saved scenes name a temperature such as 4600K. The
        # light has only one visible white channel, so it is accepted and ignored.
        kelvin = arguments.pop(0)[:-1]
        if not kelvin.isascii() or not kelvin.isdigit():
            raise _error(source, line, "a white temperature from an older script must be whole kelvin such as 4600K")
    if not arguments:
        brightness_expr: IntLiteral | VarRef | RandomIntRange = IntLiteral(100)
    else:
        brightness_expr, next_idx = _parse_brightness_expr(arguments, 0, env, source, line)
        if next_idx != len(arguments):
            raise _error(source, line, usage)
    if isinstance(brightness_expr, IntLiteral):
        parameters = white_parameters(brightness_expr.value)
        return LightCommand(line.number, f"white, brightness {brightness_expr.value}", COMMAND_WHITE, parameters)
    return DynamicWhite(line.number, brightness_expr)


def _parse_color(
    words: Sequence[str], env: dict[str, VarType], source: str, line: _SourceLine
) -> LightCommand | DynamicColor:
    if len(words) < 2:
        raise _error(source, line, "color requires RRGGBB and optional brightness from 1 through 100")
    color_expr, idx = _parse_color_expr(words, 1, env, source, line)
    if idx < len(words):
        brightness_expr, idx = _parse_brightness_expr(words, idx, env, source, line)
    else:
        brightness_expr = IntLiteral(100)
    if idx != len(words):
        raise _error(source, line, "color requires RRGGBB and optional brightness from 1 through 100")
    if isinstance(color_expr, ColorLiteral) and isinstance(brightness_expr, IntLiteral):
        red, green, blue = color_expr.rgb
        parameters = rgb_parameters(red, green, blue, brightness_expr.value)
        return LightCommand(
            line.number,
            f"colour rgb #{red:02x}{green:02x}{blue:02x}, brightness {brightness_expr.value}",
            COMMAND_RGB,
            parameters,
        )
    return DynamicColor(line.number, color_expr, brightness_expr)


def _parse_fade(
    words: Sequence[str],
    env: dict[str, VarType],
    has_light_state: bool,
    source: str,
    line: _SourceLine,
) -> Fade:
    if "over" not in words[1:]:
        raise _error(source, line, "fade requires 'over DURATION'")
    over_index = len(words) - 1 - words[::-1].index("over")
    if over_index <= 1 or over_index + 1 >= len(words):
        raise _error(source, line, "fade requires 'over DURATION'")
    duration_expr, dur_end = _parse_duration_expr(words, over_index + 1, env, source, line)
    if dur_end != len(words):
        raise _error(source, line, "unexpected extra arguments after fade duration")

    spec = list(words[1:over_index])
    if spec[0] == "brightness":
        if not has_light_state:
            raise _error(source, line, "'fade brightness' requires an earlier color, white, rainbow, or fade command")
        if len(spec) < 2:
            raise _error(source, line, "fade brightness requires a target brightness (1-100) or 'off'")
        if spec[1] == "off":
            if len(spec) != 2:
                raise _error(source, line, "unexpected extra arguments after 'off'")
            return Fade(line.number, "brightness", None, None, None, None, True, duration_expr, True)
        end_b, end_idx = _parse_brightness_expr(spec, 1, env, source, line)
        if end_idx != len(spec):
            raise _error(source, line, "unexpected extra arguments in 'fade brightness'")
        return Fade(line.number, "brightness", None, None, None, end_b, False, duration_expr, True)

    if "to" in spec:
        to_index = spec.index("to")
        if to_index == 0 or to_index + 1 >= len(spec) or "to" in spec[to_index + 1 :]:
            raise _error(source, line, "fade 'to' requires a start and end target")
        lhs = spec[:to_index]
        rhs = spec[to_index + 1 :]
        if lhs[0] == "white":
            if len(lhs) == 1:
                start_b: IntLiteral | VarRef | RandomIntRange = IntLiteral(100)
            else:
                start_b, l_end = _parse_brightness_expr(lhs, 1, env, source, line)
                if l_end != len(lhs):
                    raise _error(source, line, "invalid start brightness in 'fade white'")
            if rhs == ["off"]:
                return Fade(line.number, "white", None, start_b, None, None, True, duration_expr, False)
            end_b, r_end = _parse_brightness_expr(rhs, 0, env, source, line)
            if r_end != len(rhs):
                raise _error(source, line, "invalid end brightness in 'fade white'")
            return Fade(line.number, "white", None, start_b, None, end_b, False, duration_expr, False)

        start_c, l_idx = _parse_color_expr(lhs, 0, env, source, line)
        if l_idx < len(lhs):
            start_b, l_idx = _parse_brightness_expr(lhs, l_idx, env, source, line)
        else:
            start_b = IntLiteral(100)
        if l_idx != len(lhs):
            raise _error(source, line, "invalid start colour in 'fade'")
        if rhs == ["off"]:
            return Fade(line.number, "color", start_c, start_b, None, None, True, duration_expr, False)
        end_c, r_idx = _parse_color_expr(rhs, 0, env, source, line)
        if r_idx < len(rhs):
            end_b, r_idx = _parse_brightness_expr(rhs, r_idx, env, source, line)
        else:
            end_b = IntLiteral(100)
        if r_idx != len(rhs):
            raise _error(source, line, "invalid end colour in 'fade'")
        return Fade(line.number, "color", start_c, start_b, end_c, end_b, False, duration_expr, False)

    # Implicit start: fade white [B] over D or fade COLOR [B] over D
    if spec[0] == "white":
        if len(spec) == 1:
            end_b = IntLiteral(100)
        else:
            end_b, end_idx = _parse_brightness_expr(spec, 1, env, source, line)
            if end_idx != len(spec):
                raise _error(source, line, "invalid brightness in 'fade white'")
        return Fade(line.number, "white", None, None, None, end_b, False, duration_expr, True)

    end_c, c_idx = _parse_color_expr(spec, 0, env, source, line)
    if c_idx < len(spec):
        end_b, c_idx = _parse_brightness_expr(spec, c_idx, env, source, line)
    else:
        end_b = IntLiteral(100)
    if c_idx != len(spec):
        raise _error(source, line, "invalid colour or brightness in 'fade'")
    return Fade(line.number, "color", None, None, end_c, end_b, False, duration_expr, True)


def _parse_wait(
    words: Sequence[str], env: dict[str, VarType], source: str, line: _SourceLine
) -> Delay | DynamicWait | WaitUntil:
    if len(words) >= 2 and words[1] == "until":
        if len(words) != 3:
            raise _error(source, line, "wait until must be written as 'wait until HH:MM'")
        match = _TIME_OF_DAY_PATTERN.fullmatch(words[2])
        if match is None or int(match.group(1)) > 23 or int(match.group(2)) > 59:
            raise _error(source, line, f"invalid time {words[2]!r}; use 24-hour HH:MM such as 07:00")
        return WaitUntil(line.number, int(match.group(1)), int(match.group(2)))
    expr, idx = _parse_duration_expr(words, 1, env, source, line)
    if idx != len(words):
        raise _error(source, line, "wait requires one positive duration")
    if isinstance(expr, DurationLiteral):
        return Delay(line.number, expr.milliseconds / 1000.0)
    return DynamicWait(line.number, expr)


def _parse_rainbow(
    words: Sequence[str], env: dict[str, VarType], source: str, line: _SourceLine
) -> Rainbow | DynamicRainbow:
    expr, idx = _parse_duration_expr(words, 1, env, source, line)
    if idx != len(words):
        raise _error(source, line, "rainbow requires one positive duration per colour")
    if isinstance(expr, DurationLiteral):
        return Rainbow(line.number, expr.milliseconds / 1000.0)
    return DynamicRainbow(line.number, expr)


def _parse_instruction(
    line: _SourceLine, source: str, env: dict[str, VarType], has_light_state: bool
) -> ScriptStep:
    words = line.text.split()
    instruction = words[0]
    if instruction == "on":
        if len(words) != 1:
            raise _error(source, line, "on does not take arguments")
        return LightCommand(line.number, "on", COMMAND_ON_OFF, on_parameters())
    if instruction == "off":
        if len(words) != 1:
            raise _error(source, line, "off does not take arguments")
        return LightCommand(line.number, "off", COMMAND_ON_OFF, off_parameters())
    if instruction == "color":
        return _parse_color(words, env, source, line)
    if instruction == "white":
        return _parse_white(words, env, source, line)
    if instruction == "wait":
        return _parse_wait(words, env, source, line)
    if instruction == "rainbow":
        return _parse_rainbow(words, env, source, line)
    if instruction == "set":
        return _parse_set(words, env, source, line)
    if instruction == "fade":
        return _parse_fade(words, env, has_light_state, source, line)
    if instruction in {"loop", "repeat"}:
        raise _error(source, line, f"{instruction} blocks must end with ':'")
    if line.text.endswith(":"):
        raise _error(source, line, "only 'loop:' and 'repeat N:' can introduce a block")
    raise _error(source, line, f"unknown instruction {instruction!r}")


def _parse_loop_header(
    line: _SourceLine, env: dict[str, VarType], source: str
) -> tuple[bool, int | str | None]:
    if line.text == "loop:":
        return True, None
    if line.text == "loop" or line.text.startswith("loop "):
        raise _error(source, line, "loop blocks must be written as 'loop:'")
    if line.text == "repeat:" or line.text.startswith("repeat "):
        if not line.text.endswith(":"):
            raise _error(source, line, "repeat blocks must be written as 'repeat N:'")
        words = line.text[:-1].split()
        if len(words) != 2:
            raise _error(source, line, "repeat requires one positive integer count")
        count_text = words[1]
        if count_text.startswith("$"):
            ref, _ = _parse_var_ref(count_text, env, source, line, expected=VarType.INT)
            return True, ref.name
        if not count_text.isascii() or not count_text.isdigit() or int(count_text) <= 0:
            raise _error(source, line, "repeat count must be a positive integer")
        count = int(count_text)
        if count > MAX_REPEAT_COUNT:
            raise _error(source, line, f"repeat count must be at most {MAX_REPEAT_COUNT}")
        return True, count
    return False, None


def _sets_light_state(step: ScriptStep) -> bool:
    if isinstance(step, LightCommand):
        return step.opcode != COMMAND_ON_OFF
    return isinstance(step, (DynamicColor, DynamicWhite, Rainbow, DynamicRainbow, Fade))


def _parse_block(
    lines: Sequence[_SourceLine],
    source: str,
    index: int,
    indentation: int,
    depth: int,
    env: dict[str, VarType],
    has_light_state: bool,
) -> tuple[tuple[ScriptStep, ...], int, bool]:
    steps: list[ScriptStep] = []
    state_known = has_light_state
    while index < len(lines):
        line = lines[index]
        if line.indentation < indentation:
            break
        if line.indentation > indentation:
            raise _error(source, line, "unexpected indentation; indent only below a loop or repeat block")

        is_loop, count = _parse_loop_header(line, env, source)
        if not is_loop:
            step = _parse_instruction(line, source, env, state_known)
            steps.append(step)
            if _sets_light_state(step):
                state_known = True
            index += 1
            continue

        if depth >= MAX_NESTING_DEPTH:
            raise _error(source, line, f"blocks may be nested at most {MAX_NESTING_DEPTH} levels deep")
        index += 1
        if index == len(lines) or lines[index].indentation <= indentation:
            raise _error(source, line, "loop or repeat block needs an indented body")
        body_indentation = lines[index].indentation
        body, index, body_state = _parse_block(
            lines, source, index, body_indentation, depth + 1, env, state_known
        )
        state_known = state_known or body_state
        if isinstance(count, str):
            steps.append(DynamicRepeat(line.number, count, body))
        else:
            steps.append(Loop(line.number, count, body))
    return tuple(steps), index, state_known


def _contains_light_command(steps: Sequence[ScriptStep]) -> bool:
    return any(
        isinstance(step, (LightCommand, DynamicColor, DynamicWhite, Rainbow, DynamicRainbow, Fade))
        or (isinstance(step, (Loop, DynamicRepeat)) and _contains_light_command(step.body))
        for step in steps
    )


def _contains_delay(steps: Sequence[ScriptStep]) -> bool:
    return any(
        isinstance(step, (Delay, DynamicWait, WaitUntil, Rainbow, DynamicRainbow, Fade))
        or (isinstance(step, (Loop, DynamicRepeat)) and _contains_delay(step.body))
        for step in steps
    )


def _validate_loops(steps: Sequence[ScriptStep], source: str) -> None:
    for step in steps:
        if not isinstance(step, (Loop, DynamicRepeat)):
            continue
        _validate_loops(step.body, source)
        if isinstance(step, Loop) and step.count is None and not _contains_delay(step.body):
            raise ScriptError(f"{source}:{step.line}: an endless loop needs at least one wait command")


def parse_script(text: str, source: str = "<script>") -> tuple[ScriptStep, ...]:
    """Parse and validate an entire script before it can send any command."""

    lines = _source_lines(text, source)
    if not lines:
        raise ScriptError(f"{source}: script contains no instructions")
    if lines[0].indentation:
        raise _error(source, lines[0], "the first instruction must not be indented")
    env: dict[str, VarType] = {}
    program, index, _ = _parse_block(lines, source, 0, 0, 0, env, False)
    if index != len(lines):
        raise _error(source, lines[index], "unexpected indentation")
    if not _contains_light_command(program):
        raise ScriptError(f"{source}: script contains no light commands")
    _validate_loops(program, source)
    return program


def load_script(path: Path) -> tuple[ScriptStep, ...]:
    """Read UTF-8 script text from ``path`` and return its validated program."""

    try:
        text = path.read_text(encoding="utf-8")
    except (OSError, UnicodeError) as exc:
        raise ScriptError(f"{path}: could not read script: {exc}") from exc
    return parse_script(text, str(path))


@dataclass(frozen=True)
class _FadeSpec:
    mode: str  # "rgb" or "white"
    rgb: tuple[int, int, int]
    brightness: int


def plan_fade_steps(
    *,
    mode: str,
    start_rgb: tuple[int, int, int],
    start_brightness: int,
    end_rgb: tuple[int, int, int],
    end_brightness: int,
    to_off: bool,
    duration_ms: int,
    implicit_start: bool,
    line: int,
) -> list[tuple[LightCommand, int]]:
    """Build deterministic ``(command, wait_ms)`` pairs for one fade execution."""

    duration_ms = max(1, duration_ms)
    intervals = max(1, min(FADE_MAX_INTERVALS, duration_ms // FADE_MIN_STEP_MS))
    spacing_ms = duration_ms / intervals
    target_b = 1 if to_off else end_brightness

    def sample(fraction: float) -> tuple[str, int, bytes, str]:
        b = min(100, max(1, int(start_brightness + (target_b - start_brightness) * fraction + 0.5)))
        if mode == "white":
            return (f"w:{b}", COMMAND_WHITE, white_parameters(b), f"fade white, brightness {b}")
        r = min(255, max(0, int(start_rgb[0] + (end_rgb[0] - start_rgb[0]) * fraction + 0.5)))
        g = min(255, max(0, int(start_rgb[1] + (end_rgb[1] - start_rgb[1]) * fraction + 0.5)))
        bl = min(255, max(0, int(start_rgb[2] + (end_rgb[2] - start_rgb[2]) * fraction + 0.5)))
        return (
            f"c:{r:02x}{g:02x}{bl:02x}:{b}",
            COMMAND_RGB,
            rgb_parameters(r, g, bl, b),
            f"fade colour rgb #{r:02x}{g:02x}{bl:02x}, brightness {b}",
        )

    raw_samples: list[tuple[tuple[str, int, bytes, str], float]] = []
    if to_off:
        if implicit_start:
            for idx in range(1, intervals + 1):
                raw_samples.append((sample(idx / intervals), spacing_ms))
        elif intervals == 1:
            raw_samples.append((sample(1.0), float(duration_ms)))
        else:
            denom = intervals - 1
            for idx in range(intervals):
                raw_samples.append((sample(idx / denom), spacing_ms))
    else:
        start_idx = 1 if implicit_start else 0
        for idx in range(start_idx, intervals + 1):
            wait_after = spacing_ms if (implicit_start or idx < intervals) else 0.0
            raw_samples.append((sample(idx / intervals), wait_after))

    merged: list[tuple[tuple[str, int, bytes, str], float]] = []
    for entry, wait_ms in raw_samples:
        if merged and merged[-1][0][0] == entry[0]:
            merged[-1] = (merged[-1][0], merged[-1][1] + wait_ms)
        else:
            merged.append((entry, wait_ms))

    result: list[tuple[LightCommand, int]] = []
    for index, ((_, opcode, params, desc), wait_ms) in enumerate(merged):
        rounded_wait = max(1, int(wait_ms + 0.5)) if wait_ms > 0.0 else 0
        result.append((LightCommand(line, desc, opcode, params, report=(index == 0)), rounded_wait))
    if to_off:
        result.append((LightCommand(line, "off", COMMAND_ON_OFF, off_parameters(), report=not result), 0))
    return result


async def execute_script(
    program: Sequence[ScriptStep],
    *,
    send_command: CommandSender,
    wait: DelayWaiter,
    random_int: Callable[[int], int] | None = None,
    clock: Callable[[], float] | None = None,
    monotonic: Callable[[], float] | None = None,
    max_runtime_seconds: float | None = None,
) -> None:
    """Run a previously validated program in source order.

    Errors from ``send_command`` and cancellation from ``wait`` deliberately
    propagate: a failed Bluetooth write has an unknown outcome, so retrying it
    automatically could make the light do something unexpected.
    """

    rng = secrets.randbelow if random_int is None else random_int
    clock_fn = time.time if clock is None else clock
    monotonic_fn = time.monotonic if monotonic is None else monotonic
    deadline = None if max_runtime_seconds is None else monotonic_fn() + max_runtime_seconds
    variables: dict[str, int | tuple[int, int, int]] = {}
    last_state: _FadeSpec | None = None

    def rand_range(low: int, high: int) -> int:
        span = high - low + 1
        if span <= 1:
            return low
        if span <= 0x7FFFFFFF:
            return low + rng(span)
        # Draw two 30-bit chunks to cover spans above 2^31-1 while keeping small spans single-call.
        value = ((rng(1 << 30) << 30) | rng(1 << 30)) % span
        return low + value

    def eval_int(expr: IntLiteral | VarRef | RandomIntRange, line_num: int) -> int:
        if isinstance(expr, IntLiteral):
            return expr.value
        if isinstance(expr, RandomIntRange):
            return rand_range(expr.low, expr.high)
        value = variables.get(expr.name)
        if not isinstance(value, int):
            raise ScriptError(f"line {line_num}: variable '${expr.name}' is not an integer")
        return value

    def eval_brightness(expr: IntLiteral | VarRef | RandomIntRange, line_num: int) -> int:
        value = eval_int(expr, line_num)
        if not 1 <= value <= 100:
            raise ScriptError(f"line {line_num}: brightness must be from 1 through 100 (got {value})")
        return value

    def eval_color(
        expr: ColorLiteral | VarRef | RandomRainbowColor | RandomColorRange, line_num: int
    ) -> tuple[int, int, int]:
        if isinstance(expr, ColorLiteral):
            return expr.rgb
        if isinstance(expr, RandomRainbowColor):
            return RAINBOW_COLORS[rng(len(RAINBOW_COLORS))]
        if isinstance(expr, RandomColorRange):
            return (
                rand_range(min(expr.low[0], expr.high[0]), max(expr.low[0], expr.high[0])),
                rand_range(min(expr.low[1], expr.high[1]), max(expr.low[1], expr.high[1])),
                rand_range(min(expr.low[2], expr.high[2]), max(expr.low[2], expr.high[2])),
            )
        value = variables.get(expr.name)
        if not isinstance(value, tuple):
            raise ScriptError(f"line {line_num}: variable '${expr.name}' is not a colour")
        return value

    def eval_duration_ms(
        expr: DurationLiteral | VarRef | RandomDurationRange, line_num: int
    ) -> int:
        if isinstance(expr, DurationLiteral):
            return expr.milliseconds
        if isinstance(expr, RandomDurationRange):
            return rand_range(expr.low_ms, expr.high_ms)
        value = variables.get(expr.name)
        if not isinstance(value, int) or value <= 0:
            raise ScriptError(f"line {line_num}: variable '${expr.name}' is not a positive duration")
        return value

    def eval_any(expr: ValueExpr, line_num: int) -> int | tuple[int, int, int]:
        if isinstance(expr, IntLiteral):
            return expr.value
        if isinstance(expr, DurationLiteral):
            return expr.milliseconds
        if isinstance(expr, ColorLiteral):
            return expr.rgb
        if isinstance(expr, RandomRainbowColor):
            return RAINBOW_COLORS[rng(len(RAINBOW_COLORS))]
        if isinstance(expr, RandomIntRange):
            return rand_range(expr.low, expr.high)
        if isinstance(expr, RandomDurationRange):
            return rand_range(expr.low_ms, expr.high_ms)
        if isinstance(expr, RandomColorRange):
            return (
                rand_range(min(expr.low[0], expr.high[0]), max(expr.low[0], expr.high[0])),
                rand_range(min(expr.low[1], expr.high[1]), max(expr.low[1], expr.high[1])),
                rand_range(min(expr.low[2], expr.high[2]), max(expr.low[2], expr.high[2])),
            )
        if isinstance(expr, VarRef):
            return variables[expr.name]
        assert isinstance(expr, BinaryOp)
        left = eval_int(expr.left, line_num)
        right = eval_int(expr.right, line_num)
        if expr.operator == "+":
            return left + right
        if expr.operator == "-":
            return left - right
        if expr.operator == "*":
            return left * right
        if right == 0:
            raise ScriptError(f"line {line_num}: division by zero")
        if expr.operator == "/":
            return int(left / right)
        return left - int(left / right) * right

    def timed_out() -> bool:
        return deadline is not None and monotonic_fn() >= deadline

    async def wait_capped(line_num: int, seconds: float, *, report: bool) -> bool:
        if seconds <= 0:
            return timed_out()
        if deadline is not None:
            remaining_budget = deadline - monotonic_fn()
            if remaining_budget <= 0:
                return True
            if seconds > remaining_budget:
                await wait(Delay(line_num, remaining_budget, report=report))
                return True
        await wait(Delay(line_num, seconds, report=report))
        return timed_out()

    async def execute_steps(steps: Sequence[ScriptStep]) -> None:
        nonlocal last_state
        for step in steps:
            if timed_out():
                return
            if isinstance(step, LightCommand):
                await send_command(step)
                if step.opcode == COMMAND_ON_OFF and step.parameters == off_parameters():
                    last_state = None
                elif step.opcode == COMMAND_WHITE and len(step.parameters) >= 6:
                    if step.parameters[5] == 255 and step.parameters[1:4] == b"\x00\x00\x00":
                        last_state = _FadeSpec("white", (0, 0, 0), step.parameters[0])
                    else:
                        last_state = _FadeSpec(
                            "rgb",
                            (step.parameters[1], step.parameters[2], step.parameters[3]),
                            step.parameters[0],
                        )
            elif isinstance(step, Delay):
                if await wait_capped(step.line, step.seconds, report=step.report):
                    return
            elif isinstance(step, SetVar):
                variables[step.name] = eval_any(step.expr, step.line)
            elif isinstance(step, DynamicColor):
                red, green, blue = eval_color(step.color_expr, step.line)
                brightness = eval_brightness(step.brightness_expr, step.line)
                await send_command(
                    LightCommand(
                        step.line,
                        f"colour rgb #{red:02x}{green:02x}{blue:02x}, brightness {brightness}",
                        COMMAND_RGB,
                        rgb_parameters(red, green, blue, brightness),
                    )
                )
                last_state = _FadeSpec("rgb", (red, green, blue), brightness)
            elif isinstance(step, DynamicWhite):
                brightness = eval_brightness(step.brightness_expr, step.line)
                await send_command(
                    LightCommand(
                        step.line,
                        f"white, brightness {brightness}",
                        COMMAND_WHITE,
                        white_parameters(brightness),
                    )
                )
                last_state = _FadeSpec("white", (0, 0, 0), brightness)
            elif isinstance(step, DynamicWait):
                seconds = eval_duration_ms(step.duration_expr, step.line) / 1000.0
                if await wait_capped(step.line, seconds, report=True):
                    return
            elif isinstance(step, WaitUntil):
                target = next_local_time(step.hour, step.minute, clock_fn())
                first_chunk = True
                while True:
                    remaining = target - clock_fn()
                    if remaining <= 0:
                        break
                    chunk = min(remaining, _WAIT_UNTIL_CHUNK_SECONDS)
                    if await wait_capped(step.line, chunk, report=first_chunk):
                        return
                    first_chunk = False
            elif isinstance(step, (Rainbow, DynamicRainbow)):
                dwell_seconds = (
                    step.seconds
                    if isinstance(step, Rainbow)
                    else eval_duration_ms(step.duration_expr, step.line) / 1000.0
                )
                for index, (red, green, blue) in enumerate(RAINBOW_COLORS):
                    if timed_out():
                        return
                    await send_command(
                        LightCommand(
                            step.line,
                            f"rainbow colour rgb #{red:02x}{green:02x}{blue:02x}",
                            COMMAND_RGB,
                            rgb_parameters(red, green, blue, 100),
                            report=index == 0,
                        )
                    )
                    last_state = _FadeSpec("rgb", (red, green, blue), 100)
                    if await wait_capped(step.line, dwell_seconds, report=False):
                        return
            elif isinstance(step, Fade):
                duration_ms = eval_duration_ms(step.duration_expr, step.line)
                if step.mode == "brightness":
                    if last_state is None:
                        raise ScriptError(
                            f"line {step.line}: 'fade brightness' has no previous colour or white state"
                        )
                    fade_mode = last_state.mode
                    start_rgb = last_state.rgb
                    start_b = last_state.brightness
                    end_rgb = start_rgb
                    end_b = 1 if step.to_off else eval_brightness(step.end_brightness, step.line)  # type: ignore[arg-type]
                elif step.mode == "white":
                    fade_mode = "white"
                    start_rgb = (0, 0, 0)
                    end_rgb = (0, 0, 0)
                    if step.implicit_start:
                        start_b = last_state.brightness if (last_state and last_state.mode == "white") else 1
                    else:
                        start_b = eval_brightness(step.start_brightness, step.line)  # type: ignore[arg-type]
                    end_b = 1 if step.to_off else eval_brightness(step.end_brightness, step.line)  # type: ignore[arg-type]
                else:
                    fade_mode = "rgb"
                    if step.implicit_start:
                        assert step.end_color is not None and step.end_brightness is not None
                        end_rgb = eval_color(step.end_color, step.line)
                        end_b = eval_brightness(step.end_brightness, step.line)
                        if last_state is not None and last_state.mode == "rgb":
                            start_rgb = last_state.rgb
                            start_b = last_state.brightness
                        else:
                            start_rgb = end_rgb
                            start_b = 1
                    else:
                        assert step.start_color is not None and step.start_brightness is not None
                        start_rgb = eval_color(step.start_color, step.line)
                        start_b = eval_brightness(step.start_brightness, step.line)
                        if step.to_off:
                            end_rgb = start_rgb
                            end_b = 1
                        else:
                            assert step.end_color is not None and step.end_brightness is not None
                            end_rgb = eval_color(step.end_color, step.line)
                            end_b = eval_brightness(step.end_brightness, step.line)

                planned = plan_fade_steps(
                    mode=fade_mode,
                    start_rgb=start_rgb,
                    start_brightness=start_b,
                    end_rgb=end_rgb,
                    end_brightness=end_b,
                    to_off=step.to_off,
                    duration_ms=duration_ms,
                    implicit_start=step.implicit_start,
                    line=step.line,
                )
                for cmd, wait_ms in planned:
                    if timed_out():
                        return
                    await send_command(cmd)
                    if cmd.opcode == COMMAND_ON_OFF and cmd.parameters == off_parameters():
                        last_state = None
                    elif fade_mode == "white":
                        last_state = _FadeSpec("white", (0, 0, 0), cmd.parameters[0])
                    else:
                        last_state = _FadeSpec(
                            "rgb", (cmd.parameters[1], cmd.parameters[2], cmd.parameters[3]), cmd.parameters[0]
                        )
                    if wait_ms > 0:
                        if await wait_capped(step.line, wait_ms / 1000.0, report=False):
                            return
            elif isinstance(step, DynamicRepeat):
                count = eval_int(VarRef(step.count_var), step.line)
                if not 1 <= count <= MAX_REPEAT_COUNT:
                    raise ScriptError(
                        f"line {step.line}: repeat count must be from 1 through {MAX_REPEAT_COUNT} (got {count})"
                    )
                for _ in range(count):
                    if timed_out():
                        return
                    await execute_steps(step.body)
            elif step.count is None:
                while not timed_out():
                    await execute_steps(step.body)
            else:
                for _ in range(step.count):
                    if timed_out():
                        return
                    await execute_steps(step.body)

    await execute_steps(program)
