"""Tests for the backported upstream fixes: fake_tls_eof.py (#1751) and
listener_restore.py (#1750), adapted from the tests in those PRs."""
import asyncio
import os
import struct
import sys
from unittest.mock import Mock, patch

import pytest

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, 'android', 'app', 'src', 'main', 'python'))

import android_entry  # noqa: E402,F401  (installs fake_tls_eof)
import listener_restore  # noqa: E402
from proxy import fake_tls, tg_ws_proxy  # noqa: E402
from proxy.config import ProxyConfig  # noqa: E402
from proxy.fake_tls import TLS_RECORD_CCS, wrap_tls_record  # noqa: E402


def _stream(data):
    reader = asyncio.StreamReader()
    reader.feed_data(data)
    reader.feed_eof()
    return fake_tls.FakeTlsStream(reader, Mock())


def test_read_at_record_boundary_ends_normally():
    async def run():
        stream = _stream(wrap_tls_record(b'hello'))
        assert await stream.read(2) == b'he'
        assert await stream.read(8) == b'llo'
        assert await stream.read(8) == b''
    asyncio.run(run())


def test_readexactly_at_record_boundary():
    async def run():
        stream = _stream(wrap_tls_record(b'hello'))
        with pytest.raises(asyncio.IncompleteReadError) as info:
            await stream.readexactly(6)
        assert info.value.partial == b'hello' and info.value.expected == 6
    asyncio.run(run())


@pytest.mark.parametrize("cut, partial, expected", [
    (2, None, 5),      # half a header
    ("ccs", b'', 1),   # a CCS record without its body
    (5, b'', 5),       # a header without its body
])
def test_truncated_record_is_still_an_error(cut, partial, expected):
    record = wrap_tls_record(b'hello')
    data = struct.pack('>BHH', TLS_RECORD_CCS, 0x0303, 1) if cut == "ccs" else record[:cut]

    async def run():
        with pytest.raises(asyncio.IncompleteReadError) as info:
            await _stream(data).read(8)
        assert info.value.partial == (record[:2] if partial is None else partial)
        assert info.value.expected == expected
    asyncio.run(run())


def test_an_empty_record_is_not_the_end():
    async def run():
        empty = struct.pack('>BHH', 0x17, 0x0303, 0)  # application data, no body
        stream = _stream(wrap_tls_record(b'he') + empty + wrap_tls_record(b'llo'))
        assert await stream.read(8) == b'he'
        assert await stream.read(8) == b'llo'
        assert await stream.read(8) == b''
    asyncio.run(run())


def test_partially_delivered_body():
    async def run():
        stream = _stream(wrap_tls_record(b'hello')[:-3])
        assert await stream.read(8) == b'he'
        with pytest.raises(asyncio.IncompleteReadError) as info:
            await stream.read(8)
        assert info.value.partial == b'' and info.value.expected == 3
    asyncio.run(run())


def test_listener_recovers_while_a_client_stays_connected():
    config = ProxyConfig(port=0, dc_redirects={}, pool_size=0, fallback_cfproxy=False)
    clients = []

    async def echo(reader, writer, secret):
        try:
            while data := await reader.read(1024):
                writer.write(data)
                await writer.drain()
        finally:
            writer.close()
            await writer.wait_closed()

    async def wait_for_listener(previous):
        while tg_ws_proxy._server_instance is previous:
            await asyncio.sleep(.005)
        return tg_ws_proxy._server_instance

    async def connect():
        reader, writer = await asyncio.open_connection(config.host, config.port)
        clients.append(writer)
        return reader, writer

    async def assert_echo(reader, writer):
        writer.write(b'ping')
        await writer.drain()
        assert await asyncio.wait_for(reader.readexactly(4), 1) == b'ping'

    async def run():
        stop = asyncio.Event()
        listener_restore.install(asyncio.get_running_loop(), stop.is_set)
        with patch.object(tg_ws_proxy, 'proxy_config', config), \
                patch.object(tg_ws_proxy, 'start_cfproxy_domain_refresh'), \
                patch.object(tg_ws_proxy, '_handle_client', echo), \
                patch.object(tg_ws_proxy, 'LISTENER_CHECK_INTERVAL', .01), \
                patch.object(tg_ws_proxy, 'LISTENER_RESTART_DELAY', .01):
            proxy = asyncio.create_task(tg_ws_proxy._run(stop))
            try:
                initial = await asyncio.wait_for(wait_for_listener(None), 2)
                config.port = initial.sockets[0].getsockname()[1]
                first = await connect()
                await assert_echo(*first)

                initial.close()
                await asyncio.wait_for(wait_for_listener(initial), 2)

                second = await connect()
                await assert_echo(*second)
                await assert_echo(*first)
            finally:
                for writer in clients:
                    writer.close()
                    try:
                        await writer.wait_closed()
                    except OSError:
                        pass
                stop.set()
                await asyncio.wait_for(proxy, 3)

    asyncio.run(run())


def test_final_stop_still_waits_for_clients():
    """wait_closed() waits as before once the core is stopping."""
    waited = []

    class Server:
        def is_serving(self):
            return True

        async def wait_closed(self):
            waited.append(True)

    stopping = [False]
    server = listener_restore._patch(Server(), lambda: stopping[0])
    asyncio.run(server.wait_closed())
    assert waited == []
    stopping[0] = True
    asyncio.run(server.wait_closed())
    assert waited == [True]
