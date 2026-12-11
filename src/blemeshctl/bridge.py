"""Local HTTP REST and MQTT bridge exposing ``blemeshctl`` on the local network."""

from __future__ import annotations

import asyncio
import contextlib
import hmac
import ipaddress
import json
import re
from dataclasses import dataclass
from typing import Any
from urllib.parse import parse_qs, unquote

from . import config
from .client import (
    BROADCAST_MESH_ADDRESS,
    DEFAULT_CONNECTION_SCAN_TIMEOUT,
    BleMeshError,
    capture_status,
    discover_lights,
)
from .config import ConfigError, ResolvedLight
from .daemon import MAX_IDLE_TIMEOUT, DaemonError, request_daemon, socket_path_for_address
from .mqtt import MqttClient, MqttError, MqttPublishMessage
from .protocol import (
    COMMAND_ON_OFF,
    COMMAND_RGB,
    COMMAND_WHITE,
    DEFAULT_MESH_NAME,
    DEFAULT_PASSWORD,
    LightStatus,
    TelinkProtocolError,
    off_parameters,
    on_parameters,
    parse_color,
    rgb_parameters,
    white_parameters,
)
from .script import LightCommand, ScriptError, execute_script
from .timers import count_commands

MAX_HEADER_BYTES = 16 * 1024
MAX_BODY_BYTES = 16 * 1024
DEFAULT_HTTP_HOST = "127.0.0.1"
DEFAULT_HTTP_PORT = 8765
DEFAULT_MQTT_PORT = 1883
DEFAULT_MQTT_PREFIX = "blemeshctl"
DEFAULT_HA_DISCOVERY_PREFIX = "homeassistant"

_SAFE_ID_PATTERN = re.compile(r"[^a-zA-Z0-9_-]+")


class BridgeError(RuntimeError):
    """Raised when the HTTP/MQTT bridge configuration or runtime fails."""


def is_loopback_host(host: str) -> bool:
    """Return True only when ``host`` unambiguously refers to loopback."""

    normalized = host.strip().lower()
    if normalized == "localhost":
        return True
    if normalized.startswith("[") and normalized.endswith("]"):
        normalized = normalized[1:-1]
    try:
        return ipaddress.ip_address(normalized).is_loopback
    except ValueError:
        return False


def validate_bind_security(host: str, token: str | None) -> None:
    """Refuse non-loopback HTTP binding unless a bearer token is configured."""

    if not is_loopback_host(host) and not token:
        raise BridgeError(
            f"binding the HTTP bridge to non-loopback address {host!r} requires --token or BLEMESHCTL_SERVE_TOKEN"
        )


def _status_to_dict(status: LightStatus | None) -> dict[str, Any] | None:
    if status is None:
        return None
    return {
        "is_on": status.is_on,
        "brightness": status.brightness,
        "red": status.red,
        "green": status.green,
        "blue": status.blue,
        "white": status.white,
        "rgb": f"#{status.red:02x}{status.green:02x}{status.blue:02x}",
    }


def _safe_discovery_id(name: str) -> str:
    return _SAFE_ID_PATTERN.sub("_", name.lower()).strip("_") or "light"


@dataclass(frozen=True)
class BridgeOptions:
    """Runtime options for :class:`MeshBridge`."""

    http_host: str = DEFAULT_HTTP_HOST
    http_port: int = DEFAULT_HTTP_PORT
    token: str | None = None
    enable_http: bool = True
    mesh_name: str = DEFAULT_MESH_NAME
    password: str = DEFAULT_PASSWORD
    scan_timeout: float = DEFAULT_CONNECTION_SCAN_TIMEOUT
    connect_timeout: float = 20.0
    idle_timeout: float = 60.0
    mqtt_broker: str | None = None
    mqtt_port: int = DEFAULT_MQTT_PORT
    mqtt_username: str | None = None
    mqtt_password: str | None = None
    mqtt_tls: bool = False
    mqtt_prefix: str = DEFAULT_MQTT_PREFIX
    ha_discovery: bool = False
    ha_discovery_prefix: str = DEFAULT_HA_DISCOVERY_PREFIX


class MeshBridge:
    """Coordinates REST and MQTT commands over the local keepalive daemon and raw ATT readback."""

    def __init__(self, options: BridgeOptions) -> None:
        self.options = options
        if options.enable_http:
            validate_bind_security(options.http_host, options.token)
        if not 0 <= options.idle_timeout <= MAX_IDLE_TIMEOUT:
            raise BridgeError(f"keepalive timeout must be from 0 through {MAX_IDLE_TIMEOUT:g} seconds")
        self._http_server: asyncio.AbstractServer | None = None
        self._mqtt_client: MqttClient | None = None

    @property
    def http_port(self) -> int:
        if self._http_server and self._http_server.sockets:
            return int(self._http_server.sockets[0].getsockname()[1])
        return self.options.http_port

    def _resolve_target(self, target: str, *, require_group: bool = False) -> ResolvedLight:
        if require_group:
            registry = config.load_lights()
            if target not in registry.groups:
                raise ConfigError(f"unknown group {target!r}")
            return config.resolve_light(registry, target)
        registry = config.LightRegistry() if config.is_address(target) else config.load_lights()
        return config.resolve_light(registry, target)

    def _daemon_payload(
        self,
        address: str,
        opcode: int,
        parameters: bytes,
        *,
        target_mesh_address: int | None = None,
    ) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "type": "command",
            "opcode": opcode,
            "parameters": parameters.hex(),
            "address": address,
            "mesh_name": self.options.mesh_name,
            "password": self.options.password,
            "scan_timeout": self.options.scan_timeout,
            "connect_timeout": self.options.connect_timeout,
            "idle_timeout": self.options.idle_timeout,
        }
        if target_mesh_address is not None:
            payload["target_mesh_address"] = target_mesh_address
        return payload

    async def _send_single(self, address: str, opcode: int, parameters: bytes) -> dict[str, Any]:
        return await request_daemon(
            self._daemon_payload(address, opcode, parameters),
            socket_path=socket_path_for_address(address),
        )

    async def _send_group(
        self,
        light: ResolvedLight,
        steps: list[tuple[int, bytes, float]],
    ) -> tuple[int, dict[str, Any]]:
        connected: dict[str, int | None] = {}
        for address in light.addresses:
            try:
                status = await request_daemon(
                    {"type": "status"},
                    start_if_needed=False,
                    socket_path=socket_path_for_address(address),
                )
            except DaemonError:
                connected[address] = None
                continue
            mesh_addr = status.get("mesh_address")
            if status.get("connected") is True and isinstance(mesh_addr, int) and not isinstance(mesh_addr, bool):
                connected[address] = mesh_addr
            else:
                connected[address] = None

        discovered = await discover_lights(self.options.scan_timeout)
        seen = {item.info.address.upper(): item.info for item in discovered}

        addressable: dict[str, tuple[int, int | None, bool]] = {}
        unaddressable: dict[str, str] = {}
        for address in light.addresses:
            mesh_addr = connected[address]
            if mesh_addr is not None:
                member_info = (mesh_addr, None, True)
            elif address in seen:
                info = seen[address]
                member_info = (info.mesh_address, info.rssi, False)
            else:
                unaddressable[address] = "not seen advertising"
                continue
            if member_info[0] == BROADCAST_MESH_ADDRESS:
                unaddressable[address] = "broadcast mesh address"
                continue
            addressable[address] = member_info

        if not addressable:
            return 502, {
                "ok": False,
                "target": light.name,
                "is_group": True,
                "acknowledged": False,
                "relayed_unacknowledged": True,
                "error": f"group {light.name}: no member is addressable",
                "unaddressable": unaddressable,
            }

        pos = {address: idx for idx, address in enumerate(light.addresses)}
        candidates = sorted(
            addressable,
            key=lambda addr: (
                0 if addressable[addr][2] else 1,
                0 if addressable[addr][1] is not None else 1,
                -(addressable[addr][1] or 0),
                pos[addr],
            ),
        )

        gateway: str | None = None
        relayed: list[str] = []
        sent_members: list[str] = []
        last_error: str | None = None
        stopped = False

        for step_index, (opcode, parameters, delay_s) in enumerate(steps):
            sent_this_step: list[str] = []
            if gateway is None:
                for cand in candidates:
                    try:
                        await self._send_single(cand, opcode, parameters)
                    except DaemonError as exc:
                        last_error = str(exc)
                        if not exc.retryable:
                            stopped = True
                            break
                        continue
                    gateway = cand
                    sent_this_step.append(cand)
                    break
                if gateway is None:
                    return 502, {
                        "ok": False,
                        "target": light.name,
                        "is_group": True,
                        "acknowledged": False,
                        "relayed_unacknowledged": True,
                        "error": last_error or f"group {light.name}: no member accepted a connection",
                        "unaddressable": unaddressable,
                    }
                relayed = [addr for addr in addressable if addr != gateway]
                targets: list[tuple[str, int | None]] = [(addr, addressable[addr][0]) for addr in relayed]
            else:
                targets = [(gateway, None)] + [(addr, addressable[addr][0]) for addr in relayed]

            for addr, target_mesh in targets:
                try:
                    await request_daemon(
                        self._daemon_payload(gateway, opcode, parameters, target_mesh_address=target_mesh),
                        socket_path=socket_path_for_address(gateway),
                    )
                except DaemonError as exc:
                    stopped = True
                    last_error = str(exc)
                    break
                sent_this_step.append(addr)

            sent_members = sent_this_step
            if stopped:
                break
            if delay_s > 0 and step_index + 1 < len(steps):
                await asyncio.sleep(delay_s)

        ok = not stopped and not unaddressable
        status_code = 200 if ok else 502
        return status_code, {
            "ok": ok,
            "target": light.name,
            "is_group": True,
            "gateway": gateway,
            "sent": sent_members,
            "unaddressable": unaddressable,
            "acknowledged": not stopped,
            "relayed_unacknowledged": bool(relayed),
            **({"error": last_error} if last_error else {}),
        }

    async def execute_action(
        self,
        target: str,
        action: str,
        body: dict[str, Any] | None = None,
        *,
        require_group: bool = False,
    ) -> tuple[int, dict[str, Any]]:
        """Execute a validated control action against one light or a group."""

        payload = body or {}
        resolved = self._resolve_target(target, require_group=require_group)

        if action == "daemon/stop":
            stopped = []
            for addr in resolved.addresses:
                try:
                    await request_daemon(
                        {"type": "stop"},
                        start_if_needed=False,
                        socket_path=socket_path_for_address(addr),
                    )
                    stopped.append(addr)
                except DaemonError:
                    pass
            return 200, {"ok": True, "target": target, "stopped": stopped}

        steps: list[tuple[int, bytes, float]] = []
        if action == "on":
            steps.append((COMMAND_ON_OFF, on_parameters(), 0.0))
        elif action == "off":
            steps.append((COMMAND_ON_OFF, off_parameters(), 0.0))
        elif action == "color":
            raw_color = payload.get("color")
            if isinstance(raw_color, (list, tuple)) and len(raw_color) == 3:
                red, green, blue = (int(c) for c in raw_color)
            elif isinstance(raw_color, str):
                red, green, blue = parse_color(raw_color)
            else:
                raise TelinkProtocolError("'color' must be a colour name, RRGGBB hex, or [r, g, b]")
            brightness = int(payload.get("brightness", 100))
            steps.append((COMMAND_RGB, rgb_parameters(red, green, blue, brightness), 0.0))
        elif action == "white":
            brightness = int(payload.get("brightness", 100))
            steps.append((COMMAND_WHITE, white_parameters(brightness), 0.0))
        elif action == "scene":
            scene_name = payload.get("scene")
            if not isinstance(scene_name, str) or not scene_name.strip():
                raise ConfigError("'scene' must be a saved scene name")
            program = config.load_scene(scene_name)
            if count_commands(program) is None:
                raise ConfigError(f"scene {scene_name!r} does not finish on its own and cannot run via the bridge")

            collected: list[tuple[int, bytes, float]] = []

            async def collect_cmd(cmd: LightCommand) -> None:
                collected.append((cmd.opcode, cmd.parameters, 0.0))

            async def collect_wait(delay: Any) -> None:
                if collected:
                    op, par, prev_wait = collected[-1]
                    collected[-1] = (op, par, prev_wait + float(delay.seconds))

            await execute_script(program, send_command=collect_cmd, wait=collect_wait)
            steps = collected
        else:
            return 404, {"ok": False, "error": f"unknown action {action!r}"}

        if resolved.is_group:
            code, result = await self._send_group(resolved, steps)
            await self._publish_ack(target, result)
            return code, result

        address = resolved.addresses[0]
        last_resp: dict[str, Any] = {}
        for index, (opcode, params, delay_s) in enumerate(steps):
            last_resp = await self._send_single(address, opcode, params)
            if delay_s > 0 and index + 1 < len(steps):
                await asyncio.sleep(delay_s)

        result = {
            "ok": True,
            "target": target,
            "address": last_resp.get("address", address),
            "mesh_address": last_resp.get("mesh_address"),
            "acknowledged": True,
            "reused": bool(last_resp.get("reused")),
        }
        await self._publish_ack(target, result)
        return 200, result

    async def read_state(
        self, target: str, *, seconds: float = 5.0, stop_daemon: bool = False
    ) -> tuple[int, dict[str, Any]]:
        """Read confirmed ``0xDB`` status for a single light (never guesses from sent commands)."""

        if seconds <= 0:
            raise BleMeshError("seconds must be positive")
        resolved = self._resolve_target(target)
        if resolved.is_group:
            return 400, {"ok": False, "error": "state readback works on a single light, not a group"}
        address = resolved.addresses[0]
        sock = socket_path_for_address(address)

        daemon_running = False
        try:
            await request_daemon({"type": "status"}, start_if_needed=False, socket_path=sock)
            daemon_running = True
        except DaemonError:
            daemon_running = False

        if daemon_running:
            if not stop_daemon:
                return 409, {
                    "ok": False,
                    "error": f"a keepalive daemon holds the connection to {address}; pass stop_daemon=true first",
                }
            with contextlib.suppress(DaemonError):
                await request_daemon({"type": "stop"}, start_if_needed=False, socket_path=sock)
            await asyncio.sleep(0.1)

        capture = await capture_status(
            address,
            mesh_name=self.options.mesh_name,
            password=self.options.password,
            scan_timeout=self.options.scan_timeout,
            connect_timeout=self.options.connect_timeout,
            listen_seconds=seconds,
            query=True,
            stop_at_status=True,
        )
        state_name = "unknown"
        if capture.status is not None:
            state_name = "on" if capture.status.is_on else "off"

        payload: dict[str, Any] = {
            "ok": True,
            "target": target,
            "address": capture.info.address,
            "mesh_address": capture.info.mesh_address,
            "state": state_name,
            "reported": _status_to_dict(capture.status),
        }
        if capture.status is not None:
            await self._publish_confirmed_state(target, capture.status)
        return 200, payload

    async def _publish_ack(self, target: str, result: dict[str, Any]) -> None:
        client = self._mqtt_client
        if client is None or not client.is_connected:
            return
        topic = f"{self.options.mqtt_prefix}/{target}/ack"
        with contextlib.suppress(MqttError, OSError):
            await client.publish(topic, json.dumps(result))

    async def _publish_confirmed_state(self, target: str, status: LightStatus) -> None:
        client = self._mqtt_client
        if client is None or not client.is_connected:
            return
        ha_payload: dict[str, Any] = {
            "state": "ON" if status.is_on else "OFF",
            "brightness": status.brightness,
        }
        if status.is_on:
            if (status.red, status.green, status.blue) != (0, 0, 0):
                ha_payload["color_mode"] = "rgb"
                ha_payload["color"] = {"r": status.red, "g": status.green, "b": status.blue}
            elif status.white > 0:
                ha_payload["color_mode"] = "white"
        topic = f"{self.options.mqtt_prefix}/{target}/state"
        with contextlib.suppress(MqttError, OSError):
            await client.publish(topic, json.dumps(ha_payload), retain=False)

    async def handle_http_request(
        self,
        method: str,
        raw_target: str,
        headers: dict[str, str],
        body_bytes: bytes,
    ) -> tuple[int, dict[str, Any]]:
        """Route one parsed HTTP request and return ``(status_code, json_payload)``."""

        if self.options.token is not None:
            auth = headers.get("authorization", "")
            expected = f"Bearer {self.options.token}"
            if not hmac.compare_digest(auth, expected):
                return 401, {"ok": False, "error": "unauthorized"}

        path, _, query_string = raw_target.partition("?")
        query = parse_qs(query_string)
        segments = [unquote(part) for part in path.split("/") if part]

        try:
            if method == "GET" and segments == ["health"]:
                return 200, {"ok": True, "service": "blemeshctl"}
            if method == "GET" and segments == ["lights"]:
                reg = config.load_lights()
                return 200, {
                    "ok": True,
                    "aliases": dict(sorted(reg.aliases.items())),
                    "groups": {k: list(v) for k, v in sorted(reg.groups.items())},
                }
            if method == "GET" and segments == ["scenes"]:
                return 200, {"ok": True, "scenes": config.list_scenes()}
            if method == "GET" and segments == ["scan"]:
                timeout = float(query.get("timeout", ["8"])[0])
                if timeout <= 0:
                    return 400, {"ok": False, "error": "timeout must be positive"}
                lights = await discover_lights(timeout)
                reg = config.load_lights()
                by_addr: dict[str, list[str]] = {}
                for name, addr in sorted(reg.aliases.items()):
                    by_addr.setdefault(addr, []).append(name)
                return 200, {
                    "ok": True,
                    "lights": [
                        {
                            "address": item.info.address,
                            "name": item.info.name,
                            "mesh_uuid": item.info.mesh_uuid,
                            "mesh_address": item.info.mesh_address,
                            "product_uuid": item.info.product_uuid,
                            "status": item.info.status,
                            "rssi": item.info.rssi,
                            "aliases": by_addr.get(item.info.address.upper(), []),
                        }
                        for item in lights
                    ],
                }
            if method == "GET" and len(segments) == 3 and segments[0] == "lights" and segments[2] == "state":
                seconds = float(query.get("seconds", ["5"])[0])
                stop_daemon = query.get("stop_daemon", ["false"])[0].lower() in ("1", "true", "yes")
                return await self.read_state(segments[1], seconds=seconds, stop_daemon=stop_daemon)

            if method == "POST" and len(segments) >= 3 and segments[0] in ("lights", "groups"):
                require_group = segments[0] == "groups"
                target = segments[1]
                action = "/".join(segments[2:])
                body: dict[str, Any] = {}
                if body_bytes.strip():
                    parsed = json.loads(body_bytes.decode("utf-8"))
                    if not isinstance(parsed, dict):
                        return 400, {"ok": False, "error": "JSON body must be an object"}
                    body = parsed
                return await self.execute_action(target, action, body, require_group=require_group)

            return 404, {"ok": False, "error": "not found"}
        except (ConfigError, TelinkProtocolError, ScriptError, ValueError) as exc:
            return 400, {"ok": False, "error": str(exc)}
        except (BleMeshError, DaemonError) as exc:
            return 502, {"ok": False, "error": str(exc)}

    async def _serve_http_client(
        self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter
    ) -> None:
        try:
            header_data = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=10.0)
        except (asyncio.IncompleteReadError, asyncio.LimitOverrunError, TimeoutError, OSError):
            writer.close()
            with contextlib.suppress(OSError):
                await writer.wait_closed()
            return

        if len(header_data) > MAX_HEADER_BYTES:
            await self._write_http_response(writer, 431, {"ok": False, "error": "headers too large"})
            return

        lines = header_data.decode("latin-1").split("\r\n")
        request_line = lines[0].split(" ")
        if len(request_line) != 3:
            await self._write_http_response(writer, 400, {"ok": False, "error": "invalid HTTP request line"})
            return
        method, raw_target, _ = request_line
        headers: dict[str, str] = {}
        for line in lines[1:]:
            if not line or ":" not in line:
                continue
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()

        body_bytes = b""
        if "content-length" in headers:
            try:
                content_length = int(headers["content-length"])
            except ValueError:
                await self._write_http_response(writer, 400, {"ok": False, "error": "invalid Content-Length"})
                return
            if content_length < 0 or content_length > MAX_BODY_BYTES:
                await self._write_http_response(writer, 413, {"ok": False, "error": "request body too large"})
                return
            if content_length > 0:
                try:
                    body_bytes = await asyncio.wait_for(reader.readexactly(content_length), timeout=10.0)
                except (asyncio.IncompleteReadError, TimeoutError):
                    await self._write_http_response(writer, 400, {"ok": False, "error": "incomplete request body"})
                    return

        status_code, payload = await self.handle_http_request(method.upper(), raw_target, headers, body_bytes)
        await self._write_http_response(writer, status_code, payload)

    async def _write_http_response(
        self, writer: asyncio.StreamWriter, status_code: int, payload: dict[str, Any]
    ) -> None:
        reasons = {
            200: "OK",
            400: "Bad Request",
            401: "Unauthorized",
            404: "Not Found",
            409: "Conflict",
            413: "Payload Too Large",
            431: "Request Header Fields Too Large",
            502: "Bad Gateway",
        }
        body = (json.dumps(payload) + "\n").encode("utf-8")
        response = (
            f"HTTP/1.1 {status_code} {reasons.get(status_code, 'Error')}\r\n"
            f"Content-Type: application/json; charset=utf-8\r\n"
            f"Content-Length: {len(body)}\r\n"
            "Cache-Control: no-store\r\n"
            "Connection: close\r\n\r\n"
        ).encode("ascii") + body
        try:
            writer.write(response)
            await writer.drain()
        except OSError:
            pass
        finally:
            writer.close()
            with contextlib.suppress(OSError):
                await writer.wait_closed()

    async def handle_mqtt_message(self, message: MqttPublishMessage) -> None:
        """Handle one MQTT message on ``<prefix>/<target>/set`` or ``<prefix>/<target>/command``."""

        prefix = self.options.mqtt_prefix.rstrip("/")
        if not message.topic.startswith(prefix + "/"):
            return
        rest = message.topic[len(prefix) + 1 :]
        parts = rest.split("/")
        if len(parts) != 2:
            return
        target, kind = parts
        text = message.payload.decode("utf-8", errors="replace").strip()

        try:
            if kind == "set":
                await self._handle_mqtt_set(target, text)
            elif kind == "command":
                await self._handle_mqtt_text(target, text)
        except (ConfigError, TelinkProtocolError, ScriptError, BleMeshError, DaemonError, ValueError) as exc:
            await self._publish_ack(target, {"ok": False, "target": target, "error": str(exc)})

    async def _handle_mqtt_set(self, target: str, text: str) -> None:
        if text.upper() in ("ON", "OFF"):
            await self.execute_action(target, text.lower())
            return
        data = json.loads(text)
        if not isinstance(data, dict):
            raise ValueError("MQTT JSON payload must be an object")
        state = str(data.get("state", "ON")).upper()
        if state == "OFF":
            await self.execute_action(target, "off")
            return
        scene = data.get("scene") or data.get("effect")
        if isinstance(scene, str) and scene:
            await self.execute_action(target, "scene", {"scene": scene})
            return

        if "brightness_pct" in data:
            brightness = max(1, min(100, int(data["brightness_pct"])))
        elif "brightness" in data:
            raw_b = int(data["brightness"])
            # Home Assistant MQTT JSON lights send 0..255 by default.
            brightness = max(1, min(100, int(raw_b * 100 / 255 + 0.5))) if raw_b > 100 else max(1, raw_b)
        else:
            brightness = 100

        color = data.get("color")
        if isinstance(color, dict):
            await self.execute_action(
                target,
                "color",
                {"color": [int(color["r"]), int(color["g"]), int(color["b"])], "brightness": brightness},
            )
            return
        if isinstance(color, str):
            await self.execute_action(target, "color", {"color": color, "brightness": brightness})
            return
        if data.get("color_mode") == "white" or data.get("white_value") is not None:
            await self.execute_action(target, "white", {"brightness": brightness})
            return
        if "brightness" in data or "brightness_pct" in data:
            await self.execute_action(target, "white", {"brightness": brightness})
            return
        await self.execute_action(target, "on")

    async def _handle_mqtt_text(self, target: str, text: str) -> None:
        words = text.split()
        if not words:
            return
        cmd = words[0].lower()
        if cmd in ("on", "off"):
            await self.execute_action(target, cmd)
        elif cmd == "color" and len(words) in (2, 3):
            brightness = int(words[2]) if len(words) == 3 else 100
            await self.execute_action(target, "color", {"color": words[1], "brightness": brightness})
        elif cmd == "white" and len(words) in (1, 2):
            brightness = int(words[1]) if len(words) == 2 else 100
            await self.execute_action(target, "white", {"brightness": brightness})
        elif cmd == "scene" and len(words) == 2:
            await self.execute_action(target, "scene", {"scene": words[1]})
        elif cmd == "state":
            await self.read_state(target)
        else:
            raise ValueError(f"unsupported MQTT command {text!r}")

    def build_ha_discovery_configs(self) -> list[tuple[str, dict[str, Any]]]:
        """Build retained Home Assistant MQTT discovery payloads for configured lights & groups."""

        reg = config.load_lights()
        scenes = config.list_scenes()
        prefix = self.options.mqtt_prefix.rstrip("/")
        disc_prefix = self.options.ha_discovery_prefix.rstrip("/")
        entries: list[tuple[str, dict[str, Any]]] = []
        for name in [*sorted(reg.aliases), *sorted(reg.groups)]:
            uid = f"blemeshctl_{_safe_discovery_id(name)}"
            payload: dict[str, Any] = {
                "name": name,
                "unique_id": uid,
                "schema": "json",
                "optimistic": False,
                "supported_color_modes": ["rgb", "white"],
                "brightness": True,
                "brightness_scale": 100,
                "availability_topic": f"{prefix}/bridge/status",
                "payload_available": "online",
                "payload_not_available": "offline",
                "command_topic": f"{prefix}/{name}/set",
                "state_topic": f"{prefix}/{name}/state",
            }
            if scenes:
                payload["effect"] = True
                payload["effect_list"] = scenes
            entries.append((f"{disc_prefix}/light/{uid}/config", payload))
        return entries

    async def start(self) -> None:
        """Start the HTTP listener and optional MQTT client."""

        if not self.options.enable_http and not self.options.mqtt_broker:
            raise BridgeError("at least one of HTTP or MQTT must be enabled")

        if self.options.enable_http:
            self._http_server = await asyncio.start_server(
                self._serve_http_client,
                host=self.options.http_host,
                port=self.options.http_port,
            )

        if self.options.mqtt_broker:
            prefix = self.options.mqtt_prefix.rstrip("/")
            client = MqttClient(
                self.options.mqtt_broker,
                port=self.options.mqtt_port,
                username=self.options.mqtt_username,
                password=self.options.mqtt_password,
                use_tls=self.options.mqtt_tls,
                will_topic=f"{prefix}/bridge/status",
                will_payload=b"offline",
                will_retain=True,
            )
            await client.connect()
            self._mqtt_client = client
            await client.publish(f"{prefix}/bridge/status", b"online", retain=True)
            await client.subscribe([(f"{prefix}/+/set", 0), (f"{prefix}/+/command", 0)])
            if self.options.ha_discovery:
                for topic, cfg in self.build_ha_discovery_configs():
                    await client.publish(topic, json.dumps(cfg), retain=True)

    async def serve_forever(self) -> None:
        """Run HTTP and/or MQTT loops until cancelled."""

        await self.start()
        try:
            tasks: list[asyncio.Task[Any]] = []
            if self._http_server is not None:
                tasks.append(asyncio.create_task(self._http_server.serve_forever()))
            if self._mqtt_client is not None:
                tasks.append(asyncio.create_task(self._mqtt_client.run_forever(self.handle_mqtt_message)))
            await asyncio.gather(*tasks)
        finally:
            await self.close()

    async def close(self) -> None:
        if self._http_server is not None:
            self._http_server.close()
            with contextlib.suppress(OSError):
                await self._http_server.wait_closed()
            self._http_server = None
        if self._mqtt_client is not None:
            prefix = self.options.mqtt_prefix.rstrip("/")
            if self._mqtt_client.is_connected:
                with contextlib.suppress(MqttError, OSError):
                    await self._mqtt_client.publish(f"{prefix}/bridge/status", b"offline", retain=True)
            await self._mqtt_client.close()
            self._mqtt_client = None
