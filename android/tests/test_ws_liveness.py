"""Tests for closing WebSocket sessions that died while the phone was idle
(android/app/src/main/python/ws_liveness.py)."""
import asyncio
import os
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, 'android', 'app', 'src', 'main', 'python'))

import ws_liveness  # noqa: E402
from proxy.raw_websocket import RawWebSocket  # noqa: E402

ws_liveness.install()


async def _serve(answer_pings: bool):
    """A WebSocket peer on 127.0.0.1 (no HTTP upgrade: the client speaks frames
    from the start) that answers pings with a pong, or ignores everything, like
    an upstream whose connection the network forgot."""
    async def handle(reader, writer):
        try:
            while True:
                head = await reader.readexactly(2)
                length = head[1] & 0x7F
                if length == 126:
                    length = int.from_bytes(await reader.readexactly(2), 'big')
                elif length == 127:
                    length = int.from_bytes(await reader.readexactly(8), 'big')
                await reader.readexactly(4 + length)  # client frames are masked
                if answer_pings and head[0] & 0x0F == RawWebSocket.OP_PING:
                    writer.write(bytes([0x80 | RawWebSocket.OP_PONG, 0]))
                    await writer.drain()
        except (asyncio.IncompleteReadError, ConnectionError):
            pass

    server = await asyncio.start_server(handle, '127.0.0.1', 0)
    return server, server.sockets[0].getsockname()[1]


async def _connect(port: int) -> RawWebSocket:
    reader, writer = await asyncio.open_connection('127.0.0.1', port)
    return RawWebSocket(reader, writer)


def test_a_session_that_answers_stays_and_a_silent_one_is_closed():
    async def run():
        live_server, live_port = await _serve(answer_pings=True)
        dead_server, dead_port = await _serve(answer_pings=False)
        live, dead = await _connect(live_port), await _connect(dead_port)
        # A connection reads from each, as the core's bridge does.
        readers = [asyncio.ensure_future(ws.recv()) for ws in (live, dead)]
        await asyncio.sleep(0.05)
        pinged, closed = await ws_liveness.probe(wait_s=0.5)
        assert (pinged, closed) == (2, 1)
        assert not live.writer.is_closing()
        assert dead.writer.is_closing()
        for task in readers:
            task.cancel()
        await asyncio.gather(*readers, return_exceptions=True)
        for ws in (live, dead):
            ws.writer.close()
        live_server.close()
        dead_server.close()

    asyncio.run(run())


def test_a_pooled_websocket_nothing_reads_from_is_left_alone():
    # Its pong would never be read, so it would look dead.
    async def run():
        server, port = await _serve(answer_pings=True)
        idle = await _connect(port)
        pinged, closed = await ws_liveness.probe(wait_s=0.2)
        assert (pinged, closed) == (0, 0)
        assert not idle.writer.is_closing()
        idle.writer.close()
        server.close()

    asyncio.run(run())


def test_a_large_frame_still_arriving_counts_as_alive():
    # A slow download: bytes keep coming, but no frame completes during the wait.
    async def run():
        async def handle(reader, writer):
            await reader.read(64)  # the ping
            writer.write(bytes([0x80 | RawWebSocket.OP_BINARY, 126]) + (60000).to_bytes(2, 'big'))
            for _ in range(10):
                writer.write(b'x' * 100)
                await writer.drain()
                await asyncio.sleep(0.05)
            await asyncio.sleep(1)

        server = await asyncio.start_server(handle, '127.0.0.1', 0)
        ws = await _connect(server.sockets[0].getsockname()[1])
        reader = asyncio.ensure_future(ws.recv())
        await asyncio.sleep(0.05)
        assert await ws_liveness.probe(wait_s=0.3) == (1, 0)
        assert not ws.writer.is_closing()
        reader.cancel()
        await asyncio.gather(reader, return_exceptions=True)
        ws.writer.close()
        server.close()

    asyncio.run(run())


def test_a_session_receiving_data_counts_as_alive():
    # Any frame after the ping counts, not only the pong.
    async def run():
        async def handle(reader, writer):
            await reader.read(64)  # the ping
            writer.write(bytes([0x80 | RawWebSocket.OP_BINARY, 3]) + b'abc')
            await writer.drain()
            await asyncio.sleep(1)

        server = await asyncio.start_server(handle, '127.0.0.1', 0)
        ws = await _connect(server.sockets[0].getsockname()[1])
        reader = asyncio.ensure_future(ws.recv())
        await asyncio.sleep(0.05)
        assert await ws_liveness.probe(wait_s=0.3) == (1, 0)
        assert await reader == b'abc'
        ws.writer.close()
        server.close()

    asyncio.run(run())
