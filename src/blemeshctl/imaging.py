"""Pure-Python image decoders and deterministic colour extraction."""

from __future__ import annotations

import shutil
import struct
import subprocess
import zlib
from pathlib import Path


class ImageError(ValueError):
    """Raised when an image file cannot be read, decoded, or analysed."""


def dominant_color(width: int, height: int, rgb_bytes: bytes) -> tuple[int, int, int]:
    """Return the dominant RGB colour from packed 24-bit RGB pixels.

    Samples a deterministic grid of up to 64x64 pixels, weighting saturated,
    bright pixels more heavily than muted greys or near-black background pixels,
    and averages the winning 4-bit quantized RGB bucket.
    """

    if width <= 0 or height <= 0:
        raise ImageError("image dimensions must be positive")
    if len(rgb_bytes) < width * height * 3:
        raise ImageError("image pixel buffer is smaller than width * height * 3")

    step_x = max(1, width // 64)
    step_y = max(1, height // 64)
    buckets: dict[int, list[float]] = {}

    for y in range(0, height, step_y):
        row_offset = y * width * 3
        for x in range(0, width, step_x):
            offset = row_offset + x * 3
            red = rgb_bytes[offset]
            green = rgb_bytes[offset + 1]
            blue = rgb_bytes[offset + 2]
            mx = max(red, green, blue)
            mn = min(red, green, blue)
            sat = 0.0 if mx == 0 else (mx - mn) / mx
            val = mx / 255.0
            weight = 0.25 + 1.5 * sat * val
            bucket = ((red >> 4) << 8) | ((green >> 4) << 4) | (blue >> 4)
            entry = buckets.get(bucket)
            if entry is None:
                buckets[bucket] = [weight, weight * red, weight * green, weight * blue]
            else:
                entry[0] += weight
                entry[1] += weight * red
                entry[2] += weight * green
                entry[3] += weight * blue

    best_bucket = min(buckets, key=lambda key: (-buckets[key][0], key))
    total_w, sum_r, sum_g, sum_b = buckets[best_bucket]
    return (
        min(255, max(0, int(sum_r / total_w + 0.5))),
        min(255, max(0, int(sum_g / total_w + 0.5))),
        min(255, max(0, int(sum_b / total_w + 0.5))),
    )


def average_color(width: int, height: int, rgb_bytes: bytes) -> tuple[int, int, int]:
    """Return the sampled average RGB colour from packed 24-bit RGB pixels."""

    if width <= 0 or height <= 0:
        raise ImageError("image dimensions must be positive")
    if len(rgb_bytes) < width * height * 3:
        raise ImageError("image pixel buffer is smaller than width * height * 3")

    step_x = max(1, width // 64)
    step_y = max(1, height // 64)
    count = 0
    sum_r = 0
    sum_g = 0
    sum_b = 0
    for y in range(0, height, step_y):
        row_offset = y * width * 3
        for x in range(0, width, step_x):
            offset = row_offset + x * 3
            sum_r += rgb_bytes[offset]
            sum_g += rgb_bytes[offset + 1]
            sum_b += rgb_bytes[offset + 2]
            count += 1
    return (
        min(255, max(0, int(sum_r / count + 0.5))),
        min(255, max(0, int(sum_g / count + 0.5))),
        min(255, max(0, int(sum_b / count + 0.5))),
    )


def _decode_pnm(data: bytes) -> tuple[int, int, bytes]:
    pos = 0
    length = len(data)

    def next_token() -> bytes:
        nonlocal pos
        while pos < length:
            byte = data[pos]
            if byte in b" \t\r\n":
                pos += 1
                continue
            if byte == ord("#"):
                while pos < length and data[pos] not in b"\r\n":
                    pos += 1
                continue
            break
        start = pos
        while pos < length and data[pos] not in b" \t\r\n#":
            pos += 1
        if start == pos:
            raise ImageError("unexpected end of PNM header")
        return data[start:pos]

    magic = next_token()
    if magic not in (b"P2", b"P3", b"P5", b"P6"):
        raise ImageError("not a PNM image")
    width = int(next_token())
    height = int(next_token())
    maxval = int(next_token())
    if width <= 0 or height <= 0 or not 1 <= maxval <= 255:
        raise ImageError("unsupported PNM dimensions or maxval")
    if magic in (b"P5", b"P6"):
        if pos >= length or data[pos] not in b" \t\r\n":
            raise ImageError("invalid PNM binary header separator")
        pos += 1
        payload = data[pos:]
        channels = 3 if magic == b"P6" else 1
        expected = width * height * channels
        if len(payload) < expected:
            raise ImageError("truncated PNM image data")
        if magic == b"P6" and maxval == 255:
            return width, height, payload[:expected]
        scale = 255.0 / maxval
        out = bytearray(width * height * 3)
        if magic == b"P6":
            for i in range(expected):
                out[i] = min(255, int(payload[i] * scale + 0.5))
        else:
            for i in range(width * height):
                gray = min(255, int(payload[i] * scale + 0.5))
                out[i * 3 : i * 3 + 3] = bytes((gray, gray, gray))
        return width, height, bytes(out)

    # ASCII P2 / P3
    channels = 3 if magic == b"P3" else 1
    expected = width * height * channels
    values = [int(next_token()) for _ in range(expected)]
    scale = 255.0 / maxval
    out = bytearray(width * height * 3)
    if channels == 3:
        for i in range(expected):
            out[i] = min(255, max(0, int(values[i] * scale + 0.5)))
    else:
        for i in range(width * height):
            gray = min(255, max(0, int(values[i] * scale + 0.5)))
            out[i * 3 : i * 3 + 3] = bytes((gray, gray, gray))
    return width, height, bytes(out)


def _decode_bmp(data: bytes) -> tuple[int, int, bytes]:
    if len(data) < 54 or data[:2] != b"BM":
        raise ImageError("not a BMP image")
    pixel_offset = struct.unpack_from("<I", data, 10)[0]
    dib_size = struct.unpack_from("<I", data, 14)[0]
    if dib_size < 40 or len(data) < 14 + dib_size:
        raise ImageError("unsupported BMP header")
    width, raw_height, planes, bpp, compression = struct.unpack_from("<iiHHI", data, 18)
    if planes != 1 or width <= 0 or raw_height == 0:
        raise ImageError("unsupported BMP geometry")
    if bpp not in (24, 32) or compression not in (0, 3):
        raise ImageError(f"unsupported BMP format ({bpp} bpp, compression {compression})")
    if compression == 3 and bpp != 32:
        raise ImageError("unsupported BMP bitfields format")
    height = abs(raw_height)
    top_down = raw_height < 0
    bytes_per_pixel = bpp // 8
    row_stride = ((width * bytes_per_pixel + 3) // 4) * 4
    if pixel_offset + row_stride * height > len(data):
        raise ImageError("truncated BMP pixel data")

    out = bytearray(width * height * 3)
    for dst_y in range(height):
        src_y = dst_y if top_down else (height - 1 - dst_y)
        src_row = pixel_offset + src_y * row_stride
        dst_row = dst_y * width * 3
        for x in range(width):
            px = src_row + x * bytes_per_pixel
            blue, green, red = data[px], data[px + 1], data[px + 2]
            out[dst_row + x * 3 : dst_row + x * 3 + 3] = bytes((red, green, blue))
    return width, height, bytes(out)


def _paeth(a: int, b: int, c: int) -> int:
    p = a + b - c
    pa = abs(p - a)
    pb = abs(p - b)
    pc = abs(p - c)
    if pa <= pb and pa <= pc:
        return a
    if pb <= pc:
        return b
    return c


def _decode_png(data: bytes) -> tuple[int, int, bytes]:
    if len(data) < 8 or data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ImageError("not a PNG image")
    pos = 8
    width = 0
    height = 0
    bit_depth = 0
    color_type = -1
    interlace = 0
    palette: bytes = b""
    idat_parts: list[bytes] = []

    while pos + 8 <= len(data):
        chunk_len = struct.unpack_from(">I", data, pos)[0]
        chunk_type = data[pos + 4 : pos + 8]
        chunk_start = pos + 8
        chunk_end = chunk_start + chunk_len
        if chunk_end + 4 > len(data):
            raise ImageError("truncated PNG chunk")
        chunk = data[chunk_start:chunk_end]
        pos = chunk_end + 4

        if chunk_type == b"IHDR":
            if len(chunk) != 13:
                raise ImageError("invalid PNG IHDR chunk")
            width, height, bit_depth, color_type, compression, filter_method, interlace = struct.unpack(
                ">IIBBBBB", chunk
            )
            if compression != 0 or filter_method != 0:
                raise ImageError("unsupported PNG compression or filter method")
        elif chunk_type == b"PLTE":
            palette = chunk
        elif chunk_type == b"IDAT":
            idat_parts.append(chunk)
        elif chunk_type == b"IEND":
            break

    if width <= 0 or height <= 0:
        raise ImageError("missing PNG IHDR chunk")
    if interlace != 0:
        raise ImageError("interlaced PNG requires Pillow or ffmpeg")
    if bit_depth != 8:
        raise ImageError(f"PNG bit depth {bit_depth} requires Pillow or ffmpeg")

    channels_by_type = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}
    bpp = channels_by_type.get(color_type)
    if bpp is None:
        raise ImageError(f"unsupported PNG color type {color_type}")
    if color_type == 3 and len(palette) < 3:
        raise ImageError("indexed PNG is missing PLTE palette")

    try:
        raw = zlib.decompress(b"".join(idat_parts))
    except zlib.error as exc:
        raise ImageError(f"corrupt PNG image data: {exc}") from exc

    stride = width * bpp
    if len(raw) < height * (1 + stride):
        raise ImageError("truncated PNG scanlines")

    prev_row = bytearray(stride)
    out = bytearray(width * height * 3)
    raw_pos = 0
    for y in range(height):
        filter_type = raw[raw_pos]
        raw_pos += 1
        row = bytearray(raw[raw_pos : raw_pos + stride])
        raw_pos += stride

        if filter_type == 0:
            pass
        elif filter_type == 1:
            for i in range(bpp, stride):
                row[i] = (row[i] + row[i - bpp]) & 0xFF
        elif filter_type == 2:
            for i in range(stride):
                row[i] = (row[i] + prev_row[i]) & 0xFF
        elif filter_type == 3:
            for i in range(stride):
                left = row[i - bpp] if i >= bpp else 0
                row[i] = (row[i] + ((left + prev_row[i]) // 2)) & 0xFF
        elif filter_type == 4:
            for i in range(stride):
                left = row[i - bpp] if i >= bpp else 0
                up = prev_row[i]
                up_left = prev_row[i - bpp] if i >= bpp else 0
                row[i] = (row[i] + _paeth(left, up, up_left)) & 0xFF
        else:
            raise ImageError(f"unsupported PNG filter type {filter_type}")

        dst_row = y * width * 3
        if color_type == 2:
            out[dst_row : dst_row + width * 3] = row
        elif color_type == 6:
            for x in range(width):
                s = x * 4
                d = dst_row + x * 3
                out[d : d + 3] = row[s : s + 3]
        elif color_type == 0:
            for x in range(width):
                g = row[x]
                d = dst_row + x * 3
                out[d : d + 3] = bytes((g, g, g))
        elif color_type == 4:
            for x in range(width):
                g = row[x * 2]
                d = dst_row + x * 3
                out[d : d + 3] = bytes((g, g, g))
        else:  # color_type == 3
            for x in range(width):
                idx = row[x] * 3
                if idx + 3 > len(palette):
                    raise ImageError("PNG palette index out of range")
                d = dst_row + x * 3
                out[d : d + 3] = palette[idx : idx + 3]

        prev_row = row

    return width, height, bytes(out)


def _decode_with_pillow(path: Path) -> tuple[int, int, bytes] | None:
    try:
        from PIL import Image, ImageOps  # type: ignore[import-not-found]
    except ImportError:
        return None
    try:
        with Image.open(path) as img:
            img = ImageOps.exif_transpose(img).convert("RGB")
            return img.width, img.height, img.tobytes()
    except Exception as exc:
        raise ImageError(f"{path}: could not decode image with Pillow: {exc}") from exc


def _decode_with_external_tool(path: Path) -> tuple[int, int, bytes] | None:
    ffmpeg = shutil.which("ffmpeg")
    if ffmpeg is not None:
        proc = subprocess.run(
            [ffmpeg, "-v", "error", "-i", str(path), "-frames:v", "1", "-f", "image2pipe", "-vcodec", "ppm", "-"],
            capture_output=True,
            check=False,
        )
        if proc.returncode == 0 and proc.stdout:
            return _decode_pnm(proc.stdout)
    magick = shutil.which("magick") or shutil.which("convert")
    if magick is not None:
        proc = subprocess.run([magick, str(path), "ppm:-"], capture_output=True, check=False)
        if proc.returncode == 0 and proc.stdout:
            return _decode_pnm(proc.stdout)
    return None


def decode_image_bytes(data: bytes, source: str = "<image>") -> tuple[int, int, bytes]:
    """Decode raw PNG, BMP, or PNM bytes into ``(width, height, rgb_bytes)``."""

    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return _decode_png(data)
    if data.startswith(b"BM"):
        return _decode_bmp(data)
    if data[:2] in (b"P2", b"P3", b"P5", b"P6"):
        return _decode_pnm(data)
    raise ImageError(
        f"{source}: unsupported built-in image format (built-in decoders support PNG, BMP, and PPM/PGM; "
        "install Pillow via \"pip install 'blemeshctl[images]'\" or ffmpeg for JPEG/WebP)"
    )


def load_image(path: Path) -> tuple[int, int, bytes]:
    """Load an image file into packed 24-bit RGB bytes."""

    try:
        data = path.read_bytes()
    except OSError as exc:
        raise ImageError(f"{path}: could not read image: {exc}") from exc

    try:
        return decode_image_bytes(data, str(path))
    except ImageError as builtin_exc:
        pillow = _decode_with_pillow(path)
        if pillow is not None:
            return pillow
        external = _decode_with_external_tool(path)
        if external is not None:
            return external
        raise builtin_exc


def extract_dominant_color(path: Path) -> tuple[int, int, int]:
    """Read ``path`` and return its dominant RGB colour."""

    width, height, rgb = load_image(path)
    return dominant_color(width, height, rgb)
