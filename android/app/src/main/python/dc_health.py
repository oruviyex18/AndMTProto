"""
How each Telegram data center (DC1-DC5) is reached right now (AndMTProto only),
for the main screen, the problem report and the log.

Telegram keeps each account on one DC and fetches media from others; through
the shared CF proxy, DC 1, 3 and 5 often fail while 2 and 4 work, so photos
from some chats never load while messages do. Per DC, status() says which way
Telegram's connections got data back over in the last WINDOW_S (direct
WebSocket, CF proxy, the user's own CF Worker, or direct TCP), or that they
failed: no way opened, or one opened and nothing came back for FAILED_AFTER_S.

install() wraps, without editing the core, the calls _handle_client makes for
a connection (tg_ws_proxy.bridge_ws_reencrypt for the direct WebSocket,
tg_ws_proxy.do_fallback for the rest) and the fallback steps in bridge.py
that say which way do_fallback took. The client's writer is wrapped to notice
the data that came back.

The download speeds are counted where the data arrives, not where the core
hands it to the client: a WebSocket message or H2 answer (a file part of up to
1 MB) goes there only once all of it is in, so on a slow way one second would
hold what took twenty to come. So bridge.bridge_ws_reencrypt is wrapped too
(the CF ways), the WebSocket's StreamReader is watched (_count_arrivals), and
so are the H2 answers' chunks (_counting_chunks). TCP data goes to the client
as it arrives, so the client's writer counts it.

Review it whenever upstream changes _handle_client, do_fallback, the
_*_fallback functions or bridge_ws_reencrypt in bridge.py, RawWebSocket.reader,
or _ResponseStream in h2_transport.py.
"""
from __future__ import annotations

import collections
import contextvars
import logging
import threading
import time
from typing import Any, Deque, Dict, List, Optional, Tuple

from proxy import bridge, h2_transport, tg_ws_proxy

log = logging.getLogger('tg-mtproto-proxy')

WINDOW_S = 600.0
# A connection that got nothing back counts as failed only if it stayed open
# this long: Telegram often opens connections it closes again at once.
FAILED_AFTER_S = 10.0
_KEEP = 200  # outcomes kept per DC
# A connection that keeps getting data counts again this often.
MARK_EVERY_S = 60.0
# A DC whose latest connections all failed counts as failing, whatever worked
# earlier in the window, unless a connection got data within MARK_EVERY_S (one
# that stays open counts again that often).
FAILING_AFTER = 3

WS, CF, WORKER, TCP = "ws", "cf", "worker", "tcp"

# Download speed per way: bytes that arrived from Telegram, all of the way's
# connections together, per whole second, for the last WINDOW_S. speeds()
# reports the best rate over SPEED_MIN_SPAN_S to SPEED_SPAN_S seconds in a row
# that carried at least SPEED_MIN_BYTES, so a photo counts at about its own
# speed and a few KB of messages don't count as a speed at all. Not one second
# alone: after a pause the system can hand over at once what came before.
SPEED_SPAN_S = 5
SPEED_MIN_SPAN_S = 2
SPEED_MIN_BYTES = 256 * 1024
_bytes: Dict[str, Dict[int, int]] = {}

# Per DC: (time.monotonic(), the way that got data back, or None: failed).
_outcomes: Dict[int, Deque[Tuple[float, Optional[str]]]] = {}
_lock = threading.Lock()
_route: contextvars.ContextVar[Optional[List[str]]] = contextvars.ContextVar(
    "andmtproto_dc_route", default=None)
_installed = False
_last_logged = ""


class _CountingWriter:
    """The client's writer, noting when data comes back from Telegram (what is
    written to it): at the first bytes and then at most every MARK_EVERY_S, so
    a connection that stays open for hours still counts for its DC. Everything
    else goes to the real writer."""

    def __init__(self, writer: Any, dc: Any, way: Any) -> None:
        self._andmtproto_writer = writer
        self._andmtproto_dc = dc if isinstance(dc, int) and dc > 0 else None
        self._andmtproto_way = way  # () -> the way the data comes over
        self._andmtproto_marked = None
        self.down = 0

    def write(self, data: bytes) -> None:
        self.down += len(data)
        dc = self._andmtproto_dc
        if dc is not None and data:
            now = time.monotonic()
            last = self._andmtproto_marked
            way = self._andmtproto_way()
            if way == TCP:  # the other ways count as the data arrives
                count_bytes(way, len(data), now)
            if way and (last is None or now - last >= MARK_EVERY_S):
                self._andmtproto_marked = now
                record(dc, way, now)
        self._andmtproto_writer.write(data)

    def __getattr__(self, name: str) -> Any:
        return getattr(self._andmtproto_writer, name)


def record(dc: int, way: Optional[str], now: Optional[float] = None) -> None:
    now = time.monotonic() if now is None else now
    with _lock:
        _outcomes.setdefault(dc, collections.deque(maxlen=_KEEP)).append((now, way))


def count_bytes(way: str, size: int, now: Optional[float] = None) -> None:
    """`size` bytes arrived from Telegram over `way`."""
    now = time.monotonic() if now is None else now
    second = int(now)
    with _lock:
        seconds = _bytes.setdefault(way, {})
        seconds[second] = seconds.get(second, 0) + size
        if len(seconds) > WINDOW_S + SPEED_SPAN_S:
            for old in [t for t in seconds if t <= now - WINDOW_S]:
                del seconds[old]


def speeds(now: Optional[float] = None) -> Dict[str, int]:
    """{"ws": 2100000, "cf": 640000, ...}: per way, the most bytes per second
    that came back in the last WINDOW_S (the current, unfinished second left
    out): over SPEED_MIN_SPAN_S to SPEED_SPAN_S whole seconds in a row with at least
    SPEED_MIN_BYTES, or, where no stretch had that much, the best SPEED_SPAN_S
    average. Ways with no data, or under 1 byte a second, are left out."""
    now = time.monotonic() if now is None else now
    current = int(now)
    result: Dict[str, int] = {}
    with _lock:
        for way, seconds in _bytes.items():
            timed = {t: b for t, b in seconds.items() if now - WINDOW_S <= t < current}
            if not timed:
                continue
            best = 0
            for t in timed:
                total = 0
                for i in range(SPEED_SPAN_S):
                    total += timed.get(t + i, 0)
                    if i + 1 >= SPEED_MIN_SPAN_S and total >= SPEED_MIN_BYTES:
                        best = max(best, total // (i + 1))
                if total < SPEED_MIN_BYTES:  # a slow way: its 5 s average
                    best = max(best, total // SPEED_SPAN_S)
            if best > 0:
                result[way] = best
    return result


def _speed_text(value: int) -> str:
    return f"{value / 1e6:.1f} MB/s" if value >= 1e6 else f"{max(1, value // 1000)} KB/s"


def speed_summary(now: Optional[float] = None) -> str:
    """"WebSocket 2.1 MB/s, CF proxy 640 KB/s" for the log; '' if nothing came back."""
    names = {WS: "WebSocket", CF: "CF proxy", WORKER: "own CF Worker", TCP: "TCP"}
    return ", ".join(f"{names.get(w, w)} {_speed_text(v)}"
                     for w, v in sorted(speeds(now).items(), key=lambda kv: -kv[1]))


def _finish(writer: _CountingWriter, failed_at_once: bool, started: float) -> None:
    """A connection that never got data back counts as failed for its DC if no
    way opened at all, or one did and it stayed open FAILED_AFTER_S."""
    dc = writer._andmtproto_dc
    if dc is None or writer.down > 0:
        return
    now = time.monotonic()
    if failed_at_once or now - started >= FAILED_AFTER_S:
        record(dc, None, now)


def _count_arrivals(ws: Any, way: str) -> None:
    """Counts what the WebSocket's connection receives from now on, as it comes."""
    reader = getattr(ws, "reader", None)
    feed = getattr(reader, "feed_data", None)
    if feed is None:
        return

    def feed_data(data: bytes) -> None:
        if data:
            count_bytes(way, len(data))
        feed(data)

    reader.feed_data = feed_data


def _wrap_fallback_bridge(real_bridge: Any) -> Any:
    """bridge.bridge_ws_reencrypt, which the CF proxy and CF Worker steps of
    do_fallback call, counting the speed of the way they took."""

    async def bridge_ws_reencrypt(reader: Any, writer: Any, ws: Any,
                                  *args: Any, **kwargs: Any) -> Any:
        tried = _route.get()
        if tried:
            _count_arrivals(ws, tried[-1])
        return await real_bridge(reader, writer, ws, *args, **kwargs)

    return bridge_ws_reencrypt


def _counting_chunks(real_iter: Any) -> Any:
    """h2_transport._ResponseStream.__aiter__, counting each chunk of an answer
    as it arrives. Only the CF proxy's media goes over H2."""

    async def __aiter__(self: Any) -> Any:
        async for chunk in real_iter(self):
            count_bytes(CF, len(chunk))
            yield chunk

    return __aiter__


def _wrap_bridge(real_bridge: Any) -> Any:
    """tg_ws_proxy.bridge_ws_reencrypt for the direct WebSocket, noting its DC."""

    async def bridge_ws_reencrypt(reader: Any, writer: Any, ws: Any, label: Any,
                                  ctx: Any, *args: Any, **kwargs: Any) -> Any:
        dc = kwargs.get("dc", args[0] if args else None)
        counted = _CountingWriter(writer, dc, lambda: WS)
        if counted._andmtproto_dc is not None:
            _count_arrivals(ws, WS)
        started = time.monotonic()
        try:
            return await real_bridge(reader, counted, ws, label, ctx, *args, **kwargs)
        finally:
            _finish(counted, False, started)

    return bridge_ws_reencrypt


def _wrap_fallback(real_fallback: Any) -> Any:
    """tg_ws_proxy.do_fallback, noting its DC and the way it took (_marking)."""

    async def do_fallback(reader: Any, writer: Any, relay_init: Any, label: Any,
                          dc: Any, *args: Any, **kwargs: Any) -> Any:
        way: List[str] = []
        # Test DCs share the production DCs' numbers: they aren't counted.
        is_test_dc = kwargs.get("is_test_dc", args[0] if args else False)
        counted = _CountingWriter(writer, None if is_test_dc else dc,
                                  lambda: way[-1] if way else None)
        started = time.monotonic()
        token = _route.set(None if is_test_dc else way)
        no_way = False  # do_fallback said no way opened (not: the client left)
        try:
            ok = await real_fallback(reader, counted, relay_init, label, dc, *args, **kwargs)
            no_way = not ok
            return ok
        finally:
            _route.reset(token)
            _finish(counted, no_way, started)

    return do_fallback


def _marking(real: Any, way: str) -> Any:
    """`real` (a step of do_fallback) noting that the connection tries `way`."""

    async def step(*args: Any, **kwargs: Any) -> Any:
        tried = _route.get()
        if tried is not None:
            tried.append(way)
        return await real(*args, **kwargs)

    return step


def install() -> None:
    global _installed
    if _installed:
        return
    _installed = True
    tg_ws_proxy.bridge_ws_reencrypt = _wrap_bridge(tg_ws_proxy.bridge_ws_reencrypt)
    bridge.bridge_ws_reencrypt = _wrap_fallback_bridge(bridge.bridge_ws_reencrypt)
    stream = h2_transport._ResponseStream
    stream.__aiter__ = _counting_chunks(stream.__aiter__)
    tg_ws_proxy.do_fallback = _wrap_fallback(tg_ws_proxy.do_fallback)
    bridge._cfproxy_worker_fallback = _marking(bridge._cfproxy_worker_fallback, WORKER)
    bridge._cfproxy_fallback = _marking(bridge._cfproxy_fallback, CF)
    bridge._tcp_fallback = _marking(bridge._tcp_fallback, TCP)
    bridge.bridge_h2 = _marking(bridge.bridge_h2, CF)  # media over the CF proxy's H2


def reset() -> None:
    global _last_logged
    with _lock:
        _outcomes.clear()
        _bytes.clear()
    _last_logged = ""


def status(now: Optional[float] = None) -> Dict[str, Dict[str, Any]]:
    """{"2": {"way": "ws", "ok": 12, "failed": 0}, "5": {"way": None, "ok": 0,
    "failed": 3}, ...} for the DCs Telegram used in the last WINDOW_S: "way"
    is the way of the latest connection that got data, None if none did or
    the latest FAILING_AFTER all failed."""
    now = time.monotonic() if now is None else now
    result: Dict[str, Dict[str, Any]] = {}
    with _lock:
        for dc, outcomes in sorted(_outcomes.items()):
            timed = [(at, w) for at, w in outcomes if now - at < WINDOW_S]
            if not timed:
                continue
            recent = [w for _, w in timed]
            ok = [w for w in recent if w is not None]
            failing = (len(recent) >= FAILING_AFTER
                       and all(w is None for w in recent[-FAILING_AFTER:])
                       and not any(w is not None and now - at < MARK_EVERY_S
                                   for at, w in timed))
            result[str(dc)] = {"way": ok[-1] if ok and not failing else None, "ok": len(ok),
                               "failed": len(recent) - len(ok)}
    return result


def summary(now: Optional[float] = None) -> str:
    """"DC2 WebSocket, DC4 CF proxy, DC5 fails" for the log; '' if none used."""
    names = {WS: "WebSocket", CF: "CF proxy", WORKER: "own CF Worker", TCP: "TCP"}
    return ", ".join(
        f"DC{dc} {names.get(s['way'], s['way']) if s['way'] else 'fails'}"
        for dc, s in status(now).items())


def log_if_changed() -> None:
    """Logs summary() when it differs from what was logged last."""
    global _last_logged
    text = summary()
    if text and text != _last_logged:
        _last_logged = text
        log.info("AndMTProto: data centers in the last %d minutes: %s", int(WINDOW_S // 60), text)
