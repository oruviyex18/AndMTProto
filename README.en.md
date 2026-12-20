<div align="center">

**[🇷🇺 Русский](./README.md) • 🇬🇧 English**

[![Downloads](https://img.shields.io/github/downloads/oruviyex18/AndMTProto/total?label=Downloads)](https://github.com/oruviyex18/AndMTProto/releases)

</div>

<div align="center">
	<br />
	<p>
		<img width="1729" height="910" alt="tgwsproxy" src="./docs/images/workflow.png" />
	</p>
</div>

> [!NOTE]
>
> ### This is an Android fork
>
> **AndMTProto** is a fork of [Flowseal/tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy) made to run on Android.
> The proxy core (`proxy/`) is taken from the original project unchanged and runs on the phone inside an Android app.
> Please report Android issues in [this repository](https://github.com/oruviyex18/AndMTProto/issues), not in the original one.

> [!TIP]
>
> ### [🎉 Support the author of the original project](./docs/EN/Funding.md)
>
> **USDT (TRC20)**: `TXPnKs2Ww1RD8JN6nChFUVmi5r2hqrWjuu`  
> **BTC**: `bc1qr8vd6jelkyyry3m4mq6z5txdx4pl856fu6ss0w`  
> **ETH**: `0x1417878fdc5047E670a77748B34819b9A49C72F1`  

> [!IMPORTANT]
>
> ### Google Play Protect
>
> AndMTProto has passed Google Play Protect's review. Android may still warn that the app comes from outside Google Play or hasn't been scanned yet; it does this for apps installed outside the store. Tap **More details** (or the down arrow) → **Install anyway**. If Android offers to send the app for a scan, you can accept.
>
> If Google Play Protect calls AndMTProto a **harmful app**, it's most likely an old version, or the file didn't come from here or was modified. Delete it and download the latest version from the releases page.
>
> AndMTProto collects no data and talks to no servers other than Telegram, Cloudflare (the fallback route through the shared CF proxy or your own domains and Worker) and GitHub (where the current list of CF proxy domains is downloaded from, and where it checks once a day whether a new AndMTProto version is out; you can turn the check off in the settings). The proxy listens only on `127.0.0.1`, so only Telegram on the same phone can connect to it. All the code is open in this repository, and the APKs are built from it by GitHub Actions.
>
> **Download the APK only from [this repository's releases page](https://github.com/oruviyex18/AndMTProto/releases).** Every release since `1.11.2-android.2` is signed with the same AndMTProto key (certificate SHA-256 starts with `14:03:0C:3F`), so Android won't install a tampered build over it.
>
> Other people's repositories with look-alike names such as "TG WS Proxy fix for Telegram" keep appearing on GitHub and are re-created daily. They have nothing to do with AndMTProto or the original tg-ws-proxy, and their builds may contain anything. Don't install APKs from them. If an APK from the releases page won't install over the "AndMTProto" you have (Android reports a conflict with the installed app), the installed one is someone else's build: uninstall it and install AndMTProto again.

# AndMTProto (TG WS Proxy for Android)

**A local MTProto proxy** for the Telegram app on Android that **speeds up Telegram** by routing its traffic through WebSocket connections. Data stays encrypted exactly as before, and no third-party servers are needed. The proxy only serves Telegram on the same phone.

## Contents

- **🚀 [Quick start](#quick-start)**
- [Setting up your own Cloudflare Worker (a free alternative to the CF proxy; connects only to Telegram)](./android/docs/cf-worker-en.md)
- [Setting up a Cloudflare domain (CF proxy)](./docs/EN/CfProxy.md)
- [Root mode (Magisk module): TLS to CF where the provider blocks it](./android/docs/root-mode-en.md)
- [Telegram test environment (test DCs)](./docs/EN/TestDc.md)
- [Fake TLS + upstream in Nginx](./docs/EN/FakeTlsNginx.md)
- [Building the Android app and syncing with the original project](./android/README.md)

## Quick start

**Requirements:** Android 7.0 or newer, a 64-bit processor (ARM64 or x86_64), and the Telegram app.

1. Go to the [releases page](https://github.com/oruviyex18/AndMTProto/releases) and download the latest `AndMTProto-android-v….apk` from **Assets**.
2. Open the file. If Android asks, allow installing apps from this source (your browser or file manager) and go back.
3. Tap **Install**.

New versions install over old ones and keep your settings. The exceptions are version `1.11.2-android.1` and debug builds you made yourself: they're signed with a different key, so uninstall them first.

**If it won't install**

- **"Package appears to be corrupt"**, "There was a problem parsing the package" or similar: the file most likely didn't download completely (this sometimes happens with GitHub). Download the APK again; the downloaded file's size should match the size under **Assets**. If the browser warns that the file may be harmful, choose "Download anyway".
- **"App not compatible"**, or the install doesn't start on a budget phone: check whether its Android is 32-bit. Some models (for example, the Samsung Galaxy A13) have a 64-bit processor but run Android in 32-bit mode. Any system info app can tell you: if its list of supported architectures (ABIs) doesn't include `arm64-v8a` (or `x86_64`), Android is 32-bit. AndMTProto doesn't work on such phones, and there won't be a 32-bit version: the Python runtime the proxy core runs on is only available for 32-bit Android with older Python versions, and the core needs a newer one.

### Features

- **Big start button** on the main screen: the proxy runs in the background as a service with a notification. Below it you see the state, the routes (WebSocket / Cloudflare) and connection stats
- **Open in Telegram / Copy link**: on the main screen after starting, until Telegram connects; then in the ⋮ menu of the “Telegram connected” card, and always in **Settings → Telegram link**
- **Hint cards**: errors, redundant proxies in Telegram, a new version; they go away once the problem is solved
- **Settings** (top bar): connection, route, masking (Fake TLS), app and advanced options. The secret is hidden. Changes are saved when you leave Settings, and a running proxy restarts
- **Log** (top bar): the latest log lines with a warnings / errors filter and copy; **Send full log** shares the whole log as a file (with dates). At every proxy start the log records the AndMTProto version, the phone model and Android version, battery optimisation and notifications, the main settings (without domains) and the network: Wi-Fi or mobile (with the carrier), the Wi-Fi band and signal, the local subnet, IPv6, the Private DNS mode and the MTU. The secret, domain names, the Wi-Fi network name and a public IP are not logged
- **TLS-blocking bypass**: since 16 Nov 2026 Russia blocks the CF proxy by the site name at the start of the TLS connection. By default AndMTProto splits that first message into two TLS records and two TCP packets, so the ISP's filter can't read the name while Cloudflare reassembles it as usual; no root needed. In **Settings → Route → CF connection**, "Choose automatically" is on by default: at every start, on a network change and when nothing gets through for a minute, AndMTProto checks the ways to connect and uses the first that works (TLS with the bypass, plain TLS, no TLS), meaning Telegram answers through it and more than 24 KB pass one connection each way: some ISPs cut connections to Cloudflare off after about 16 KB, and then the main screen says only another network or a VPN helps; the one in use shows under that option and on the main screen, and a card appears if none works. You can also fix one way for good: "TLS with blocking bypass", "Plain TLS" or "No TLS (port 80)", which AndMTProto then never changes. For the bypass you can pick a strategy: "Automatic" (the default: AndMTProto checks the ready-made strategies at start and on a network change and uses the first that works, meaning Telegram actually answers through it: on Beeline mobile data on 18 Nov 2026 the split connection opened but carried no data, and AndMTProto picked "Bare domain in SNI" there), one of them, or your own, ByeDPI-style (`--tlsrec`, `--split`, `--oob`, `--sni-parent`).
- **Telegram data centers**: under the routes, the main screen shows how Telegram reached each data center (DC1–DC5) in the last 10 minutes: WebSocket, CF, your Worker or TCP, or that a DC doesn't answer. If one doesn't, a hint below says that your own CF Worker usually helps. The problem report has the same line
- **Network changes**: when the phone switches between Wi-Fi and mobile data, or after airplane mode, the proxy restarts on the new network by itself (after 15 s on a switch, and not at all if the phone is back on the earlier network by then). AndMTProto remembers the CF connection that worked on each network (stored only as a hash; no Wi-Fi name needed) and starts with it when the phone comes back there, so the check only confirms it. If nothing gets through for a minute while Telegram keeps trying, it restarts once more, and if that doesn't help a card says what to try
- **Update the app** (at the bottom of the main screen): AndMTProto checks the GitHub releases; if there is a new version, a card with **Download** appears. It opens the new APK in the browser; then open the downloaded file and tap "Update" (settings are kept). AndMTProto doesn't download or install APKs itself: version 1.11.4-android.7 did, and Google Play Protect blocked it as harmful. If you installed it, just update to the next version. Below it, **Open project** opens the page with all AndMTProto releases on GitHub
- **Check for updates daily** (on by default): once a day AndMTProto checks the GitHub releases and shows a notification when a new version is out. Tapping it opens AndMTProto, where a card offers the update
- **Quick Settings tile**: turns the proxy on and off from the notification shade
- **Start on boot**: the proxy starts by itself after a restart (after the first unlock); on by default
- **Phone setup for background work**: one checklist card on the main screen: background work (battery optimisation), Autostart (Xiaomi, Huawei, Honor, OPPO / realme / OnePlus, Vivo), Start on boot and notifications. Each button opens the right settings, and when you come back AndMTProto ticks the step by itself; where a setting can't be read, tick it with “Done”. The card goes away once everything is done

### Setting up Telegram

**Automatic**

1. Open AndMTProto and tap the big start button. On Android 13 and newer, allow notifications.
2. Tap **Open in Telegram**, then **Connect proxy** in Telegram.

If Telegram doesn't open, tap **Copy link**, send the link to your Saved Messages in Telegram and tap it.

**Manual**

1. Telegram → **Settings** → **Data and Storage** → **Proxy Settings** → **Add Proxy**
2. Add a proxy:
   - **Type:** MTProto
   - **Server:** `127.0.0.1` (or your own)
   - **Port:** `1443` (or your own)
   - **Secret:** `dd` + the secret from AndMTProto's settings (copying the link is easier)

> [!WARNING]
> While Telegram is set to use this proxy, it only works when AndMTProto is running. If you turn the proxy off, turn it off in Telegram too: **Data and Storage** → **Proxy Settings**.

### Background work

To keep the system from stopping the proxy, go through the steps of the “Set up the phone for background work” card on the main screen. What to do at each step:

- Tap **Allow background work** in AndMTProto. In the list that opens, find AndMTProto and turn battery optimisation off for it (the wording depends on the phone).
- **Xiaomi, Redmi, POCO (MIUI / HyperOS):** tap **Allow background work**, pick AndMTProto, open its background activity control and choose "No restrictions". Then tap **Open Autostart settings** and turn on Autostart for AndMTProto.

## How it works

```
Telegram (Android) → MTProto Proxy (127.0.0.1:1443) → WebSocket → Telegram DC
```

1. The app starts an MTProto proxy on `127.0.0.1:1443`
2. Intercepts connections to Telegram IP addresses
3. Extracts the DC ID from the MTProto obfuscation init packet
4. Opens a WebSocket (TLS) connection to the matching DC through Telegram domains
5. If WS is unavailable (302 redirect), falls back to CfProxy / a direct TCP connection

The proxy core is written in Python and runs inside the app through [Chaquopy](https://chaquo.com/chaquopy/); the interface is Kotlin and Jetpack Compose.

> [!IMPORTANT] 
> ### Photos or videos don't load?
> **In AndMTProto's settings, remove everything from DC → IP except `4:149.154.167.220`**  
> **If that doesn't help, clear the field completely**  
> This mostly happens on accounts without Premium  
> If it still doesn't help, set up your own domain: [CfProxy.md](./docs/EN/CfProxy.md)

> [!TIP]
> ### Port already in use?
> On the first start after installing, AndMTProto picks the next free port by itself if `1443` is taken (e.g. by another proxy). If the port is taken later, it shows an error with a **Use port N** button. Tap it, then **Open in Telegram** → **Connect proxy** again.

## Automated builds

The Android app lives in [`android/`](./android/). The GitHub Actions workflow ([`.github/workflows/android.yml`](./.github/workflows/android.yml)) runs the tests, builds the APK and publishes a signed release when an `android-v*` tag is pushed. The [`.github/workflows/upstream-sync.yml`](./.github/workflows/upstream-sync.yml) workflow checks the original project for changes daily and opens a pull request to bring them in.

Supported devices for current builds:

- Android 7.0+ (API 24), ARM64 (`arm64-v8a`): most phones
- Android 7.0+ (API 24), x86_64: emulators and some tablets

## License

[MIT License](./LICENSE)
