from __future__ import annotations

import asyncio
import struct
import unittest

from blemeshctl.mqtt import (
    PACKET_CONNACK,
    PACKET_CONNECT,
    PACKET_DISCONNECT,
    PACKET_PINGREQ,
    PACKET_PINGRESP,
    PACKET_PUBACK,
    PACKET_PUBLISH,
    PACKET_SUBACK,
    PACKET_SUBSCRIBE,
    MqttClient,
    MqttError,
    MqttPublishMessage,
    build_connect,
    build_publish,
    build_subscribe,
    decode_remaining_length,
    decode_utf8,
    encode_remaining_length,
    parse_publish,
    read_packet,
)


class MqttCodecTests(unittest.TestCase):
    def test_remaining_length_round_trips_across_boundaries(self) -> None:
        for value in (0, 127, 128, 16383, 16384, 2_097_151, 268_435_455):
            encoded = encode_remaining_length(value)
            decoded, offset = decode_remaining_length(encoded)
            self.assertEqual((decoded, offset), (value, len(encoded)))

        with self.assertRaises(MqttError):
            encode_remaining_length(268_435_456)

    def test_build_connect_publish_and_subscribe_packets(self) -> None:
        conn = build_connect(
            "cid-1",
            keepalive=45,
            username="u1",
            password="p1",
            will_topic="blemeshctl/bridge/status",
            will_payload=b"offline",
            will_retain=True,
            will_qos=1,
        )
        self.assertEqual(conn[0] >> 4, PACKET_CONNECT)
        rem_len, offset = decode_remaining_length(conn, 1)
        self.assertEqual(rem_len, len(conn) - offset)
        proto, p = decode_utf8(conn, offset)
        self.assertEqual(proto, "MQTT")
        self.assertEqual(conn[p], 4)
        flags = conn[p + 1]
        self.assertEqual(flags, 0x02 | 0x04 | (1 << 3) | 0x20 | 0x80 | 0x40)

        pub = build_publish("blemeshctl/desk/set", b'{"state":"ON"}', qos=1, retain=True, packet_id=7)
        self.assertEqual(pub[0] >> 4, PACKET_PUBLISH)
        _, p_off = decode_remaining_length(pub, 1)
        msg = parse_publish(pub[0] & 0x0F, pub[p_off:])
        self.assertEqual(msg, MqttPublishMessage("blemeshctl/desk/set", b'{"state":"ON"}', 1, True, 7))

        sub = build_subscribe(3, [("blemeshctl/+/set", 0), ("blemeshctl/+/command", 1)])
        self.assertEqual(sub[0] >> 4, PACKET_SUBSCRIBE)
        self.assertEqual(sub[0] & 0x0F, 0x02)


class MqttLoopbackBrokerTests(unittest.TestCase):
    def test_connect_subscribe_publish_qos1_and_disconnect_against_mock_broker(self) -> None:
        async def scenario() -> None:
            broker_seen: list[tuple[int, bytes]] = []
            received_by_client: list[MqttPublishMessage] = []
            client_ready = asyncio.Event()

            async def handle_broker(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
                try:
                    # 1. Expect CONNECT -> send CONNACK(0)
                    pkt = await read_packet(reader)
                    broker_seen.append((pkt.packet_type, pkt.body))
                    writer.write(bytes((PACKET_CONNACK << 4, 2, 0, 0)))
                    await writer.drain()

                    # 2. Expect SUBSCRIBE -> send SUBACK
                    pkt = await read_packet(reader)
                    broker_seen.append((pkt.packet_type, pkt.body))
                    pid = struct.unpack_from("!H", pkt.body, 0)[0]
                    writer.write(bytes((PACKET_SUBACK << 4, 4)) + struct.pack("!H", pid) + b"\x00\x00")
                    await writer.drain()

                    # 3. Expect QoS1 PUBLISH -> send PUBACK, then push a QoS1 PUBLISH to client
                    pkt = await read_packet(reader)
                    broker_seen.append((pkt.packet_type, pkt.body))
                    pub = parse_publish(pkt.flags, pkt.body)
                    assert pub.packet_id is not None
                    writer.write(bytes((PACKET_PUBACK << 4, 2)) + struct.pack("!H", pub.packet_id))
                    writer.write(build_publish("blemeshctl/desk/set", b"ON", qos=1, packet_id=42))
                    await writer.drain()

                    # 4. Expect PUBACK for 42, then PINGREQ or DISCONNECT
                    while True:
                        pkt = await read_packet(reader)
                        broker_seen.append((pkt.packet_type, pkt.body))
                        if pkt.packet_type == PACKET_PINGREQ:
                            writer.write(bytes((PACKET_PINGRESP << 4, 0)))
                            await writer.drain()
                        elif pkt.packet_type == PACKET_DISCONNECT:
                            break
                except asyncio.IncompleteReadError:
                    pass
                finally:
                    writer.close()

            server = await asyncio.start_server(handle_broker, "127.0.0.1", 0)
            port = server.sockets[0].getsockname()[1]
            client = MqttClient("127.0.0.1", port, client_id="test-client", keepalive=60)
            try:
                await client.connect()
                loop_task = asyncio.create_task(
                    client.run_forever(
                        lambda msg: _record_and_set(received_by_client, msg, client_ready)
                    )
                )
                await client.subscribe([("blemeshctl/+/set", 0), ("blemeshctl/+/command", 0)])
                await client.publish("blemeshctl/desk/ack", b'{"ok":true}', qos=1)
                await asyncio.wait_for(client_ready.wait(), timeout=2.0)
                await asyncio.sleep(0.05)
                await client.close()
                await asyncio.wait_for(loop_task, timeout=2.0)
            finally:
                server.close()
                await server.wait_closed()

            self.assertEqual([t for t, _ in broker_seen], [PACKET_CONNECT, PACKET_SUBSCRIBE, PACKET_PUBLISH, PACKET_PUBACK, PACKET_DISCONNECT])
            self.assertEqual(len(received_by_client), 1)
            self.assertEqual(received_by_client[0].topic, "blemeshctl/desk/set")
            self.assertEqual(received_by_client[0].payload, b"ON")

        asyncio.run(scenario())

    def test_subscribe_and_qos1_publish_work_before_run_forever(self) -> None:
        async def scenario() -> None:
            received_by_client: list[MqttPublishMessage] = []
            client_ready = asyncio.Event()

            async def handle_broker(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
                try:
                    await read_packet(reader)  # CONNECT
                    writer.write(bytes((PACKET_CONNACK << 4, 2, 0, 0)))
                    await writer.drain()

                    sub_pkt = await read_packet(reader)
                    sub_pid = struct.unpack_from("!H", sub_pkt.body, 0)[0]
                    # Push an early retained-like message right before SUBACK arrives
                    writer.write(build_publish("blemeshctl/desk/set", b"EARLY", qos=0))
                    writer.write(bytes((PACKET_SUBACK << 4, 3)) + struct.pack("!H", sub_pid) + b"\x00")
                    await writer.drain()

                    pub_pkt = await read_packet(reader)
                    pub = parse_publish(pub_pkt.flags, pub_pkt.body)
                    assert pub.packet_id is not None
                    writer.write(bytes((PACKET_PUBACK << 4, 2)) + struct.pack("!H", pub.packet_id))
                    await writer.drain()

                    await read_packet(reader)  # DISCONNECT
                except asyncio.IncompleteReadError:
                    pass
                finally:
                    writer.close()

            server = await asyncio.start_server(handle_broker, "127.0.0.1", 0)
            port = server.sockets[0].getsockname()[1]
            client = MqttClient("127.0.0.1", port, client_id="startup-test", keepalive=60)
            try:
                await client.connect()
                await client.subscribe([("blemeshctl/+/set", 0)])
                await client.publish("blemeshctl/desk/ack", b"{}", qos=1)
                loop_task = asyncio.create_task(
                    client.run_forever(lambda msg: _record_and_set(received_by_client, msg, client_ready))
                )
                await asyncio.wait_for(client_ready.wait(), timeout=2.0)
                await client.close()
                await asyncio.wait_for(loop_task, timeout=2.0)
            finally:
                server.close()
                await server.wait_closed()

            self.assertEqual([msg.payload for msg in received_by_client], [b"EARLY"])

        asyncio.run(scenario())


async def _record_and_set(
    target: list[MqttPublishMessage], msg: MqttPublishMessage, event: asyncio.Event
) -> None:
    target.append(msg)
    event.set()


if __name__ == "__main__":
    unittest.main()
