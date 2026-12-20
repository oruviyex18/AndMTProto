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


def _sh(tmp_path, script, conf=None):
    """Runs `script` after sourcing the module's common.sh, with its paths in tmp_path."""
    import shutil
    import subprocess
    sh = shutil.which("sh") or shutil.which("bash")
    if sh is None:
        pytest.skip("no POSIX shell")
    moddir = tmp_path / "mod"
    moddir.mkdir(exist_ok=True)
    (moddir / "strategy.conf").write_bytes((bmm.MODULE_DIR / "strategy.conf").read_bytes())
    files = tmp_path / "files"
    files.mkdir(exist_ok=True)
    run = tmp_path / "run"
    run.mkdir(exist_ok=True)
    user_conf = tmp_path / "user.conf"
    if conf is not None:
        user_conf.write_text(conf, encoding="utf-8")
    common = (bmm.MODULE_DIR / "common.sh").as_posix()
    prelude = (f'MODDIR="{moddir.as_posix()}"; . "{common}"; CONF="{user_conf.as_posix()}"; '
               f'RUN_DIR="{run.as_posix()}"; INDEX_FILE="$RUN_DIR/index"; BAD_FILE="$RUN_DIR/bad"; APP_FILES="{files.as_posix()}"; '
               'stop_nfqws() { :; }; log() { echo "LOG $*"; }; ')
    out = subprocess.run([sh, "-c", prelude + script], capture_output=True, text=True, timeout=30)
    assert out.returncode == 0, out.stderr
    return out.stdout.strip(), files, run


def test_the_module_lists_its_strategies_in_order(tmp_path):
    out, _, _ = _sh(tmp_path, 'strategy_count; strategy_index; strategy')
    count, index, first = out.splitlines()
    assert (count, index) == ("2", "0")
    assert "--dpi-desync-split-seqovl=681" in first and "@MODDIR@" not in first
    assert first.endswith("/mod/fake/tls_clienthello_gosuslugi_ru.bin")


def test_the_users_own_list_wins(tmp_path):
    out, _, _ = _sh(tmp_path, 'strategy_count; strategy', conf="# mine\n\n--dpi-desync=fake\n")
    assert out.splitlines() == ["1", "--dpi-desync=fake"]


def test_the_app_can_ask_only_for_a_strategy_on_the_list(tmp_path):
    files = tmp_path / "files"
    files.mkdir()
    # (what the app wrote, what the module takes from it); 0 is the one in use.
    for asked, taken in (("1", "1"), ("1\n", "1"), ("0", "0"), ("2", ""), ("-1", ""), ("1; reboot", ""), ("", "")):
        (files / "root_strategy").write_text(asked)
        out, _, _ = _sh(tmp_path, 'requested_index; new_request && echo NEW || echo SAME')
        lines = out.splitlines()
        assert (lines[0] if len(lines) == 2 else "") == taken, asked
        assert lines[-1] == ("NEW" if taken == "1" else "SAME"), asked


def test_taking_a_request_switches_the_strategy(tmp_path):
    files = tmp_path / "files"
    files.mkdir()
    (files / "root_strategy").write_text("1")
    out, _, run = _sh(tmp_path, 'take_request; strategy_index; strategy; new_request && echo NEW || echo SAME')
    lines = out.splitlines()
    assert lines[0] == "LOG the app asked for strategy 2 of 2"
    assert lines[1] == "1" and lines[2].startswith("--dpi-desync=fake ")
    assert lines[3] == "SAME"
    assert (run / "index").read_text().strip() == "1"


def test_an_index_past_a_shorter_list_falls_back_to_the_first(tmp_path):
    run = tmp_path / "run"
    run.mkdir()
    (run / "index").write_text("1")
    out, _, _ = _sh(tmp_path, 'strategy_index; strategy', conf="--only\n")
    assert out.splitlines() == ["0", "--only"]


def test_the_status_says_which_strategy_of_how_many(tmp_path):
    import json
    (tmp_path / "mod").mkdir()
    (tmp_path / "mod" / "module.prop").write_text("version=1.12.0-android.10\n")
    out, files, _ = _sh(tmp_path, 'echo 1 > "$INDEX_FILE"; BOOT_COUNT=7; setuidgid() { shift; "$@"; }; '
                                  'write_status running 10281; cat "$APP_FILES/root_module.json"')
    status = json.loads(out.splitlines()[-1])
    assert (status["index"], status["count"], status["boot"]) == (1, 2, 7)
    assert status["strategy"].startswith("--dpi-desync=fake ")
    assert not (files / ".root_module.json.tmp").exists()


def test_the_status_is_put_in_place_as_the_app(tmp_path):
    # Root only builds it; the copy into the app's directory runs as the app's
    # user (setuidgid), so a link the app left there gets no root write.
    (tmp_path / "mod").mkdir()
    (tmp_path / "mod" / "module.prop").write_text("version=x\n")
    out, _, _ = _sh(tmp_path, 'setuidgid() { echo "AS $1"; shift; "$@"; }; BOOT_COUNT=1; '
                              'write_status running 10281')
    assert out.splitlines()[0] == "AS 10281"


def test_a_strategy_nfqws_refuses_is_set_aside_for_the_boot(tmp_path):
    files = tmp_path / "files"
    files.mkdir()
    (files / "root_strategy").write_text("1")
    out, _, run = _sh(tmp_path, 'take_request; drop_strategy && echo DROPPED; strategy_index; '
                                'new_request && echo NEW || echo SAME; requested_index; '
                                'drop_strategy && echo AGAIN || echo FIRST')
    lines = [l for l in out.splitlines() if not l.startswith("LOG")]
    # Back to the first; the app's request for 2 is ignored from now on;
    # nfqws failing with the first is no reason to set it aside.
    assert lines == ["DROPPED", "0", "SAME", "FIRST"]
    assert (run / "bad").read_text().split() == ["1"]


def test_windows_line_endings_dont_reach_nfqws(tmp_path):
    out, _, _ = _sh(tmp_path, 'strategy_count; strategy | od -c',
                    conf="# mine\r\n\r\n--dpi-desync=fake --dpi-desync-repeats=6\r\n")
    lines = out.splitlines()
    assert lines[0] == "1"
    assert "\\r" not in "".join(lines[1:])


def test_the_status_lists_the_strategies_set_aside(tmp_path):
    import json
    (tmp_path / "mod").mkdir()
    (tmp_path / "mod" / "module.prop").write_text("version=x\n")
    out, _, _ = _sh(tmp_path, 'BOOT_COUNT=1; setuidgid() { shift; "$@"; }; write_status running 1; '
                              'cat "$APP_FILES/root_module.json"; echo 1 > "$BAD_FILE"; '
                              'write_status running 1; cat "$APP_FILES/root_module.json"')
    first, second = [json.loads(l) for l in out.splitlines() if l.startswith("{")]
    assert first["bad"] == [] and second["bad"] == [1]


def test_a_request_with_leading_zeros_is_the_plain_number(tmp_path):
    files = tmp_path / "files"
    files.mkdir()
    run = tmp_path / "run"
    run.mkdir()
    (run / "bad").write_text("1\n")
    for asked, taken in (("01", ""), ("00", "0"), ("0", "0")):
        (files / "root_strategy").write_text(asked)
        out, _, _ = _sh(tmp_path, 'requested_index')
        assert out == taken, asked


def test_stopping_nfqws_waits_until_it_has_gone(tmp_path):
    # A stand-in that takes a moment to exit after SIGTERM, like nfqws unbinding its
    # queue. The test's stop_nfqws stub is replaced by the real one, in the test's folder.
    common = (bmm.MODULE_DIR / "common.sh").as_posix()
    script = (f'R="$RUN_DIR"; . "{common}"; RUN_DIR="$R"; PIDFILE="$R/nfqws.pid"; '
              'sh -c "trap \'sleep 1; exit 0\' TERM; while :; do sleep 0.1; done" </dev/null >/dev/null 2>&1 & '
              'pid=$!; echo $pid > "$PIDFILE"; sleep 0.3; stop_nfqws; '
              'kill -0 $pid 2>/dev/null && echo ALIVE || echo GONE; kill -9 $pid 2>/dev/null; true')
    out, _, _ = _sh(tmp_path, script)
    assert out.splitlines()[-1] == "GONE"


def test_the_action_button_starts_the_list_afresh():
    action = (bmm.MODULE_DIR / "action.sh").read_text(encoding="utf-8")
    reset = action.index('rm -f "$INDEX_FILE" "$BAD_FILE"')
    assert reset < action.index("stop_nfqws")
