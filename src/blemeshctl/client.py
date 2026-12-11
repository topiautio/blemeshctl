"""Async Bluetooth transport for the legacy Telink light protocol."""

from __future__ import annotations

import asyncio
import secrets
import time
from collections.abc import Callable
from dataclasses import dataclass, field

from bleak import BleakClient, BleakError, BleakScanner

from .att import BDADDR_LE_PUBLIC, BDADDR_LE_RANDOM, AttClient, AttError, AttTransport, L2capAttTransport

from .protocol import (
    COMMAND_ON_OFF,
    COMMAND_RGB,
    COMMAND_STATUS_QUERY,
    COMMAND_WHITE,
    DEFAULT_MESH_NAME,
    DEFAULT_PASSWORD,
    TELINK_COMPANY_ID,
    AdvertisementInfo,
    LightStatus,
    TelinkProtocolError,
    build_command_frame,
    build_pair_request,
    decrypt_notification,
    derive_session_key,
    encrypt_command_frame,
    off_parameters,
    on_parameters,
    parse_advertisement,
    parse_status_report,
    rgb_parameters,
    status_query_parameters,
    white_parameters,
)

SERVICE_UUID = "00010203-0405-0607-0809-0a0b0c0d1910"
PAIR_UUID = "00010203-0405-0607-0809-0a0b0c0d1914"
COMMAND_UUID = "00010203-0405-0607-0809-0a0b0c0d1912"
NOTIFY_UUID = "00010203-0405-0607-0809-0a0b0c0d1911"
DEFAULT_CONNECTION_SCAN_TIMEOUT = 20.0
BROADCAST_MESH_ADDRESS = 0xFFFF


class BleMeshError(RuntimeError):
    """Raised when discovery or a GATT command cannot be completed."""


class InitialConnectionError(BleMeshError):
    """A retryable failure before any encrypted light command was sent."""


class LightUnavailableError(InitialConnectionError):
    """The explicitly selected light was not advertising a usable Telink payload."""


class StatusReadError(BleMeshError):
    """Status read-back failed over the direct ATT link."""


def validate_target_mesh_address(mesh_address: int | None) -> None:
    """Reject a destination that is not one light's 16-bit mesh address."""

    if mesh_address is None:
        return
    if isinstance(mesh_address, bool) or not isinstance(mesh_address, int):
        raise TelinkProtocolError("target mesh address must be an integer")
    if mesh_address == BROADCAST_MESH_ADDRESS:
        raise TelinkProtocolError("target mesh address 0xffff is the broadcast address and is not allowed")
    if not 0 <= mesh_address < BROADCAST_MESH_ADDRESS:
        raise TelinkProtocolError("target mesh address must be from 0x0000 through 0xfffe")


@dataclass(frozen=True)
class CapturedNotification:
    """One notification from the status characteristic, before interpretation."""

    elapsed: float
    raw: bytes
    decrypted: bytes | None
    error: str | None = None


@dataclass(frozen=True)
class StatusCapture:
    """What one light reported over its status characteristic."""

    info: AdvertisementInfo
    status: LightStatus | None
    notifications: list[CapturedNotification] = field(default_factory=list)


@dataclass(frozen=True)
class DiscoveredLight:
    """A compatible BLE device and its Telink advertisement information."""

    device: object
    info: AdvertisementInfo


async def discover_lights(timeout: float = 8.0) -> list[DiscoveredLight]:
    """Discover advertising Telink lights without connecting to them."""

    try:
        results = await BleakScanner.discover(timeout=timeout, return_adv=True)
    except (BleakError, OSError) as exc:
        raise BleMeshError(f"Bluetooth scan failed: {exc}") from exc
    if not isinstance(results, dict):
        raise BleMeshError("this Bleak version did not return advertisement data")

    lights: list[DiscoveredLight] = []
    for device, advertisement in results.values():
        payload = advertisement.manufacturer_data.get(TELINK_COMPANY_ID)
        if payload is None:
            continue
        try:
            info = parse_advertisement(
                device.address,
                advertisement.local_name or device.name,
                bytes(payload),
                advertisement.rssi,
            )
        except TelinkProtocolError:
            continue
        lights.append(DiscoveredLight(device=device, info=info))
    return sorted(lights, key=lambda light: light.info.address)


async def select_light(address: str | None, timeout: float) -> DiscoveredLight:
    """Find an explicit address, or one unambiguous compatible light."""

    if address:
        normalized = address.upper()
        selected: DiscoveredLight | None = None

        def matches_target(device: object, advertisement: object) -> bool:
            nonlocal selected
            if device.address.upper() != normalized:
                return False
            payload = advertisement.manufacturer_data.get(TELINK_COMPANY_ID)
            if payload is None:
                return False
            try:
                info = parse_advertisement(
                    device.address,
                    advertisement.local_name or device.name,
                    bytes(payload),
                    advertisement.rssi,
                )
            except TelinkProtocolError:
                return False
            selected = DiscoveredLight(device=device, info=info)
            return True

        try:
            await BleakScanner.find_device_by_filter(matches_target, timeout=timeout)
        except (BleakError, OSError) as exc:
            raise BleMeshError(f"Bluetooth scan failed: {exc}") from exc
        if selected is not None:
            return selected
        raise LightUnavailableError(f"{normalized} was not advertising as a compatible Telink light")

    lights = await discover_lights(timeout)
    if not lights:
        raise BleMeshError("no compatible Telink lights were advertising")
    if len(lights) > 1:
        choices = ", ".join(light.info.address for light in lights)
        raise BleMeshError(f"more than one compatible light is visible ({choices}); use --address")
    return lights[0]


async def _open_login(
    target: DiscoveredLight, mesh_name: str, password: str, connect_timeout: float
) -> tuple[BleakClient, bytes]:
    """Connect to ``target`` and log in; return the client and the session key.

    A :class:`TelinkProtocolError` means the light answered the login but its
    reply did not match the credentials. Any other failure is reported as an
    :class:`InitialConnectionError`. The client is disconnected on failure.
    """

    pair_request, local_random = build_pair_request(mesh_name, password)
    client = BleakClient(target.device, timeout=connect_timeout)
    try:
        await client.connect()
        await client.write_gatt_char(PAIR_UUID, pair_request, response=True)
        await asyncio.sleep(0.2)
        pair_response = bytes(await client.read_gatt_char(PAIR_UUID))
        session_key = derive_session_key(mesh_name, password, local_random, pair_response)
    except TelinkProtocolError:
        try:
            await client.disconnect()
        except Exception:
            pass
        raise
    except Exception as exc:
        try:
            await client.disconnect()
        except Exception:
            pass
        raise InitialConnectionError(f"Bluetooth connection attempt failed: {exc}") from exc
    return client, session_key


async def verify_login(
    target: DiscoveredLight,
    mesh_name: str = DEFAULT_MESH_NAME,
    password: str = DEFAULT_PASSWORD,
    connect_timeout: float = 20.0,
) -> None:
    """Connect, log in, and disconnect again without sending any light command."""

    client, _ = await _open_login(target, mesh_name, password, connect_timeout)
    try:
        await client.disconnect()
    except Exception:
        pass


class BleMeshController:
    """Send a normal light-control command with a short-lived session."""

    def __init__(
        self,
        address: str | None = None,
        mesh_name: str = DEFAULT_MESH_NAME,
        password: str = DEFAULT_PASSWORD,
        scan_timeout: float = DEFAULT_CONNECTION_SCAN_TIMEOUT,
        connect_timeout: float = 20.0,
    ) -> None:
        self.address = address
        self.mesh_name = mesh_name
        self.password = password
        self.scan_timeout = scan_timeout
        self.connect_timeout = connect_timeout

    async def send(self, opcode: int, parameters: bytes) -> AdvertisementInfo:
        """Connect, authenticate, send a command, and disconnect."""

        async with BleMeshSession(
            address=self.address,
            mesh_name=self.mesh_name,
            password=self.password,
            scan_timeout=self.scan_timeout,
            connect_timeout=self.connect_timeout,
        ) as session:
            return await session.send(opcode, parameters)

    async def turn_on(self) -> AdvertisementInfo:
        return await self.send(COMMAND_ON_OFF, on_parameters())

    async def turn_off(self) -> AdvertisementInfo:
        return await self.send(COMMAND_ON_OFF, off_parameters())

    async def set_rgb(self, red: int, green: int, blue: int, brightness: int) -> AdvertisementInfo:
        return await self.send(COMMAND_RGB, rgb_parameters(red, green, blue, brightness))

    async def set_white(self, brightness: int) -> AdvertisementInfo:
        return await self.send(COMMAND_WHITE, white_parameters(brightness))


class BleMeshSession:
    """An authenticated Telink connection which can send multiple commands."""

    def __init__(
        self,
        address: str | None = None,
        mesh_name: str = DEFAULT_MESH_NAME,
        password: str = DEFAULT_PASSWORD,
        scan_timeout: float = DEFAULT_CONNECTION_SCAN_TIMEOUT,
        connect_timeout: float = 20.0,
    ) -> None:
        self.address = address
        self.mesh_name = mesh_name
        self.password = password
        self.scan_timeout = scan_timeout
        self.connect_timeout = connect_timeout
        self._client: BleakClient | None = None
        self._info: AdvertisementInfo | None = None
        self._session_key: bytes | None = None
        self._lock = asyncio.Lock()

    @property
    def info(self) -> AdvertisementInfo | None:
        """The target discovered during the active connection, if any."""

        return self._info

    @property
    def is_connected(self) -> bool:
        """Whether the authenticated GATT connection is currently usable."""

        return (
            self._client is not None
            and self._client.is_connected
            and self._info is not None
            and self._session_key is not None
        )

    async def __aenter__(self) -> "BleMeshSession":
        return self

    async def __aexit__(self, exc_type: object, exc: object, traceback: object) -> bool:
        await self.close()
        return False

    async def close(self) -> None:
        """Disconnect and discard the derived session key."""

        client = self._client
        self._client = None
        self._info = None
        self._session_key = None
        if client is None:
            return
        try:
            await client.disconnect()
        except Exception:
            # A remote disconnect is already sufficient for cleanup.
            pass

    async def _connect(self) -> None:
        target = await select_light(self.address, self.scan_timeout)
        client, session_key = await _open_login(target, self.mesh_name, self.password, self.connect_timeout)
        self._client = client
        self._info = target.info
        self._session_key = session_key

    async def _send_once(
        self, opcode: int, parameters: bytes, mesh_address: int | None = None
    ) -> AdvertisementInfo:
        if not self.is_connected:
            await self._connect()
        assert self._client is not None
        assert self._info is not None
        assert self._session_key is not None
        destination = self._info.mesh_address if mesh_address is None else mesh_address
        sequence = secrets.randbelow(0xFFFFFE) + 1
        frame = build_command_frame(sequence, destination, opcode, parameters)
        # The frame is encrypted for the connected light even when another
        # light's mesh address is the destination and the mesh relays it.
        command = encrypt_command_frame(self._session_key, self._info.address, frame)
        await self._client.write_gatt_char(COMMAND_UUID, command, response=True)
        return self._info

    async def send(
        self, opcode: int, parameters: bytes, mesh_address: int | None = None
    ) -> AdvertisementInfo:
        """Send one command and invalidate a session if its link is dropped.

        ``mesh_address`` addresses another light in the same mesh through the
        connected one; by default the connected light's own address is used.
        The broadcast address is refused so a command cannot reach every light.
        """

        validate_target_mesh_address(mesh_address)
        async with self._lock:
            was_connected = self.is_connected
            try:
                return await self._send_once(opcode, parameters, mesh_address)
            except TelinkProtocolError:
                raise
            except BleMeshError:
                await self.close()
                raise
            except Exception as error:
                await self.close()
                if was_connected:
                    raise BleMeshError(
                        "Bluetooth connection dropped; command outcome is unknown, retry manually"
                    ) from error
                raise BleMeshError(f"Bluetooth command failed: {error}") from error


def _address_type(device: object) -> int:
    """Return the LE address type BlueZ reported for a scanned device."""

    details = getattr(device, "details", None)
    if isinstance(details, dict):
        props = details.get("props")
        if isinstance(props, dict) and props.get("AddressType") == "random":
            return BDADDR_LE_RANDOM
    return BDADDR_LE_PUBLIC


def capture_status_sync(
    info: AdvertisementInfo,
    transport: AttTransport,
    mesh_name: str,
    password: str,
    listen_seconds: float,
    query: bool = True,
    stop_at_status: bool = True,
    clock: Callable[[], float] = time.monotonic,
    sleep: Callable[[float], None] = time.sleep,
) -> StatusCapture:
    """Log in over raw ATT, enable status reports, and collect them.

    The light's status characteristic is enabled by writing ``0x01`` to its
    value; its notification descriptor is never written, because the tested
    light leaves that write unanswered and the link then drops. With ``query``
    one ``0xDA`` status query is sent to the light's own mesh address. Nothing
    that changes the light is sent.
    """

    att = AttClient(transport, clock)
    try:
        handles = att.characteristic_handles(SERVICE_UUID)
        try:
            pair_handle = handles[PAIR_UUID]
            notify_handle = handles[NOTIFY_UUID]
            command_handle = handles[COMMAND_UUID]
        except KeyError as exc:
            raise StatusReadError(f"the light lacks Telink characteristic {exc.args[0]}") from exc
        pair_request, local_random = build_pair_request(mesh_name, password)
        att.write(pair_handle, pair_request)
        sleep(0.2)
        session_key = derive_session_key(mesh_name, password, local_random, att.read(pair_handle))
        att.write(notify_handle, b"\x01")
        started = clock()
        if query:
            sequence = secrets.randbelow(0xFFFFFE) + 1
            frame = build_command_frame(sequence, info.mesh_address, COMMAND_STATUS_QUERY, status_query_parameters())
            att.write(command_handle, encrypt_command_frame(session_key, info.address, frame))

        captured: list[CapturedNotification] = []
        status: LightStatus | None = None
        deadline = started + listen_seconds
        while (remaining := deadline - clock()) > 0:
            notification = att.wait_for_notification(lambda item: item.handle == notify_handle, remaining)
            if notification is None:
                break
            try:
                decrypted: bytes | None = decrypt_notification(session_key, info.address, notification.value)
                error = None
            except TelinkProtocolError as exc:
                decrypted, error = None, str(exc)
            captured.append(
                CapturedNotification(notification.received_at - started, notification.value, decrypted, error)
            )
            if status is None and decrypted is not None:
                status = parse_status_report(decrypted, info.mesh_address)
                if status is not None and stop_at_status:
                    break
        return StatusCapture(info, status, captured)
    except AttError as exc:
        raise StatusReadError(f"status read failed: {exc}") from exc
    finally:
        att.close()


async def capture_status(
    address: str | None,
    mesh_name: str = DEFAULT_MESH_NAME,
    password: str = DEFAULT_PASSWORD,
    scan_timeout: float = DEFAULT_CONNECTION_SCAN_TIMEOUT,
    connect_timeout: float = 20.0,
    listen_seconds: float = 5.0,
    query: bool = True,
    stop_at_status: bool = True,
) -> StatusCapture:
    """Find one light and read its status over a direct ATT link."""

    if listen_seconds <= 0:
        raise ValueError("listen time must be positive")
    target = await select_light(address, scan_timeout)

    def run() -> StatusCapture:
        try:
            transport = L2capAttTransport(target.info.address, _address_type(target.device), connect_timeout)
        except AttError as exc:
            raise InitialConnectionError(f"Bluetooth connection attempt failed: {exc}") from exc
        return capture_status_sync(
            target.info, transport, mesh_name, password, listen_seconds, query, stop_at_status
        )

    return await asyncio.to_thread(run)
