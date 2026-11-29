"""Tests for renewing CF H2 connections early (android/app/src/main/python/h2_rotate.py)."""
import asyncio
import os
import sys
from types import SimpleNamespace

import pytest

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, 'android', 'app', 'src', 'main', 'python'))

import h2_rotate  # noqa: E402
from proxy import h2_transport  # noqa: E402


class FakeConnection:
    def __init__(self, last_stream_id, streams=()):
        self.error = None
        self.h2 = SimpleNamespace(highest_outbound_stream_id=last_stream_id)
        self.streams = dict.fromkeys(streams)
        self.closed = False

    async def aclose(self):
        self.closed = True


@pytest.fixture
def transport(monkeypatch):
    """An H2Transport whose core methods only record what they were given."""
    h2_rotate.install()
    seen = []

    async def handle(self, request):
        seen.append(self.connection)
        if self.connection is None:
            self.connection = FakeConnection(1)  # the core opens a fresh one
        return 'response'

    async def aclose(self):
        self.closed = True

    monkeypatch.setattr(h2_rotate, '_original_handle', handle)
    monkeypatch.setattr(h2_rotate, '_original_aclose', aclose)
    monkeypatch.setattr(h2_rotate, '_DRAIN_POLL_S', 0.01)
    monkeypatch.setattr(h2_rotate, 'rotations', 0)
    t = h2_transport.H2Transport()
    t.seen = seen
    return t


def test_install_wraps_the_core_once():
    h2_rotate.install()
    h2_rotate.install()
    assert h2_transport.H2Transport.handle_async_request is h2_rotate._handle_async_request
    assert h2_transport.H2Transport.aclose is h2_rotate._aclose


def test_a_young_connection_is_kept(transport):
    old = FakeConnection(h2_rotate.ROTATE_AT_STREAM_ID - 2)
    transport.connection = old

    async def run():
        return await transport.handle_async_request('request')

    assert asyncio.run(run()) == 'response'
    assert transport.seen == [old]
    assert transport.connection is old
    assert h2_rotate.rotations == 0


def test_near_the_limit_new_requests_get_a_fresh_connection(transport):
    old = FakeConnection(h2_rotate.ROTATE_AT_STREAM_ID, streams=[15001])
    transport.connection = old

    async def run():
        await transport.handle_async_request('request')
        assert transport.seen == [None]  # the core found no connection and opened one
        assert transport.connection is not old
        await asyncio.sleep(0.05)
        assert not old.closed  # its request is still running
        old.streams.clear()
        await asyncio.sleep(0.05)
        assert old.closed
        assert not transport._andmtproto_retired

    asyncio.run(run())
    assert h2_rotate.rotations == 1


def test_a_request_that_never_ends_doesnt_keep_the_old_connection_open(transport, monkeypatch):
    monkeypatch.setattr(h2_rotate, 'DRAIN_TIMEOUT_S', 0.05)
    old = FakeConnection(h2_rotate.ROTATE_AT_STREAM_ID, streams=[15001])
    transport.connection = old

    async def run():
        await transport.handle_async_request('request')
        await asyncio.sleep(0.2)

    asyncio.run(run())
    assert old.closed


def test_a_long_download_outlasts_the_core_s_own_wait():
    # A download's request stays open while data comes, up to REQUEST_TIMEOUT
    # between pieces; a 60 s drain cut such downloads on a phone (29 Nov 2026).
    from proxy import cf_h2
    assert h2_rotate.DRAIN_TIMEOUT_S >= 5 * cf_h2.REQUEST_TIMEOUT


def test_closing_the_transport_closes_retired_connections(transport):
    old = FakeConnection(h2_rotate.ROTATE_AT_STREAM_ID, streams=[15001])
    transport.connection = old

    async def run():
        await transport.handle_async_request('request')
        await transport.aclose()
        assert old.closed
        assert transport.closed

    asyncio.run(run())


def test_a_failed_connection_is_left_to_the_core(transport):
    old = FakeConnection(h2_rotate.ROTATE_AT_STREAM_ID)
    old.error = RuntimeError('GOAWAY')
    transport.connection = old

    async def run():
        await transport.handle_async_request('request')

    asyncio.run(run())
    assert transport.seen == [old]  # the core replaces a failed connection itself
    assert h2_rotate.rotations == 0


# --- Against a real HTTP/2 server that, like Cloudflare, ends a connection with
# GOAWAY error 0 after a number of requests (10,000 at Cloudflare, fewer here).

def _self_signed(tmp_path):
    import datetime
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID

    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, 'localhost')])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
            .public_key(key.public_key()).serial_number(1)
            .not_valid_before(now - datetime.timedelta(days=1))
            .not_valid_after(now + datetime.timedelta(days=1))
            .add_extension(x509.SubjectAlternativeName([x509.DNSName('localhost')]), False)
            .sign(key, hashes.SHA256()))
    cert_file, key_file = tmp_path / 'cert.pem', tmp_path / 'key.pem'
    cert_file.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    key_file.write_bytes(key.private_bytes(serialization.Encoding.PEM,
                                           serialization.PrivateFormat.PKCS8,
                                           serialization.NoEncryption()))
    return str(cert_file), str(key_file)


async def _goaway_server(cert, key, limit):
    import ssl
    from h2.config import H2Configuration
    from h2.connection import H2Connection
    from h2.events import DataReceived, StreamEnded

    connections = []

    async def serve(reader, writer):
        conn = H2Connection(config=H2Configuration(client_side=False))
        conn.initiate_connection()
        writer.write(conn.data_to_send())
        connections.append(conn)
        answered = 0
        try:
            while True:
                data = await reader.read(65536)
                if not data:
                    break
                for event in conn.receive_data(data):
                    if isinstance(event, DataReceived):
                        conn.acknowledge_received_data(event.flow_controlled_length, event.stream_id)
                    elif isinstance(event, StreamEnded) and answered < limit:
                        answered += 1
                        conn.send_headers(event.stream_id, [(':status', '200'), ('content-length', '2')])
                        conn.send_data(event.stream_id, b'ok', end_stream=True)
                        if answered == limit:
                            conn.close_connection(error_code=0, last_stream_id=event.stream_id)
                writer.write(conn.data_to_send())
                await writer.drain()
        except Exception:
            pass
        finally:
            writer.close()

    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(cert, key)
    ctx.set_alpn_protocols(['h2'])
    server = await asyncio.start_server(serve, '127.0.0.1', 0, ssl=ctx)
    return server, connections


def _requests_through(tmp_path, rotate_at, count=60, at_once=4, limit=15):
    # 4 at once against a limit of 15: requests are in flight when the GOAWAY comes.
    import ssl
    import httpx

    cert, key = _self_signed(tmp_path)

    async def run():
        server, connections = await _goaway_server(cert, key, limit)
        port = server.sockets[0].getsockname()[1]
        ctx = ssl.create_default_context(cafile=cert)
        transport = h2_transport.H2Transport(ssl_context=ctx)
        failed = 0

        async def one():
            nonlocal failed
            request = httpx.Request('POST', 'https://localhost:%d/api' % port, content=b'x',
                                    extensions={'timeout': {'connect': 2, 'read': 1.5, 'write': 2, 'pool': 2}})
            try:
                response = await transport.handle_async_request(request)
                body = b''.join([chunk async for chunk in response.stream])
                assert body == b'ok'
            except httpx.HTTPError:
                failed += 1

        for _ in range(count // at_once):
            await asyncio.gather(*(one() for _ in range(at_once)))
        await transport.aclose()
        server.close()
        await server.wait_closed()
        return failed, len(connections)

    h2_rotate.install()
    old = h2_rotate.ROTATE_AT_STREAM_ID
    h2_rotate.ROTATE_AT_STREAM_ID = rotate_at
    try:
        return asyncio.run(run())
    finally:
        h2_rotate.ROTATE_AT_STREAM_ID = old


def test_the_core_alone_loses_requests_at_the_goaway(tmp_path):
    # The case h2_rotate exists for: without renewing early, requests fail.
    failed, _ = _requests_through(tmp_path, rotate_at=10 ** 9)
    assert failed > 0


def test_renewing_early_loses_no_request(tmp_path):
    # Stream ids 1, 3, 5...: id 21 is the 11th request, before the server's 15th.
    failed, connections = _requests_through(tmp_path, rotate_at=21)
    assert failed == 0
    assert connections >= 5


def test_only_requests_that_fail_on_an_open_channel_are_counted(monkeypatch):
    import httpx
    from proxy import cf_h2

    h2_rotate.install()
    assert cf_h2._HttpLane._post is h2_rotate._post
    outcomes = iter([b'reply', httpx.RemoteProtocolError('H2 GOAWAY error=1'),
                     cf_h2._MTProtoTransportError(-404, 'HTTP 404'), asyncio.CancelledError(),
                     BufferError('H2 lane response buffers exceeded bound')])

    async def post(self, body, channel_id, replay=False, channel=None):
        outcome = next(outcomes)
        if isinstance(outcome, BaseException):
            raise outcome
        return outcome

    monkeypatch.setattr(h2_rotate, '_original_post', post)
    monkeypatch.setattr(h2_rotate, 'failed_requests', 0)

    async def run():
        results = []
        for _ in range(5):
            try:
                results.append(await cf_h2._HttpLane._post(object(), b'x', 1))
            except BaseException as exc:  # CancelledError too
                results.append(type(exc).__name__)
        return results

    assert asyncio.run(run()) == [b'reply', 'RemoteProtocolError', '_MTProtoTransportError',
                                  'CancelledError', 'BufferError']
    # Telegram's own error answer and a closing channel aren't media lost by H2.
    assert h2_rotate.failed_requests == 2
