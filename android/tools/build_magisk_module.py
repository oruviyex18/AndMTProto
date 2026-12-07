"""
Build the AndMTProto root mode Magisk module (android/magisk/).

    python android/tools/build_magisk_module.py
    python android/tools/build_magisk_module.py --zapret-tar path/to/zapret-v72.13.tar.gz

Downloads zapret's release archive (or takes the one given), checks it against the
pinned SHA-256, and packs the module with zapret's Android arm64 nfqws, the
gosuslugi.ru fake ClientHello and zapret's MIT license. The module's version and
versionCode follow the app's (android/app/build.gradle.kts), so a release's module
matches its APK. Writes android/build/magisk/AndMTProto-root-<version>.zip.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import re
import sys
import tarfile
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MODULE_DIR = ROOT / "android" / "magisk"
GRADLE = ROOT / "android" / "app" / "build.gradle.kts"
CORE_INIT = ROOT / "proxy" / "__init__.py"
OUT_DIR = ROOT / "android" / "build" / "magisk"
CACHE_DIR = ROOT / "android" / "build" / "zapret"

ZAPRET_VERSION = "v72.13"
ZAPRET_URL = (f"https://github.com/bol-van/zapret/releases/download/{ZAPRET_VERSION}/"
              f"zapret-{ZAPRET_VERSION}.tar.gz")
ZAPRET_SHA256 = "25c74e6c5f48963fa244c2955e76694a07c39447245a0457e2efdc74b3317e68"

# From the zapret archive: (path inside zapret-<version>/, path in the module).
ZAPRET_FILES = [
    ("binaries/android-arm64/nfqws", "bin/nfqws"),
    ("files/fake/tls_clienthello_gosuslugi_ru.bin", "fake/tls_clienthello_gosuslugi_ru.bin"),
    ("docs/LICENSE.txt", "LICENSE-zapret.txt"),
]
# From android/magisk/, with the files that must be executable.
MODULE_FILES = ["customize.sh", "service.sh", "action.sh", "uninstall.sh", "common.sh",
                "strategy.conf", "META-INF/com/google/android/update-binary",
                "META-INF/com/google/android/updater-script"]
EXECUTABLE = {"bin/nfqws", "customize.sh", "service.sh", "action.sh", "uninstall.sh",
              "common.sh", "META-INF/com/google/android/update-binary"}


def _read(pattern: str, path: Path) -> str:
    match = re.search(pattern, path.read_text(encoding="utf-8"), re.M)
    if not match:
        sys.exit(f"Cannot find {pattern!r} in {path}")
    return match.group(1)


def app_version() -> tuple[str, str]:
    core = _read(r'__version__\s*=\s*"([^"]+)"', CORE_INIT)
    revision = _read(r"^val androidRevision = (\d+)", GRADLE)
    code = _read(r"^\s*versionCode = (\d+)", GRADLE)
    return f"{core}-android.{revision}", code


def zapret_archive(given: Path | None) -> bytes:
    if given is not None:
        data = given.read_bytes()
    else:
        cached = CACHE_DIR / f"zapret-{ZAPRET_VERSION}.tar.gz"
        if cached.exists():
            data = cached.read_bytes()
        else:
            print(f"Downloading {ZAPRET_URL}")
            with urllib.request.urlopen(ZAPRET_URL, timeout=120) as resp:
                data = resp.read()
    digest = hashlib.sha256(data).hexdigest()
    if digest != ZAPRET_SHA256:
        sys.exit(f"zapret archive SHA-256 {digest} is not the pinned {ZAPRET_SHA256}")
    if given is None:
        CACHE_DIR.mkdir(parents=True, exist_ok=True)
        (CACHE_DIR / f"zapret-{ZAPRET_VERSION}.tar.gz").write_bytes(data)
    return data


def zapret_files(archive: bytes) -> dict[str, bytes]:
    out: dict[str, bytes] = {}
    with tarfile.open(fileobj=io.BytesIO(archive), mode="r:gz") as tar:
        for inside, dest in ZAPRET_FILES:
            member = tar.getmember(f"zapret-{ZAPRET_VERSION}/{inside}")
            f = tar.extractfile(member)
            if f is None:
                sys.exit(f"{inside} is not a file in the zapret archive")
            out[dest] = f.read()
    return out


def _text(path: Path) -> bytes:
    # Shell scripts run on Android: LF line endings whatever the checkout has.
    return path.read_bytes().replace(b"\r\n", b"\n")


def module_entries(version: str, code: str, zapret: dict[str, bytes]) -> dict[str, bytes]:
    prop = (_text(MODULE_DIR / "module.prop.in").decode("utf-8")
            .replace("@VERSION@", version).replace("@VERSION_CODE@", code)
            .replace("@ZAPRET@", ZAPRET_VERSION.lstrip("v")))
    entries = {"module.prop": prop.encode("utf-8")}
    for name in MODULE_FILES:
        entries[name] = _text(MODULE_DIR / name)
    entries.update(zapret)
    return entries


def write_zip(path: Path, entries: dict[str, bytes]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as zf:
        for name in sorted(entries):
            info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))  # reproducible
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = (0o100755 if name in EXECUTABLE else 0o100644) << 16
            zf.writestr(info, entries[name])


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--zapret-tar", type=Path, help="zapret release archive to use instead of downloading")
    parser.add_argument("--out", type=Path, help="output zip (default android/build/magisk/AndMTProto-root-<version>.zip)")
    args = parser.parse_args()
    version, code = app_version()
    entries = module_entries(version, code, zapret_files(zapret_archive(args.zapret_tar)))
    out = args.out or OUT_DIR / f"AndMTProto-root-{version}.zip"
    write_zip(out, entries)
    print(f"Wrote {out} ({out.stat().st_size} bytes, module {version} / {code}, zapret {ZAPRET_VERSION})")


if __name__ == "__main__":
    main()
