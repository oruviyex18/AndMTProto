# AndMTProto: tg-ws-proxy for Android

Runs the unmodified [tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy) Python core
(`../proxy/`) on Android through [Chaquopy](https://chaquo.com/chaquopy/). The core
listens on `127.0.0.1:1443`, and the Telegram app connects to it as an MTProto proxy.

## Layout

| Path | What it is |
|---|---|
| `../proxy/` | Upstream core, copied into the APK at build time (`syncUpstreamProxy` task). **Never edit it here.** |
| `app/src/main/python/android_entry.py` | Adapter: config mapping, start/stop thread, status, `tg://` link. Mirrors `utils/tray_common.py`. |
| `app/src/main/python/ws_pool_control.py` | Pauses the core's WebSocket pool while the screen is off; WebSockets opened on demand meanwhile. |
| `app/src/main/python/cf_outcomes.py` | Counts the core's Cloudflare attempts and why they fail, for the automatic CF recheck and the app's reasons line. |
| `app/src/main/python/cf_dns.py` | Resolves the Cloudflare hosts: DNS over HTTPS when the system's DNS fails (or always), or one chosen Cloudflare IP; IPv4 addresses first. |
| `app/src/main/python/h2_rotate.py` | Moves the core's CF HTTP/2 media connections to a fresh connection before Cloudflare's GOAWAY after 10,000 requests cuts their requests. |
| `app/src/main/python/dc_health.py` | Which way each Telegram data center was reached in the last 10 minutes, for the main screen, the report and the log. |
| `app/src/main/python/fake_tls_eof.py`, `app/src/main/python/listener_restore.py` | Backports of upstream fixes not merged yet (Flowseal/tg-ws-proxy#1751, #1750); remove once upstream has them. |
| `app/src/main/python/log_repeats.py` | Writes a run of log lines that differ only by the client's port once, plus how many more there were. |
| `app/src/main/python/tls_bypass.py` | TLS-blocking bypass for the core's connections to CF and Telegram. |
| `app/src/main/java/.../ProxyCore.kt` | Kotlin → Python calls. |
| `app/src/main/java/.../ProxyService.kt` | Foreground service that owns the proxy thread, with notification actions. |
| `app/src/main/java/.../MainActivity.kt` | Compose screen: status, start/stop, Telegram link, settings, logs. |
| `app/src/main/java/.../NetworkMemory.kt` | The CF connection (and root mode strategy) that worked on each network, kept by a hash of the network. |
| `app/src/main/java/.../ProxySettings.kt` | Settings, stored with the same JSON keys as the desktop tray config. |
| `app/src/main/java/.../ProxyTileService.kt` | Quick Settings tile that shows and toggles the proxy. |
| `app/src/main/java/.../BootReceiver.kt` | Starts the proxy after boot when "Start on boot" is on. |
| `tools/make_icons.py` | Generates launcher and notification icons from upstream `icon.ico`. |
| `release-notes-template.md`, `tools/release_notes.py` | Release notes template (Russian, with install and setup guide) and the script that fills it in. |
| `app/requirements.txt` | Python packages for the core, shared by Chaquopy and CI. |
| `gradle/libs.versions.toml` | Versions of Gradle plugins and Android libraries. |
| `tests/test_android_entry.py` | Desktop pytest for the adapter against the real `proxy/`. |
| `tests/test_ws_pool_control.py`, `tests/test_cf_outcomes.py`, `tests/test_cf_dns.py`, `tests/test_h2_rotate.py`, `tests/test_log_repeats.py`, `tests/test_tls_bypass.py`, `tests/test_dc_health.py`, `tests/test_upstream_backports.py` | Desktop pytest for the modules above. |
| `tests/core_helpers.py` | Helpers for the tests that start the real core. |
| `cf-worker/worker.js`, `docs/cf-worker-*.md` | Our Cloudflare Worker (relays only to Telegram's networks) and its setup guide, linked from the app. Tests: `node --test android/cf-worker/worker.test.mjs`. |

## Build

Requirements: JDK 17+, Android SDK (platform 37), and **Python 3.13** on `PATH`
(`py -3.13` on Windows). Chaquopy requires the build Python's major.minor to match
the app's Python version. If 3.13 isn't on `PATH`, pass its path explicitly:

```bash
cd android
./gradlew assembleDebug -Pandmtproto.buildPython=/path/to/python3.13
```

The APK is written to `app/build/outputs/apk/debug/`. CI (`.github/workflows/android.yml`)
runs the upstream core tests and the adapter tests, then builds debug and release APKs.
Pushing a tag `android-vX.Y.Z` publishes a GitHub release.

### Release signing

Release APKs are signed with the AndMTProto release key. Without it they fall back to the
debug key, which is fine for local testing but must never be published: Android refuses
updates signed with a different key.

- **CI:** the repository secrets `ANDROID_KEYSTORE_BASE64` (base64 of the PKCS12 keystore),
  `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD`. The
  workflow prints the signer and fails on an `android-v*` tag if the APK is debug-signed.
- **Locally:** `./gradlew assembleRelease -Pandmtproto.signing=/path/to/keystore.properties`,
  where the file has `storeFile`, `storePassword`, `keyAlias` and `keyPassword`.

Keep the keystore and its passwords out of the repository, with a backup. If the key is
lost, existing installs can't be updated.

### Releasing

Release notes are in Russian, with the installation and setup guide, and an English
summary at the end. They come from [`release-notes-template.md`](release-notes-template.md);
only the summary and the list of changes are written for each release.

1. In `app/build.gradle.kts`, raise `versionCode` by 1 and set `androidRevision`: back to 1
   when upstream's `__version__` changed since the last release, otherwise +1. Merge to `main`.
   (After an upstream sync the sync PR already did this; don't bump again.) Name a bump
   commit pushed to `main` `Release <versionName>`, e.g. `Release 1.11.3-android.3`: CI
   skips that branch run because the tag run in step 4 builds the same commit.
2. Generate the notes from the repository root. This fills in the version, the previous release
   and the core version, and writes `android/build/release-notes.md` (not committed):
   ```bash
   python android/tools/release_notes.py
   ```
3. In that file, replace `{{SUMMARY}}` and `{{CHANGES}}` (Russian) and `{{SUMMARY_EN}}` and
   `{{CHANGES_EN}}` (English). If the installation or setup steps changed, update the template too.
4. Create an **annotated** tag with the notes and push it. `--cleanup=verbatim` keeps the
   `##` headings, which git would otherwise strip as comments:
   ```bash
   git tag -a android-v1.11.2-android.5 --cleanup=verbatim -F android/build/release-notes.md
   git push origin android-v1.11.2-android.5
   ```
   The workflow refuses to build a tag whose message is empty or still contains `{{...}}`,
   and publishes the message as the GitHub release notes.

Run the adapter tests locally:

```bash
pip install -r android/app/requirements.txt pytest
python -m pytest android/tests
```

## Keeping up with upstream

`.github/workflows/upstream-sync.yml` runs daily (or manually). It merges
`Flowseal/tg-ws-proxy` `main` into `upstream-sync/<sha>`, runs tests and the APK
build, and opens a PR. The PR lists any changes to the files the adapter mirrors.

When reviewing a sync PR:

1. **`proxy/config.py` (`ProxyConfig`) or CLI flags in `proxy/tg_ws_proxy.py` changed:**
   update `DEFAULT_CONFIG` and `_apply_config` in `android_entry.py`, then
   `ProxySettings.kt`, the settings form in `MainActivity.kt`, and both `strings.xml`.
2. **`_run()` / `stop_event` or the lifecycle in `utils/tray_common.py` changed:**
   update `start()`/`stop()` in `android_entry.py`. `_run_until_stopped()` cancels a run that
   is still preparing (e.g. the Fake TLS probe) when stop comes before the server listens;
   check it still holds if `_run()` starts waiting on something new before `start_server`.
3. **TLS code changed** (`create_ssl_context` / `set_x25519` in `proxy/utils.py`, the probe in
   `proxy/fake_tls.py`, or any new TLS client): upstream limits the key exchange to X25519
   because some ISPs' DPI stalls the large post-quantum ClientHello. Add every new TLS client
   to `test_core_tls_offers_only_x25519`. On the device, `_check_core_tls()` logs an error at
   start if the core's TLS offers more than X25519; if upstream drops the limit, restore an
   adapter patch (see android.6, PR #8) that covers every client in that test.
   The TLS-blocking bypass (`tls_bypass.py`) hooks `asyncio.sslproto.SSLProtocol`, so it covers
   only TLS opened with `asyncio.open_connection(ssl=...)`; a CF or Telegram client that
   opens TLS another way needs its own hook. `test_tls_bypass.py` checks the hook on a real socket.
4. **`proxy/pool.py` changed:** `ws_pool_control.py` uses its internals (`_refilling`, `_idle`,
   `_refill_after`, `try_fronting_first`, `_quiet_close`, `warmup()`) and wraps `ws_pool.get()`;
   check `_pause_pool`, `_ws_on_demand` and `install()` still match, and run
   `test_ws_pool_control.py`.
5. **CF proxy or CF Worker connect code changed** (`proxy/cf_websocket.py`,
   `_cfproxy_fallback` in `proxy/bridge.py`, `connect_one` in `proxy/pool.py`): the automatic CF
   recheck and the app's line on why Cloudflare fails count the core's attempts in
   `cf_outcomes.py`. Its `install()` replaces the `RawWebSocket` that `cf_websocket.py` and
   `pool.py` imported with counting subclasses and wraps `bridge.connect_cf_domains`. Check
   those names are still used that way, and run `test_cf_outcomes.py`, which drives the core's
   own code.
6. **New import or version pin in `pyproject.toml` that `proxy/` uses:** add it to
   `app/requirements.txt` (Chaquopy and CI both install from it). A native package needs an
   Android wheel from Chaquopy's index.
7. **`icon.ico` changed:** regenerate the launcher and notification icons with
   `pip install Pillow && python android/tools/make_icons.py`, then commit `android/app/src/main/res`.
8. **Only desktop files changed** (`windows.py`, `ui/`, `utils/`, packaging): nothing to do.
9. Install the APK, connect Telegram, and check that chats and media load. Then set the
   version as in [Releasing](#releasing) step 1 and merge with a merge commit (not squash),
   so upstream's commits stay in `main`'s history.
   `versionName` follows upstream's `__version__` automatically.

One-time setup on the fork: enable Actions, and allow GitHub Actions to create pull
requests (Settings → Actions → General).
