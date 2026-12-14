"""Tests for the staggered, ranked CF proxy connect
(android/app/src/main/python/cf_race.py)."""
import asyncio
import math
import os
import sys
import time

import pytest

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, 'android', 'app', 'src', 'main', 'python'))

import android_entry  # noqa: E402,F401  (installs cf_race before cf_outcomes)
import cf_race  # noqa: E402
from proxy import cf_websocket, raw_websocket  # noqa: E402


class _Ws:
    def __init__(self, host):
        self.host = host
        self.closed = False

    async def close(self):
        self.closed = True


@pytest.fixture
def fake_connect(monkeypatch):
    """RawWebSocket.connect by name: {"a.example": ("open", 0.1)} opens after 0.1 s;
    "reset" fails at once, "timeout" times out, "hang" never answers. Returns
    the plan to fill in, the (host, tls, timeout) tries and the WebSockets opened."""
    plan, tries, opened = {}, [], []

    async def connect(host, domain, *, path, secure, timeout):
        tries.append((host, secure, timeout))
        name = host.split(".", 1)[1]
        kind, delay = plan.get((name, secure), plan.get(name, ("reset", 0)))
        await asyncio.sleep(delay)
        if kind == "open":
            ws = _Ws(host)
            opened.append(ws)
            return ws
        if kind == "timeout":
            raise asyncio.TimeoutError()
        if kind == "hang":
            await asyncio.sleep(3600)
        raise ConnectionResetError()
    monkeypatch.setattr(raw_websocket.RawWebSocket, "connect", staticmethod(connect))
    monkeypatch.setattr(cf_race, "STAGGER_S", 0.05)
    cf_websocket.reset_cf_timeouts()
    cf_race.reset()
    yield plan, tries, opened
    cf_websocket.reset_cf_timeouts()
    cf_race.reset()


def _hosts(*names):
    return [(name, "kws2." + name) for name in names]


def _connect(names, secure=False):
    return asyncio.run(cf_race.connect(_hosts(*names), label="t", secure=secure))


def test_a_hanging_domain_doesnt_hold_up_the_next(fake_connect):
    plan, tries, opened = fake_connect
    plan["slow.example"] = ("hang", 0)
    plan["good.example"] = ("open", 0.01)
    started = time.monotonic()
    ws, name = _connect(["slow.example", "good.example"])
    assert name == "good.example" and ws is opened[0]
    assert time.monotonic() - started < 1.0  # not the 3 s timeout of the first
    assert [host for host, _, _ in tries] == ["kws2.slow.example", "kws2.good.example"]


def test_a_failure_starts_the_next_try_at_once(fake_connect, monkeypatch):
    plan, tries, _ = fake_connect
    monkeypatch.setattr(cf_race, "STAGGER_S", 5.0)
    plan["good.example"] = ("open", 0)
    started = time.monotonic()
    assert _connect(["bad.example", "good.example"])[1] == "good.example"
    assert time.monotonic() - started < 1.0


def test_a_second_websocket_that_opens_is_closed(fake_connect):
    plan, _, opened = fake_connect
    plan["a.example"] = ("open", 0.08)
    plan["b.example"] = ("open", 0.08)
    ws, name = _connect(["a.example", "b.example"])
    assert name == "a.example"
    assert [w.closed for w in opened] in ([False], [False, True])


def test_tls_stays_the_mode_until_a_timeout_like_the_cores(fake_connect):
    """Fast failures keep the preferred mode (TLS here); the other mode comes in
    the second pass, and after a timeout, as in the core."""
    plan, tries, _ = fake_connect
    assert _connect(["a.example", "b.example"], secure=True) is None
    modes = [(host.split(".", 1)[1], tls) for host, tls, _ in tries]
    assert modes == [("a.example", True), ("b.example", True),
                     ("a.example", False), ("b.example", False)]
    tries.clear()
    cf_websocket.reset_cf_timeouts()
    cf_race.reset()
    plan["a.example"] = ("timeout", 0)
    plan[("b.example", False)] = ("open", 0)
    assert _connect(["a.example", "b.example"], secure=True)[1] == "b.example"
    assert [(host.split(".", 1)[1], tls) for host, tls, _ in tries] == [
        ("a.example", True), ("b.example", False)]


def test_a_single_domain_gets_both_modes(fake_connect):
    _, tries, _ = fake_connect
    assert _connect(["a.example"], secure=True) is None
    assert [tls for _, tls, _ in tries] == [True, False]


def test_timeouts_grow_like_the_cores_and_pause_the_domain(fake_connect):
    plan, tries, _ = fake_connect
    plan["a.example"] = ("timeout", 0)
    plan["b.example"] = ("timeout", 0)
    plan["c.example"] = ("timeout", 0)
    assert _connect(["a.example", "b.example", "c.example"]) is None
    assert [t for _, _, t in tries] == list(cf_websocket.CF_CONNECT_TIMEOUTS[:3])
    assert ("a.example", False) in cf_websocket._cf_timeout_until
    tries.clear()
    plan["d.example"] = ("open", 0)
    assert _connect(["a.example", "d.example"])[1] == "d.example"
    assert [host for host, _, _ in tries] == ["kws2.d.example"]  # a.example sits out


def test_domains_that_worked_go_first_and_failing_ones_last(fake_connect):
    now = time.monotonic()
    cf_race.record_ok("fast.example", False, 200)
    cf_race.record_ok("slow.example", False, 900)
    cf_race.record_failure("bad.example", False, now)
    ranked = cf_race._ranked(_hosts("current.example", "bad.example", "new.example",
                                    "slow.example", "fast.example"), now, False)
    assert [name for name, _ in ranked] == ["current.example", "fast.example", "slow.example",
                                            "new.example", "bad.example"]
    # The core's current domain goes back once it fails; an old failure is forgotten.
    cf_race.record_failure("current.example", False, now + 0.5)
    ranked = cf_race._ranked(_hosts("current.example", "bad.example"), now + 1, False)
    assert [name for name, _ in ranked] == ["bad.example", "current.example"]
    ranked = cf_race._ranked(_hosts("new.example", "bad.example"),
                             now + cf_race.FAILURE_MEMORY_S + 1, False)
    assert [name for name, _ in ranked] == ["new.example", "bad.example"]
    # A failure over port 80 doesn't rank the domain down for TLS tries.
    cf_race.record_ok("bad.example", True, 100)
    ranked = cf_race._ranked(_hosts("new.example", "bad.example", "other.example"), now + 1, True)
    assert [name for name, _ in ranked] == ["new.example", "bad.example", "other.example"]


def test_a_success_counts_for_the_cores_tls_preference(fake_connect):
    plan, _, _ = fake_connect
    plan[("a.example", False)] = ("open", 0)
    stats = cf_websocket._cf_connection_stats
    assert (stats.tls, stats.no_tls) == (0, 0)
    assert _connect(["a.example"], secure=True)[1] == "a.example"
    assert (stats.tls, stats.no_tls) == (0, 1)


def test_tries_stop_after_the_cores_number_of_timeouts(fake_connect):
    plan, tries, _ = fake_connect
    for i in range(8):
        plan[f"d{i}.example"] = ("timeout", 0)
    assert _connect([f"d{i}.example" for i in range(8)]) is None
    assert len(tries) == len(cf_websocket.CF_CONNECT_TIMEOUTS)


def test_fast_failures_dont_use_up_the_tries(fake_connect):
    plan, tries, _ = fake_connect
    plan["d9.example"] = ("open", 0)
    assert _connect([f"d{i}.example" for i in range(10)])[1] == "d9.example"
    assert len(tries) == 10


def test_a_cancelled_connect_cancels_its_tries(fake_connect):
    plan, tries, opened = fake_connect
    plan["a.example"] = ("hang", 0)

    async def scenario():
        task = asyncio.ensure_future(cf_race.connect(_hosts("a.example"), label="t", secure=False))
        await asyncio.sleep(0.02)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
    asyncio.run(scenario())
    assert len(tries) == 1 and opened == []


def test_a_pause_that_ended_is_retried_by_one_connection_at_a_time(fake_connect):
    """Like the core: while one connection retries a domain whose pause ended,
    others skip it; when that try ends without a timeout, the old pause end is back."""
    plan, tries, _ = fake_connect
    plan["slow.example"] = ("hang", 0)
    plan["b.example"] = ("open", 0.2)
    ended = time.monotonic() - 1
    cf_websocket._cf_timeout_until[("slow.example", False)] = ended

    async def scenario():
        first = asyncio.ensure_future(cf_race.connect(_hosts("slow.example", "b.example"),
                                                      label="t", secure=False))
        await asyncio.sleep(0.02)
        assert cf_websocket._cf_timeout_until[("slow.example", False)] == math.inf
        second = await cf_race.connect(_hosts("slow.example", "b.example"), label="t", secure=False)
        return await first, second
    first, second = asyncio.run(scenario())
    assert first[1] == "b.example" and second[1] == "b.example"
    assert [host for host, _, _ in tries].count("kws2.slow.example") == 1
    assert cf_websocket._cf_timeout_until[("slow.example", False)] == ended


def test_a_domain_that_answers_429_sits_out_in_both_modes(fake_connect, monkeypatch):
    """HTTP 429: the domain pauses for its Retry-After, else 60 s doubling."""
    from proxy.raw_websocket import WsHandshakeError
    plan, tries, _ = fake_connect
    calls = {"n": 0}

    async def connect(host, domain, *, path, secure, timeout):
        tries.append((host, secure, timeout))
        name = host.split(".", 1)[1]
        if name == "busy.example":
            calls["n"] += 1
            raise WsHandshakeError(429, "HTTP/1.1 429 Too Many Requests",
                                   {"retry-after": "120"} if calls["n"] == 1 else {})
        if name == "slow.example":
            await asyncio.sleep(0.3)  # still opening when busy.example answers
        ws = _Ws(host)
        return ws
    monkeypatch.setattr(raw_websocket.RawWebSocket, "connect", staticmethod(connect))
    before = time.monotonic()
    assert _connect(["busy.example", "ok.example"])[1] == "ok.example"
    until = cf_websocket._cf_timeout_until
    for tls in (True, False):
        assert 115 <= until[("busy.example", tls)] - before <= 125  # Retry-After: 120
    # While it sits out, it isn't tried at all.
    tries.clear()
    assert _connect(["busy.example", "ok.example"])[1] == "ok.example"
    assert [h for h, _, _ in tries] == ["kws2.ok.example"]
    # A second 429 in a row without Retry-After, once the first pause is over: 60 s doubled.
    cf_websocket.reset_cf_timeouts()
    cf_race._rate_paused_until.clear()
    # slow.example (untried) goes first; busy.example starts beside it and gets the
    # 429 while another domain is still there to take over.
    assert _connect(["slow.example", "busy.example"])[1] == "slow.example"
    assert 115 <= until[("busy.example", True)] - time.monotonic() <= 125
    # Retry-After as an HTTP date works too.
    assert cf_race._retry_after_s(WsHandshakeError(429, "x", {"retry-after": "Wed, 21 Oct 2015 07:28:00 GMT"})) == 0.0


def test_a_lone_domain_sits_out_only_briefly_after_429(fake_connect, monkeypatch):
    """With no other domain to go to (a user's own single domain), a 429 mustn't
    cut the CF route off for minutes."""
    from proxy.raw_websocket import WsHandshakeError
    _, tries, _ = fake_connect

    async def connect(host, domain, *, path, secure, timeout):
        tries.append((host, secure, timeout))
        raise WsHandshakeError(429, "HTTP/1.1 429", {"retry-after": "600"})
    monkeypatch.setattr(raw_websocket.RawWebSocket, "connect", staticmethod(connect))
    assert _connect(["own.example"]) is None
    left = cf_websocket._cf_timeout_until[("own.example", False)] - time.monotonic()
    assert 0 < left <= cf_race.RATE_LIMIT_ALONE_S


def test_429s_side_by_side_count_once(fake_connect, monkeypatch):
    """Tries that ran side by side and all got 429 make one pause, not a doubled one."""
    from proxy.raw_websocket import WsHandshakeError
    _fake = fake_connect

    async def connect(host, domain, *, path, secure, timeout):
        raise WsHandshakeError(429, "HTTP/1.1 429")
    monkeypatch.setattr(raw_websocket.RawWebSocket, "connect", staticmethod(connect))
    now = time.monotonic()
    first = cf_race._rate_limit("busy.example", WsHandshakeError(429, "x"), now, alone=False)
    again = cf_race._rate_limit("busy.example", WsHandshakeError(429, "x"), now + 1, alone=False)
    assert first == cf_race.RATE_LIMIT_FIRST_S
    assert again == pytest.approx(cf_race.RATE_LIMIT_FIRST_S - 1)  # the pause already running
    assert cf_race._rate_limited["busy.example"] == 1


def test_a_timeout_pause_doesnt_stand_in_for_a_429_pause(fake_connect):
    """One mode sits out a 30 s timeout; a 429 in the other still gets its own pause."""
    from proxy.raw_websocket import WsHandshakeError
    now = time.monotonic()
    cf_websocket._cf_timeout_until[("busy.example", False)] = now + 30
    pause = cf_race._rate_limit(
        "busy.example", WsHandshakeError(429, "x", {"retry-after": "600"}), now, alone=False)
    assert pause == 600
    for tls in (True, False):
        assert cf_websocket._cf_timeout_until[("busy.example", tls)] == now + 600
