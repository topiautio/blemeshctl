"""Circadian (time-of-day) colour temperature curve and solar approximation."""

from __future__ import annotations

import math
from dataclasses import dataclass
from datetime import datetime


class CircadianError(ValueError):
    """Raised when circadian settings or solar coordinates are invalid."""


@dataclass(frozen=True)
class CircadianState:
    """Evaluated circadian colour temperature, RGB colour, and brightness."""

    kelvin: int
    rgb: tuple[int, int, int]
    brightness: int
    phase: str
    sunrise_minute: int
    sunset_minute: int


def kelvin_to_rgb(kelvin: int) -> tuple[int, int, int]:
    """Approximate RGB colour for a blackbody colour temperature in Kelvin.

    Clamps to 1500..10000 K using the Tanner Helland curve and half-up rounding
    matching ``CircadianCurve.kelvinToRgb`` in the Android app.
    """

    clamped = min(10_000, max(1500, kelvin))
    temp = clamped / 100.0

    if temp <= 66.0:
        red = 255.0
        green = 99.4708025861 * math.log(temp) - 161.1195681661
        if temp <= 19.0:
            blue = 0.0
        else:
            blue = 138.5177312231 * math.log(temp - 10.0) - 305.0447927307
    else:
        red = 329.698727446 * ((temp - 60.0) ** -0.1332047592)
        green = 288.1221695283 * ((temp - 60.0) ** -0.0755148492)
        blue = 255.0

    def clamp_byte(value: float) -> int:
        return min(255, max(0, int(value + 0.5)))

    return clamp_byte(red), clamp_byte(green), clamp_byte(blue)


def solar_times(
    year: int,
    month: int,
    day: int,
    lat: float,
    lon: float,
    utc_offset_minutes: int,
) -> tuple[int, int]:
    """Estimate local ``(sunrise_minute, sunset_minute)`` via NOAA solar equations."""

    if not -90.0 <= lat <= 90.0:
        raise CircadianError("latitude must be between -90 and 90")
    if not -180.0 <= lon <= 180.0:
        raise CircadianError("longitude must be between -180 and 180")

    day_of_year = datetime(year, month, day).timetuple().tm_yday
    gamma = (2.0 * math.pi / 365.0) * (day_of_year - 1 + 0.5)
    eqtime = 229.18 * (
        0.000075
        + 0.001868 * math.cos(gamma)
        - 0.032077 * math.sin(gamma)
        - 0.014615 * math.cos(2.0 * gamma)
        - 0.040849 * math.sin(2.0 * gamma)
    )
    decl = (
        0.006918
        - 0.399912 * math.cos(gamma)
        + 0.070257 * math.sin(gamma)
        - 0.006758 * math.cos(2.0 * gamma)
        + 0.000907 * math.sin(2.0 * gamma)
        - 0.002697 * math.cos(3.0 * gamma)
        + 0.00148 * math.sin(3.0 * gamma)
    )
    lat_rad = math.radians(lat)
    denom = math.cos(lat_rad) * math.cos(decl)
    zenith = math.radians(90.833)
    if abs(denom) < 1e-12:
        cos_ha = -2.0 if lat * decl >= 0 else 2.0
    else:
        cos_ha = (math.cos(zenith) / denom) - math.tan(lat_rad) * math.tan(decl)

    if cos_ha < -1.0:
        return 0, 1440  # polar day
    if cos_ha > 1.0:
        return 720, 720  # polar night

    ha_deg = math.degrees(math.acos(cos_ha))
    sunrise_utc = 720.0 - 4.0 * (lon + ha_deg) - eqtime
    sunset_utc = 720.0 - 4.0 * (lon - ha_deg) - eqtime
    sunrise_local = min(1440, max(0, int(sunrise_utc + utc_offset_minutes + 0.5)))
    sunset_local = min(1440, max(0, int(sunset_utc + utc_offset_minutes + 0.5)))
    if sunset_local < sunrise_local:
        sunrise_local, sunset_local = sunset_local, sunrise_local
    return sunrise_local, sunset_local


def evaluate_circadian(
    minute_of_day: float,
    *,
    sunrise_min: int = 390,
    sunset_min: int = 1170,
    min_kelvin: int = 2200,
    max_kelvin: int = 6000,
    min_brightness: int = 25,
    max_brightness: int = 100,
) -> CircadianState:
    """Compute the circadian Kelvin, RGB approximation, and brightness for ``minute_of_day``."""

    if min_kelvin > max_kelvin:
        raise CircadianError("--min-kelvin must not exceed --max-kelvin")
    if not 1 <= min_brightness <= max_brightness <= 100:
        raise CircadianError("brightness bounds must satisfy 1 <= min <= max <= 100")
    if not 0 <= sunrise_min <= sunset_min <= 1440:
        raise CircadianError("sunrise must not be after sunset")

    minute = minute_of_day % 1440.0
    dawn_start = sunrise_min - 30.0
    noon = (sunrise_min + sunset_min) / 2.0
    morning_end = min(sunrise_min + 90.0, noon)
    dusk_start = max(sunset_min - 90.0, noon)
    evening_end = sunset_min + 120.0

    if minute < dawn_start or minute >= evening_end:
        factor = 0.0
        phase = "night"
    elif minute < morning_end:
        t = (minute - dawn_start) / max(1.0, morning_end - dawn_start)
        factor = 0.5 * (1.0 - math.cos(math.pi * t))
        phase = "morning"
    elif minute < dusk_start:
        factor = 1.0
        phase = "day"
    else:
        t = (minute - dusk_start) / max(1.0, evening_end - dusk_start)
        factor = 0.5 * (1.0 + math.cos(math.pi * t))
        phase = "evening"

    kelvin = int(min_kelvin + (max_kelvin - min_kelvin) * factor + 0.5)
    brightness = min(100, max(1, int(min_brightness + (max_brightness - min_brightness) * factor + 0.5)))
    rgb = kelvin_to_rgb(kelvin)
    return CircadianState(
        kelvin=kelvin,
        rgb=rgb,
        brightness=brightness,
        phase=phase,
        sunrise_minute=sunrise_min,
        sunset_minute=sunset_min,
    )
