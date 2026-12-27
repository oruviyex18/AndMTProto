"""Tests for the per-DC status (android/app/src/main/python/dc_health.py)."""
import asyncio
import os
import sys
import time

import pytest

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, 'android', 'app', 'src', 'main', 'python'))

import android_entry  # noqa: E402,F401  (installs dc_health on the core)
import dc_health  # noqa: E402
from proxy import bridge, tg_ws_proxy  # noqa: E402


class FakeWriter:
    def __init__(self):
        self.written = b""
        self.closed = False

    def write(self, data):
        self.written += data

    def close(self):
        self.closed = True


@pytest.fixture(autouse=True)
def clean():
    dc_health.reset()
    yield
    dc_health.reset()


@pytest.fixture
def clock(monkeypatch):
    now = [1000.0]
    monkeypatch.setattr(dc_health.time, "monotonic", lambda: now[0])
    return now


def test_installed_on_the_core():
    assert tg_ws_proxy.bridge_ws_reencrypt.__qualname__.startswith("_wrap_bridge")
    assert tg_ws_proxy.do_fallback.__qualname__.startswith("_wrap_fallback")
    for step in (bridge._cfproxy_fallback, bridge._cfproxy_worker_fallback,
                 bridge._tcp_fallback, bridge.bridge_h2):
        assert step.__qualname__.startswith("_marking")


def test_direct_websocket_counts_when_data_comes_back(clock):
    writer = FakeWriter()

    async def real(reader, w, ws, label, ctx, dc=None, is_media=False, splitter=None):
        w.write(b"answer")
        w.close()  # everything else reaches the real writer

    asyncio.run(dc_health._wrap_bridge(real)(None, writer, None, "x", None, dc=2, is_media=False))
    assert writer.written == b"answer" and writer.closed
    assert dc_health.status() == {"2": {"way": "ws", "ok": 1, "failed": 0}}


def test_a_long_connection_counts_again_while_data_flows(clock):
    writer = dc_health._CountingWriter(FakeWriter(), 4, lambda: dc_health.WS)
    writer.write(b"a")
    clock[0] += 30
    writer.write(b"b")  # within MARK_EVERY_S: not again
    clock[0] += 31
    writer.write(b"c")
    assert dc_health.status()["4"]["ok"] == 2
    clock[0] += dc_health.WINDOW_S - 1
    assert dc_health.status()["4"]["way"] == "ws"  # the second mark is still recent


def test_fallback_notes_the_way_that_carried_the_data(clock):
    async def worker_step(w):
        return False  # the user's Worker didn't open

    async def cf_step(w):
        w.write(b"media")
        return True

    worker = dc_health._marking(worker_step, dc_health.WORKER)
    cf = dc_health._marking(cf_step, dc_health.CF)

    async def real(reader, w, relay_init, label, dc, *args, **kwargs):
        return await worker(w) or await cf(w)

    ok = asyncio.run(dc_health._wrap_fallback(real)(None, FakeWriter(), b"", "x", 5, False, True, " media", None))
    assert ok
    assert dc_health.status() == {"5": {"way": "cf", "ok": 1, "failed": 0}}
    assert dc_health.summary() == "DC5 CF proxy"


def test_no_way_counts_as_failed_at_once(clock):
    async def real(reader, w, relay_init, label, dc, *args, **kwargs):
        return False

    asyncio.run(dc_health._wrap_fallback(real)(None, FakeWriter(), b"", "x", 3, False, False, "", None))
    assert dc_health.status() == {"3": {"way": None, "ok": 0, "failed": 1}}
    assert dc_health.summary() == "DC3 fails"


def test_test_dcs_are_not_counted(clock):
    async def real(reader, w, relay_init, label, dc, *args, **kwargs):
        return False

    asyncio.run(dc_health._wrap_fallback(real)(None, FakeWriter(), b"", "x", 2, True, False, "", None))
    assert dc_health.status() == {}


def test_a_client_that_leaves_early_is_no_failure(clock):
    async def real(reader, w, relay_init, label, dc, *args, **kwargs):
        raise asyncio.CancelledError  # Telegram closed it while the CF proxy was dialled

    with pytest.raises(asyncio.CancelledError):
        asyncio.run(dc_health._wrap_fallback(real)(None, FakeWriter(), b"", "x", 3, False, False, "", None))
    assert dc_health.status() == {}


def test_nothing_back_fails_only_after_a_while(clock):
    async def quick(reader, w, ws, label, ctx, dc=None, **kwargs):
        clock[0] += 1

    async def slow(reader, w, ws, label, ctx, dc=None, **kwargs):
        clock[0] += dc_health.FAILED_AFTER_S

    asyncio.run(dc_health._wrap_bridge(quick)(None, FakeWriter(), None, "x", None, dc=1))
    assert dc_health.status() == {}
    asyncio.run(dc_health._wrap_bridge(slow)(None, FakeWriter(), None, "x", None, dc=1))
    assert dc_health.status() == {"1": {"way": None, "ok": 0, "failed": 1}}


def test_window_and_latest_way(clock):
    dc_health.record(2, dc_health.CF)
    clock[0] += 10
    dc_health.record(2, dc_health.WS)
    dc_health.record(2, None)
    assert dc_health.status() == {"2": {"way": "ws", "ok": 2, "failed": 1}}
    clock[0] += dc_health.WINDOW_S
    assert dc_health.status() == {}


def test_bad_dc_is_ignored(clock):
    writer = dc_health._CountingWriter(FakeWriter(), None, lambda: dc_health.WS)
    writer.write(b"x")
    dc_health._finish(writer, True, 0)
    assert dc_health.status() == {}


def test_log_only_on_change(clock, caplog):
    caplog.set_level("INFO", logger="tg-mtproto-proxy")
    dc_health.record(2, dc_health.WS)
    dc_health.log_if_changed()
    dc_health.log_if_changed()
    dc_health.record(5, None)
    dc_health.log_if_changed()
    lines = [r.getMessage() for r in caplog.records if "data centers" in r.getMessage()]
    assert lines == [
        "AndMTProto: data centers in the last 10 minutes: DC2 WebSocket",
        "AndMTProto: data centers in the last 10 minutes: DC2 WebSocket, DC5 fails",
    ]


def test_status_reports_dcs(tmp_path):
    import json
    from core_helpers import _cfg, _wait, _listening
    cfg = _cfg()
    port = json.loads(cfg)["port"]
    assert android_entry.start(cfg, str(tmp_path)) is None
    try:
        assert _wait(lambda: _listening(port))
        dc_health.record(2, dc_health.WS)
        assert json.loads(android_entry.status())["dcs"]["2"]["way"] == "ws"
    finally:
        android_entry.stop()


def test_a_dc_that_fails_now_shows_as_failing(clock):
    dc_health.record(5, dc_health.CF, clock[0])
    for _ in range(dc_health.FAILING_AFTER - 1):
        clock[0] += 20
        dc_health.record(5, None, clock[0])
    assert dc_health.status()["5"]["way"] == "cf"  # one success, then two failures
    clock[0] += 20
    dc_health.record(5, None, clock[0])
    assert dc_health.status()["5"] == {"way": None, "ok": 1, "failed": dc_health.FAILING_AFTER}
    clock[0] += 20
    dc_health.record(5, dc_health.CF, clock[0])
    assert dc_health.status()["5"]["way"] == "cf"  # back


def test_a_dc_with_a_live_connection_isnt_failing(clock):
    dc_health.record(2, dc_health.WS, clock[0])  # a long connection's mark
    for _ in range(dc_health.FAILING_AFTER):
        clock[0] += 5
        dc_health.record(2, None, clock[0])
    assert dc_health.status()["2"]["way"] == "ws"  # data came back under a minute ago
    clock[0] += dc_health.MARK_EVERY_S
    assert dc_health.status()["2"]["way"] is None  # no new mark: it went quiet too


def test_speed_is_the_best_stretch_with_enough_data():
    dc_health.reset()
    # 1 MB/s for 5 s on WebSocket, then a 3 MB photo within a single second:
    # it counts over 2 s, as its parts may have taken that long to arrive.
    for t in range(100, 105):
        dc_health.count_bytes(dc_health.WS, 1_000_000, t + 0.5)
    dc_health.count_bytes(dc_health.WS, 3_000_000, 200.5)
    # 100 KB a second for 3 s: never 256 KB in one second, 300 KB over three.
    for t in range(150, 153):
        dc_health.count_bytes(dc_health.WORKER, 100_000, t + 0.5)
    # Only a few KB: no stretch reaches 256 KB, so the 5 s average.
    dc_health.count_bytes(dc_health.CF, 50_000, 150.2)
    speeds = dc_health.speeds(now=300.0)
    assert speeds[dc_health.WS] == 1_500_000
    assert speeds[dc_health.WORKER] == 100_000
    assert speeds[dc_health.CF] == 10_000
    assert dc_health.speed_summary(now=300.0).startswith("WebSocket 1.5 MB/s")


def test_speed_leaves_out_the_current_second_and_old_data():
    dc_health.reset()
    dc_health.count_bytes(dc_health.WS, 500_000, 10.5)
    assert dc_health.speeds(now=10.9) == {}  # second 10 hasn't finished
    # 500 KB in one second: counted over at least 2 s.
    assert dc_health.speeds(now=11.0) == {dc_health.WS: 250_000}
    assert dc_health.speeds(now=10.5 + dc_health.WINDOW_S + 2) == {}
    dc_health.count_bytes(dc_health.TCP, 3, 20.5)  # 3 bytes: under 1 byte a second
    assert dc_health.TCP not in dc_health.speeds(now=30.0)
    dc_health.reset()
    assert dc_health.speed_summary() == ""


def test_connection_data_counts_toward_its_way():
    dc_health.reset()

    class Sink:
        def write(self, data):
            pass

    w = dc_health._CountingWriter(Sink(), 2, lambda: dc_health.CF)
    w.write(b"x" * 20_000)
    assert dc_health.speeds(now=time.monotonic() + 1)[dc_health.CF] > 0
