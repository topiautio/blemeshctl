"""Minimal pure-Python async MQTT 3.1.1 client for ``blemeshctl serve``."""

from __future__ import annotations

import asyncio
import contextlib
import ssl
import struct
from collections import deque
from collections.abc import Awaitable, Callable, Sequence
from dataclasses import dataclass

PACKET_CONNECT = 1
PACKET_CONNACK = 2
PACKET_PUBLISH = 3
PACKET_PUBACK = 4
PACKET_SUBSCRIBE = 8
PACKET_SUBACK = 9
PACKET_PINGREQ = 12
PACKET_PINGRESP = 13
PACKET_DISCONNECT = 14


class MqttError(RuntimeError):
    """Raised when an MQTT connection or packet fails."""


@dataclass(frozen=True)
class MqttPacket:
    """One decoded MQTT control packet."""

    packet_type: int
    flags: int
    body: bytes


@dataclass(frozen=True)
class MqttPublishMessage:
    """One incoming MQTT PUBLISH payload."""

    topic: str
    payload: bytes
    qos: int
    retain: bool
    packet_id: int | None


MessageHandler = Callable[[MqttPublishMessage], Awaitable[None]]


def encode_remaining_length(length: int) -> bytes:
    """Encode an MQTT variable-length integer (up to 268,435,455)."""

    if not 0 <= length <= 268_435_455:
        raise MqttError(f"MQTT packet length {length} out of range")
    out = bytearray()
    remaining = length
    while True:
        encoded = remaining % 128
        remaining //= 128
        if remaining > 0:
            encoded |= 0x80
        out.append(encoded)
        if remaining == 0:
            return bytes(out)


def decode_remaining_length(data: bytes, offset: int = 0) -> tuple[int, int]:
    """Decode MQTT remaining length starting at ``offset``, returning ``(value, next_offset)``."""

    multiplier = 1
    value = 0
    pos = offset
    while True:
        if pos >= len(data):
            raise MqttError("truncated MQTT remaining length")
        encoded = data[pos]
        pos += 1
        value += (encoded & 0x7F) * multiplier
        if (encoded & 0x80) == 0:
            return value, pos
        multiplier *= 128
        if multiplier > 128 * 128 * 128:
            raise MqttError("malformed MQTT remaining length")


async def read_remaining_length(reader: asyncio.StreamReader) -> int:
    """Read MQTT remaining length directly from an async stream."""

    multiplier = 1
    value = 0
    while True:
        byte = (await reader.readexactly(1))[0]
        value += (byte & 0x7F) * multiplier
        if (byte & 0x80) == 0:
            return value
        multiplier *= 128
        if multiplier > 128 * 128 * 128:
            raise MqttError("malformed MQTT remaining length")


def encode_utf8(text: str) -> bytes:
    encoded = text.encode("utf-8")
    if len(encoded) > 0xFFFF:
        raise MqttError("MQTT UTF-8 string exceeds 65535 bytes")
    return struct.pack("!H", len(encoded)) + encoded


def decode_utf8(data: bytes, offset: int) -> tuple[str, int]:
    if offset + 2 > len(data):
        raise MqttError("truncated MQTT string length")
    length = struct.unpack_from("!H", data, offset)[0]
    start = offset + 2
    end = start + length
    if end > len(data):
        raise MqttError("truncated MQTT string payload")
    return data[start:end].decode("utf-8", errors="replace"), end


def _wrap_packet(packet_type: int, flags: int, body: bytes) -> bytes:
    header = ((packet_type & 0x0F) << 4) | (flags & 0x0F)
    return bytes((header,)) + encode_remaining_length(len(body)) + body


def build_connect(
    client_id: str,
    *,
    keepalive: int = 60,
    clean_session: bool = True,
    username: str | None = None,
    password: str | None = None,
    will_topic: str | None = None,
    will_payload: bytes | None = None,
    will_retain: bool = False,
    will_qos: int = 0,
) -> bytes:
    """Build an MQTT 3.1.1 CONNECT packet."""

    flags = 0x02 if clean_session else 0x00
    payload = bytearray(encode_utf8(client_id))

    if will_topic is not None:
        flags |= 0x04 | ((will_qos & 0x03) << 3) | (0x20 if will_retain else 0)
        will_bytes = will_payload or b""
        payload.extend(encode_utf8(will_topic))
        payload.extend(struct.pack("!H", len(will_bytes)))
        payload.extend(will_bytes)

    if username is not None:
        flags |= 0x80
        payload.extend(encode_utf8(username))
    if password is not None:
        if username is None:
            raise MqttError("MQTT password requires a username")
        flags |= 0x40
        pwd_bytes = password.encode("utf-8")
        payload.extend(struct.pack("!H", len(pwd_bytes)))
        payload.extend(pwd_bytes)

    variable_header = encode_utf8("MQTT") + bytes((4, flags)) + struct.pack("!H", keepalive)
    return _wrap_packet(PACKET_CONNECT, 0, variable_header + bytes(payload))


def build_publish(
    topic: str,
    payload: bytes,
    *,
    qos: int = 0,
    retain: bool = False,
    packet_id: int | None = None,
) -> bytes:
    """Build an MQTT PUBLISH packet (QoS 0 or 1)."""

    if qos not in (0, 1):
        raise MqttError(f"unsupported MQTT QoS {qos}")
    flags = (qos << 1) | (1 if retain else 0)
    body = bytearray(encode_utf8(topic))
    if qos > 0:
        if packet_id is None or not 1 <= packet_id <= 0xFFFF:
            raise MqttError("QoS 1 publish requires a 16-bit packet_id")
        body.extend(struct.pack("!H", packet_id))
    body.extend(payload)
    return _wrap_packet(PACKET_PUBLISH, flags, bytes(body))


def build_subscribe(packet_id: int, topics: Sequence[tuple[str, int]]) -> bytes:
    """Build an MQTT SUBSCRIBE packet."""

    if not 1 <= packet_id <= 0xFFFF:
        raise MqttError("packet_id must fit in 1..65535")
    body = bytearray(struct.pack("!H", packet_id))
    for topic, qos in topics:
        body.extend(encode_utf8(topic))
        body.append(qos & 0x03)
    return _wrap_packet(PACKET_SUBSCRIBE, 0x02, bytes(body))


def build_puback(packet_id: int) -> bytes:
    return _wrap_packet(PACKET_PUBACK, 0, struct.pack("!H", packet_id))


def build_pingreq() -> bytes:
    return _wrap_packet(PACKET_PINGREQ, 0, b"")


def build_disconnect() -> bytes:
    return _wrap_packet(PACKET_DISCONNECT, 0, b"")


def parse_publish(flags: int, body: bytes) -> MqttPublishMessage:
    """Parse the variable header and payload of a PUBLISH packet."""

    retain = bool(flags & 0x01)
    qos = (flags >> 1) & 0x03
    topic, offset = decode_utf8(body, 0)
    packet_id: int | None = None
    if qos > 0:
        if offset + 2 > len(body):
            raise MqttError("truncated MQTT PUBLISH packet id")
        packet_id = struct.unpack_from("!H", body, offset)[0]
        offset += 2
    return MqttPublishMessage(topic=topic, payload=body[offset:], qos=qos, retain=retain, packet_id=packet_id)


async def read_packet(reader: asyncio.StreamReader) -> MqttPacket:
    """Read and frame one complete MQTT control packet from ``reader``."""

    first = (await reader.readexactly(1))[0]
    length = await read_remaining_length(reader)
    body = await reader.readexactly(length) if length > 0 else b""
    return MqttPacket(packet_type=first >> 4, flags=first & 0x0F, body=body)


class MqttClient:
    """Async MQTT 3.1.1 client over TCP or TLS."""

    def __init__(
        self,
        host: str,
        port: int = 1883,
        *,
        client_id: str = "blemeshctl-bridge",
        username: str | None = None,
        password: str | None = None,
        use_tls: bool = False,
        keepalive: int = 60,
        will_topic: str | None = None,
        will_payload: bytes | None = None,
        will_retain: bool = False,
    ) -> None:
        self.host = host
        self.port = port
        self.client_id = client_id
        self.username = username
        self.password = password
        self.use_tls = use_tls
        self.keepalive = keepalive
        self.will_topic = will_topic
        self.will_payload = will_payload
        self.will_retain = will_retain

        self._reader: asyncio.StreamReader | None = None
        self._writer: asyncio.StreamWriter | None = None
        self._write_lock = asyncio.Lock()
        self._read_lock = asyncio.Lock()
        self._next_packet_id = 1
        self._pending_ack: dict[int, asyncio.Future[None]] = {}
        self._early_messages: deque[MqttPublishMessage] = deque()
        self._reader_active = False
        self._ping_task: asyncio.Task[None] | None = None
        self._connected = False

    @property
    def is_connected(self) -> bool:
        return self._connected

    def _allocate_packet_id(self) -> int:
        pid = self._next_packet_id
        self._next_packet_id = 1 if pid >= 0xFFFF else pid + 1
        return pid

    async def _send_raw(self, data: bytes) -> None:
        writer = self._writer
        if writer is None:
            raise MqttError("MQTT client is not connected")
        async with self._write_lock:
            writer.write(data)
            await writer.drain()

    async def connect(self, *, timeout: float = 10.0) -> None:
        ssl_context = ssl.create_default_context() if self.use_tls else None
        try:
            self._reader, self._writer = await asyncio.wait_for(
                asyncio.open_connection(self.host, self.port, ssl=ssl_context),
                timeout=timeout,
            )
            await self._send_raw(
                build_connect(
                    self.client_id,
                    keepalive=self.keepalive,
                    username=self.username,
                    password=self.password,
                    will_topic=self.will_topic,
                    will_payload=self.will_payload,
                    will_retain=self.will_retain,
                )
            )
            packet = await asyncio.wait_for(read_packet(self._reader), timeout=timeout)
        except (OSError, asyncio.IncompleteReadError, TimeoutError) as exc:
            await self.close(send_disconnect=False)
            raise MqttError(f"MQTT connect failed: {exc}") from exc

        if packet.packet_type != PACKET_CONNACK or len(packet.body) < 2:
            await self.close(send_disconnect=False)
            raise MqttError("MQTT broker did not return CONNACK")
        return_code = packet.body[1]
        if return_code != 0:
            await self.close(send_disconnect=False)
            raise MqttError(f"MQTT broker refused connection (code {return_code})")
        self._connected = True
        if self.keepalive > 0:
            self._ping_task = asyncio.create_task(self._ping_loop())

    async def _ping_loop(self) -> None:
        interval = max(1.0, self.keepalive / 2.0)
        try:
            while self._connected:
                await asyncio.sleep(interval)
                if not self._connected:
                    return
                await self._send_raw(build_pingreq())
        except (asyncio.CancelledError, MqttError, OSError):
            return

    async def _dispatch_control_packet(
        self,
        packet: MqttPacket,
        dispatch_publish: Callable[[MqttPublishMessage], None] | None,
    ) -> None:
        if packet.packet_type == PACKET_PUBLISH:
            msg = parse_publish(packet.flags, packet.body)
            if msg.qos == 1 and msg.packet_id is not None:
                await self._send_raw(build_puback(msg.packet_id))
            if dispatch_publish is not None:
                dispatch_publish(msg)
            else:
                self._early_messages.append(msg)
        elif packet.packet_type in (PACKET_PUBACK, PACKET_SUBACK):
            if len(packet.body) >= 2:
                pid = struct.unpack_from("!H", packet.body, 0)[0]
                fut = self._pending_ack.pop(pid, None)
                if fut is not None and not fut.done():
                    fut.set_result(None)

    async def _wait_for_ack(self, fut: asyncio.Future[None], *, timeout: float = 10.0) -> None:
        if self._reader_active:
            await asyncio.wait_for(fut, timeout=timeout)
            return
        reader = self._reader
        if reader is None or not self._connected:
            raise MqttError("MQTT client is not connected")

        async def read_until_ack() -> None:
            async with self._read_lock:
                while not fut.done():
                    try:
                        packet = await read_packet(reader)
                    except asyncio.IncompleteReadError as exc:
                        raise MqttError("MQTT broker closed connection before acknowledging packet") from exc
                    await self._dispatch_control_packet(packet, None)

        await asyncio.wait_for(read_until_ack(), timeout=timeout)

    async def publish(
        self,
        topic: str,
        payload: bytes | str,
        *,
        qos: int = 0,
        retain: bool = False,
    ) -> None:
        data = payload.encode("utf-8") if isinstance(payload, str) else payload
        packet_id = self._allocate_packet_id() if qos > 0 else None
        fut: asyncio.Future[None] | None = None
        if packet_id is not None:
            fut = asyncio.get_running_loop().create_future()
            self._pending_ack[packet_id] = fut
        try:
            await self._send_raw(build_publish(topic, data, qos=qos, retain=retain, packet_id=packet_id))
            if fut is not None:
                await self._wait_for_ack(fut, timeout=10.0)
        except Exception:
            if packet_id is not None:
                self._pending_ack.pop(packet_id, None)
            raise

    async def subscribe(self, topics: Sequence[tuple[str, int]]) -> None:
        packet_id = self._allocate_packet_id()
        fut = asyncio.get_running_loop().create_future()
        self._pending_ack[packet_id] = fut
        try:
            await self._send_raw(build_subscribe(packet_id, topics))
            await self._wait_for_ack(fut, timeout=10.0)
        except Exception:
            self._pending_ack.pop(packet_id, None)
            raise

    async def run_forever(self, on_message: MessageHandler) -> None:
        reader = self._reader
        if reader is None or not self._connected:
            raise MqttError("MQTT client is not connected")
        tasks: set[asyncio.Task[None]] = set()

        def enqueue(msg: MqttPublishMessage) -> None:
            task = asyncio.create_task(on_message(msg))
            tasks.add(task)
            task.add_done_callback(tasks.discard)

        self._reader_active = True
        try:
            while self._early_messages:
                enqueue(self._early_messages.popleft())
            while self._connected:
                try:
                    async with self._read_lock:
                        packet = await read_packet(reader)
                except asyncio.IncompleteReadError:
                    break
                await self._dispatch_control_packet(packet, enqueue)
        finally:
            self._reader_active = False
            for task in list(tasks):
                task.cancel()
            if tasks:
                with contextlib.suppress(BaseException):
                    await asyncio.gather(*tasks)

    async def close(self, *, send_disconnect: bool = True) -> None:
        was_connected = self._connected
        self._connected = False
        if self._ping_task is not None:
            self._ping_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._ping_task
            self._ping_task = None
        for fut in self._pending_ack.values():
            if not fut.done():
                fut.cancel()
        self._pending_ack.clear()
        writer = self._writer
        self._writer = None
        self._reader = None
        if writer is not None:
            if send_disconnect and was_connected:
                with contextlib.suppress(OSError):
                    writer.write(build_disconnect())
                    await writer.drain()
            writer.close()
            with contextlib.suppress(OSError):
                await writer.wait_closed()
