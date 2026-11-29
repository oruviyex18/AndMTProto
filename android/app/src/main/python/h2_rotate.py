"""
Moves the core's CF HTTP/2 media connections to a fresh connection before
Cloudflare ends them (AndMTProto only).

Cloudflare closes an HTTP/2 connection after 10,000 requests with a GOAWAY that
has error code 0, a normal close. The core's h2_transport.py treats every GOAWAY
as a failure, so all media requests on that connection fail at once and Telegram
has to reconnect them (Flowseal/tg-ws-proxy#1700: 355 such GOAWAYs a day on a
busy server; media stopped loading each time). Media polling sends many requests,
so one phone reaches the limit too.

install() wraps H2Transport.handle_async_request without editing the core: once a
connection has used ROTATE_AT_STREAM_ID stream ids (well before Cloudflare's
limit), new requests go to a fresh connection, and the old one closes when its
requests have finished (at most DRAIN_TIMEOUT_S, 10 minutes, later).
H2Transport.aclose also closes the retired connections.

It also counts failed media requests (failed_requests) for the app, which turns
H2 off on a network where they pile up. The core's stats.h2_errors can't serve:
it also counts H2 setups that fail, after which the core just uses the CF
WebSocket, and Telegram's own error answers. install() wraps
cf_h2._HttpLane._post, the request on an open media channel.

Review it whenever upstream changes h2_transport.py (H2Transport, _Connection)
or cf_h2.py (_HttpLane._post, _MTProtoTransportError).
"""
from __future__ import annotations

import asyncio
import logging
from typing import Any, Set

from proxy import cf_h2, h2_transport

log = logging.getLogger('tg-mtproto-proxy')

# Client stream ids are odd, so this is after 7,500 requests; Cloudflare's GOAWAY
# comes after 10,000 (last_stream=19999).
ROTATE_AT_STREAM_ID = 15001
# A request on the old connection that hasn't finished by then fails as it would
# have at Cloudflare's GOAWAY. A media download keeps its request open for as long
# as data comes (the core waits up to cf_h2.REQUEST_TIMEOUT, 65 s, between pieces),
# and on 29 Nov 2026 a 60 s limit cut such downloads, so this is a backstop only:
# a stalled request ends at the core's timeout, and the connection closes then.
DRAIN_TIMEOUT_S = 600.0
_DRAIN_POLL_S = 1.0

rotations = 0  # connections retired so far, for the status
failed_requests = 0  # media requests on open channels that failed, for the status

_installed = False
_tasks: Set["asyncio.Task[None]"] = set()  # keeps the drain tasks alive


def should_rotate(connection: Any) -> bool:
    """The connection still works but is near Cloudflare's request limit."""
    return (connection is not None and connection.error is None
            and connection.h2.highest_outbound_stream_id >= ROTATE_AT_STREAM_ID)


async def _drain_and_close(transport: Any, connection: Any) -> None:
    loop = asyncio.get_running_loop()
    deadline = loop.time() + DRAIN_TIMEOUT_S
    try:
        while connection.streams and connection.error is None and loop.time() < deadline:
            await asyncio.sleep(_DRAIN_POLL_S)
    finally:
        try:
            await connection.aclose()
        finally:
            transport._andmtproto_retired.discard(connection)


def _retire(transport: Any, connection: Any) -> None:
    global rotations
    rotations += 1
    retired = getattr(transport, '_andmtproto_retired', None)
    if retired is None:
        retired = transport._andmtproto_retired = set()
    retired.add(connection)
    task = asyncio.get_running_loop().create_task(_drain_and_close(transport, connection))
    _tasks.add(task)
    task.add_done_callback(_tasks.discard)
    log.info('AndMTProto: CF H2 connection near Cloudflare\'s request limit; '
             'new requests go to a fresh one')


# The core's own methods, set by install(); module-level so tests can stand in for them.
_original_handle: Any = None
_original_aclose: Any = None
_original_post: Any = None


class _NeverRaised(Exception):
    pass


# Telegram's own error answers, which the core passes on to the client; set by install().
_answer_error: Any = _NeverRaised


async def _post(self, *args, **kwargs):
    global failed_requests
    try:
        return await _original_post(self, *args, **kwargs)
    except (asyncio.CancelledError, _answer_error):
        raise  # a closing channel; Telegram's own error answer, passed on to it
    except Exception:
        failed_requests += 1
        raise


async def _handle_async_request(self, request):
    connection = self.connection
    if should_rotate(connection):
        async with self.connect_lock:
            if self.connection is connection and not self.closed:
                # The core opens a new connection when it finds none.
                self.connection = None
                _retire(self, connection)
    return await _original_handle(self, request)


async def _aclose(self):
    try:
        await _original_aclose(self)
    finally:
        for connection in list(getattr(self, '_andmtproto_retired', ())):
            await connection.aclose()


def install() -> None:
    global _installed, _original_handle, _original_aclose, _original_post, _answer_error
    if _installed:
        return
    _installed = True
    cls = h2_transport.H2Transport
    _original_handle = cls.handle_async_request
    _original_aclose = cls.aclose
    cls.handle_async_request = _handle_async_request
    cls.aclose = _aclose
    _original_post = cf_h2._HttpLane._post
    cf_h2._HttpLane._post = _post
    _answer_error = getattr(cf_h2, '_MTProtoTransportError', None) or _NeverRaised
    if _answer_error is _NeverRaised:
        log.warning('AndMTProto: cf_h2._MTProtoTransportError is gone; '
                    "Telegram's error answers now count as failed H2 requests")
