"""Tests for the root mode Magisk module build (android/tools/build_magisk_module.py)."""
import io
import os
import sys
import tarfile
import zipfile

import pytest

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
sys.path.insert(0, os.path.join(ROOT, 'android', 'tools'))

import build_magisk_module as bmm  # noqa: E402


def _fake_zapret() -> bytes:
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tar:
        for inside, _ in bmm.ZAPRET_FILES:
            data = f"contents of {inside}".encode()
            info = tarfile.TarInfo(f"zapret-{bmm.ZAPRET_VERSION}/{inside}")
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
    return buf.getvalue()


def test_module_zip_has_every_file_with_the_right_modes(tmp_path):
    version, code = bmm.app_version()
    entries = bmm.module_entries(version, code, bmm.zapret_files(_fake_zapret()))
    out = tmp_path / "module.zip"
    bmm.write_zip(out, entries)
    with zipfile.ZipFile(out) as zf:
        names = set(zf.namelist())
        assert {"module.prop", "customize.sh", "service.sh", "uninstall.sh", "action.sh",
                "common.sh", "strategy.conf", "bin/nfqws", "LICENSE-zapret.txt",
                "fake/tls_clienthello_gosuslugi_ru.bin",
                "META-INF/com/google/android/update-binary",
                "META-INF/com/google/android/updater-script"} <= names
        for info in zf.infolist():
            mode = info.external_attr >> 16
            assert mode & 0o111 if info.filename in bmm.EXECUTABLE else not mode & 0o111, info.filename
        prop = zf.read("module.prop").decode()
        assert "id=andmtproto-nfqws" in prop
        assert f"version={version}" in prop and f"versionCode={code}" in prop
        assert "@VERSION" not in prop and "@ZAPRET@" not in prop
        for name in names:
            if name.endswith(".sh") or name.endswith("update-binary"):
                assert b"\r\n" not in zf.read(name), name
        assert zf.read("META-INF/com/google/android/updater-script").strip() == b"#MAGISK"


def test_a_wrong_zapret_archive_is_refused(tmp_path):
    bad = tmp_path / "zapret.tar.gz"
    bad.write_bytes(_fake_zapret())
    with pytest.raises(SystemExit, match="not the pinned"):
        bmm.zapret_archive(bad)


def test_the_default_strategy_points_into_the_module():
    conf = (bmm.MODULE_DIR / "strategy.conf").read_text(encoding="utf-8")
    first = next(line for line in conf.splitlines() if line.strip() and not line.startswith("#"))
    assert "--dpi-desync-split-seqovl=681" in first
    assert "@@MODDIR@/fake/tls_clienthello_gosuslugi_ru.bin" in first
