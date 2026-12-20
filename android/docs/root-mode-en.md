# Root mode (Magisk module)

For phones rooted with Magisk. The module helps where the provider blocks TLS connections to the Cloudflare proxy: without it, AndMTProto reaches CF on such networks only without TLS (port 80).

## What the module does

- It runs [nfqws from the zapret project](https://github.com/bol-van/zapret) (MIT license), which reshapes the first packets of **AndMTProto's own** TLS connections so the provider's filter lets them through.
- Other apps and Telegram itself are untouched, and so are AndMTProto's direct connections to Telegram's servers.
- AndMTProto notices the module by itself: with "Choose automatically" it connects to CF over plain TLS and doesn't use its own TLS bypass (together with the module they get in each other's way).
- The module has two bypass methods. If TLS doesn't get through with the first on a network, AndMTProto asks the module to switch to the second (it takes a few seconds) and checks again. It remembers the method that worked for that network and asks for it straight away the next time.
- The problem report (log) shows a "Root mode module … active" line.

Tested on 8 Dec 2026 on a Redmi Note 10 Pro (MIUI 14, Android 13, Magisk 31.1): TLS to the CF proxy got through 5 of 5 times on GPB mobile data and 3 of 3 on MTS Wi-Fi, and on Beeline Wi-Fi 2 of 6 with the first method, 3 of 6 with the second. Telegram over GPB mobile data worked over TLS, photos and videos included. Other networks may differ.

## Installing

1. You need root with **Magisk** and a 64-bit ARM phone (almost every recent one).
2. Download `AndMTProto-root-android-v….zip` from the **Assets** of the release; check it against `SHA256SUMS` if you like.
3. Magisk → **Modules** → **Install from storage** → pick the file.
4. Reboot. The module starts working 1–2 minutes after the phone has started.

AndMTProto itself needs no root: don't grant it anything in Magisk → Superuser.

## Settings and removal

- By default the module uses its own tested bypass methods, which module updates may improve. To use your own, copy `/data/adb/andmtproto/strategy.conf.example` to `strategy.conf` in the same folder (kept across module updates), edit it and press the module's action button in Magisk to restart nfqws. Each line without `#` is one method, in order; AndMTProto switches between them by itself. Delete `strategy.conf` to go back to the module's methods.
- The module's log: `/dev/andmtproto_nfqws/log`.
- Disable or remove the module in Magisk → **Modules**; after a reboot AndMTProto picks its connection as usual again.
