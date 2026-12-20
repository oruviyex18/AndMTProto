"""
Fake TLS: a client that disconnects between two records ends its session
normally (AndMTProto only; Flowseal/tg-ws-proxy#1751, not merged upstream yet).

The core's FakeTlsStream._read_tls_payload reads each record's 5-byte header
with readexactly(). When Telegram closes the connection right after a whole
record, that raises IncompleteReadError on zero bytes, and the bridge logs the
session as a client failure instead of a normal close. EOF in the middle of a
record (a partial header or body) is still an error: the session was cut off.

install() replaces the method without editing the core. Review it whenever
upstream changes FakeTlsStream in fake_tls.py; once #1751 (or an equivalent)
is merged upstream, this module can go.
"""
from __future__ import annotations

import asyncio
import struct

from proxy import fake_tls
from proxy.fake_tls import TLS_RECORD_APPDATA, TLS_RECORD_CCS

_installed = False


async def _read_tls_payload(self: "fake_tls.FakeTlsStream") -> bytes:
    """Upstream's method with the #1751 change: b'' only for a clean EOF
    between records (or a record that isn't application data, as before).
    Also skips an empty application data record, which upstream returns as b''."""
    if self._read_left > 0:
        data = await self._reader.read(self._read_left)
        if not data:
            raise asyncio.IncompleteReadError(b'', self._read_left)
        self._read_left -= len(data)
        return data

    while True:
        try:
            hdr = await self._reader.readexactly(5)
        except asyncio.IncompleteReadError as exc:
            if exc.partial:
                raise
            return b''
        rtype = hdr[0]
        rec_len = struct.unpack('>H', hdr[3:5])[0]

        if rtype == TLS_RECORD_CCS:
            if rec_len > 0:
                await self._reader.readexactly(rec_len)
            continue

        if rtype != TLS_RECORD_APPDATA:
            return b''
        if rec_len == 0:
            continue  # an empty record isn't the end of the stream (read(0) gives b'')

        data = await self._reader.read(min(rec_len, 65536))
        if not data and rec_len:
            raise asyncio.IncompleteReadError(b'', rec_len)
        remaining = rec_len - len(data)
        if remaining > 0:
            self._read_left = remaining
        return data


def install() -> None:
    global _installed
    if _installed:
        return
    _installed = True
    fake_tls.FakeTlsStream._read_tls_payload = _read_tls_payload
