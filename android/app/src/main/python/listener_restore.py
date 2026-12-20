"""
Reopens the core's listening socket without waiting for the clients already
connected (AndMTProto only; Flowseal/tg-ws-proxy#1750, not merged upstream yet).

When the listening socket dies, upstream's _run() cancels its serve_forever()
task and awaits Server.wait_closed() before it listens again. Since Python
3.12 both wait until every accepted connection has closed, so while Telegram
keeps one connection open (it always does), the port stays closed and new
connections are refused. Upstream builds its desktop apps with Python 3.11,
which returned at once; the app runs 3.13.

install(loop) wraps loop.create_server() on the core's own event loop, so only
the core's servers change: their serve_forever() just keeps the server serving
until it is cancelled (create_server already starts accepting), and their
wait_closed() returns at once unless the core is stopping. The final stop still
waits as before, after _run() has closed its clients. Review it whenever
upstream changes the listener loop in _run(); once #1750 (or an equivalent) is
merged upstream, this module can go.
"""
from __future__ import annotations

import asyncio
import types
from typing import Any, Callable


def _patch(server: Any, stopping: Callable[[], bool]) -> Any:
    real_wait_closed = server.wait_closed

    async def serve_forever(self: Any) -> None:
        if not self.is_serving():
            await self.start_serving()
        # Never closes the server or waits for its clients: _run() closes it
        # itself, and on a restore the clients keep their connections.
        await asyncio.get_running_loop().create_future()

    async def wait_closed(self: Any) -> None:
        if stopping():
            await real_wait_closed()

    server.serve_forever = types.MethodType(serve_forever, server)
    server.wait_closed = types.MethodType(wait_closed, server)
    return server


def install(loop: asyncio.AbstractEventLoop, stopping: Callable[[], bool]) -> None:
    """Servers created on `loop` from now on reopen without waiting for their
    clients; `stopping()` says whether the core is shutting down."""
    real_create_server = loop.create_server

    async def create_server(*args: Any, **kwargs: Any) -> Any:
        return _patch(await real_create_server(*args, **kwargs), stopping)

    loop.create_server = create_server  # type: ignore[method-assign]
