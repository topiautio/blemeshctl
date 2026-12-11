from __future__ import annotations

import asyncio
import json
import os
import tempfile
import unittest
from pathlib import Path
from typing import Any
from unittest.mock import AsyncMock, patch

from blemeshctl import config
from blemeshctl.bridge import BridgeError, BridgeOptions, MeshBridge, validate_bind_security
from blemeshctl.client import DiscoveredLight, StatusCapture
from blemeshctl.daemon import DaemonError
from blemeshctl.mqtt import MqttPublishMessage
from blemeshctl.protocol import (
    COMMAND_ON_OFF,
    COMMAND_RGB,
    COMMAND_WHITE,
    AdvertisementInfo,
    LightStatus,
    off_parameters,
    on_parameters,
    rgb_parameters,
    white_parameters,
)

DESK = "A4:C1:38:93:1B:72"
SHELF = "00:11:22:33:44:55"
SECRET_MESH = "secret-mesh-name"
SECRET_PASSWORD = "secret-password-value"


async def _http_call(
    port: int,
    method: str,
    path: str,
    *,
    body: dict[str, Any] | None = None,
    token: str | None = None,
) -> tuple[int, dict[str, Any]]:
    reader, writer = await asyncio.open_connection("127.0.0.1", port)
    try:
        raw_body = b"" if body is None else json.dumps(body).encode("utf-8")
        headers = [
            f"{method} {path} HTTP/1.1",
            f"Host: 127.0.0.1:{port}",
            f"Content-Length: {len(raw_body)}",
            "Content-Type: application/json",
            "Connection: close",
        ]
        if token is not None:
            headers.append(f"Authorization: Bearer {token}")
        req = ("\r\n".join(headers) + "\r\n\r\n").encode("ascii") + raw_body
        writer.write(req)
        await writer.drain()
        raw = await reader.read()
    finally:
        writer.close()
        await writer.wait_closed()
    head, _, payload = raw.partition(b"\r\n\r\n")
    status_line = head.decode("latin-1").split("\r\n", 1)[0]
    status_code = int(status_line.split(" ")[1])
    return status_code, json.loads(payload.decode("utf-8"))


class BridgeSecurityTests(unittest.TestCase):
    def test_non_loopback_bind_requires_token(self) -> None:
        validate_bind_security("127.0.0.1", None)
        validate_bind_security("localhost", None)
        validate_bind_security("::1", None)
        validate_bind_security("0.0.0.0", "secret-token")
        with self.assertRaisesRegex(BridgeError, "requires --token"):
            validate_bind_security("0.0.0.0", None)
        with self.assertRaisesRegex(BridgeError, "requires --token"):
            validate_bind_security("192.168.1.50", None)


class BridgeHttpAndMqttTests(unittest.TestCase):
    def setUp(self) -> None:
        super().setUp()
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        env = patch.dict(
            os.environ,
            {"XDG_CONFIG_HOME": str(self.root / "config"), "XDG_RUNTIME_DIR": str(self.root / "run")},
        )
        env.start()
        self.addCleanup(env.stop)
        config.add_alias("desk", DESK)
        config.add_alias("shelf", SHELF)
        config.add_group("office", ["desk", "shelf"])
        config.save_scene("evening", "color ff8800 40\n")
        config.save_scene("party", "on\nloop:\n  rainbow 100ms\n")

    def test_http_auth_rest_endpoints_state_and_no_credential_leaks(self) -> None:
        daemon_calls: list[dict[str, Any]] = []
        daemon_active = True

        async def fake_request_daemon(
            payload: dict[str, Any], *, start_if_needed: bool = True, socket_path: Path | None = None
        ) -> dict[str, Any]:
            nonlocal daemon_active
            if payload["type"] == "status":
                if not daemon_active:
                    raise DaemonError("no keepalive daemon is running")
                return {"ok": True, "connected": True, "address": DESK, "mesh_address": 0x67, "idle_timeout": 60.0}
            if payload["type"] == "stop":
                daemon_active = False
                return {"ok": True}
            daemon_calls.append(payload)
            return {
                "ok": True,
                "address": payload["address"],
                "mesh_address": 0x67,
                "reused": False,
                "idle_timeout": 60.0,
            }

        discovered = [
            DiscoveredLight(object(), AdvertisementInfo(DESK, "BleMesh", 0x0211, 0x0004, 1, 0x0101, -45)),
            DiscoveredLight(object(), AdvertisementInfo(SHELF, "BleMesh", 0x0211, 0x0004, 1, 0x0102, -55)),
        ]
        capture = StatusCapture(
            AdvertisementInfo(DESK, "BleMesh", 0x0211, 0x0004, 1, 0x0101, -45),
            LightStatus(0x0101, 70, 0x12, 0x34, 0x56, 0),
            [],
        )

        async def scenario() -> None:
            bridge = MeshBridge(
                BridgeOptions(
                    http_host="127.0.0.1",
                    http_port=0,
                    token="top-secret-token",
                    mesh_name=SECRET_MESH,
                    password=SECRET_PASSWORD,
                )
            )
            with (
                patch("blemeshctl.bridge.request_daemon", side_effect=fake_request_daemon),
                patch("blemeshctl.bridge.discover_lights", new=AsyncMock(return_value=discovered)),
                patch("blemeshctl.bridge.capture_status", new=AsyncMock(return_value=capture)),
            ):
                await bridge.start()
                port = bridge.http_port
                try:
                    # Unauthorized without token or with wrong token
                    self.assertEqual((await _http_call(port, "GET", "/health"))[0], 401)
                    self.assertEqual((await _http_call(port, "GET", "/health", token="wrong"))[0], 401)

                    # Authorized GET endpoints
                    code, health = await _http_call(port, "GET", "/health", token="top-secret-token")
                    self.assertEqual((code, health["ok"]), (200, True))

                    code, lights = await _http_call(port, "GET", "/lights", token="top-secret-token")
                    self.assertEqual(code, 200)
                    self.assertEqual(lights["aliases"], {"desk": DESK, "shelf": SHELF})

                    code, scenes = await _http_call(port, "GET", "/scenes", token="top-secret-token")
                    self.assertEqual((code, scenes["scenes"]), (200, ["evening", "party"]))

                    # POST single light color & scene
                    code, resp = await _http_call(
                        port,
                        "POST",
                        "/lights/desk/color",
                        body={"color": "ff8800", "brightness": 55},
                        token="top-secret-token",
                    )
                    self.assertEqual((code, resp["acknowledged"]), (200, True))
                    self.assertNotIn(SECRET_MESH, json.dumps(resp))
                    self.assertNotIn(SECRET_PASSWORD, json.dumps(resp))
                    self.assertEqual(daemon_calls[-1]["opcode"], COMMAND_RGB)
                    self.assertEqual(daemon_calls[-1]["parameters"], rgb_parameters(255, 136, 0, 55).hex())

                    code, resp = await _http_call(
                        port,
                        "POST",
                        "/lights/desk/scene",
                        body={"scene": "evening"},
                        token="top-secret-token",
                    )
                    self.assertEqual(code, 200)
                    self.assertEqual(daemon_calls[-1]["parameters"], rgb_parameters(255, 136, 0, 40).hex())

                    # Endless scene is rejected with 400
                    code, resp = await _http_call(
                        port,
                        "POST",
                        "/lights/desk/scene",
                        body={"scene": "party"},
                        token="top-secret-token",
                    )
                    self.assertEqual(code, 400)

                    # Group POST relays through strongest member
                    code, resp = await _http_call(
                        port,
                        "POST",
                        "/groups/office/off",
                        body={},
                        token="top-secret-token",
                    )
                    self.assertEqual((code, resp["ok"], resp["relayed_unacknowledged"]), (200, True, True))

                    # State readback refuses when daemon holds connection (409), succeeds with stop_daemon=true
                    code, _ = await _http_call(port, "GET", "/lights/desk/state", token="top-secret-token")
                    self.assertEqual(code, 409)

                    code, state_resp = await _http_call(
                        port, "GET", "/lights/desk/state?stop_daemon=true", token="top-secret-token"
                    )
                    self.assertEqual(code, 200)
                    self.assertEqual(state_resp["state"], "on")
                    self.assertEqual(state_resp["reported"]["rgb"], "#123456")
                    self.assertNotIn(SECRET_MESH, json.dumps(state_resp))
                    self.assertNotIn(SECRET_PASSWORD, json.dumps(state_resp))

                    # Group state readback is refused
                    code, _ = await _http_call(port, "GET", "/lights/office/state", token="top-secret-token")
                    self.assertEqual(code, 400)
                finally:
                    await bridge.close()

        asyncio.run(scenario())

    def test_mqtt_commands_confirmed_only_state_and_ha_discovery(self) -> None:
        published: list[tuple[str, str, bool]] = []
        daemon_calls: list[dict[str, Any]] = []

        class FakeMqtt:
            is_connected = True

            async def publish(self, topic: str, payload: bytes | str, *, qos: int = 0, retain: bool = False) -> None:
                text = payload.decode("utf-8") if isinstance(payload, bytes) else payload
                published.append((topic, text, retain))

        async def fake_request_daemon(
            payload: dict[str, Any], *, start_if_needed: bool = True, socket_path: Path | None = None
        ) -> dict[str, Any]:
            if payload["type"] == "status":
                raise DaemonError("no daemon")
            daemon_calls.append(payload)
            return {"ok": True, "address": payload["address"], "mesh_address": 0x67, "reused": False, "idle_timeout": 60.0}

        capture_unknown = StatusCapture(
            AdvertisementInfo(DESK, "BleMesh", 0x0211, 0x0004, 1, 0x0101, -45),
            None,
            [],
        )
        capture_on = StatusCapture(
            AdvertisementInfo(DESK, "BleMesh", 0x0211, 0x0004, 1, 0x0101, -45),
            LightStatus(0x0101, 60, 0, 0, 0, 255),
            [],
        )

        async def scenario() -> None:
            bridge = MeshBridge(BridgeOptions(enable_http=False, mqtt_broker="localhost", ha_discovery=True))
            bridge._mqtt_client = FakeMqtt()  # type: ignore[assignment]

            # HA discovery includes both alias & group, optimistic=False, and finite/all scene list
            configs = dict(bridge.build_ha_discovery_configs())
            self.assertIn("homeassistant/light/blemeshctl_desk/config", configs)
            self.assertIn("homeassistant/light/blemeshctl_office/config", configs)
            self.assertFalse(configs["homeassistant/light/blemeshctl_desk/config"]["optimistic"])

            with (
                patch("blemeshctl.bridge.request_daemon", side_effect=fake_request_daemon),
                patch("blemeshctl.bridge.capture_status", side_effect=[capture_unknown, capture_on]),
            ):
                # HA JSON RGB command (brightness 255 -> 100)
                await bridge.handle_mqtt_message(
                    MqttPublishMessage(
                        "blemeshctl/desk/set",
                        b'{"state":"ON","color":{"r":10,"g":20,"b":30},"brightness":255}',
                        0,
                        False,
                        None,
                    )
                )
                self.assertEqual(daemon_calls[-1]["opcode"], COMMAND_RGB)
                self.assertEqual(daemon_calls[-1]["parameters"], rgb_parameters(10, 20, 30, 100).hex())
                # Sending a command publishes /ack ONLY, NEVER /state (#21)
                self.assertTrue(any(t == "blemeshctl/desk/ack" for t, _, _ in published))
                self.assertFalse(any(t == "blemeshctl/desk/state" for t, _, _ in published))

                # Plain text white & off commands
                await bridge.handle_mqtt_message(MqttPublishMessage("blemeshctl/desk/command", b"white 60", 0, False, None))
                self.assertEqual(daemon_calls[-1]["opcode"], COMMAND_WHITE)
                self.assertEqual(daemon_calls[-1]["parameters"], white_parameters(60).hex())

                await bridge.handle_mqtt_message(MqttPublishMessage("blemeshctl/desk/command", b"off", 0, False, None))
                self.assertEqual(daemon_calls[-1]["opcode"], COMMAND_ON_OFF)
                self.assertEqual(daemon_calls[-1]["parameters"], off_parameters().hex())

                # Unknown state readback publishes NO /state message
                await bridge.handle_mqtt_message(MqttPublishMessage("blemeshctl/desk/command", b"state", 0, False, None))
                self.assertFalse(any(t == "blemeshctl/desk/state" for t, _, _ in published))

                # Confirmed 0xDB readback publishes /state
                await bridge.handle_mqtt_message(MqttPublishMessage("blemeshctl/desk/command", b"state", 0, False, None))
                state_msgs = [json.loads(p) for t, p, _ in published if t == "blemeshctl/desk/state"]
                self.assertEqual(state_msgs, [{"state": "ON", "brightness": 60, "color_mode": "white"}])

                # Also verify on command parameter sanity
                await bridge.handle_mqtt_message(MqttPublishMessage("blemeshctl/desk/set", b"ON", 0, False, None))
                self.assertEqual(daemon_calls[-1]["parameters"], on_parameters().hex())

        asyncio.run(scenario())


if __name__ == "__main__":
    unittest.main()
