from __future__ import annotations

import asyncio
import io
import os
import struct
import tempfile
import unittest
import zlib
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import AsyncMock, patch

from blemeshctl.cli import build_parser, run
from blemeshctl.client import BleMeshError
from blemeshctl.imaging import ImageError, average_color, decode_image_bytes, dominant_color, extract_dominant_color
from blemeshctl.protocol import COMMAND_RGB, rgb_parameters


def _make_png(width: int, height: int, rows: list[bytes], *, color_type: int = 2, palette: bytes = b"", filter_byte: int = 0) -> bytes:
    def chunk(kind: bytes, payload: bytes) -> bytes:
        crc = zlib.crc32(kind + payload) & 0xFFFFFFFF
        return struct.pack(">I", len(payload)) + kind + payload + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, color_type, 0, 0, 0)
    raw = b"".join(bytes((filter_byte,)) + row for row in rows)
    parts = [b"\x89PNG\r\n\x1a\n", chunk(b"IHDR", ihdr)]
    if palette:
        parts.append(chunk(b"PLTE", palette))
    parts.append(chunk(b"IDAT", zlib.compress(raw)))
    parts.append(chunk(b"IEND", b""))
    return b"".join(parts)


def _make_bmp_24(width: int, height: int, rows_top_down: list[bytes], *, top_down: bool = False) -> bytes:
    row_stride = ((width * 3 + 3) // 4) * 4
    pad = b"\x00" * (row_stride - width * 3)
    ordered = rows_top_down if top_down else list(reversed(rows_top_down))
    pixels = b"".join(
        b"".join(bytes((row[x * 3 + 2], row[x * 3 + 1], row[x * 3])) for x in range(width)) + pad
        for row in ordered
    )
    raw_height = -height if top_down else height
    dib = struct.pack("<IiiHHIIIIII", 40, width, raw_height, 1, 24, 0, len(pixels), 2835, 2835, 0, 0)
    header = struct.pack("<2sIHHI", b"BM", 14 + 40 + len(pixels), 0, 0, 14 + 40)
    return header + dib + pixels


class ImagingDecoderTests(unittest.TestCase):
    def test_dominant_color_golden_vectors_shared_with_android(self) -> None:
        # 4x2 image: 5 dark grey pixels (20,20,20), 3 vivid orange pixels (240,120,10)
        # Orange weight = 0.25 + 1.5 * ((240-10)/240) * (240/255) = 1.60294 each -> 4.8088 total
        # Grey weight = 0.25 each -> 1.25 total -> orange wins!
        pixels = bytearray()
        for _ in range(5):
            pixels.extend((20, 20, 20))
        for _ in range(3):
            pixels.extend((240, 120, 10))
        self.assertEqual(dominant_color(4, 2, bytes(pixels)), (240, 120, 10))

        # Two pixels in the same 4-bit bucket average accurately
        same_bucket = bytes((0xF2, 0x42, 0x10, 0xF8, 0x48, 0x12))
        self.assertEqual(dominant_color(2, 1, same_bucket), (245, 69, 17))
        self.assertEqual(average_color(2, 1, same_bucket), (245, 69, 17))

    def test_decodes_ppm_p6_and_p3_and_pgm(self) -> None:
        p6 = b"P6\n# comment\n2 2\n255\n" + bytes([255, 0, 0, 255, 0, 0, 0, 0, 0, 255, 0, 0])
        w, h, rgb = decode_image_bytes(p6, "sample.ppm")
        self.assertEqual((w, h), (2, 2))
        self.assertEqual(dominant_color(w, h, rgb), (255, 0, 0))

        p3 = b"P3\n2 1\n255\n0 255 0 0 255 0\n"
        w, h, rgb = decode_image_bytes(p3, "ascii.ppm")
        self.assertEqual(dominant_color(w, h, rgb), (0, 255, 0))

        p5 = b"P5\n2 1\n255\n\x80\x80"
        w, h, rgb = decode_image_bytes(p5, "gray.pgm")
        self.assertEqual(dominant_color(w, h, rgb), (128, 128, 128))

    def test_decodes_bmp_bottom_up_and_top_down(self) -> None:
        rows = [bytes([0, 0, 255, 0, 0, 255]), bytes([20, 20, 20, 0, 0, 255])]
        for top_down in (False, True):
            with self.subTest(top_down=top_down):
                bmp = _make_bmp_24(2, 2, rows, top_down=top_down)
                w, h, rgb = decode_image_bytes(bmp, "sample.bmp")
                self.assertEqual((w, h), (2, 2))
                self.assertEqual(dominant_color(w, h, rgb), (0, 0, 255))

    def test_decodes_png_rgb_rgba_indexed_and_filtered(self) -> None:
        # RGBA (color type 6) with Sub filter (1)
        row0 = bytes([0, 255, 0, 255, 255, 255, 0, 255])  # Sub: px0=(0,255,0,255), px1=(255,255,0,255)? Wait:
        # Sub filter adds left pixel byte-by-byte: px0=(10,200,30,255), diff=(0,0,0,0) -> px1=(10,200,30,255)
        sub_row = bytes([10, 200, 30, 255, 0, 0, 0, 0])
        png_rgba = _make_png(2, 1, [sub_row], color_type=6, filter_byte=1)
        w, h, rgb = decode_image_bytes(png_rgba, "rgba.png")
        self.assertEqual((w, h, rgb), (2, 1, bytes([10, 200, 30, 10, 200, 30])))

        # Indexed PNG (color type 3)
        palette = bytes([10, 10, 10, 255, 128, 0])
        png_pal = _make_png(2, 2, [bytes([1, 1]), bytes([0, 1])], color_type=3, palette=palette)
        w, h, rgb = decode_image_bytes(png_pal, "pal.png")
        self.assertEqual(dominant_color(w, h, rgb), (255, 128, 0))

        # Paeth filter (4) on RGB (color type 2)
        raw_r0 = bytes([0]) + bytes([100, 150, 200, 100, 150, 200])
        raw_r1 = bytes([4]) + bytes([0, 0, 0, 0, 0, 0])  # Paeth predicts exact match
        ihdr = struct.pack(">IIBBBBB", 2, 2, 8, 2, 0, 0, 0)

        def chunk(kind: bytes, payload: bytes) -> bytes:
            crc = zlib.crc32(kind + payload) & 0xFFFFFFFF
            return struct.pack(">I", len(payload)) + kind + payload + struct.pack(">I", crc)

        png_paeth = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(raw_r0 + raw_r1)) + chunk(b"IEND", b"")
        w, h, rgb = decode_image_bytes(png_paeth, "paeth.png")
        self.assertEqual(dominant_color(w, h, rgb), (100, 150, 200))

    def test_unsupported_format_raises_actionable_error(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "fake.jpg"
            path.write_bytes(b"\xff\xd8\xff\xe0not-a-real-jpeg")
            with (
                patch("blemeshctl.imaging._decode_with_pillow", return_value=None),
                patch("blemeshctl.imaging._decode_with_external_tool", return_value=None),
                self.assertRaisesRegex(ImageError, "unsupported built-in image format"),
            ):
                extract_dominant_color(path)


class ColorFromImageCliTests(unittest.TestCase):
    def test_cli_color_from_image_sends_extracted_rgb_and_validates_exclusivity(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            photo = root / "sunset.png"
            photo.write_bytes(
                _make_png(2, 2, [bytes([255, 96, 16, 255, 96, 16]), bytes([255, 96, 16, 20, 20, 20])], color_type=2)
            )
            request = AsyncMock(
                return_value={"address": "A4:C1:38:93:1B:72", "mesh_address": 0x67, "reused": False, "idle_timeout": 60.0}
            )
            args = build_parser().parse_args(
                ["color", "--from-image", str(photo), "--brightness", "70", "--address", "A4:C1:38:93:1B:72"]
            )
            stdout = io.StringIO()
            with (
                patch.dict(os.environ, {"XDG_RUNTIME_DIR": str(root / "run")}),
                patch("blemeshctl.cli.request_daemon", new=request),
                redirect_stdout(stdout),
            ):
                code = asyncio.run(run(args))

            self.assertEqual(code, 0)
            payload = request.await_args.args[0]
            self.assertEqual(payload["opcode"], COMMAND_RGB)
            self.assertEqual(payload["parameters"], rgb_parameters(255, 96, 16, 70).hex())
            self.assertIn("Extracted colour #ff6010", stdout.getvalue())

            with self.assertRaisesRegex(BleMeshError, "not both"):
                asyncio.run(
                    run(build_parser().parse_args(["color", "ff0000", "--from-image", str(photo)]))
                )
            with self.assertRaisesRegex(BleMeshError, "requires RRGGBB or --from-image"):
                asyncio.run(run(build_parser().parse_args(["color"])))


if __name__ == "__main__":
    unittest.main()
