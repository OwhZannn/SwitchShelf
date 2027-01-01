# SwitchShelf Android redesign — development status
**Branch:** `develop/android-redesign` · **Baseline:** `0295681f364e41e91f91f886fb321e1ce556a749` (v0.1.4) · **Date:** 2027-01-01

This is the implementation record for [the agreed specification](SWITCHSHELF_DEVELOPMENT.md). It is a development candidate, not a release approval, security audit certification, or proof that an APK has compiled or run. The main branch and release tags are not modified.

## Merged route fixes (branch `claude/fervent-shannon-9pxi9e`)

- One route owner (`ProxyRoute` / `RouteSwitch`) now serves the app and the background service. It replaces the per-manager mutex and uncertain-state guard: the route is unknown until ProxyController confirms it, other-route pages of both owners are closed first, and after a timeout the next open applies the route again instead of requiring a restart.
- Background auto-approve may run alongside proxied accounts again. It loads direct accounts only, pauses while an open page uses a proxy, and stays off while the VPN is requested.
- Deleting an account no longer clears a proxy that other open accounts share. A switched-on but invalid account proxy fails closed.
- While the VPN is requested, account downloads are fetched in-app on the VPN network instead of by DownloadManager, and are refused when the tunnel is not verified.
- None of this has been verified on a device yet.

## Baseline read-only audit

| Area | Finding and action |
| --- | --- |
| Account identity / profiles | Existing WebKit multi-profile API binds each WebView to its stable UUID before loading. The main activity blocks incompatible WebView versions. The background auto-approve service previously could create a default-profile view if the feature was unavailable; now it refuses. Never reassign a view across accounts. |
| Process-wide proxy | The existing code awaited ProxyController callbacks and serialized distinct group routes, but cached/background pages and rapid switching could overlap with a route transition. Added a mutex, uncertain-state guard on callback timeout, view identity/generation checks, disposal of different-route views, synchronous background-watcher teardown and guarded mount. This reduces known risks, but Chromium service workers and in-flight connections still require device verification. |
| WebView resources | Existing lazy cache max 4, group waves protected. Low-RAM cache target now 2; explicit trim and activity teardown. Prioritize protected group/active views; this is not a hard global RAM limit. Cookie profiles survive view eviction; external web composer drafts may not. |
| Quota | `quota.js` exposes plan percent and additional balance/total but does not establish compatible absolute plan capacity and unit. A total cannot safely be calculated from these data. Added optional typed balances, weighted calculation, strict validation and unknown state. No speculative scraping or manufactured capacity. |
| Data/backup | Existing account/group JSON, proxy crypto and encrypted backup contracts retained. Cookie mirror lives in app-private JSON (not app-level encrypted); a migration needs real-device and backup/restore fixtures before changing existing users' sessions. New skills use separate versioned atomic storage; VPN keys use a dedicated Android Keystore AES-GCM key. |
| Skills | Legacy per-group snippets were the only Android skill feature. Local library added, explicitly copies existing group snippets using deterministic IDs and preserves originals. No remote skill management or plugin execution. |
| Android SDK | Baseline minSdk 26, compile/target 35, AGP 8.7.3, JVM 17. Pinned WireGuard dependency requires CI compatibility/ABI check. |

## Development candidate: implemented in source

- **UI-01 / UI-02:** Emerald and Soft Dark semantic palette, high-contrast primary button text, preserved stacked cards, search repacks grid, All/Active/Muse filters, responsive 3-column grid with up to 9 initial items and View all, stable ID detail selection. The Monitor retains separate plan and additional metrics and freshness. Account status describes saved sessions rather than claiming online authentication from cookie presence.
- **CORE-01 / CORE-02 / CORE-03:** Native session profile isolation, no shared-profile background fallback; bounded WebView cache, low-memory trim, teardown; bottom-sheet searchable Quick Account Switcher from the account screen; route-ready gating and stale navigation token; same-route reuse, incompatible route view disposal.
- **QUOTA-01:** weighted total with exact compatible balances only; zero vs unknown distinct; old snapshots remain readable. Current extraction does not supply verified compatible balances, so small Muse cards will show a neutral track and “total unavailable.” Monitor remains the source for individual percentages.
- **SKILL-01:** versioned local registry, counts, search, active/inactive filter, create/edit/delete, toggle persisted, global/account/group/manual scopes, bounded UTF-8 Markdown import saved disabled after review, export name/description/body; duplicate names get distinct slugs after confirmation. Existing group snippets are unchanged, with optional explicit copy. Muse and group quick picker require review and explicit action to insert. Native local drafts keyed by stable account/group IDs are session-memory only. Direct Muse insertion supports a uniquely identified visible textarea on a trusted Muse host; other composers keep the draft for manual copy. Never submit a prompt from the skill picker.
- **NET-01 / NET-02 / NET-03 (experimental debug only):** import own Proton-provided .conf, validate one peer/numeric endpoint/full IPv4 route/DNS and deny imported split-app directives; encrypt config locally; selected profile, permission and one-click connect; official WireGuard userspace GoBackend; inject SwitchShelf package allowlist; backend state, recent peer handshake and Android VPN transport check; opt-in startup auto-connect. Persistent app-side requested gate pauses new account loads when tunnel is unverified. The branch does *not* promise an OS-level kill switch, absence of DNS/IPv6 leaks, always-on or automatic reconnect after service loss. VPN + active proxy is deliberately blocked pending routing tests. Background approval also disabled when VPN/proxy is configured. Release builds cannot start the embedded VPN. See the caveats below.
- **SEC-02:** existing backup formats unchanged; private VPN configurations excluded by separation. No key or secret strings committed.
- **UI-03 / UI-04 / UI-05:** existing service presets, login/import, group workflows and legacy settings retained, new network and AI/Skills sections; no replacement of the existing app with a prototype.

## Developer APK and testing

Debug APK is intentionally isolated from production with applicationId suffix `.dev`, versionName suffix `-dev`; new profiles, storage and login are separate. Do not uninstall the production APK. Export and restore only test data into the developer copy if desired. No signed release or automatic merge.

Local static verification: `python3 android/tools/verify.py` (Kotlin delimiter scan, JS syntax, XML/JSON, algorithm mirrors and structural assertions). The new JVM unit tests cover weighted quota and eligibility/Markdown parsing, and must be run by Gradle. Static verification is not compilation.

Build on an Android SDK 35/JDK 17 machine:

```bash
cd android
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Install only after compile success; use test accounts, a legitimate test VPN config, and no private data for initial leak tests.

## Device verification gates (not yet completed)

1. Account A/B same domain, different cookies/storage, rapid A→B→A switching, direct/proxy A/B, group waves; forced proxy timeout, deletion, renderer crash, low-memory/rotation.
2. VPN permission denied/revoked, tunnel handshake failure and network change; inspect actual exit IP from SwitchShelf, IPv4/IPv6, DNS, WebSocket, service workers, downloads and background/kill conditions. Test that other apps do not route via the SwitchShelf tunnel. No claim of kill-switch safety based on app-side state.
3. WireGuard dependency version/ABI/native 16KB-page compatibility, license/notice and vulnerability review; foreground-service behavior on Android 8 through 15+.
4. Free and top-up absolute unit/capacity contract verified with real Muse responses and sanitized fixtures before enabling total. Individual Monitor percentages should be unchanged.
5. Skill import/export/duplicate/invalid file, scope, toggle and restart; test actual Muse composer selector and non-submitting insertion. Verify typed draft isolation and legacy group behavior. Validate backup migration separately before changing storage formats.
6. Run layout/touch target, contrast, font scaling and TalkBack checks; compare the latest Android UI to the approved preview. Measure startup, switching, RAM, battery, ANR and crash baseline vs development.
7. App Lock, Plugin Manager, historical analytics/notifications/widgets and custom theme are deferred proposals from Section 13 of the specification, not active features.

**Important limits:** Android per-app VPN is a package policy, not a per-account geography policy. Handshake proves peer authentication, not internet reachability or all-route privacy; an Android VPN service can stop or be replaced, and protection can lapse before UI reacts. The development build is not appropriate for sensitive use until the above tests pass. The original provider config remains on the user's storage until they remove it. This integration is not Proton's official client. Free plan server availability depends on provider configuration.

Technical references: [Proton WireGuard setup](https://protonvpn.com/support/wireguard-configurations), [Android VPN developer guidance](https://developer.android.com/develop/connectivity/vpn), [WireGuard tunnel library](https://central.sonatype.com/artifact/com.wireguard.android/tunnel/1.0.20260102) (Apache-2.0), [WireGuard upstream](https://git.zx2c4.com/wireguard-android/).
