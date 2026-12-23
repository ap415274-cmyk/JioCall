<div align="center">

<img src="app/src/main/res/drawable/app_logo.png" width="92" alt="JioCall Logo" />

# JioCall

**Native Android SIP / VoIP Dialer with PJSIP 2.17 (`libpjsua2.so`) — Automatic JioFiber Provisioning, plus Airtel, BSNL & *any* SIP fiber**

*Open-source JioJoin alternative built with **native C/C++ PJSIP (`PJSUA2 2.17`)**, **Kotlin**, and **Jetpack Compose** — make and receive landline VoIP calls (`AMR` / `PCMA` / `PCMU`) from your Android phone over Wi-Fi. **On Jio it connects automatically; on Airtel, BSNL or any other fiber it connects with the SIP credentials your ISP gives you.***

[![Latest Release](https://img.shields.io/github/v/release/ap415274-cmyk/JioCall?label=Release&color=1A73E8&style=flat-square)](https://github.com/ap415274-cmyk/JioCall/releases/latest)
[![GitHub Downloads](https://img.shields.io/github/downloads/ap415274-cmyk/JioCall/total?label=Downloads&color=2E7D32&style=flat-square)](https://github.com/ap415274-cmyk/JioCall/releases)
[![Android CI](https://img.shields.io/github/actions/workflow/status/ap415274-cmyk/JioCall/release.yml?branch=main&label=CI%20Build&style=flat-square)](https://github.com/ap415274-cmyk/JioCall/actions)
[![License](https://img.shields.io/github/license/ap415274-cmyk/JioCall?color=blue&style=flat-square)](LICENSE)

[![Android API](https://img.shields.io/badge/Android-9.0%2B%20(API%2028)-3DDC84?style=flat-square&logo=android&logoColor=white)](app/build.gradle.kts)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.2.10-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](gradle/libs.versions.toml)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white)](gradle/libs.versions.toml)
[![PJSIP](https://img.shields.io/badge/Native%20Engine-PJSIP%202.17%20(libpjsua2)-orange?style=flat-square)](#tech-stack--requirements)
[![ISP Support](https://img.shields.io/badge/ISP%20Support-Jio%20%C2%B7%20Airtel%20%C2%B7%20BSNL%20%C2%B7%20Any%20SIP-0B5FFF?style=flat-square&logoColor=white)](#works-with-airtel-bsnl-and-any-sip-fiber)

[Website](https://ap415274-cmyk.github.io/JioCall/) •
[Download APK](#download--install) •
[Screenshots](#screenshots) •
**[Works With Any Fiber](#works-with-airtel-bsnl-and-any-sip-fiber)** •
[Features](#features) •
[How It Works](#how-jiofiber--jioairfiber-provisioning-works) •
[Build From Source](#build-from-source) •
[FAQ](#troubleshooting--faq)

</div>

---

> [!IMPORTANT]
> **Independent Open-Source Project:** JioCall is not affiliated with, endorsed by, or sponsored by Reliance Jio Infocomm Ltd. *"Jio"*, *"JioFiber"*, *"JioAirFiber"*, and *"JioJoin"* are trademarks of their respective owners and are mentioned strictly to describe compatibility with your local ONT router. Use only on your own router/voice line or authorized SIP server.

---

🌐

## Works With Airtel BSNL and Any SIP Fiber

**Not on Jio? JioCall still works.** It's a complete SIP dialer — bring the credentials your ISP gives you.

> [!TIP]
> ## 📡 Three ways to connect
>
> | ISP / Fiber | Setup | What you need |
> | --- | --- | --- |
> | 🟢 **JioFiber / JioAirFiber** | **Fully automatic** — one tap | Nothing. JioCall finds your ONT and provisions itself (no OTP in Temporary mode). |
> | 🔵 **Airtel Xstream Fiber** | **Bring your own SIP credentials** | SIP username, password, realm & proxy from your Airtel ONT's **Voice / VoIP** page (e.g. `+91XXXXXXXXXX@<circle>.ims.airtel.in`) |
> | 🔵 **BSNL Bharat Fibre** | **Bring your own SIP credentials** | SIP username, password & server from your BSNL ONT's **VoIP** page (e.g. `mp.ftth.ims.bsnl.in`) — password usually comes from your LCO / 1500 |
> | 🔵 **Any other fiber, PBX or VoIP provider** | **Bring your own SIP credentials** | Any standard **SIP `UDP` / `TCP` / `TLS`** server — Asterisk, FreePBX, Grandstream, VoIP.ms, your office PBX… |
>
> **Open _Accounts → + →_ paste your credentials → dial.** Works on the same native PJSIP engine, with recording, video, diagnostics and the full dialer UI.
>
> **Why this matters:** Jio is the only Indian fiber ISP that hands out credentials automatically. Airtel and BSNL keep them behind your ONT's web page — JioCall doesn't need any hack for them, it just needs the values you already have access to.

---

## Why Switch from JioJoin to JioCall?

If you're tired of bloated apps, dropped landline calls, missing recordings, or clunky SIP setup on JioFiber / JioAirFiber — **JioCall** is built to be the cleanest, most capable open-source replacement on Android:

- **Instant setup**: Auto-discovers your Jio ONT router (no-OTP **Temporary** mode or OTP-verified **Permanent** mode).
- **Any fiber, not just Jio**: On **Airtel**, **BSNL**, or any other ISP, enter the SIP credentials you were given and call — no proprietary client, no vendor lock-in.
- **Native C/C++ PJSIP 2.17**: Real `libpjsua2.so` signaling & adaptive jitter buffering — built for rock-solid audio and mid-call stability.
- **Native H.264 video calling**: Direct video calls, peer upgrade handling, and camera-off slate streaming so calls don't drop.
- **Silent local call recording**: Saved directly to `Music/JioCall` with date/time filenames, seamless segment merging, inline scrubber playback, and sharing.
- **Zero ads, zero tracking, 100% open-source** (Apache-2.0).

---

## Download & Install

1. Download the signed release APK from [**GitHub Releases**](https://github.com/ap415274-cmyk/JioCall/releases/latest) (or directly from [`releases/JioCall-v1.21-release.apk`](releases/JioCall-v1.21-release.apk)).
2. Install on Android **9.0 (API 28)** or newer (`arm64-v8a`, `armeabi-v7a`, or `x86`).
3. Connect to your **JioFiber / JioAirFiber** Wi-Fi network, open the app menu -> **Connect JioFiber/AirFiber**, and choose:
   - **Temporary (`eth`)**: Instant setup with no OTP (credentials auto-renew when needed).
   - **Permanent (`wifi`)**: One-time OTP verification sent to your registered mobile number.
4. **On Airtel, BSNL or any other fiber / SIP provider**, skip step 3 — open **Accounts → +** and enter the SIP credentials your ISP gave you:
   - **Server / Proxy**, **Username**, **Password**, **Realm/Domain**, and transport (`UDP` / `TCP` / `TLS`).
   - Codec priority defaults to `AMR-WB, AMR, PCMA, PCMU` — for Airtel/BSNL move **PCMA (G.711 A-law)** to the top in **Settings → Codecs**.

---

## Screenshots

<div align="center">
<table>
  <tr>
    <td align="center"><b>T9 Dialer & Status</b></td>
    <td align="center"><b>Recents & Recordings</b></td>
    <td align="center"><b>Active AMR / VoIP Call</b></td>
    <td align="center"><b>Incoming Call Controls</b></td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/dialer.png" width="210" alt="JioCall Dialer Screen" /></td>
    <td><img src="docs/screenshots/recents.png" width="210" alt="JioCall Recents Screen" /></td>
    <td><img src="docs/screenshots/active-call.png" width="210" alt="JioCall Active Call Screen" /></td>
    <td><img src="docs/screenshots/incoming-call.png" width="210" alt="JioCall Incoming Call Screen" /></td>
  </tr>
</table>
</div>

---

## Features

### 🌐 Any Fiber: Airtel, BSNL & BYO SIP Credentials
- **One-tap carrier guides (new in v1.17)**: On **Accounts**, tap **Airtel**, **BSNL** or **Other** under *Airtel · BSNL · other fiber* — a dialog walks you through pulling the SIP details out of your ONT (with AI / YouTube walkthrough tips per ONT model), then **Add SIP account by hand** opens the editor pre-filled so calls start as soon as you paste the values.
- **Airtel Xstream Fiber**: Enter the SIP credentials from your Airtel ONT's **Voice / VoIP** page — username `+91<landline>`, auth user `+91<landline>@<circle>.ims.airtel.in`, realm and the regional SBC proxy. Standard IMS over **UDP `:5060`** with **PCMA** audio, so no Jio-specific headers are required.
- **BSNL Bharat Fibre**: Enter the SIP credentials from your BSNL ONT's **VoIP** page — username `+91<STD><number>`, realm `<circle>.ftth.ims.bsnl.in` (or `ftth.utims.bsnl.in`), and the voice server address. Plain RFC 3261 SIP; your password normally comes from your LCO or BSNL 1500.
- **Any other ISP, PBX or VoIP provider**: Full **SIP `UDP` / `TCP` / `TLS`** client with MD5 Digest auth, custom headers, number URI templates, SRTP/DTLS, ICE and STUN — works against Asterisk, FreePBX, Grandstream, VoIP.ms or any standards-compliant server.
- **Same engine, same features**: Recording, native H.264 video, diagnostics, call history and the full dialer UI work identically regardless of carrier.
- **Bring-your-own-credential model**: Jio is the only Indian fiber ISP that auto-provisions. For everyone else JioCall simply uses the credentials you already have — no router unlocking, no firmware hacks, no proprietary app.

### JioFiber & JioAirFiber Auto-Provisioning
- **Zero-config ONT discovery**: Automatically probes `jiofiber.local.html`, the active IPv4 default gateway, `192.168.29.1`, and `192.168.31.1` on port `8080` (`/request_account`) via raw ONT-compatible HTTP/HTTPS ([`JioRouter`](app/src/main/java/com/pp/jiocall/jio/JioRouter.kt), [`JioClient`](app/src/main/java/com/pp/jiocall/jio/JioClient.kt), [`RouterHttp`](app/src/main/java/com/pp/jiocall/jio/RouterHttp.kt)).
- **Both credential modes supported**: Instant **Temporary (`eth`)** credentials with automatic background renewal, or OTP-verified **Permanent (`wifi`)** registration.
- **Router whitelisting compliant**: Generates deterministic device MAC + `+sip.instance` UUID headers required by Jio ONT SIP proxies (`port 5068` over TLS).

### Native C/C++ PJSIP (`2.17`) SIP & Media Engine
- **Prebuilt `libpjsua2.so` (`arm64-v8a`, `armeabi-v7a`, `x86`)**: Uses native PJSIP/PJSUA2 (`2.17`) on Android via JNI ([`PjsipBackend`](app/src/main/java/com/pp/jiocall/sip/PjsipBackend.kt)) for RFC 3261 signaling (`TLS`, `TCP`, `UDP`), MD5 Digest auth, `100rel`/`PRACK`, SIP Outbound (`+sip.instance`), NAT keep-alives (`viaRewriteUse = 0`, `contactRewriteUse = 0`, `sdpNatRewriteUse = 0` matching RusTone), Hold/Unhold with mid-dialog glare retry, Call Waiting, Call Forwarding (`302`), Do Not Disturb (`486 Busy Here`), and Caller ID hiding (`Privacy: id`).
- **Tuned Native Audio & Codecs**:
  - Prioritizes **AMR-WB (`16000 Hz`)** and **AMR (`8000 Hz`, OpenCORE)** with `octet-align=1`, alongside **PCMA** and **PCMU** ([`codecSetParam`](app/src/main/java/com/pp/jiocall/sip/PjsipBackend.kt)).
  - Matches `pjmedia` `clockRate` and `sndClockRate` at `16000 Hz` mono (`noVad = true`, `ecTailLen = 0`, PJSIP adaptive jitter buffer defaults `jbInit = -1` / `jbMinPre = -1` / `jbMaxPre = -1` / `jbMax = 400`, `sndPlayLatency = 100`, `sndRecLatency = 100`, `streamKaEnabled = false`, `lockCodecEnabled = false` (no early UPDATE, same as pjsua default plus Jio router safety), unity `1.0f` levels, `4000-4200` RTP port range) with Android `MODE_IN_COMMUNICATION` focus/routing coordination and automatic mic/device recovery after concurrent SIM calls, speaker switches, or silenced capture ([`CallAudioController`](app/src/main/java/com/pp/jiocall/sip/CallAudioController.kt)).
  - Supports silent in-call WAV recording saved to `Music/JioCall` (with seamless resumed-segment merging, inline playback, and sharing), RFC 2833/4733 DTMF, serialized Hold/Unhold & unmute mic recovery, Speaker/Mute controls, CPU/Wi-Fi active call wake locks ([`CallService`](app/src/main/java/com/pp/jiocall/sip/CallService.kt)), and ITU-T E-model MOS quality telemetry ([`CallQuality`](app/src/main/java/com/pp/jiocall/sip/CallQuality.kt)).
- **Pure-Kotlin SIP/RTP Fallback Retained**: The original Kotlin signaling/RTP/AMR files ([`SipAccount`](app/src/main/java/com/pp/jiocall/sip/SipAccount.kt), [`RtpAudio`](app/src/main/java/com/pp/jiocall/sip/RtpAudio.kt), [`AmrCodec`](app/src/main/java/com/pp/jiocall/sip/AmrCodec.kt), [`JitterBuffer`](app/src/main/java/com/pp/jiocall/sip/JitterBuffer.kt), etc.) remain intact on disk and automatically run in non-native environments such as JVM unit tests.

### VPN & Remote Tunnel Routing (NetBird / Tailscale / WireGuard)
- **Call from anywhere**: When the phone is connected to the home network through a VPN tunnel (NetBird, Tailscale, WireGuard, OpenVPN or any Android VPN app), JioCall routes SIP and RTP through the tunnel automatically. The phone can use Wi-Fi or mobile data; the VPN must send `192.168.29.0/24` through the tunnel to the router.
- **One-time home setup**: advertise the router subnet from one device at home with masquerade (NAT) on, for example:
  ```bash
  # NetBird routing peer
  netbird up --network-route 192.168.29.0/24 --masquerade

  # Tailscale subnet router (then approve the route in the Tailscale admin page)
  tailscale up --advertise-routes=192.168.29.0/24
  ```
  On the phone, install the VPN app, join the same tailnet/network, and keep JioCall included in the VPN (not excluded in per-app settings).
- **Kernel route aware**: The app connects a UDP socket to the proxy to ask the kernel which source IP and interface (Wi-Fi, Ethernet, cellular or `tun*` / `wt*` / `wg*` tunnel) reaches the router. That IP is put in REGISTER, Contact and SDP (`o=`, `c=` and `a=rtcp:` lines), and RTP sockets bind to `0.0.0.0` so media flows over any interface (same logic as jf-landline).
- **Automatic switch**: JioCall watches default, Wi-Fi, VPN and cellular network callbacks plus a 60 s IP check. When the VPN starts, stops or gets a new tunnel IP, the app refreshes the PJSIP transports, reconnects the SIP session and puts the new tunnel / Wi-Fi IP into every SDP.
- **Router discovery and credential renewal over VPN**: While any VPN is active, the app skips the local Wi-Fi gateway and probes `192.168.29.1` first, which the tunnel routes to the home router. JioFiber/AirFiber temporary credential renewal works over the same tunnel, so calls keep working away from home.

### Dialer UX & Diagnostics
- **Material 3 Light & Dark Modes**: Smooth 3-tab pager (`Dial`, `Recents`, `Contacts`) with pre-cached pages (`beyondViewportPageCount = 2`) and GPU-driven Compose transitions.
- **Collapsible SmartDial Pad**: Scrolling contact suggestions automatically glides the dialpad down into a floating dialpad button (matching **Recents** & **Contacts**) with a compact typed-number bar, long-press **Paste / Copy / Clear** (and tap-to-paste when empty) clipboard support, centered Call pill, T9 highlighted matches ([`SmartDial`](app/src/main/java/com/pp/jiocall/data/SmartDial.kt)), `libphonenumber` formatting, contact avatars, and WhatsApp shortcut (`com.whatsapp` / `com.whatsapp.w4b`).
- **System Call Integration**: Full-screen dark caller/state-adaptive dynamic [`CallScreen`](app/src/main/java/com/pp/jiocall/ui/CallScreen.kt), swipe-to-answer/decline incoming controls ([`IncomingSlideControls`](app/src/main/java/com/pp/jiocall/ui/components/IncomingSlideControls.kt)), pre-answer Hold/Record guards, Android `CallStyle` notifications & missed-call alerts ([`CallService`](app/src/main/java/com/pp/jiocall/sip/CallService.kt)), per-contact [`CallHistoryScreen`](app/src/main/java/com/pp/jiocall/ui/CallHistoryScreen.kt), ongoing-call banner, proximity/CPU/Wi-Fi wake locks, and `tel:` / `sip:` deep links.
- **Live SIP Packet Inspector**: Built-in [`DiagnosticsScreen`](app/src/main/java/com/pp/jiocall/ui/DiagnosticsScreen.kt) with TX/RX counters, filters, search, copy, and share.

### What's New in v1.21
- **Call over VPN away from home (NetBird / Tailscale / WireGuard / OpenVPN)**: the app asks the kernel routing table which source IP reaches `192.168.29.1`. That tunnel IP goes into REGISTER, Contact and SDP (`o=`, `c=` and `a=rtcp:` lines), and RTP sockets bind to `0.0.0.0`, so media flows over the tunnel. The phone can use Wi-Fi or mobile data while the VPN stays connected.
- **Automatic switch**: JioCall watches default, Wi-Fi, VPN and cellular network callbacks plus a 60 s IP check. When the VPN starts, stops or gets a new tunnel IP, it refreshes the PJSIP transports, reconnects the SIP session and puts the new IP into every SDP. Every SDP rewrite covers the origin, connection and RTCP lines.
- **Router setup and renewal over VPN**: while any VPN is active, the app skips the local Wi-Fi gateway and probes `192.168.29.1` first. JioFiber/AirFiber temporary credential renewal works over the same tunnel.
- **Battery optimisation prompt and Settings card**: a new dialog and Settings card ask to exempt JioCall from battery optimisation, so incoming call alerts stay alive in the background.
- **Support Us**: the overflow menu has a "Support Us" item with a dialog to star the GitHub repository.
- **Verification**: unit tests pass. On a Samsung SM-G990B2 on home Wi-Fi with a NetBird tunnel to the home LAN, registration, a 199 test call INVITE, SDP and RTP all used the tunnel IP (`100.68.213.134`), and media went through `tun1`. The VPN on/off switch was not tested on the phone, and Tailscale/WireGuard were not tested on a phone.

### What's New in v1.20
- **"Connect JioFiber/AirFiber" 400 error fixed**: Some ONT routers answered `192.168.29.1 answered 400` on other users' fiber, while the same code worked on the test fiber. The router wants the request that RusTone sends. The app now sends `request_account` with exactly the same bytes as RusTone's HTTP client (`ureq` 3.4.2): `GET /request_account HTTP/1.1`, then `accept-encoding: gzip`, `user-agent: ureq/3.4.2`, an `accept` header for any type and `host: <router>:8080`, with no `Connection` header. If an ONT still says 400, the app retries the old bare-host request once.
- **Router replies read to the end**: The reply reader now stops at `Content-Length` or the final chunk, so a keep-alive answer does not hang, and gzip answers are decoded.
- **Clearer error text**: When a router still refuses, the message shows its status and the first part of its reply, plus a hint about the Wi-Fi network.
- **Verification**: `RouterHttpTest` (8 tests, one compares the exact request bytes) and `RequestAccountErrorTest` (4 tests) pass. A fake strict ONT on `emulator-5554` returned 200 to the first request, and the real JioFiber ONT `192.168.29.1` still found its voice line. The ONT of the affected user was not available, so that case is untested.

### What's New in v1.19
- **Background update checks no longer need a SIP account.** Every trip to the background (Home button, switching apps) now checks GitHub for a new release and posts an update notification — previously the check was skipped entirely unless you had a registered account with the background service enabled, so account-less users only ever learned about updates by opening Settings.
- **Doze-proof background checks.** The background check now holds a short partial wake lock, so the 15-minute keep-alive heartbeat can no longer let the device suspend the process mid-request and silently abort the check.
- **Stale-pending fix (from `4fd76e1`)**: an app holding a saved older update (e.g. pending 1.17 after 1.18 shipped) now refreshes against GitHub and shows the newer release instead of being shadowed by the saved one; the refresh no longer blanks an already-showing dialog.
- **Verification**: `testDebugUnitTest` + `lintDebug` pass. Live on `emulator-5554` with **no account configured**: open → GitHub → dialog; backgrounded after the 5-minute floor → update notification `id=45` posted, `update_notified_version=1.18` armed. Logcat clean.

### What's New in v1.18
- **Update Check Overhaul**: The app now checks GitHub **every time it opens or returns to the foreground** (the old six-hour throttle could hide a brand-new release until you tapped *Check for updates* in Settings). While the background service waits for incoming calls, a dedicated **5-minute check loop** runs and posts an **update notification** — one per version — so you hear about a new release even if you never open the app.
- **Rate-Limit Safe**: All automatic checks share one five-minute floor (GitHub allows 60 requests/hour), pending updates still open the dialog instantly without any network round-trip, and a failed check retries after one hour. The manual **Settings → Check for updates** button stays unlimited.
- **Verification**: `testDebugUnitTest` and `lintDebug` pass. End-to-end on `emulator-5554` against the real GitHub API: app open → check → *Update available* dialog on the first attempt; backgrounded service → 5-minute loop → update notification `id=45` with the dedupe flag set; Settings manual check → dialog. Logcat clean.

### What's New in v1.17
- **Airtel, BSNL & Other Fiber Buttons**: The Accounts screen now has an **Airtel · BSNL · other fiber** section next to the Jio auto-connect button. Tap your carrier to get a step-by-step guide for copying the SIP credentials out of your ONT's VoIP page — including built-in tips to ask AI or search YouTube for a walkthrough of your ONT model — then **Add SIP account by hand** opens the editor pre-filled (label + UDP transport) so you can paste the values and start calling.
- **Guided Setup Dialog**: Each carrier shows its expected realm format (`<circle>.ims.airtel.in`, `<circle>.ftth.ims.bsnl.in`), where to find the ONT login (`192.168.1.1` / `192.168.100.1`, sticker), which tab to open (Voice / VoIP / SIP), who to ask for the missing password (Airtel 121, BSNL 1500 / LCO), and a reminder to put **PCMA** first in Settings → Codecs.
- **Verification**: `testDebugUnitTest` and `lintDebug` pass; installed and launched on `emulator-5554`.

### What's New in v1.16
- **Custom SIP Server Options**: Every account now has a **Media & Security** section (**SRTP encryption** Off / Optional / Required / DTLS-SRTP / DTLS or SDES, **ICE**, **Rewrite NAT addresses**) and an **Advanced** section (**IP version**, **Empty initial auth header**, **Number URI template**, **Custom headers** on REGISTER and outgoing INVITE) in the account editor. **Settings** also has a new **SIP Network** section for STUN servers and User-Agent.
- **Codecs & NAT**: Every audio codec listed in Settings (Opus, G.722, iLBC and more) is now ordered automatically, not only AMR / PCMA / PCMU. Jio defaults stay the same: AMR-WB first, SRTP off, ICE off, no rewrite, 300 s registration.
- **TLS Self-Signed Support**: SIP TLS now accepts self-signed server certificates on all servers. The separate "Verify TLS certificate" switch is removed.
- **Android 17 Local Network Permission**: Declares and requests `ACCESS_LOCAL_NETWORK`, so custom SIP servers on your Wi-Fi network work on Android 17.
- **Faster Update Check**: The automatic GitHub update check now runs every 6 hours (retry after a failure stays 1 hour).
- **Account Update Fix**: The native account now rebuilds when any engine setting changes, including public address, SRTP, ICE, IP version, custom headers and number template.
- **Verification**: Unit tests and the release build pass. The 8-case custom-SIP test passed on `emulator-5554` against the local test server (UDP, TCP, TLS with self-signed cert, SRTP mandatory/optional/off, TLS+SRTP, RTP-only SRTP reject). The JioFiber line registered with `200 OK` on `emulator-5554` and re-registered after 300 s. No hosted third-party SIP provider and no incoming Jio call could be tested (no second line).

### What's New in v1.15
- **Built-in GitHub Update Checker**: Opens from **Settings -> App updates**. Checks the latest GitHub release with numeric version comparison, shows release notes, downloads the signed APK with a SHA-256 check, and opens the Android installer. The app also checks once when it opens.
- **Background Update Notifications**: While JioCall waits for incoming calls in the background, it checks GitHub at most once per day (one-hour retry after a failure, skipped during active calls). When a newer release exists, it posts one notification on the separate **App Updates** channel with release notes and an **Update now** action. Tapping the notification opens the app and the update dialog directly.
- **Safe Update Flow**: Pending updates are saved across app restarts, notifications are cancelled when the update dialog opens, and the notification uses its own ID and channel so call and missed-call notifications are not changed. Existing Settings manual check still works at any time.
- **Verification**: 5 `UpdateChecker` unit tests pass. The GitHub check, update dialog, download, install permission, and installer flow were tested on `emulator-5554` and a Samsung SM-G990B2. No dialling or call behaviour was changed.

### What's New in v1.14
- **JioFiber Router Stability**: Turned off early-dialog codec locking (`lockCodecEnabled = false`) so pjsua stops sending an UPDATE during ringing. The Jio router left that UPDATE unanswered, and a cancel at ringing then crashed the router voice service. Also kept pjsua's default REGISTER retry intervals (60 s first retry, then 5 min) instead of the 15/5/3 s overrides, so a failing router is not hit every few seconds.
- **Calm Registration Recovery**: A `FAILED` registration no longer deletes and recreates the account on every health check; pjsua keeps its own retry schedule, like RusTone. A successful credential renewal, a network change, or the manual refresh still starts a new attempt.
- **Jio 300 s Refresh & Renewal Limits**: Jio accounts register and refresh every 300 s, including older saved accounts that still say 3600 s. Automatic credential renewal is limited to once per 5 minutes, with a 5-minute back-off after a router `401`/`403` refusal (manual refresh buttons bypass these limits). Outgoing call failures only request new credentials on `401`/`403`/`407`, not on `502`/`503`/`504`.
- **Dialer & Accounts UI Polish**: Keypad keys now give smooth press feedback (slight scale and pressed color) with no layout or color changes. The account editor shows 300 s refresh for Jio accounts and warns before turning on Hide caller ID, since Jio does not fully support it.

### What's New in v1.13
- **Equal Two-Way Call Volume (Audio Gain Direction Fix)**: The pjsua2 wrapper swaps the level method names, so the earlier `callAud.adjustRxLevel(rxGain)` boost actually raised our outgoing voice and left the remote caller's voice at unity. [`PjsipBackend`](app/src/main/java/com/pp/jiocall/sip/PjsipBackend.kt) now boosts both directions on the call conference port with the same level (`1.5x` earpiece/headset, `1.8x` speaker): remote voice with `adjustTxLevel()` (`pjsua_conf_adjust_rx_level`) and outgoing voice with `adjustRxLevel()`. `connectMedia()` also keeps the playback port at unity via `adjustRxLevel(1.0f)`.
- **Kotlin Fallback Playback Gain**: Raised remote-voice playback in [`AudioGain`](app/src/main/java/com/pp/jiocall/sip/AudioGain.kt) to `1.5x` earpiece and `1.8x` speaker to match the native PJSIP path (used by video/fallback calls).
- **Verification**: 167 unit tests pass; live `199` call on `emulator-5554` logged `remoteVoiceGain=1.5 outgoingVoiceGain=1.5` and ended cleanly.

### What's New in v1.12
- **Louder Remote Voice (RX) Audio**: Boosted incoming remote-caller audio on PJSIP's conference bridge (`callAud.adjustRxLevel`: `1.5f` earpiece/headset, `1.8f` speaker) while keeping outgoing microphone (TX) strictly at `1.0f`; fixed `playDev.adjustTxLevel(1.0f)` in `connectMedia()` and ensured `applyMuteAndSpeaker()` updates RX gain even when muted or in speaker-only mode.
- **Per-Device Call Volume Fix**: Fixed [`CallAudioController`](app/src/main/java/com/pp/jiocall/sip/CallAudioController.kt) leaving `STREAM_VOICE_CALL` stuck at low volume (e.g., `3/15`) on devices without a built-in earpiece, and raised the auto-comfort floor to `60% → 85%` (tightened to skip premature speaker marking if HAL reports `null`).
- **Random `403 Forbidden` Auto-Recovery (RusTone-aligned)**: Added automatic router credential renewal on outgoing pre-answer `INVITE` `403/401/407/502/503/504` failures in [`PjsipBackend`](app/src/main/java/com/pp/jiocall/sip/PjsipBackend.kt), kept `accCfg.idUri` real on `REGISTER` when `hideCid` is enabled (applying `Anonymous` + `Privacy: id` only on outgoing `INVITE`), and enabled automatic Permanent → Temporary fallback in [`App.kt`](app/src/main/java/com/pp/jiocall/App.kt) after repeated `401/403/407` failures.

### What's New in v1.11
- **Call Recording & Recents Upgrade**: Save call recordings directly to `Music/JioCall` with standard date/time filenames (`Call recording <contact> (<direction>) yyyy-MM-dd_HH-mm-ss.wav`) and optional File Manager permission prompt; pause/resume recording seamlessly merges segments into one WAV file with chunked conversion on sample-rate mismatch; redesigned [`RecentsScreen`](app/src/main/java/com/pp/jiocall/ui/RecentsScreen.kt) and [`CallHistoryScreen`](app/src/main/java/com/pp/jiocall/ui/CallHistoryScreen.kt) with `All / Missed / Recorded` filters, direction icons, inline playback bar with scrubber, and FileProvider/MediaStore sharing.
- **Remote Audio & Jitter Stability (RusTone-aligned)**: Restored PJSIP adaptive jitter buffer defaults (`jbInit = -1`, `jbMinPre = -1`, `jbMaxPre = -1`, `jbMax = 400`), `sndPlayLatency = 100` / `sndRecLatency = 100`, RTP port base `4000-4200`, `streamKaEnabled = false`, and `lockCodecEnabled = true` to eliminate remote audio chopping/glitches; added `PJSUA_SND_DEV_SPEAKER_ONLY` watchdog guard and fixed `ensureAudioControllerReady()` return value.
- **Video, Security & Foreground Service Hardening**: Scoped trust-all TLS to local/private router hosts in both [`PjsipBackend`](app/src/main/java/com/pp/jiocall/sip/PjsipBackend.kt) and [`RouterHttp`](app/src/main/java/com/pp/jiocall/jio/RouterHttp.kt) (public hosts verify against the Android CA bundle, refreshed every 7 days); fixed `RouterHttp` swallowed errors, `dechunk()` copying, and `Set-Cookie` trimming; eliminated `PjsipAccountSession` ↔ `PjCallHandle` and `PJSUA_LOCK` ↔ `recordingOpMutex` deadlock risks; removed the `ACTION_ANSWER` notification trampoline; hardened Android 12+ FGS fallbacks and lock-screen minimization; fixed `VideoMedia` surface detach and thread teardown joins; added `sdpEpoch` versioning in [`SipAccount`](app/src/main/java/com/pp/jiocall/sip/SipAccount.kt); fixed `sip:` URI parsing, `callsFlow` races, `Store.lock` I/O, `VideoCallScreen` pointer pass-through, `BackHandler` order, `RecordingPlaybackController` lifecycle guards, and `SettingsScreen` forwarding drafts.

### What's New in v1.10
- **Smooth Jitter-Buffered Playback**: Configured PJSIP jitter buffer pre-buffering (`jbInit = 60`, `jbMinPre = 40`, `jbMaxPre = 160`, `jbMax = 400`) and playback/record latency (`sndPlayLatency = 140L`, `sndRecLatency = 120L`) to eliminate `prefetch=0` PLC chopping and `AudioTrack` underruns.
- **Per-Device Speakerphone Volume Boost**: Fixed [`CallAudioController`](app/src/main/java/com/pp/jiocall/sip/CallAudioController.kt) to wait for Android 12+ HAL communication-device confirmation (`OnCommunicationDeviceChangedListener` + fallback check) before boosting per-device `STREAM_VOICE_CALL`, preventing quiet speakerphone routes from remaining stuck at index `1`.
- **One-Way Audio (`rx=0`) Recovery & Warning**: Added [`InboundRtpStallDetector`](app/src/main/java/com/pp/jiocall/sip/DeadCallDetector.kt) to trigger a one-shot `PJSUA_CALL_REINIT_MEDIA` re-INVITE when outbound TX streams for 5 seconds with zero inbound RTP, plus a subtle `"No remote audio"` badge in [`CallScreen`](app/src/main/java/com/pp/jiocall/ui/CallScreen.kt).
- **Call-End Beep**: Added a smooth descending two-tone call-end chime (`660 Hz -> 440 Hz`) in [`ToneGenerator`](app/src/main/java/com/pp/jiocall/sip/ToneGenerator.kt) and deferred `AudioManager` teardown so call hangup feedback plays cleanly over the active earpiece or speakerphone route without HAL truncation.

### What's New in v1.9
- **Mid-Call Drop Prevention (RusTone-aligned)**: Filtered spurious Android connectivity callbacks by usable non-cellular IP signature so unchanged IPs never tear down live sockets mid-call, disarmed [`DeadCallDetector`](app/src/main/java/com/pp/jiocall/sip/DeadCallDetector.kt) (and legacy transport-loss watchdogs) upon reconnect while tracking active video RX packets, deferred mid-call credential renewals and `probeRegistration()` calls, disabled unsolicited NAT Contact/Via/SDP rewrites, and held `PARTIAL_WAKE_LOCK` + `WifiLock` for the duration of active calls.
- **Voice TX & Speaker/Earpiece Clarity**: Replaced stacked double TX/RX gain multipliers with unity `1.0f` levels to eliminate PCM overdrive clipping and speakerphone echo distortion, capped initial call volume lift at 75%, restored adaptive jitter buffering (`-1`), removed unsupported `adm.inputVolume` calls, and added automatic recovery for system-silenced or detached mic capture.
- **Registration `502` Recovery & Call History / Missed Calls**: Improved automatic router credential recovery across permanent/temporary fallback on `502`/router failures, added missed-call notification actions & per-contact [`CallHistoryScreen`](app/src/main/java/com/pp/jiocall/ui/CallHistoryScreen.kt), and updated recents/contacts live state.
- **Dark Dynamic Call Screen & Dialpad Paste**: Upgraded [`CallScreen`](app/src/main/java/com/pp/jiocall/ui/CallScreen.kt) with a deep obsidian caller- and state-adaptive aurora backdrop and smoked frosted glass control deck, and added long-press **Paste / Copy / Clear** on [`DialerScreen`](app/src/main/java/com/pp/jiocall/ui/DialerScreen.kt).

### What's New in v1.8
- **Full Native Video Calling (`PJSIP` + `PjCamera2`)**: Direct outgoing video calls (long-press **Call**), incoming video call answer with video or audio-only, mid-call camera upgrade and peer video-upgrade banner, upright front/back Camera2 rotation & aspect matching, and continuous `Camera off` slate video streaming with keyframe sync so IMS calls stay connected when turning camera off.
- **Jio IMS Video Interoperability**: Automatic voice redial with call-screen notice when the destination rejects initial video offers (`488`/`415`/`580`/`606`), clean handling of cancelled fallbacks, and automatic post-`200 OK` video stream recovery when Jio ISBC tears down early-media video in an `UPDATE` before answer.
- **Expanded Verification**: Added unit and native PJSIP instrumented tests covering Jio early `UPDATE` recovery, `488` voice redial cancellation, peer mid-call video upgrades, and camera pause/resume RTP flow.

### What's New in v1.7
- **Call Forwarding (`302`) & Decline (`603`) Fixes**: Fixed PJSIP `302 Moved Temporarily` responses so the forwarding `Contact:` target URI is actually transmitted (via `Call.answer(302)` + `SipTxOption`), switched user call declines to `603 Decline`, and prevented declined calls from being logged as missed.
- **Audio Volume & Multi-Session Reliability**: Preserved original pre-call volumes across overlapping/handoff sessions (`claimBaseline` / `consumeRestoreIfOwner`), capped in-call `STREAM_MUSIC` boost at ~85% instead of 100%, scoped `AudioRecordingCallback` to voice capture sources, and raised initial capture silence tolerance.
- **SIP/SDP/RTP Protocol & Lock Safety**: Preserved `CallState.FAILED` on call errors, kept answered `INVITE`s for pre-`ACK` `200 OK` retransmission, fixed multi-account incoming call isolation, validated RTP SSRC & negotiated payload types before NAT latching, supported `m=audio 0` SDP and `SHA-256` / case-insensitive Digest, and narrowed `SipEngine.dial()` locking.
- **UI Navigation, Settings & Manifest Hardening**: Fixed `BackHandler` precedence between the in-call keypad, route overlays, and call minimization; preserved unsaved Settings drafts and blocked blank Call Forwarding persistence; added startup `READ_CONTACTS` request; unexported `BootReceiver`.

### What's New in v1.6
- **Concurrent SIM Call & Mute Recovery**: Automatically re-acquires `MODE_IN_COMMUNICATION`, audio focus, and PJSIP's Android sound device (`AudioRecordingCallback`, `ACTION_MICROPHONE_MUTE_CHANGED`, `OnModeChangedListener`) when returning from a SIM call or SIM-side mute.
- **Reliable Hold & Unmute**: Disables Hold/Record until calls are answered, serializes concurrent Hold/Unhold toggles, and restores full audio/mic capture if a Hold request fails.
- **Dialer Collapsible Pad & Smooth Transitions**: Scroll-to-collapse dialpad to FAB with tap-to-reopen, compact centered **Call** pill (`152dp × 46dp`), and tear-free dialpad & tab slide animations.

---

## How JioFiber / JioAirFiber Provisioning Works

```mermaid
flowchart LR
    A[Android on Jio Wi-Fi] -->|1. Discover :8080/request_account| B[Jio ONT Router]
    B -->|2. Line info & voice status| A
    A -->|3. Request credentials :8443 HTTPS| B
    B -->|Temporary eth / Permanent wifi + OTP| A
    A -->|4. PJSIP REGISTER +sip.instance :5068 TLS| B
    A <-->|5. Native PJMEDIA RTP AMR / G.711| B
```

> [!NOTE]
> The auto-provisioning flow above is **Jio-specific** — Jio is the only carrier that exposes a local credential API on the ONT. On **Airtel**, **BSNL** or any other provider, steps 1–3 are replaced by credentials you enter once in **Accounts**, and registration goes straight to your ISP's SIP server (`UDP :5060`, `PCMA` codec) instead of the Jio ONT proxy (`TLS :5068`, `AMR`).

---

## Architecture

```text
app/src/main/
├── jniLibs/                      # Prebuilt PJSIP 2.17 binaries (arm64-v8a, armeabi-v7a, x86)
│   └── */{libpjsua2.so, libc++_shared.so}
└── java/
    ├── org/pjsip/pjsua2/         # SWIG Java JNI bindings for PJSUA2
    └── com/pp/jiocall/
        ├── App.kt                # Engine lifecycle, foreground watcher, credential refresh
        ├── MainActivity.kt       # Edge-to-edge Compose host, tel:/sip: intents, 3-tab UI
        ├── jio/                  # JioFiber / JioAirFiber ONT discovery & provisioning
        ├── sip/                  # PjsipBackend, SipEngine, SipAccount, CallAudioController, CallService
        ├── data/                 # Persistence, SmartDial index, contact & phone helpers
        └── ui/                   # Dialer, Recents, CallHistory, Contacts, CallScreen, VideoCallScreen, Connect, Settings, Diagnostics
```

---

## Tech Stack & Requirements

| Component | Details |
| --- | --- |
| **Android SDK** | Min SDK `28` (Android 9.0) • Compile / Target SDK `37` |
| **Language** | Kotlin `2.2.10` • Java `11` bytecode target |
| **Build System** | Gradle `9.6.0` • Android Gradle Plugin `9.5.2` (R8 optimization enabled) |
| **UI & Async** | Jetpack Compose BOM `2026.02.01`, Material 3, Coroutines `1.9.0`, `libphonenumber` `9.0.44` |
| **Native Engine** | Prebuilt `libpjsua2.so` & `libc++_shared.so` (`PJSIP 2.17` for `arm64-v8a`, `armeabi-v7a`, `x86`) — no local NDK required |

---

## Build From Source

### Clone & Build
```bash
git clone https://github.com/ap415274-cmyk/JioCall.git
cd JioCall

# Build debug APK
./gradlew assembleDebug

# Build minified release APK (auto-signs if keystore.properties or CI secrets are present)
./gradlew assembleRelease

# Install debug build on a connected device/emulator
./gradlew installDebug
```

On Windows PowerShell, use `.\gradlew.bat` with `JAVA_HOME` set to JDK 17+ / Android Studio JBR.

<details>
<summary>Optional: Release APK signing configuration (local & GitHub Actions)</summary>

- **Local signing**: create a gitignored `keystore.properties` in the repo root with `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`.
- **GitHub Actions (manual trigger)**: [`release.yml`](.github/workflows/release.yml) uses `workflow_dispatch` only (so pushing code or tags never auto-uploads unsigned APKs); set `RELEASE_KEYSTORE_BASE64`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and `RELEASE_KEY_PASSWORD` if running it manually.

</details>

### Tests & Lint
```bash
# Run JVM unit tests (SIP, SDP, RFC 4867 AMR framing, JitterBuffer, SmartDial, JioRouter)
./gradlew testDebugUnitTest

# Run Android Lint
./gradlew lintDebug

# Run instrumented tests on a connected Android device/emulator
./gradlew connectedDebugAndroidTest
```

---

## Troubleshooting & FAQ

- **Router not discovered automatically?**
  Make sure your phone is connected directly to your JioFiber / JioAirFiber Wi-Fi LAN (not cellular data or an isolated guest Wi-Fi). If needed, enter your router gateway IP manually (commonly `192.168.29.1` or `192.168.31.1`) on the **Connect JioFiber/AirFiber** screen.
- **`403 Device not whitelisted` during SIP `REGISTER`?**
  Verify your account was provisioned via **Connect JioFiber/AirFiber** (or re-connect in **Accounts**). Jio ONTs validate the device's deterministic `+sip.instance` UUID header alongside temporary/permanent credentials.
- **No audio on a specific PBX / SIP server?**
  Open **Diagnostics** from the overflow menu to inspect negotiated SDP codecs and check codec preference order (`AMR-WB, AMR, PCMA, PCMU`) in **Settings**.
- **Can I use this on Airtel / BSNL / another fiber instead of Jio?**
  Yes. Open **Accounts → +** and enter the SIP credentials your ISP gave you (server/proxy, username, password, realm, transport). Jio's automatic provisioning is Jio-only — every other carrier is set up manually, once. See [Works With Any Fiber](#works-with-airtel-bsnl-and-any-sip-fiber).
- **Registration fails on Airtel or BSNL?**
  Check three things: **(1)** you are on the same LAN as the ONT and the voice VLAN is reachable (Airtel uses VLAN `660`, BSNL uses a circle-specific voice VLAN — a static route to the SIP server subnet may be required); **(2)** the realm matches your circle (`<circle>.ims.airtel.in` / `<circle>.ftth.ims.bsnl.in`); **(3)** **PCMA (G.711 A-law)** is the top codec — these carriers do not use AMR.

---

## Permissions

Declared in [`AndroidManifest.xml`](app/src/main/AndroidManifest.xml):
- **Network & Local Provisioning**: `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `ACCESS_LOCAL_NETWORK` (Android 17+ local network access for LAN SIP servers; cleartext HTTP restricted in [`network_security_config.xml`](app/src/main/res/xml/network_security_config.xml) solely to local ONT endpoints `jiofiber.local.html`, `192.168.29.1`, `192.168.31.1`, and localhost/emulator).
- **Audio, Video & Calls**: `RECORD_AUDIO`, `CAMERA`, `MODIFY_AUDIO_SETTINGS`, `BLUETOOTH_CONNECT`, `WAKE_LOCK`, `VIBRATE`, `MANAGE_OWN_CALLS`.
- **Recordings & Storage**: `MANAGE_EXTERNAL_STORAGE` (optional, for saving directly to `Music/JioCall` with legacy `WRITE_EXTERNAL_STORAGE`/`READ_EXTERNAL_STORAGE` bounds), `READ_MEDIA_AUDIO`.
- **Contacts, Notifications & Background Reliability**: `READ_CONTACTS`, `POST_NOTIFICATIONS`, `REQUEST_INSTALL_PACKAGES` (for in-app update installs), `USE_FULL_SCREEN_INTENT`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `FOREGROUND_SERVICE*`, `RECEIVE_BOOT_COMPLETED`.

---

## Contributing & License

Contributions, bug reports, and device compatibility feedback are welcome via Issues and Pull Requests!

Licensed under the [**Apache License, Version 2.0**](LICENSE) — see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE).
