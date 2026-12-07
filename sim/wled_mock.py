"""Mock WLED HTTP JSON + UDP DDP server with optional 3D Matplotlib tree viewer."""

from __future__ import annotations

import argparse
import asyncio
import json
import struct
import time
from dataclasses import dataclass, field

import numpy as np
from aiohttp import web

from sim.tree_generator import generate_tree

DDP_FLAGS_VER1 = 0x40
DDP_FLAG_PUSH = 0x01
DDP_HEADER_SIZE = 10


@dataclass
class MockWledState:
    led_count: int = 500
    name: str = "x-3d-led-mock-wled"
    version: str = "0.14.4-mock"
    mac: str = "aabbccddeeff"
    http_port: int = 8080
    ddp_port: int = 4048
    on: bool = True
    brightness: int = 255
    live_override: int = 0
    staging_rgb: bytearray = field(init=False)
    latched_rgb: bytearray = field(init=False)
    packets_received: int = 0
    frames_latched: int = 0
    malformed_packets: int = 0
    last_frame_time: float = 0.0

    def __post_init__(self) -> None:
        self.staging_rgb = bytearray(self.led_count * 3)
        self.latched_rgb = bytearray(self.led_count * 3)

    def handle_ddp_packet(self, data: bytes) -> bool:
        """Parses one 10-byte DDP packet. Returns True if PUSH latched a complete frame."""
        if len(data) < DDP_HEADER_SIZE:
            self.malformed_packets += 1
            return False

        flags, _seq_flags, data_type, dest_id, offset, length = struct.unpack(
            ">BBBBIB" if False else ">BBBBIH", data[:DDP_HEADER_SIZE]
        )
        # Validate version bits (0xC0 mask == 0x40)
        if (flags & 0xC0) != DDP_FLAGS_VER1 or data_type not in (0x01, 0x0B):
            self.malformed_packets += 1
            return False
        if dest_id not in (0x01, 0xFF):
            self.malformed_packets += 1
            return False
        if len(data) < DDP_HEADER_SIZE + length:
            self.malformed_packets += 1
            return False

        self.packets_received += 1
        max_bytes = self.led_count * 3
        if offset < max_bytes:
            copy_len = min(length, max_bytes - offset)
            self.staging_rgb[offset : offset + copy_len] = data[
                DDP_HEADER_SIZE : DDP_HEADER_SIZE + copy_len
            ]

        if (flags & DDP_FLAG_PUSH) != 0:
            self.latched_rgb[:] = self.staging_rgb
            self.frames_latched += 1
            self.last_frame_time = time.monotonic()
            return True
        return False


class _DdpProtocol(asyncio.DatagramProtocol):
    def __init__(self, state: MockWledState) -> None:
        self.state = state

    def datagram_received(self, data: bytes, addr: tuple[str, int]) -> None:
        self.state.handle_ddp_packet(data)


def create_http_app(state: MockWledState) -> web.Application:
    app = web.Application()

    async def get_info(_request: web.Request) -> web.Response:
        return web.json_response(
            {
                "ver": state.version,
                "vid": 2405180,
                "leds": {
                    "count": state.led_count,
                    "rgbw": False,
                    "wv": False,
                    "cct": False,
                    "pwr": 0,
                    "fps": 60,
                    "maxpwr": 0,
                    "maxseg": 16,
                },
                "name": state.name,
                "udpport": 21324,
                "live": state.live_override > 0 or (time.monotonic() - state.last_frame_time < 2.0),
                "lm": "DDP",
                "mac": state.mac,
                "ip": "127.0.0.1",
            }
        )

    def _state_payload() -> dict:
        return {
            "on": state.on,
            "bri": state.brightness,
            "lor": state.live_override,
            "mainseg": 0,
            "seg": [{"id": 0, "start": 0, "stop": state.led_count, "on": state.on}],
        }

    async def get_state(_request: web.Request) -> web.Response:
        return web.json_response(_state_payload())

    async def post_state(request: web.Request) -> web.Response:
        try:
            body = await request.json()
        except json.JSONDecodeError:
            return web.json_response({"error": "invalid json"}, status=400)

        if "on" in body:
            state.on = bool(body["on"])
        if "bri" in body:
            state.brightness = int(max(0, min(255, int(body["bri"]))))
        if "lor" in body:
            state.live_override = int(body["lor"])
        return web.json_response(_state_payload())

    async def get_all(request: web.Request) -> web.Response:
        info_resp = await get_info(request)
        info_dict = json.loads(info_resp.text)
        return web.json_response({"state": _state_payload(), "info": info_dict})

    app.router.add_get("/json/info", get_info)
    app.router.add_get("/json/state", get_state)
    app.router.add_post("/json/state", post_state)
    app.router.add_get("/json", get_all)
    return app


class MockWledServer:
    """Combines HTTP JSON server and UDP DDP receiver in a single asyncio lifecycle."""

    def __init__(
        self,
        led_count: int = 500,
        host: str = "127.0.0.1",
        http_port: int = 8080,
        ddp_port: int = 4048,
    ) -> None:
        self.host = host
        self.state = MockWledState(
            led_count=led_count,
            http_port=http_port,
            ddp_port=ddp_port,
        )
        self._runner: web.AppRunner | None = None
        self._udp_transport: asyncio.DatagramTransport | None = None

    async def start(self) -> tuple[int, int]:
        loop = asyncio.get_running_loop()
        app = create_http_app(self.state)
        self._runner = web.AppRunner(app)
        await self._runner.setup()
        site = web.TCPSite(self._runner, self.host, self.state.http_port)
        await site.start()
        # Resolve actual bound ephemeral port when http_port == 0
        bound_http_port = int(site._server.sockets[0].getsockname()[1])  # type: ignore[union-attr]
        self.state.http_port = bound_http_port

        transport, _ = await loop.create_datagram_endpoint(
            lambda: _DdpProtocol(self.state),
            local_addr=(self.host, self.state.ddp_port),
        )
        self._udp_transport = transport
        sockname = transport.get_extra_info("sockname")
        self.state.ddp_port = int(sockname[1])
        return self.state.http_port, self.state.ddp_port

    async def stop(self) -> None:
        if self._udp_transport is not None:
            self._udp_transport.close()
            self._udp_transport = None
        if self._runner is not None:
            await self._runner.cleanup()
            self._runner = None


async def _run_server(args: argparse.Namespace) -> None:
    server = MockWledServer(
        led_count=args.leds,
        host=args.host,
        http_port=args.http_port,
        ddp_port=args.ddp_port,
    )
    http_p, ddp_p = await server.start()
    print(
        f"Mock WLED running: http://{args.host}:{http_p}  "
        f"udp-ddp://{args.host}:{ddp_p}  leds={args.leds}"
    )

    viewer_task: asyncio.Task | None = None
    if args.viewer:
        viewer_task = asyncio.create_task(_viewer_loop(server.state))

    try:
        while True:
            await asyncio.sleep(2.0)
            print(
                f"[mock-wled] frames={server.state.frames_latched} "
                f"pkts={server.state.packets_received} "
                f"malformed={server.state.malformed_packets}"
            )
    except asyncio.CancelledError:
        pass
    finally:
        if viewer_task is not None:
            viewer_task.cancel()
        await server.stop()


async def _viewer_loop(state: MockWledState) -> None:
    import matplotlib.pyplot as plt

    tree = generate_tree(led_count=state.led_count, layout="helical", seed=42)
    plt.ion()
    fig = plt.figure(figsize=(6, 7))
    ax = fig.add_subplot(111, projection="3d")
    pts = tree.positions
    scatter = ax.scatter(pts[:, 0], pts[:, 1], pts[:, 2], s=18, c=np.zeros((state.led_count, 3)))
    ax.set_title("x-3d-led Mock WLED 3D Viewer")
    ax.set_xlim(-0.8, 0.8)
    ax.set_ylim(-0.8, 0.8)
    ax.set_zlim(0.0, 2.2)

    while True:
        rgb = np.frombuffer(bytes(state.latched_rgb), dtype=np.uint8).reshape(-1, 3) / 255.0
        scatter.set_color(rgb)
        fig.canvas.draw_idle()
        fig.canvas.flush_events()
        await asyncio.sleep(1.0 / 30.0)


def main() -> None:
    parser = argparse.ArgumentParser(description="Run local mock WLED HTTP + DDP server.")
    parser.add_argument("--leds", type=int, default=500)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--http-port", type=int, default=8080)
    parser.add_argument("--ddp-port", type=int, default=4048)
    parser.add_argument("--viewer", action="store_true", help="Show live 3D Matplotlib tree viewer")
    args = parser.parse_args()
    try:
        asyncio.run(_run_server(args))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
