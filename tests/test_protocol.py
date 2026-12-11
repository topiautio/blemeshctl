from __future__ import annotations

import unittest

from blemeshctl.protocol import (
    COMMAND_ON_OFF,
    NAMED_COLORS,
    LoginRejectedError,
    TelinkProtocolError,
    build_command_frame,
    build_pair_request,
    credentials,
    decrypt_notification,
    derive_session_key,
    describe_notification,
    encrypt_command_frame,
    java_aes_encrypt,
    parse_advertisement,
    parse_color,
    parse_status_report,
    rgb_parameters,
    white_parameters,
)


class AdvertisementTests(unittest.TestCase):
    def test_parse_real_telink_layout(self) -> None:
        info = parse_advertisement(
            "A4:C1:38:93:1B:72",
            "BleMesh",
            bytes.fromhex("1102721b93380400016700000102030405060708090a0b0c0d0e0f"),
            -46,
        )
        self.assertEqual(info.mesh_uuid, 0x0211)
        self.assertEqual(info.product_uuid, 0x0004)
        self.assertEqual(info.status, 0x01)
        self.assertEqual(info.mesh_address, 0x0067)
        self.assertEqual(info.address, "A4:C1:38:93:1B:72")


class LoginTests(unittest.TestCase):
    def test_pair_request_and_session_key(self) -> None:
        local_random = bytes.fromhex("0102030405060708")
        remote_random = bytes.fromhex("1020304050607080")
        credential = credentials("BleMesh", "mesh123")
        request, actual_random = build_pair_request("BleMesh", "mesh123", local_random)
        self.assertEqual(actual_random, local_random)
        self.assertEqual(request[0], 0x0C)
        self.assertEqual(request[1:9], local_random)
        self.assertEqual(
            request[9:],
            java_aes_encrypt(local_random.ljust(16, b"\0"), credential)[8:][::-1],
        )
        response = b"\x0d" + remote_random + java_aes_encrypt(
            remote_random.ljust(16, b"\0"), credential
        )[8:][::-1]
        self.assertEqual(
            derive_session_key("BleMesh", "mesh123", local_random, response).hex(),
            "749c11ec6ea3d3a0cd7824290eb3bff0",
        )

    def test_rejected_login(self) -> None:
        # Captured from the tested light for both a wrong password and a wrong
        # mesh name. Shared with TelinkProtocolTest.kt.
        local_random = bytes.fromhex("0102030405060708")
        with self.assertRaises(LoginRejectedError) as raised:
            derive_session_key("BleMesh", "wrong", local_random, bytes.fromhex(REJECTED_LOGIN_REPLY))
        self.assertEqual(str(raised.exception), "the light rejected the mesh name or password")
        with self.assertRaises(TelinkProtocolError) as raised:
            derive_session_key("BleMesh", "mesh123", local_random, b"\x0d" + bytes(16))
        self.assertNotIsInstance(raised.exception, LoginRejectedError)


REJECTED_LOGIN_REPLY = "0e"


# Shared with android/app/src/test/.../TelinkProtocolTest.kt. The expected
# value was produced by python-dimond's decrypt_packet, ported line by line, for
# the same key, MAC, and encrypted packet. It is a cross-implementation vector,
# not a device capture.
NOTIFICATION_KEY = "749c11ec6ea3d3a0cd7824290eb3bff0"
NOTIFICATION_MAC = "A4:C1:38:93:1B:72"
NOTIFICATION_ENCRYPTED = "0a0b0c67006700fec40c58cdb092cd6d7ee81b2b"
NOTIFICATION_DECRYPTED = "0a0b0c67006700db110264ff8000000000000000"


# Real captures from the tested light (MAC above, mesh 0x0067), taken with
# `probe-state` right after the command named in each key. Each entry is the
# session key, the notification as received, and its decrypted form. Shared with
# android/app/src/test/.../TelinkProtocolTest.kt.
DEVICE_CAPTURES = {
    "color 123456 brightness 70": (
        "f5851d0efc5f9ace80523c0451ea7ea0",
        "4ae33567004008bb87cc7cb9e04334dc9ebb3120",
        "4ae33567004008db110246123456000000000000",
    ),
    "off": (
        "e5683a0a6c28e34cbca019f47bd0f6a6",
        "d0e44367004bd3bf96e4b026a2a2e47d3880ed88",
        "d0e44367004bd3db110200000000000000000000",
    ),
    "white 6500 K brightness 50": (
        "932ca65500eb539be454218939aff800",
        "d01d0d6700d7b10a0d7c9962ac796bf4810b5156",
        "d01d0d6700d7b1db11023200000000ff00000000",
    ),
    "online report while off": (
        "e5683a0a6c28e34cbca019f47bd0f6a6",
        "295641000028b1d6f415709a2c5d2d76ff120c66",
        "295641000028b1dc110267f61e41db0064400000",
    ),
}


class DeviceCaptureTests(unittest.TestCase):
    def test_device_captures_decrypt(self) -> None:
        for name, (key, received, decrypted) in DEVICE_CAPTURES.items():
            with self.subTest(name=name):
                self.assertEqual(
                    decrypt_notification(bytes.fromhex(key), NOTIFICATION_MAC, bytes.fromhex(received)).hex(),
                    decrypted,
                )

    def test_status_replies_parse_to_the_commanded_state(self) -> None:
        expected = {
            "color 123456 brightness 70": (True, 70, 0x12, 0x34, 0x56, 0),
            "off": (False, 0, 0, 0, 0, 0),
            "white 6500 K brightness 50": (True, 50, 0, 0, 0, 255),
        }
        for name, fields in expected.items():
            with self.subTest(name=name):
                status = parse_status_report(bytes.fromhex(DEVICE_CAPTURES[name][2]), 0x0067)
                self.assertIsNotNone(status)
                self.assertEqual(
                    (status.is_on, status.brightness, status.red, status.green, status.blue, status.white), fields
                )
                self.assertEqual(status.source, 0x0067)

    def test_other_packets_are_not_status_replies(self) -> None:
        reply = bytes.fromhex(DEVICE_CAPTURES["off"][2])
        self.assertIsNone(parse_status_report(bytes.fromhex(DEVICE_CAPTURES["online report while off"][2])))
        self.assertIsNone(parse_status_report(reply, 0x0068))
        self.assertIsNone(parse_status_report(reply[:8] + b"\xff\xff" + reply[10:]))
        self.assertIsNone(parse_status_report(reply[:15]))


class NotificationTests(unittest.TestCase):
    def test_decrypt_matches_python_dimond_reference(self) -> None:
        decrypted = decrypt_notification(
            bytes.fromhex(NOTIFICATION_KEY), NOTIFICATION_MAC, bytes.fromhex(NOTIFICATION_ENCRYPTED)
        )
        self.assertEqual(decrypted.hex(), NOTIFICATION_DECRYPTED)

    def test_header_bytes_stay_clear_and_short_packets_decrypt(self) -> None:
        encrypted = bytes.fromhex(NOTIFICATION_ENCRYPTED)
        decrypted = decrypt_notification(bytes.fromhex(NOTIFICATION_KEY), NOTIFICATION_MAC, encrypted[:12])
        self.assertEqual(decrypted, bytes.fromhex(NOTIFICATION_DECRYPTED)[:12])

    def test_invalid_notifications_are_refused(self) -> None:
        key = bytes.fromhex(NOTIFICATION_KEY)
        for packet in (b"\0" * 7, b"\0" * 21):
            with self.subTest(length=len(packet)), self.assertRaises(TelinkProtocolError):
                decrypt_notification(key, NOTIFICATION_MAC, packet)
        with self.assertRaises(TelinkProtocolError):
            decrypt_notification(b"\0" * 15, NOTIFICATION_MAC, b"\0" * 20)

    def test_describe_names_status_opcodes_only(self) -> None:
        self.assertEqual(describe_notification(bytes.fromhex(NOTIFICATION_DECRYPTED)), "status report")
        self.assertEqual(describe_notification(bytes(7) + b"\xdc"), "online status report")
        self.assertEqual(describe_notification(bytes(7) + b"\xe9"), "opcode 0xe9")


class CommandTests(unittest.TestCase):
    def test_frame_uses_address_then_opcode_layout(self) -> None:
        frame = build_command_frame(0x010203, 0x0067, COMMAND_ON_OFF, b"\x01\x00\x00")
        self.assertEqual(frame[0:3], bytes.fromhex("030201"))
        self.assertEqual(frame[3:5], b"\0\0")
        self.assertEqual(frame[5:10], bytes.fromhex("6700f01102"))
        self.assertEqual(frame[10:13], b"\x01\0\0")

    def test_telink_encryption_matches_native_reference_vector(self) -> None:
        frame = bytearray(bytes.fromhex("03020100006700f0110201000000000000000000"))
        encrypted = encrypt_command_frame(
            bytes.fromhex("749c11ec6ea3d3a0cd7824290eb3bff0"),
            "A4:C1:38:93:1B:72",
            frame,
        )
        self.assertEqual(encrypted.hex(), "030201f064d3c71b2c56b5591742f6f3fe30dc57")

    def test_rgb_parameters(self) -> None:
        self.assertEqual(rgb_parameters(0, 255, 0, 100), bytes((100, 0, 255, 0, 0, 0, 0, 0)))

    def test_white_parameters_drive_only_the_visible_white_channel(self) -> None:
        # Shared with android/app/src/test/.../TelinkProtocolTest.kt. Byte 4
        # (warm) stays zero: it produced no light on the tested strip.
        self.assertEqual(white_parameters(100).hex(), "6400000000ff0000")
        self.assertEqual(white_parameters(60).hex(), "3c00000000ff0000")
        for brightness in (0, 101):
            with self.subTest(brightness=brightness), self.assertRaises(TelinkProtocolError):
                white_parameters(brightness)


    def test_parse_color_accepts_names_and_hex(self) -> None:
        self.assertEqual(parse_color("red"), (255, 0, 0))
        self.assertEqual(parse_color("  Blue "), (0, 0, 255))
        self.assertEqual(parse_color("00ff00"), (0, 255, 0))
        self.assertEqual(parse_color("#123456"), (0x12, 0x34, 0x56))
        for name, rgb in NAMED_COLORS.items():
            self.assertEqual(parse_color(name), rgb)
        with self.assertRaisesRegex(TelinkProtocolError, "unknown colour 'chartreuse'"):
            parse_color("chartreuse")


if __name__ == "__main__":
    unittest.main()
