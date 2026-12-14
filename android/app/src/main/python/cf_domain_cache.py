"""
Keeps the last CF proxy domain list fetched from GitHub on the phone (AndMTProto
only).

The core starts with the domain list built into its release and fetches the
current one from GitHub (raw.githubusercontent.com) at start and every hour. Where
GitHub is unreachable (often on Russian mobile data: "Failed to fetch CF proxy
domain list" in the log), it keeps the built-in list, which ages with every day
since the release. This saves each good list fetched (config._fetch_cfproxy_domain_list),
starts the core from the saved one while it is no older than MAX_AGE_DAYS and was
saved under the release now installed (an update whose core ships a different
built-in list makes it stale) (config.CFPROXY_DEFAULT_DOMAINS, which
start_cfproxy_domain_refresh reads at each start), and answers a failed fetch with
it. An unchanged list is written again at most once a day.

Review it whenever upstream changes refresh_cfproxy_domains,
start_cfproxy_domain_refresh or _fetch_cfproxy_domain_list in config.py.
"""
from __future__ import annotations

import hashlib
import json
import logging
import os
import tempfile
import time
from typing import Any, List, Optional

from proxy import config

log = logging.getLogger('tg-mtproto-proxy')

FILE_NAME = "cf_domains.json"
# A list fetched longer ago than this may name domains that are gone.
MAX_AGE_DAYS = 60
# An unchanged list is written again only this often (to keep its time current).
RESAVE_S = 86400

_path: Optional[str] = None
_built_in: List[str] = list(config.CFPROXY_DEFAULT_DOMAINS)


def _fingerprint(domains: List[str]) -> str:
    return hashlib.sha256("\n".join(sorted(domains)).encode()).hexdigest()[:16]


# The built-in list the saved one goes with: after an update whose core ships a
# different (newer) list, a list saved before it isn't used.
_BUILT_IN_ID = _fingerprint(_built_in)
_upstream_fetch: Any = None
# The last fetch was answered with the saved list (see _FromSavedList).
_answered_from_saved = False

_FROM_GITHUB = "CF proxy domain pool updated from GitHub (%d domains)"


class _FromSavedList(logging.Filter):
    """The core logs "updated from GitHub" for whatever list the fetch gives it;
    after the saved list stood in for a failed fetch, that line says so instead."""

    def filter(self, record: logging.LogRecord) -> bool:
        global _answered_from_saved
        if _answered_from_saved and record.msg == _FROM_GITHUB:
            _answered_from_saved = False
            record.msg = "CF proxy domain pool set from the saved list (%d domains)"
        return True


def _valid(domains: Any) -> List[str]:
    if not isinstance(domains, list) or not all(isinstance(d, str) for d in domains):
        return []
    pool = config._normalize_domain_pool(domains)
    return pool if len(pool) >= config._CFPROXY_MIN_VALID_DOMAINS else []


def load(now: Optional[float] = None) -> Optional[dict]:
    """{"domains": [...], "saved": epoch seconds} if a usable list is saved."""
    if not _path:
        return None
    try:
        with open(_path, encoding="utf-8") as f:
            data = json.load(f)
    except (OSError, ValueError):
        return None
    if not isinstance(data, dict):
        return None
    domains = _valid(data.get("domains"))
    saved = data.get("saved")
    if not domains or not isinstance(saved, (int, float)):
        return None
    if data.get("built_in") != _BUILT_IN_ID:
        return None  # saved before the release now installed
    now = time.time() if now is None else now
    if not -86400 <= now - saved <= MAX_AGE_DAYS * 86400:
        return None  # too old, or saved under a clock far ahead
    return {"domains": domains, "saved": saved}


def save(domains: List[str], now: Optional[float] = None) -> None:
    if not _path:
        return
    data = {"domains": domains, "saved": time.time() if now is None else now,
            "built_in": _BUILT_IN_ID}
    try:
        folder = os.path.dirname(_path) or "."
        fd, tmp = tempfile.mkstemp(dir=folder, prefix=".cf_domains.", suffix=".tmp")
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f)
        os.replace(tmp, _path)
    except OSError as exc:
        log.debug("Cannot save the CF proxy domain list: %r", exc)


def _fetch() -> List[str]:
    """config._fetch_cfproxy_domain_list: saves a good list; answers a failed
    fetch with the saved one."""
    global _answered_from_saved
    _answered_from_saved = False
    fetched = _upstream_fetch()
    pool = _valid(fetched)
    if pool:
        saved = load()
        # Written when the list changed, or once a day to keep its time current.
        if not saved or saved["domains"] != pool or time.time() - saved["saved"] >= RESAVE_S:
            save(pool)
        return fetched
    saved = load()
    if saved:
        _answered_from_saved = True
        log.info("AndMTProto: using the CF proxy domain list saved %s (%d domains)",
                 time.strftime("%Y-%m-%d %H:%M", time.localtime(saved["saved"])),
                 len(saved["domains"]))
        return saved["domains"]
    return fetched


def configure(files_dir: str) -> None:
    """At each core start, before the core's domain refresh starts: where the list
    is kept, and the saved list (if usable) as the starting one."""
    global _path
    _path = os.path.join(files_dir, FILE_NAME)
    saved = load()
    config.CFPROXY_DEFAULT_DOMAINS = saved["domains"] if saved else list(_built_in)
    if saved:
        log.info("AndMTProto: starting from the CF proxy domain list saved %s (%d domains)",
                 time.strftime("%Y-%m-%d %H:%M", time.localtime(saved["saved"])),
                 len(saved["domains"]))


def install() -> None:
    """Wraps the core's GitHub fetch; idempotent."""
    global _upstream_fetch
    if getattr(config, "_andmtproto_domain_cache", False):
        return
    _upstream_fetch = config._fetch_cfproxy_domain_list
    config._fetch_cfproxy_domain_list = _fetch
    log.addFilter(_FromSavedList())
    config._andmtproto_domain_cache = True
