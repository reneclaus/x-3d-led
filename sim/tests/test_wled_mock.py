"""Async tests for mock WLED HTTP + multi-packet UDP DDP server."""

import socket
import struct

import aiohttp
import pytest

from sim.wled_mock import DDP_FLAG_PUSH, DDP_FLAGS_VER1, MockWledServer


def build_ddp_packets(rgb: bytes, seq_start: int = 1, max_payload: int = 1440) -> list[bytes]:
    packets = []
    offset = 0
    seq = seq_start
    total = len(rgb)
    while offset < total:
        chunk_len = min(max_payload, total - offset)
        is_last = (offset + chunk_len) >= total
        flags = DDP_FLAGS_VER1 | (DDP_FLAG_PUSH if is_last else 0)
        header = struct.pack(">BBBBIH", flags, seq & 0x0F, 0x01, 0x01, offset, chunk_len)
        packets.append(header + rgb[offset : offset + chunk_len])
        offset += chunk_len
        seq = (seq % 15) + 1
    return packets


@pytest.mark.asyncio
async def test_mock_wled_http_and_multipacket_ddp():
    server = MockWledServer(led_count=500, host="127.0.0.1", http_port=0, ddp_port=0)
    http_port, ddp_port = await server.start()
    try:
        async with aiohttp.ClientSession() as session:
            async with session.get(f"http://127.0.0.1:{http_port}/json/info") as resp:
                assert resp.status == 200
                info = await resp.json()
                assert info["leds"]["count"] == 500

            async with session.post(
                f"http://127.0.0.1:{http_port}/json/state",
                json={"on": True, "bri": 90, "lor": 1},
            ) as resp:
                assert resp.status == 200
                st = await resp.json()
                assert st["bri"] == 90
                assert st["lor"] == 1

        # Send 500 RGB LEDs -> 1500 bytes -> 2 DDP packets (1440 + 60)
        rgb = bytearray(500 * 3)
        rgb[0:3] = bytes([10, 20, 30])
        rgb[499 * 3 : 500 * 3] = bytes([200, 150, 100])
        pkts = build_ddp_packets(bytes(rgb))
        assert len(pkts) == 2

        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            for pkt in pkts:
                sock.sendto(pkt, ("127.0.0.1", ddp_port))
        finally:
            sock.close()

        # Yield briefly for asyncio datagram loop
        import asyncio

        for _ in range(20):
            if server.state.frames_latched >= 1:
                break
            await asyncio.sleep(0.01)

        assert server.state.frames_latched == 1
        assert server.state.packets_received == 2
        assert server.state.malformed_packets == 0
        assert bytes(server.state.latched_rgb[0:3]) == bytes([10, 20, 30])
        assert bytes(server.state.latched_rgb[499 * 3 : 500 * 3]) == bytes([200, 150, 100])
    finally:
        await server.stop()
