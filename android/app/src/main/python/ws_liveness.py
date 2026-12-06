"""
Finds the core's WebSocket sessions that died while the phone was idle
(AndMTProto only).

Mobile networks and home routers forget idle connections after a few minutes
without telling either end. The core never pings its WebSockets (it only answers
pings), so after the phone has been idle a while, Telegram can sit on a session
whose upstream is gone and wait for its own timeout before it reconnects: media
and messages stall for 10 seconds or more after the user comes back. Other ports
fixed the same thing (requiemxdxd/android-tg-ws-proxy 1.2.0: "no 10-second hangs
after a pause"; pvtarget-glitch: keepalive pings).

install() notes the WebSockets a connection reads from (RawWebSocket.recv) and,
for those, when bytes last came in (StreamReader.feed_data: bytes, not whole
frames, so a large frame still arriving over a slow link counts too). probe(),
which ProxyService asks for when the screen comes on after a while off, pings
them and closes the ones that send nothing back in PROBE_WAIT_S. That ends
Telegram's connection to the proxy, so Telegram reconnects at once. An idle
WebSocket in the pool has no reader, so its answer would never be seen; it isn't
pinged.

Review it whenever upstream changes raw_websocket.py (RawWebSocket.recv,
_build_frame, OP_PING) or the way it reads (asyncio streams).
"""
from __future__ import annotations

import asyncio
import logging
import time
import weakref
from typing import Any, Tuple

from proxy.event_loop import abort_transport
from proxy.raw_websocket import RawWebSocket

log = logging.getLogger('tg-mtproto-proxy')

# A live WebSocket answers a ping within a round trip; a slow mobile link takes
# well under a second, so 3 s leaves room without making Telegram wait long.
PROBE_WAIT_S = 3.0

# Keyed by the StreamReader (RawWebSocket has __slots__ and can't be weakly
# referenced): the WebSockets a connection reads from, and when bytes last came
# in for them.
_reading: "weakref.WeakSet[asyncio.StreamReader]" = weakref.WeakSet()
_last_data: "weakref.WeakKeyDictionary[asyncio.StreamReader, float]" = weakref.WeakKeyDictionary()

_installed = False
# The original methods, set by install(); module-level so tests can stand in for them.
_original_recv: Any = None
_original_feed_data: Any = None


async def _recv(self):
    _reading.add(self.reader)
    return await _original_recv(self)


def _feed_data(self, data):
    if self in _reading:
        _last_data[self] = time.monotonic()
    return _original_feed_data(self, data)


async def probe(wait_s: float = PROBE_WAIT_S) -> Tuple[int, int]:
    """Pings the WebSockets connections read from; closes those that send
    nothing back within wait_s. Returns (pinged, closed)."""
    ping = RawWebSocket._build_frame(RawWebSocket.OP_PING, b'', mask=True)
    sent_at = time.monotonic()
    pinged = []
    for reader in list(_reading):
        transport = getattr(reader, '_transport', None)
        if transport is None or transport.is_closing():
            continue
        try:
            transport.write(ping)
        except Exception:
            continue
        pinged.append((reader, transport))
    if not pinged:
        return 0, 0
    await asyncio.sleep(wait_s)
    closed = 0
    for reader, transport in pinged:
        if transport.is_closing() or _last_data.get(reader, 0.0) >= sent_at:
            continue
        try:
            abort_transport(transport)
        except Exception:
            continue
        closed += 1
    if closed:
        log.info("AndMTProto: %d of %d WebSocket sessions sent nothing back to a ping "
                 "in %.0f s after the phone was idle; closed them so Telegram reconnects",
                 closed, len(pinged), wait_s)
    else:
        log.info("AndMTProto: all %d WebSocket sessions answered a ping after the phone was idle",
                 len(pinged))
    return len(pinged), closed


def install() -> None:
    global _installed, _original_recv, _original_feed_data
    if _installed:
        return
    _installed = True
    _original_recv = RawWebSocket.recv
    _original_feed_data = asyncio.StreamReader.feed_data
    RawWebSocket.recv = _recv
    asyncio.StreamReader.feed_data = _feed_data
