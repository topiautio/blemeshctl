"""Minimal Bluetooth LE ATT client over a Linux L2CAP socket.

The tested Telink light never answers a write to the Client Characteristic
Configuration descriptor of its status characteristic, so BlueZ cannot
subscribe to it and drops the link. The light nevertheless pushes
notifications once ``0x01`` is written to the characteristic value. This
module speaks ATT directly on the fixed channel (CID 4), as bluepy does, so
those notifications can be received without a descriptor write.
"""

from __future__ import annotations

import ctypes
import ctypes.util
import errno
import os
import select
import socket
import time
import uuid
from collections import deque
from dataclasses import dataclass
from typing import Protocol

AF_BLUETOOTH = 31
BTPROTO_L2CAP = 0
ATT_CID = 4
BDADDR_LE_PUBLIC = 1
BDADDR_LE_RANDOM = 2

ATT_ERROR_RESPONSE = 0x01
ATT_EXCHANGE_MTU_REQUEST = 0x02
ATT_EXCHANGE_MTU_RESPONSE = 0x03
ATT_READ_BY_TYPE_REQUEST = 0x08
ATT_READ_BY_TYPE_RESPONSE = 0x09
ATT_READ_REQUEST = 0x0A
ATT_READ_RESPONSE = 0x0B
ATT_READ_BY_GROUP_TYPE_REQUEST = 0x10
ATT_READ_BY_GROUP_TYPE_RESPONSE = 0x11
ATT_WRITE_REQUEST = 0x12
ATT_WRITE_RESPONSE = 0x13
ATT_HANDLE_VALUE_NOTIFICATION = 0x1B
ATT_HANDLE_VALUE_INDICATION = 0x1D
ATT_HANDLE_VALUE_CONFIRMATION = 0x1E
ATT_ERROR_ATTRIBUTE_NOT_FOUND = 0x0A
ATT_ERROR_REQUEST_NOT_SUPPORTED = 0x06
ATT_DEFAULT_MTU = 23

PRIMARY_SERVICE_UUID = 0x2800
CHARACTERISTIC_UUID = 0x2803

DEFAULT_REQUEST_TIMEOUT = 5.0


class AttError(RuntimeError):
    """Raised when an ATT exchange fails, times out, or the link closes."""


class AttTransport(Protocol):
    """A connected ATT bearer; ``recv`` returns ``None`` on timeout."""

    def send(self, pdu: bytes) -> None: ...

    def recv(self, timeout: float) -> bytes | None: ...

    def close(self) -> None: ...


@dataclass(frozen=True)
class Notification:
    """A Handle Value Notification and the monotonic time it arrived."""

    handle: int
    value: bytes
    received_at: float


def _uuid_from_att(data: bytes) -> str:
    if len(data) == 2:
        return f"0000{int.from_bytes(data, 'little'):04x}-0000-1000-8000-00805f9b34fb"
    if len(data) == 16:
        return str(uuid.UUID(bytes=data[::-1]))
    raise AttError(f"unexpected {len(data)}-byte UUID")


class AttClient:
    """Send ATT requests one at a time while queueing notifications."""

    def __init__(self, transport: AttTransport, clock=time.monotonic) -> None:
        self._transport = transport
        self._clock = clock
        self._notifications: deque[Notification] = deque()

    def close(self) -> None:
        self._transport.close()

    def _receive(self, timeout: float) -> bytes | None:
        """Return the next PDU that is not a notification or a peer request."""

        pdu = self._transport.recv(max(timeout, 0.0))
        if pdu is None:
            return None
        if not pdu:
            raise AttError("the light closed the Bluetooth link")
        opcode = pdu[0]
        if opcode in (ATT_HANDLE_VALUE_NOTIFICATION, ATT_HANDLE_VALUE_INDICATION):
            if len(pdu) >= 3:
                handle = int.from_bytes(pdu[1:3], "little")
                self._notifications.append(Notification(handle, bytes(pdu[3:]), self._clock()))
            if opcode == ATT_HANDLE_VALUE_INDICATION:
                self._transport.send(bytes((ATT_HANDLE_VALUE_CONFIRMATION,)))
            return b""
        if opcode == ATT_EXCHANGE_MTU_REQUEST:
            self._transport.send(bytes((ATT_EXCHANGE_MTU_RESPONSE,)) + ATT_DEFAULT_MTU.to_bytes(2, "little"))
            return b""
        # Commands (bit 6) need no answer and are ignored. Any other request
        # from the light is refused so it does not wait out the ATT timeout.
        if opcode & 0x40:
            return b""
        if opcode & 0x01 == 0 and opcode != ATT_HANDLE_VALUE_CONFIRMATION:
            self._transport.send(bytes((ATT_ERROR_RESPONSE, opcode, 0, 0, ATT_ERROR_REQUEST_NOT_SUPPORTED)))
            return b""
        return bytes(pdu)

    def request(self, pdu: bytes, response_opcode: int, timeout: float = DEFAULT_REQUEST_TIMEOUT) -> bytes:
        """Send one request and return its response PDU."""

        self._transport.send(pdu)
        deadline = self._clock() + timeout
        while True:
            response = self._receive(deadline - self._clock())
            if response is None:
                raise AttError(f"no ATT response to request 0x{pdu[0]:02x} within {timeout:g}s")
            if not response:
                continue
            if response[0] == ATT_ERROR_RESPONSE and len(response) >= 5 and response[1] == pdu[0]:
                raise AttError(
                    f"ATT request 0x{pdu[0]:02x} failed for handle 0x{int.from_bytes(response[2:4], 'little'):04x} "
                    f"with error 0x{response[4]:02x}"
                )
            if response[0] == response_opcode:
                return response
            raise AttError(f"unexpected ATT response 0x{response[0]:02x} to request 0x{pdu[0]:02x}")

    def read(self, handle: int, timeout: float = DEFAULT_REQUEST_TIMEOUT) -> bytes:
        response = self.request(bytes((ATT_READ_REQUEST,)) + handle.to_bytes(2, "little"), ATT_READ_RESPONSE, timeout)
        return response[1:]

    def write(self, handle: int, value: bytes, timeout: float = DEFAULT_REQUEST_TIMEOUT) -> None:
        self.request(bytes((ATT_WRITE_REQUEST,)) + handle.to_bytes(2, "little") + value, ATT_WRITE_RESPONSE, timeout)

    def _read_by(
        self, opcode: int, response_opcode: int, start: int, end: int, attribute_type: int, timeout: float
    ) -> list[tuple[int, bytes]]:
        """Return ``(handle, data)`` entries for a Read By (Group) Type range."""

        entries: list[tuple[int, bytes]] = []
        while start <= end:
            pdu = (
                bytes((opcode,))
                + start.to_bytes(2, "little")
                + end.to_bytes(2, "little")
                + attribute_type.to_bytes(2, "little")
            )
            try:
                response = self.request(pdu, response_opcode, timeout)
            except AttError as exc:
                if f"error 0x{ATT_ERROR_ATTRIBUTE_NOT_FOUND:02x}" in str(exc):
                    break
                raise
            length = response[1]
            if length < 3:
                raise AttError("malformed ATT discovery response")
            last = start
            for offset in range(2, len(response) - length + 1, length):
                entry = response[offset : offset + length]
                handle = int.from_bytes(entry[0:2], "little")
                entries.append((handle, entry[2:]))
                last = int.from_bytes(entry[2:4], "little") if opcode == ATT_READ_BY_GROUP_TYPE_REQUEST else handle
            if last >= end or last < start:
                break
            start = last + 1
        return entries

    def characteristic_handles(self, service_uuid: str, timeout: float = DEFAULT_REQUEST_TIMEOUT) -> dict[str, int]:
        """Return characteristic value handles in one primary service, keyed by UUID."""

        wanted = service_uuid.lower()
        services = self._read_by(
            ATT_READ_BY_GROUP_TYPE_REQUEST,
            ATT_READ_BY_GROUP_TYPE_RESPONSE,
            0x0001,
            0xFFFF,
            PRIMARY_SERVICE_UUID,
            timeout,
        )
        for start, data in services:
            end = int.from_bytes(data[0:2], "little")
            if _uuid_from_att(data[2:]) != wanted:
                continue
            declarations = self._read_by(
                ATT_READ_BY_TYPE_REQUEST, ATT_READ_BY_TYPE_RESPONSE, start, end, CHARACTERISTIC_UUID, timeout
            )
            return {
                _uuid_from_att(data[3:]): int.from_bytes(data[1:3], "little") for _handle, data in declarations
            }
        raise AttError(f"the light has no {service_uuid} service")

    def wait_for_notification(self, predicate, timeout: float) -> Notification | None:
        """Return the first queued or arriving notification that satisfies ``predicate``."""

        deadline = self._clock() + timeout
        while True:
            while self._notifications:
                notification = self._notifications.popleft()
                if predicate(notification):
                    return notification
            remaining = deadline - self._clock()
            if remaining <= 0:
                return None
            response = self._receive(remaining)
            if response is None:
                return None
            if response:
                raise AttError(f"unexpected ATT PDU 0x{response[0]:02x}")

    def collect_notifications(self, duration: float) -> list[Notification]:
        """Return every notification received during ``duration`` seconds."""

        collected: list[Notification] = []
        deadline = self._clock() + duration
        while True:
            notification = self.wait_for_notification(lambda _notification: True, deadline - self._clock())
            if notification is None:
                return collected
            collected.append(notification)


class _SockaddrL2(ctypes.Structure):
    _pack_ = 1
    _fields_ = [
        ("l2_family", ctypes.c_ushort),
        ("l2_psm", ctypes.c_ushort),
        ("l2_bdaddr", ctypes.c_ubyte * 6),
        ("l2_cid", ctypes.c_ushort),
        ("l2_bdaddr_type", ctypes.c_ubyte),
    ]


def _sockaddr(address: str, address_type: int) -> _SockaddrL2:
    parts = address.split(":")
    if len(parts) != 6:
        raise AttError("Bluetooth address must use AA:BB:CC:DD:EE:FF form")
    raw = bytes(int(part, 16) for part in parts)[::-1]
    return _SockaddrL2(AF_BLUETOOTH, 0, (ctypes.c_ubyte * 6)(*raw), ATT_CID, address_type)


class L2capAttTransport:
    """An ATT bearer on a Linux LE L2CAP socket.

    ``bind`` and ``connect`` go through libc so this works even when Python was
    built without Bluetooth socket support, as many distributed builds are.
    """

    def __init__(self, address: str, address_type: int = BDADDR_LE_PUBLIC, timeout: float = 20.0) -> None:
        if not hasattr(os, "uname") or os.uname().sysname != "Linux":
            raise AttError("reading light state needs Linux Bluetooth sockets")
        libc = ctypes.CDLL(ctypes.util.find_library("c"), use_errno=True)
        try:
            sock = socket.socket(AF_BLUETOOTH, socket.SOCK_SEQPACKET, BTPROTO_L2CAP)
        except OSError as exc:
            raise AttError(f"cannot open a Bluetooth L2CAP socket: {exc}") from exc
        try:
            local = _sockaddr("00:00:00:00:00:00", BDADDR_LE_PUBLIC)
            if libc.bind(sock.fileno(), ctypes.byref(local), ctypes.sizeof(local)) != 0:
                code = ctypes.get_errno()
                raise AttError(f"cannot bind a Bluetooth LE socket: {os.strerror(code)}")
            sock.setblocking(False)
            remote = _sockaddr(address, address_type)
            if libc.connect(sock.fileno(), ctypes.byref(remote), ctypes.sizeof(remote)) != 0:
                code = ctypes.get_errno()
                if code not in (errno.EINPROGRESS, errno.EAGAIN):
                    raise AttError(f"cannot connect to {address}: {os.strerror(code)}")
                if not select.select([], [sock], [], timeout)[1]:
                    raise AttError(f"connecting to {address} timed out after {timeout:g}s")
                code = sock.getsockopt(socket.SOL_SOCKET, socket.SO_ERROR)
                if code:
                    raise AttError(f"cannot connect to {address}: {os.strerror(code)}")
        except BaseException:
            sock.close()
            raise
        self._socket = sock

    def send(self, pdu: bytes) -> None:
        try:
            select.select([], [self._socket], [], DEFAULT_REQUEST_TIMEOUT)
            self._socket.send(pdu)
        except OSError as exc:
            raise AttError(f"Bluetooth send failed: {exc}") from exc

    def recv(self, timeout: float) -> bytes | None:
        try:
            if not select.select([self._socket], [], [], timeout)[0]:
                return None
            return self._socket.recv(512)
        except OSError as exc:
            raise AttError(f"Bluetooth receive failed: {exc}") from exc

    def close(self) -> None:
        self._socket.close()
