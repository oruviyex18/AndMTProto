"""Tests for keeping the fetched CF proxy domain list
(android/app/src/main/python/cf_domain_cache.py)."""
import json
import os
import sys
import time

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, 'android', 'app', 'src', 'main', 'python'))

import android_entry  # noqa: E402,F401  (installs the cache)
import cf_domain_cache  # noqa: E402
from proxy import config  # noqa: E402

GOOD = ["one.example.com", "two.example.com", "three.example.com", "four.example.com"]


def _fetching(monkeypatch, result):
    monkeypatch.setattr(cf_domain_cache, "_upstream_fetch", lambda: list(result))


def test_a_good_fetch_is_saved_and_used_at_the_next_start(tmp_path, monkeypatch):
    monkeypatch.setattr(config, "CFPROXY_DEFAULT_DOMAINS", list(cf_domain_cache._built_in))
    cf_domain_cache.configure(str(tmp_path))
    _fetching(monkeypatch, GOOD)
    assert cf_domain_cache._fetch() == GOOD
    saved = json.loads((tmp_path / cf_domain_cache.FILE_NAME).read_text(encoding="utf-8"))
    assert saved["domains"] == GOOD
    # Next start: the saved list is where the core starts from.
    cf_domain_cache.configure(str(tmp_path))
    assert config.CFPROXY_DEFAULT_DOMAINS == GOOD


def test_a_failed_fetch_gets_the_saved_list(tmp_path, monkeypatch):
    cf_domain_cache.configure(str(tmp_path))
    cf_domain_cache.save(GOOD)
    _fetching(monkeypatch, [])
    assert cf_domain_cache._fetch() == GOOD
    # A list too short to trust doesn't replace the saved one either.
    _fetching(monkeypatch, ["one.example.com"])
    assert cf_domain_cache._fetch() == GOOD
    assert json.loads((tmp_path / cf_domain_cache.FILE_NAME).read_text())["domains"] == GOOD


def test_an_old_or_broken_file_is_ignored(tmp_path, monkeypatch):
    monkeypatch.setattr(config, "CFPROXY_DEFAULT_DOMAINS", list(cf_domain_cache._built_in))
    cf_domain_cache.configure(str(tmp_path))
    cf_domain_cache.save(GOOD, now=time.time() - (cf_domain_cache.MAX_AGE_DAYS + 1) * 86400)
    _fetching(monkeypatch, [])
    assert cf_domain_cache._fetch() == []
    cf_domain_cache.configure(str(tmp_path))
    assert config.CFPROXY_DEFAULT_DOMAINS == cf_domain_cache._built_in
    (tmp_path / cf_domain_cache.FILE_NAME).write_text("not json", encoding="utf-8")
    assert cf_domain_cache.load() is None
    (tmp_path / cf_domain_cache.FILE_NAME).write_text(
        json.dumps({"domains": ["bad domain", 5], "saved": time.time()}), encoding="utf-8")
    assert cf_domain_cache.load() is None


def test_the_cores_line_says_where_a_saved_list_came_from(tmp_path, monkeypatch, caplog):
    import logging
    cf_domain_cache.configure(str(tmp_path))
    cf_domain_cache.save(GOOD)
    _fetching(monkeypatch, [])
    log = logging.getLogger("tg-mtproto-proxy")
    with caplog.at_level(logging.INFO, logger="tg-mtproto-proxy"):
        cf_domain_cache._fetch()
        log.info(cf_domain_cache._FROM_GITHUB, 4)
        log.info(cf_domain_cache._FROM_GITHUB, 4)  # a later real fetch keeps its words
    lines = [r.getMessage() for r in caplog.records if "domain pool" in r.getMessage()]
    assert lines == ["CF proxy domain pool set from the saved list (4 domains)",
                     "CF proxy domain pool updated from GitHub (4 domains)"]
