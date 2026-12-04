from __future__ import annotations

import unittest
from unittest.mock import patch

from blemeshctl.att import (
    ATT_ERROR_ATTRIBUTE_NOT_FOUND,
    AttClient,
    AttError,
)
from blemeshctl.client import (
    COMMAND_UUID,
    NOTIFY_UUID,
    PAIR_UUID,
    SERVICE_UUID,
    BleMeshError,
    capture_status_sync,
)
from blemeshctl.protocol import (
    COMMAND_STATUS_QUERY,
    AdvertisementInfo,
    credentials,
    decrypt_notification,
    derive_session_key,
    encrypt_command_frame,
    java_aes_encrypt,
    parse_status_report,
)

ADDRESS = "A4:C1:38:93:1B:72"
MESH = 0x0067
LOCAL_RANDOM = bytes.fromhex("0102030405060708")
REMOTE_RANDOM = bytes.fromhex("1020304050607080")
PAIR_RESPONSE = b"\x0d" + REMOTE_RANDOM + java_aes_encrypt(
    REMOTE_RANDOM.ljust(16, b"\0"), credentials("BleMesh", "mesh123")
)[8:][::-1]
SESSION_KEY = derive_session_key("BleMesh", "mesh123", LOCAL_RANDOM, PAIR_RESPONSE)
INFO = AdvertisementInfo(ADDRESS, "BleMesh", 0x0211, 0x0004, 1, MESH, -50)

# Handles as the tested light lays them out: declaration, value, descriptor.
NOTIFY_HANDLE, COMMAND_HANDLE, OTA_HANDLE, PAIR_HANDLE = 18, 21, 24, 27
OTA_UUID = "00010203-0405-0607-0809-0a0b0c0d1913"

# Decrypted replies seen on the device (see tests/test_protocol.py).
ONLINE_REPORT = bytes.fromhex("295641000028b1dc110267f61e41db0064400000")
STATUS_REPORT = bytes.fromhex("4ae33567004008db110246123456000000000000")


def _uuid_att(value: str) -> bytes:
    return bytes.fromhex(value.replace("-", ""))[::-1]


class FakeLight:
    """An ATT peer laid out like the tested light, with a manual clock."""

    def __init__(self, *, reply_to_query: bool = True, answer_writes_to: set[int] | None = None) -> None:
        self.now = 0.0
        self.sent: list[bytes] = []
        self.queue: list[bytes] = []
        self.closed = False
        self.reply_to_query = reply_to_query
        self.unanswered = answer_writes_to

    def clock(self) -> float:
        return self.now

    def _notify(self, plaintext: bytes) -> None:
        # The notification keystream is an XOR, so "decrypting" the plaintext
        # produces what the light would put on the air.
        encrypted = decrypt_notification(SESSION_KEY, ADDRESS, plaintext)
        self.queue.append(b"\x1b" + NOTIFY_HANDLE.to_bytes(2, "little") + encrypted)

    def send(self, pdu: bytes) -> None:
        self.sent.append(bytes(pdu))
        opcode = pdu[0]
        if opcode == 0x10:  # Read By Group Type: primary services
            start = int.from_bytes(pdu[1:3], "little")
            if start <= 1:
                self.queue.append(b"\x11\x06" + (1).to_bytes(2, "little") + (7).to_bytes(2, "little") + b"\x00\x18")
            elif start <= 16:
                self.queue.append(
                    b"\x11\x14" + (16).to_bytes(2, "little") + (28).to_bytes(2, "little") + _uuid_att(SERVICE_UUID)
                )
            else:
                self.queue.append(bytes((0x01, 0x10)) + pdu[1:3] + bytes((ATT_ERROR_ATTRIBUTE_NOT_FOUND,)))
        elif opcode == 0x08:  # Read By Type: characteristic declarations, two per response
            start = int.from_bytes(pdu[1:3], "little")
            declarations = [
                (17, NOTIFY_HANDLE, NOTIFY_UUID),
                (20, COMMAND_HANDLE, COMMAND_UUID),
                (23, OTA_HANDLE, OTA_UUID),
                (26, PAIR_HANDLE, PAIR_UUID),
            ]
            remaining = [entry for entry in declarations if entry[0] >= start][:2]
            if not remaining:
                self.queue.append(bytes((0x01, 0x08)) + pdu[1:3] + bytes((ATT_ERROR_ATTRIBUTE_NOT_FOUND,)))
                return
            body = b"".join(
                handle.to_bytes(2, "little") + b"\x0a" + value.to_bytes(2, "little") + _uuid_att(uuid)
                for handle, value, uuid in remaining
            )
            self.queue.append(b"\x09\x15" + body)
        elif opcode == 0x12:  # Write Request
            handle = int.from_bytes(pdu[1:3], "little")
            if self.unanswered is not None and handle in self.unanswered:
                return
            self.queue.append(b"\x13")
            if handle == NOTIFY_HANDLE:
                self._notify(ONLINE_REPORT)
            elif handle == COMMAND_HANDLE and self.reply_to_query:
                self.queue.append(b"\x02\x17\x00")  # the light may exchange MTU at any time
                self._notify(STATUS_REPORT)
        elif opcode == 0x0A:  # Read Request
            self.queue.append(b"\x0b" + PAIR_RESPONSE)

    def recv(self, timeout: float) -> bytes | None:
        if self.queue:
            return self.queue.pop(0)
        self.now += timeout
        return None

    def close(self) -> None:
        self.closed = True


def capture(light: FakeLight, **kwargs):
    with patch(
        "blemeshctl.client.build_pair_request",
        return_value=(b"\x0c" + LOCAL_RANDOM + b"\0" * 8, LOCAL_RANDOM),
    ):
        return capture_status_sync(
            INFO, light, "BleMesh", "mesh123", 5.0, clock=light.clock, sleep=lambda _seconds: None, **kwargs
        )


class AttClientTests(unittest.TestCase):
    def test_discovery_finds_value_handles_across_pages(self) -> None:
        light = FakeLight()
        handles = AttClient(light, light.clock).characteristic_handles(SERVICE_UUID)

        self.assertEqual(
            handles,
            {NOTIFY_UUID: NOTIFY_HANDLE, COMMAND_UUID: COMMAND_HANDLE, OTA_UUID: OTA_HANDLE, PAIR_UUID: PAIR_HANDLE},
        )

    def test_unanswered_request_times_out(self) -> None:
        light = FakeLight(answer_writes_to={19})
        with self.assertRaisesRegex(AttError, "no ATT response to request 0x12 within 2s"):
            AttClient(light, light.clock).write(19, b"\x01\x00", timeout=2.0)

    def test_error_response_names_handle_and_code(self) -> None:
        light = FakeLight()
        light.queue.append(bytes.fromhex("0112130006"))
        light.send = lambda pdu: None
        with self.assertRaisesRegex(AttError, "handle 0x0013 with error 0x06"):
            AttClient(light, light.clock).write(19, b"\x01\x00")

    def test_closed_link_is_an_error(self) -> None:
        light = FakeLight()
        light.queue.append(b"")
        light.send = lambda pdu: None
        with self.assertRaisesRegex(AttError, "closed the Bluetooth link"):
            AttClient(light, light.clock).read(27)

    def test_peer_requests_are_refused_and_commands_ignored(self) -> None:
        light = FakeLight()
        light.queue.extend([b"\x0a\x01\x00", b"\x52\x12\x00\x01", b"\x0b\x05"])
        light.send = lambda pdu: light.sent.append(bytes(pdu))
        self.assertEqual(AttClient(light, light.clock).read(27), b"\x05")
        self.assertIn(bytes.fromhex("010a000006"), light.sent)
        self.assertNotIn(bytes.fromhex("0152000006"), light.sent)


class CaptureStatusTests(unittest.TestCase):
    def test_reads_status_without_writing_the_notification_descriptor(self) -> None:
        light = FakeLight()
        result = capture(light)

        self.assertEqual(result.status, parse_status_report(STATUS_REPORT, MESH))
        self.assertEqual((result.status.brightness, result.status.red, result.status.blue), (0x46, 0x12, 0x56))
        self.assertTrue(light.closed)
        writes = [pdu for pdu in light.sent if pdu[0] == 0x12]
        self.assertEqual([int.from_bytes(pdu[1:3], "little") for pdu in writes], [27, 18, 21])
        self.assertEqual(writes[1][3:], b"\x01")
        # The status query is the 0xDA frame to the light's own mesh address.
        query = bytearray(20)
        query[0:3] = writes[2][3:6]
        query[5:7] = MESH.to_bytes(2, "little")
        query[7] = COMMAND_STATUS_QUERY
        query[8:10] = b"\x11\x02"
        query[10] = 0x10
        self.assertEqual(writes[2][3:], encrypt_command_frame(SESSION_KEY, ADDRESS, query))
        self.assertIn(b"\x03\x17\x00", light.sent)  # MTU request answered
        self.assertEqual([item.decrypted for item in result.notifications], [ONLINE_REPORT, STATUS_REPORT])

    def test_no_reply_leaves_state_unknown(self) -> None:
        light = FakeLight(reply_to_query=False)
        result = capture(light)

        self.assertIsNone(result.status)
        self.assertEqual([item.decrypted for item in result.notifications], [ONLINE_REPORT])
        self.assertGreaterEqual(light.now, 5.0)
        self.assertTrue(light.closed)

    def test_without_query_only_the_enable_is_written(self) -> None:
        light = FakeLight()
        result = capture(light, query=False)

        self.assertIsNone(result.status)
        writes = [int.from_bytes(pdu[1:3], "little") for pdu in light.sent if pdu[0] == 0x12]
        self.assertEqual(writes, [27, 18])

    def test_hanging_light_is_a_bounded_failure(self) -> None:
        light = FakeLight(answer_writes_to={NOTIFY_HANDLE})
        with self.assertRaisesRegex(BleMeshError, "status read failed: no ATT response"):
            capture(light)
        self.assertTrue(light.closed)


if __name__ == "__main__":
    unittest.main()
