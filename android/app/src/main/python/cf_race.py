"""
Opens a CF proxy WebSocket by trying several domains with staggered starts,
the ones that worked best first (AndMTProto only).

The core's connect_cf_domains (cf_websocket.py) tries one domain at a time and
waits up to 3 s for each (then 3, 5, 5 and 10 s): when the domain it starts
with is overloaded or blocked, Telegram waits for every timeout in turn. Here
the next domain starts after STAGGER_S if the first hasn't opened, or at once
when it fails, with up to MAX_PARALLEL tries running; the first WebSocket that
opens wins and the other tries are cancelled. Domains are ordered by how they
did since the core started (_ranked): the domain the core used last for this
DC first while it works, then those that opened, fastest first, then untried
ones in the core's random order, then failing ones, the longest ago first.

With TLS on, a try uses the mode the core would: the preferred one
(cf_prefers_tls()), the other after each timeout so far; after every domain had
its try, each gets one in the mode it didn't try. CF_CONNECT_TIMEOUTS' order of
timeouts, the 30-second pause of a domain and mode that timed out, and the
TLS/port 80 counts all stay the core's own.

install() puts connect() in place of bridge.connect_cf_domains; it must run
before cf_outcomes.install(), which wraps whatever is there. Each try goes
through cf_websocket.RawWebSocket, which cf_outcomes replaces with its counting
subclass. Review this whenever upstream changes cf_websocket.py or
_cfproxy_fallback in bridge.py.
"""
from __future__ import annotations

import asyncio
import email.utils
import logging
import math
import time
from dataclasses import dataclass
from typing import Dict, Iterable, List, Optional, Set, Tuple

from proxy import cf_websocket
from proxy.raw_websocket import WsHandshakeError

log = logging.getLogger('tg-mtproto-proxy')

# The next try starts when the last one hasn't opened by then: a CF WebSocket
# usually opens in 0.3-1 s, so a working domain rarely gets a second try beside it.
STAGGER_S = 1.0
MAX_PARALLEL = 3
# How long new tries may start (each still gets its own timeout). Like the core,
# new tries stop after len(CF_CONNECT_TIMEOUTS) timeouts; fast failures (resets,
# DNS) don't count, so every domain still gets its try.
BUDGET_S = 20.0
# A failure this old no longer ranks a domain down.
FAILURE_MEMORY_S = 600.0
# Weight of the newest time in a domain's average time to open.
_EWMA = 0.3
# A domain that answers HTTP 429 ("too many requests") sits out in both modes: for
# the time its Retry-After asks (at most RATE_LIMIT_MAX_RETRY_S), else
# RATE_LIMIT_FIRST_S, doubling with each 429 in a row up to RATE_LIMIT_MAX_S.
RATE_LIMIT_FIRST_S = 60.0
RATE_LIMIT_MAX_S = 900.0
RATE_LIMIT_MAX_RETRY_S = 3600.0
# With no other domain to go to (a user's own single CF domain), a long pause would
# cut the CF route off: it then sits out only this long.
RATE_LIMIT_ALONE_S = 5.0


@dataclass
class _Record:
    ok_ms: Optional[float] = None    # average time to open, while it works
    failures: int = 0                # in a row
    failed_at: float = -math.inf


# Per (domain, TLS): a domain can work in one mode and not the other.
_records: Dict[Tuple[str, bool], _Record] = {}
# 429s in a row per domain, for the doubling pause, and when its 429 pause ends.
_rate_limited: Dict[str, int] = {}
_rate_paused_until: Dict[str, float] = {}


def reset() -> None:
    """From nothing at each core start (a new network ranks differently)."""
    _records.clear()
    _rate_limited.clear()
    _rate_paused_until.clear()


def record_ok(name: str, tls: bool, ms: float) -> None:
    rec = _records.setdefault((name, tls), _Record())
    rec.ok_ms = ms if rec.ok_ms is None or rec.failures else rec.ok_ms + _EWMA * (ms - rec.ok_ms)
    rec.failures = 0


def record_failure(name: str, tls: bool, now: float) -> None:
    rec = _records.setdefault((name, tls), _Record())
    rec.failures += 1
    rec.failed_at = now


def _ranked(domains: List[Tuple[str, str]], now: float, tls: bool) -> List[Tuple[str, str]]:
    """The core's order (its current domain for the DC first, the rest shuffled),
    reordered by how each did in mode `tls` (the one the first tries use): the
    current one while it isn't failing, then domains that opened (fastest
    first), untried ones, and failing ones (the oldest failure first)."""
    def failing(name: str) -> bool:
        rec = _records.get((name, tls))
        return rec is not None and rec.failures > 0 and now - rec.failed_at < FAILURE_MEMORY_S

    def key(item: Tuple[int, Tuple[str, str]]) -> Tuple[int, float, int]:
        index, (name, _) = item
        rec = _records.get((name, tls))
        if failing(name):
            return 3, rec.failed_at, index
        if index == 0:
            return 0, 0.0, index
        if rec is not None and rec.ok_ms is not None and not rec.failures:
            return 1, rec.ok_ms, index
        return 2, 0.0, index

    return [item for _, item in sorted(enumerate(domains), key=key)]


def _tries(domains: List[Tuple[str, str]], secure: bool) -> List[Tuple[str, str, bool]]:
    """(name, host, second pass): each domain once, then with TLS on each again
    in the other mode (the core retried a single domain that way)."""
    first = [(name, host, False) for name, host in domains]
    return first + [(name, host, True) for name, host in domains] if secure else first


def _mode(secure: bool, tls_first: bool, timeouts: int) -> bool:
    """TLS for a new try, as the core chooses it: the preferred mode, the other
    one after each timeout so far."""
    return secure and tls_first != bool(timeouts % 2)


def _cooling(name: str, tls: bool, now: float) -> bool:
    retry_at = cf_websocket._cf_timeout_until.get((name, tls))
    return retry_at is not None and now < retry_at


def _retry_after_s(exc: BaseException) -> Optional[float]:
    """Seconds from an HTTP 429's Retry-After (seconds or an HTTP date), if any."""
    value = (getattr(exc, "headers", None) or {}).get("retry-after", "").strip()
    if not value:
        return None
    if value.isdigit():
        return float(value)
    try:
        when = email.utils.parsedate_to_datetime(value)
    except (TypeError, ValueError):
        return None
    if when is None:
        return None
    return max(0.0, when.timestamp() - time.time())


def _paused_until(name: str, now: float) -> float:
    """When a pause of this domain in either mode ends (now if none runs; a try in
    progress, marked inf, doesn't count)."""
    ends = [at for tls in (True, False)
            if (at := cf_websocket._cf_timeout_until.get((name, tls))) is not None
            and at != math.inf and at > now]
    return max(ends, default=now)


def _rate_limit(name: str, exc: BaseException, now: float, alone: bool) -> float:
    """Pauses a domain that answered 429 in both modes; returns the pause. A 429
    while an earlier 429 pause runs (tries that ran side by side) doesn't make the
    next pause longer; a timeout pause of one mode doesn't stand in for it.
    [alone]: no other domain is there to take over."""
    already = _rate_paused_until.get(name, 0.0)
    if already > now:
        return already - now
    count = _rate_limited.get(name, 0) + 1
    _rate_limited[name] = count
    asked = _retry_after_s(exc)
    if asked is not None:
        pause = min(max(asked, 1.0), RATE_LIMIT_MAX_RETRY_S)
    else:
        pause = min(RATE_LIMIT_FIRST_S * 2 ** (count - 1), RATE_LIMIT_MAX_S)
    if alone:
        pause = min(pause, RATE_LIMIT_ALONE_S)
    _rate_paused_until[name] = now + pause
    until = cf_websocket._cf_timeout_until
    for tls in (True, False):
        current = until.get((name, tls))
        if current is None or current == math.inf or current < now + pause:
            until[(name, tls)] = now + pause
    return pause


def _timed_out(name: str, tls: bool, now: float) -> None:
    """The core's 30-second pause of a domain and mode that timed out."""
    until = cf_websocket._cf_timeout_until
    for old_key, at in list(until.items()):
        if at + cf_websocket.CF_TIMEOUT_COOLDOWN <= now:
            del until[old_key]
    until[(name, tls)] = now + cf_websocket.CF_TIMEOUT_COOLDOWN


async def connect(candidates: Iterable[Tuple[str, str]], *, label: str,
                  secure: bool, path: str = '/apiws', timeout: float = 10.0
                  ) -> Optional[Tuple[object, str]]:
    """bridge.connect_cf_domains: (WebSocket, domain name), or None."""
    loop = asyncio.get_running_loop()
    started_at = loop.time()
    tls_first = cf_websocket.cf_prefers_tls()
    plan = _tries(_ranked(list(candidates), time.monotonic(), secure and tls_first), secure)
    until = cf_websocket._cf_timeout_until
    timeouts = cf_websocket.CF_CONNECT_TIMEOUTS
    # Each try: domain, host, TLS, start time, and the end of a pause it retries.
    running: Dict[asyncio.Task, Tuple[str, str, bool, float, Optional[float]]] = {}
    tried: Dict[str, Set[bool]] = {}
    next_try = timed_out = 0
    winner: Optional[Tuple[object, str]] = None

    def more() -> bool:
        return (next_try < len(plan) and timed_out < len(timeouts)
                and loop.time() - started_at < BUDGET_S)
    try:
        while winner is None:
            if more() and len(running) < MAX_PARALLEL:
                name, host, second = plan[next_try]
                next_try += 1
                tls = _mode(secure, tls_first, timed_out)
                modes = tried.setdefault(name, set())
                if second:  # the mode this domain hasn't had (it may have sat out the first)
                    if len(modes) > 1:
                        continue
                    tls = not (next(iter(modes)) if modes else tls)
                if tls in modes or _cooling(name, tls, time.monotonic()):
                    continue
                modes.add(tls)
                # Like the core: a pause that has ended stays in place (inf) while
                # this try runs, so other connections don't all retry it at once.
                retry_at = until.get((name, tls))
                if retry_at is not None:
                    until[(name, tls)] = math.inf
                try_s = min(timeout, timeouts[min(timed_out, len(timeouts) - 1)])
                task = asyncio.ensure_future(cf_websocket.RawWebSocket.connect(
                    host, host, path=path, secure=tls, timeout=try_s))
                running[task] = (name, host, tls, loop.time(), retry_at)
            if not running:
                break
            wait_s = STAGGER_S if more() and len(running) < MAX_PARALLEL else None
            done, _ = await asyncio.wait(running, timeout=wait_s,
                                         return_when=asyncio.FIRST_COMPLETED)
            for task in done:
                name, host, tls, at, retry_at = running.pop(task)
                if task.cancelled():
                    _restore_pause(name, tls, retry_at)
                    continue
                exc = task.exception()
                now = time.monotonic()
                if exc is None:
                    if winner is None:
                        winner = (task.result(), name)
                        record_ok(name, tls, (loop.time() - at) * 1000)
                        _rate_limited.pop(name, None)
                        _rate_paused_until.pop(name, None)
                        until.pop((name, tls), None)
                        stats = cf_websocket._cf_connection_stats
                        if tls:
                            stats.tls += 1
                        else:
                            stats.no_tls += 1
                    else:
                        until.pop((name, tls), None)
                        await _quiet_close(task.result())
                    continue
                record_failure(name, tls, now)
                if isinstance(exc, (asyncio.TimeoutError, TimeoutError)):
                    _timed_out(name, tls, now)
                    timed_out += 1
                    log.warning('[%s] CF WebSocket timed out (host=%s tls=%s); retry in %.0fs',
                                label, host, tls, cf_websocket.CF_TIMEOUT_COOLDOWN)
                elif isinstance(exc, WsHandshakeError) and exc.status_code == 429:
                    alone = not any(other != name and _paused_until(other, now) <= now
                                    for other, _, _ in plan)
                    pause = _rate_limit(name, exc, now, alone)
                    log.warning('[%s] CF WebSocket got HTTP 429 (host=%s); domain sits out %.0fs',
                                label, host, pause)
                else:
                    _restore_pause(name, tls, retry_at)
                    log.warning('[%s] CF WebSocket failed (host=%s tls=%s): %r',
                                label, host, tls, exc)
    finally:
        for task, (name, _, tls, _, retry_at) in running.items():
            task.cancel()
            _restore_pause(name, tls, retry_at)
        for result in await asyncio.gather(*running, return_exceptions=True):
            if not isinstance(result, BaseException):
                await _quiet_close(result)
    return winner


def _restore_pause(name: str, tls: bool, retry_at: Optional[float]) -> None:
    """A try of a paused domain ended without a timeout or a WebSocket: its old
    pause end goes back, as in the core."""
    until = cf_websocket._cf_timeout_until
    if retry_at is not None and until.get((name, tls)) == math.inf:
        until[(name, tls)] = retry_at


async def _quiet_close(ws: object) -> None:
    try:
        await ws.close()  # type: ignore[attr-defined]
    except Exception:
        pass


def install() -> None:
    """Puts connect() in place of the core's connect_cf_domains in bridge.py;
    before cf_outcomes.install(). Idempotent."""
    from proxy import bridge
    if getattr(bridge, "_andmtproto_cf_race", False):
        return
    bridge.connect_cf_domains = connect
    bridge._andmtproto_cf_race = True
