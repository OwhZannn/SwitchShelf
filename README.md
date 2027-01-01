<p align="center">
  <img src="./docs/assets/logo.webp" alt="SwitchShelf logo" width="128" />
</p>

# SwitchShelf — Multi-Account Browser for AI, Social & Google on macOS, Windows, Linux, iOS & Android

> **SwitchShelf is the successor to Muse Switcher.** Muse Switcher is
> **frozen / abandoned** and will receive no further updates; all development
> continues here. Coming from Muse Switcher? Your old encrypted
> `.musebackup` and plain cookie backups import directly — see
> **[MIGRATION.md](./MIGRATION.md)**.

> **Credits & lineage:** SwitchShelf descends from
> [lucaisgrowing/muse-switcher](https://github.com/lucaisgrowing/muse-switcher)
> (MIT licensed — upstream built the desktop clients, quota tracking, desktop
> group chats, Phone Link / Muse Relay, `SKILL.md` tools, plugins,
> WebDAV/encrypted sync, per-account proxies, and auto-update), through
> Fallahi Bagaskara's fork
> [fallahibagaskara/muse-switcher](https://github.com/fallahibagaskara/muse-switcher)
> ("Muse Switcher"), which added the English/Bahasa Indonesia interface,
> dashboard home, plain cookie backup, native iOS and Android apps,
> per-account auto-approve, and one shared version/release across platforms.
> The original copyright and MIT license are kept in full — see
> [`LICENSE`](./LICENSE).

<p align="left">
  <strong>English</strong> | <a href="./README.id.md">Bahasa Indonesia</a> ·
  <a href="https://fallahibagaskara.github.io/SwitchShelf/">Website</a> ·
  <a href="https://github.com/fallahibagaskara/switchshelf/releases/latest">Download (macOS .dmg / Windows .exe / Linux / iOS .ipa / Android .apk)</a> ·
  <a href="./MIGRATION.md">Migrating from Muse Switcher</a> ·
  <a href="https://fallahibagaskara.github.io/SwitchShelf/llms.txt">llms.txt</a>
</p>

<p align="center">
  <img src="./docs/assets/showcase.png" alt="SwitchShelf showcase: desktop split view with Claude and Muse side by side, and the iOS app in phone mockups" width="100%" />
</p>

**SwitchShelf** is an ultra-light native client (zero Electron / bundled
Chromium) for **Meta Muse ([muse.ai](https://muse.ai))** that keeps
every account on its own shelf: OS-level isolated logins, instant switching,
live quota, and group chats — on **five platforms from one repo, one version,
one release**: macOS, Windows, Linux, iOS, and Android.

## Platforms

| Platform | Stack | Notes |
| --- | --- | --- |
| **macOS 14+** | Swift 6 + AppKit + WebKit (`WKWebsiteDataStore` per account) | Apple Silicon + Intel builds |
| **Windows 10/11** | Rust + Tauri v2 + Edge WebView2 | Unsigned; SmartScreen → "More info" → "Run anyway" |
| **Linux** | Rust + Tauri v2 + WebKitGTK | New in SwitchShelf |
| **iOS** | SwiftUI + WKWebView, real desktop `muse.ai` UI | Not on the App Store; unsigned `.ipa`, free Apple ID signing lasts 7 days — guide: [ios/docs/INSTALL-WITHOUT-MAC.md](ios/docs/INSTALL-WITHOUT-MAC.md) |
| **Android 8.0+** | Kotlin, one isolated WebView profile per account | Universal `.apk`, needs an up-to-date Android System WebView — guide: [android/docs/INSTALL-ANDROID.md](android/docs/INSTALL-ANDROID.md) |

Every platform shows the **real desktop muse.ai UI** (Spaces, Library,
checking Muse's work), not a stripped-down mobile page.


## Services / Layanan

Preset accounts: **Muse, Claude, ChatGPT, Gemini, DeepSeek, Instagram,
TikTok, X, Threads, Facebook, Google**, plus any custom HTTPS site.
Every account — every service — gets its own isolated session and its own
per-account proxy (HTTP/SOCKS5 with username/password, fail-closed, visible
exit IP). Quota, auto-approve, group chats and skills are Muse-only
capabilities; other services get switching, proxy, backup and health check.
Interface languages: **English and Bahasa Indonesia only**.

## Features

- **Isolated multi-account containers** — one persistent, separate login per
  account; cookies and site storage never mix. Instant switching, account
  search, tags/pinning.
- **Live quota, two rows everywhere** — Free plan remaining and Additional
  tokens remaining, on the account card, grid, and Monitor; one-click jump to
  the account with the most quota and cross-account conversation handoff
  ("Continue").
- **Multi-account group chats** — persistent groups, `@all` / `@member`
  mentions, Parallel / Review / A2A, roles, shared context, `@Muse`
  auto-select, compare/adopt.
- **Per-account proxy** — HTTP/SOCKS5 with username/password auth on desktop,
  iOS, and Android, fail-closed, with a visible badge, exit IP, and Check IP.
- **Global proxy (all platforms)** — Settings → Global proxy sets one
  HTTP/SOCKS5 proxy (username/password supported, credentials shown masked)
  for every account that has no proxy of its own. An account's own proxy
  always wins; with no global proxy, blank accounts stay direct / follow
  the system as before. Saving applies immediately — open accounts without
  their own proxy reload through it (on Android their pages are closed and
  load through it next time), own-proxy accounts are untouched — and
  a dead/invalid global proxy fails closed with an error badge instead of
  silently using your real IP. Badges, health check, and Check IP label the
  source ("Global proxy" vs "Account proxy") with the verified exit IP.
  Local to the device only: excluded from backups, sync, and exports.
  Linux note: changing the global proxy applies immediately, but clearing
  it only fully takes effect after restarting SwitchShelf.
- **Auto-approve (opt-in, per account)** — OFF / Filtered / Full. Filtered
  approves routine publish/upload prompts; payment, password, pure-delete,
  and email-to-people prompts always stay manual. **"Always allow" is never
  auto-clicked, in any mode.**
- **Select accounts to export or delete** — Select / Select all on desktop
  (Dashboard and sidebar), iOS, and Android; export only the selected
  accounts as encrypted `.musebackup` or plain JSON, or delete them together.
- **Backup & sync that moves between platforms** — encrypted `.musebackup`
  (PBKDF2-SHA256 + AES-256-GCM, including group chats), plain cookie
  export/import, and encrypted WebDAV sync. A backup is effectively a full
  login — treat the file like a password.
- **Phone Link / Muse Relay** — pair a phone by QR to carry desktop accounts
  in your pocket, over LAN/Tailscale or your own AES-256-GCM end-to-end
  encrypted Cloudflare Worker relay (`relay-worker/`).
- **`SKILL.md` tools & plugins**, health check in Settings, media/ZIP in-app
  downloads, update check.
- **English + Bahasa Indonesia** interface on all platforms, switchable in
  Settings and applied immediately.

Auto-approve and proxy settings are stored **locally per device** by design
and are not included in backups; imported accounts start with auto-approve
OFF.

## Migrating from Muse Switcher

Muse Switcher (the fork) is frozen — no further updates, fixes, or releases.
SwitchShelf is its successor and imports its backups as-is:

1. In Muse Switcher, export an encrypted `.musebackup` (recommended) or a
   plain cookie backup.
2. Install SwitchShelf and import the file (Settings → Backup → Import).
3. Re-set per-device options (proxy, auto-approve) — those never travelled in
   backups.
4. Keep Muse Switcher installed until every account opens correctly in
   SwitchShelf, then remove it.

Full announcement text and step-by-step guide: **[MIGRATION.md](./MIGRATION.md)**.

## Building

Desktop UI is shared TypeScript/Vite (`src/`); each platform has its own
native shell (`macos/`, `windows/`, `ios/`, `android/`). See the per-platform
READMEs ([ios/README.md](ios/README.md), [android/README.md](android/README.md))
and `package.json` scripts (`npm run build:app`, `npm run build:win`,
`npm run typecheck`, `npm test`).

## License

MIT — see [`LICENSE`](./LICENSE). Original work © the muse-switcher
contributors ([lucaisgrowing/muse-switcher](https://github.com/lucaisgrowing/muse-switcher));
Muse Switcher fork and SwitchShelf by Fallahi Bagaskara
([fallahibagaskara](https://github.com/fallahibagaskara)). SwitchShelf is an
independent open-source client and is not affiliated with Meta.
