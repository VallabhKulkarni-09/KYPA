# Notification Mirror: High-Level Design (HLD)

Version 0.1 · Draft · 15 December 2026

## 1. Purpose and Scope

This document describes the high-level design of **Notification Mirror**: an Android app plus a website that shows a phone's notifications live in a desktop browser. The phone creates a session and shows a code. The user types a secret message on the phone, then opens `website.com/<code>` on any computer and enters the same secret. Notifications then stream to that browser, end-to-end encrypted with a key derived from the secret.

This HLD covers architecture, components, protocols, security, deployment and delivery plan. It does not cover pixel-level UI design or code.

### 1.1 Goals

- Mirror notifications from an Android phone to any modern browser in near real time.
- Pair with a short code and a user-chosen secret, with no account or sign-up.
- Keep notification content unreadable to the server (end-to-end encryption).
- Work on a wide range of Android versions (minSdk 26 and up) and be resilient to OEM battery management (Samsung first).
- Keep the server simple, cheap and stateless (no database, nothing stored on disk).

### 1.2 Non-Goals (v1)

- **iOS.** Apple does not let third-party apps read other apps' notifications, so this is not possible.
- Replying to notifications from the browser (possible later; out of scope for v1).
- Mirroring SMS content directly or storing notification history.
- Accounts, multi-device sync, or permanent pairing.
- Google Play distribution (needs a separate policy review; v1 ships as APK).

## 2. Key Constraints and Assumptions

| # | Constraint | Status |
| --- | --- | --- |
| C1 | Websites cannot read phone notifications; a companion Android app with Notification Access is required. | Certain |
| C2 | Notification Access cannot be granted via a normal permission dialog; the user enables it manually in system settings. | Known platform behaviour |
| C3 | Android 15 and later redact notifications where an OTP is detected, so such notifications may arrive hidden. | Reported in Android docs and third-party research; verify on device |
| C4 | Android 17 adds restrictions around end-to-end encrypted messages. The effect on notification listeners is not clearly documented. | **Unverified**; test on the S24 |
| C5 | Android 17 reportedly freezes idle `NotificationListenerService` processes. Exact conditions unknown. | **Unverified**; long-idle tests required |
| C6 | Samsung One UI can put unused apps to sleep, which can silently stop the connection. | Known; needs user guidance |
| C7 | Developer machine uses VS Code; the Android SDK is still required. Real-device testing is preferred (Samsung S24, Android 17). | Decided |

Assumption: a stable internet connection on both phone and computer. Assumption: users accept installing an APK outside Google Play.

## 3. User Flow

1. **Phone:** the user opens the app, grants Notification Access (first run only), and taps **Connect**.
2. The app requests a session from the server. The server allocates a unique **code** (for example `K7M2-Q9XD`).
3. The user types a **secret message** (minimum length enforced). The app derives an encryption key from it and starts mirroring.
4. **Computer:** the user opens `website.com/K7M2Q9XD`. The page shows "Enter your secret message".
5. The user types the secret. The browser derives the same key, verifies it against an encrypted check value, and shows the live feed.
6. Either side can end the session. The phone shows a persistent "Connected" notification with a **Disconnect** action. When the session ends, the code is dead.

Note: the original idea had the phone generate the code. For v1 the **server allocates it** to guarantee uniqueness and avoid collisions or squatting. The user experience is identical.

## 4. System Architecture

```
+---------------------------+          +-----------------------+          +--------------------------+
|  Android phone            |          |  Relay server         |          |  Browser (any computer)  |
|                           |   WSS    |                       |   WSS    |                          |
|  Flutter UI (Dart)        | <------> |  HTTP: static web +   | <------> |  Web client (JS)         |
|  Kotlin native layer:     |          |        REST bootstrap |          |  WebCrypto decrypt       |
|   - NotificationListener  |          |  WS:   rooms by code  |          |  Live feed UI            |
|   - Foreground service    |          |  In-memory only       |          |                          |
|   - WebSocket + crypto    |          |  Rate limits, expiry  |          |                          |
+---------------------------+          +-----------------------+          +--------------------------+
        encrypts events                  relays ciphertext only                decrypts events
```

### 4.1 Component Overview

| Component | Technology | Responsibility |
| --- | --- | --- |
| Android app (UI) | Flutter / Dart | Onboarding, permission guidance, connect screen, status, per-app filter, capture test, OEM help. |
| Android native layer | Kotlin | `NotificationListenerService`, foreground service, WebSocket client (OkHttp), key derivation and AES-GCM encryption, reconnect logic. |
| Relay server | Node.js (TypeScript), `ws`, Fastify | Allocates codes, manages rooms, relays encrypted frames, enforces limits and expiry. Serves the static web app. |
| Web client | HTML, JS (no framework required), WebCrypto | Secret prompt, key derivation, verification, decryption, live feed. |
| Edge / TLS | Caddy | Automatic HTTPS, WSS termination, basic request limits. |

**Design choice:** encryption and the WebSocket live in Kotlin, not Dart. This keeps the secret and key out of the Flutter layer as much as possible, survives the UI process being killed, and lets the foreground service work without the Flutter engine running.

## 5. Component Design

### 5.1 Android App

**Flutter layer (Dart)**

- Screens: Welcome and permission, Connect (code display, secret input), Session status, App filter, Capture test, Help (OEM battery settings).
- Talks to the native layer through a `MethodChannel` (commands such as start, stop, set filters) and an `EventChannel` (status updates such as connecting, connected, error, viewers count).
- The secret input screen uses `FLAG_SECURE` to block screenshots. The secret is passed to Kotlin once and never stored.

**Kotlin native layer**

- `MirrorListenerService` extends `NotificationListenerService`. It handles `onNotificationPosted`, `onNotificationRemoved` and rebinding. It filters events (see below) and forwards them to the session manager.
- `SessionService` is a foreground service with a persistent notification ("Connected to code XXXX", action: Disconnect). It owns the WebSocket, the derived key, the sequence counter and reconnect logic. The correct foreground service type for Android 14 and later must be confirmed from current docs before implementation.
- `CryptoEngine` performs PBKDF2 key derivation and AES-256-GCM encryption.
- `FilterStore` keeps the per-app allow list in local storage (the notification content itself is never persisted).

**Event filtering (default rules)**

- Drop ongoing, foreground-service and group-summary notifications, and the app's own notification.
- Per-app allow list. Default: nothing mirrored until the user picks apps; banking and messaging apps are never pre-selected.
- Notifications that arrive redacted or empty are forwarded as "hidden content" so the browser can show that something arrived.

**Supported minimum:** Android 8 (API 26). Behaviour is branched by API level for notification permission (13+), restricted settings (13+) and foreground service types (14+).

### 5.2 Relay Server

Stateless in the sense that **nothing is written to disk**. All state lives in memory and disappears on restart.

**Room (in memory)**

| Field | Description |
| --- | --- |
| `code` | 8 characters from a 32-character alphabet (about 40 bits), unambiguous letters and digits. |
| `hostToken` | Random 256-bit token given to the phone at creation; used to reconnect and to authorise Disconnect. |
| `kdf` | Public parameters: algorithm, iteration count, salt. |
| `check` | Encrypted known value, so a browser can verify the secret. |
| `phone` | Current phone socket, if connected. |
| `viewers` | Set of browser sockets (default maximum 3). |
| `createdAt`, `expiresAt`, `lastActivity` | For expiry and idle timeout. |
| `buffer` | Optional ring buffer of the last N encrypted frames (default 50, at most 10 minutes) for browser reload. Ciphertext only. |

**Responsibilities**

- Create rooms, issue codes and host tokens.
- Accept a phone connection with a valid host token and viewer connections with a valid code.
- Relay phone frames to all viewers in the room without inspecting payloads.
- Enforce expiry (maximum session lifetime, idle timeout), per-IP and per-code rate limits, message size limits and viewer limits.
- Close the room immediately when the phone disconnects permanently or the user taps Disconnect.

### 5.3 Web Client

- Served as static files from the same domain. No third-party scripts, strict Content-Security-Policy.
- Route `/<code>`: fetches room info (salt, KDF parameters, check value) and shows the secret prompt. Invalid or expired code shows a clear message; "waiting for phone" state is shown if the phone is offline.
- Derives the key with WebCrypto PBKDF2, verifies the check value, then opens the WebSocket and decrypts frames.
- Live feed: app name, title, text, time; handles **posted**, **updated** and **removed** events (a dismissed notification disappears or greys out).
- Optional: browser sound and desktop notifications (user-controlled). Feed is kept in memory only and cleared when the tab is closed.
- Status indicators: phone connected or offline, last event time, session countdown.

## 6. Protocol

Transport: JSON text frames over WSS. REST endpoints are used only for bootstrap.

### 6.1 REST (bootstrap)

| Endpoint | Caller | Purpose |
| --- | --- | --- |
| `POST /api/rooms` | Phone | Create a room. Body: `kdf` params, salt, `check`, requested TTL. Returns `code`, `hostToken`, `expiresAt`. |
| `GET /api/rooms/:code` | Browser | Returns `kdf`, salt, `check`, phone status. Rate limited. 404 if unknown or expired. |
| `DELETE /api/rooms/:code` | Phone | Ends the session (requires `hostToken`). |

### 6.2 WebSocket

Path `/ws`. First frame identifies the role.

| Direction | Type | Purpose |
| --- | --- | --- |
| client to server | `hello` | `{role: "host", code, hostToken}` or `{role: "viewer", code}` |
| server to client | `ready` | Role accepted; current viewer count and phone status. |
| host to server | `event` | Envelope with ciphertext (see below). |
| server to viewers | `event` | The same envelope, unchanged. |
| server to client | `presence` | Phone or viewer joined or left. |
| both | `ping` / `pong` | Keep-alive. |
| server to client | `closed` | Session ended (reason: expired, disconnected, idle, limit). |
| server to client | `error` | Code and message (for example rate limited). |

### 6.3 Event Envelope

```
{ "v": 1, "seq": 1042, "nonce": "<base64, 12 bytes>", "ct": "<base64 ciphertext+tag>" }
```

Plaintext (before encryption) is a JSON object, versioned:

```
{ "kind": "posted" | "updated" | "removed",
  "id": "<notification key>", "pkg": "com.example.app", "app": "Example",
  "title": "...", "text": "...", "ts": 1765800000000,
  "hidden": false }
```

Everything, including the app name, is inside the ciphertext, so the server learns only timing and approximate size. Plaintext is padded to size buckets to reduce size leakage.

## 7. Cryptography Design

| Item | Decision |
| --- | --- |
| Key derivation | PBKDF2-HMAC-SHA256, random 16-byte salt, 600,000 iterations (OWASP guidance at time of writing; re-check when building). Native on both Android and WebCrypto, so no extra libraries. |
| Key hierarchy | Master key from PBKDF2, then HKDF to separate keys for `check` and `events`. |
| Cipher | AES-256-GCM. |
| Nonce | 96-bit: 4-byte random per-session prefix plus 8-byte counter. Never reused within a session. |
| AAD | `v`, `code`, `seq`. The server cannot replay, reorder or move frames between sessions without detection. |
| Check value | Known string encrypted with the check key; browser decrypts it to confirm the secret before opening the feed. |
| Secret handling | Never sent to the server, never stored. Key held in memory only. Wiped on disconnect (best effort; Dart strings cannot be zeroed). |
| Replay and ordering | Browser rejects frames with a `seq` that is not strictly increasing. |

**Testing:** a shared set of test vectors (fixed secret, salt, nonce, plaintext, expected ciphertext) is run on both Kotlin and JavaScript in CI. Cross-platform crypto mismatches are the most likely class of bug.

### 7.1 Honest Limitation: Offline Guessing

Because the server cannot verify the secret, anyone who knows or guesses a valid code can fetch the salt and check value and **try secrets offline**. The slow key derivation and the code's short life limit this, but a weak secret can still be broken. Mitigations in v1:

- Minimum secret length (10 characters or more) and a built-in "generate a passphrase" button; reject very common secrets.
- Long random codes, short pairing window (the browser must connect within 5 to 10 minutes of creation, configurable), rate limiting per IP on `GET /api/rooms/:code`.
- Optional QR code later, carrying a random key (removes the secret-guessing problem entirely).
- Long-term option: a PAKE protocol (SPAKE2 or OPAQUE) so the server can reject wrong guesses online and no offline attack is possible. Higher effort; tracked as a future item.

## 8. Session Lifecycle

```
CREATED  -- phone connects WS --> ACTIVE (waiting for viewer)
ACTIVE   -- viewer joins      --> STREAMING
STREAMING -- phone drops      --> PHONE_OFFLINE (grace period, e.g. 2 minutes)
PHONE_OFFLINE -- phone returns --> STREAMING   |   grace expires --> CLOSED
any state -- Disconnect / TTL / idle timeout / abuse --> CLOSED (room deleted)
```

- **Pairing window:** if no viewer joins within the window, the room closes.
- **Maximum lifetime:** user-selectable (for example 1h, 8h, 24h; default 8h).
- **Idle timeout:** no events and no viewer activity for a set period closes the room.
- Codes are never reused while a room exists and are retired when it closes.

## 9. Reliability and Performance

- **Reconnect:** exponential backoff with jitter, WebSocket pings, `ConnectivityManager.NetworkCallback` for network changes, re-binding of the listener if the system unbinds it.
- **Battery and OEM:** foreground service, battery-optimisation exemption prompt, and a help screen with Samsung, Xiaomi, OnePlus and Pixel guidance. Samsung's "Never auto sleeping apps" list is part of onboarding.
- **Delivery semantics:** best effort, in order. No server-side persistence. Browser shows a gap marker if `seq` jumps. Notifications generated while the phone was offline are dropped, not queued indefinitely.
- **Targets (to validate by load test):** end-to-end latency under 1 second at p95 on normal networks; a single small VPS instance handling about 1,000 concurrent rooms; per-frame limit of 16 KB.
- **Scaling path:** v1 is a single instance. If needed, shard rooms by code across instances (consistent routing by code) or add Redis pub/sub. Not required for the initial release.

## 10. Security and Privacy

### 10.1 Threat Model Summary

| Threat | Mitigation |
| --- | --- |
| Server operator or network attacker reads notifications | End-to-end AES-GCM; TLS in transit; server sees ciphertext only. |
| Someone guesses the code | 8-character random code, expiry, rate limits; they still need the secret. |
| Offline guessing of a weak secret | See 7.1: strong minimum, slow KDF, short pairing window; PAKE as future work. |
| Compromised or malicious server serves modified web code | Static assets under strict CSP, no third-party scripts; subresource integrity; note that a fully malicious server can still ship bad JavaScript (inherent to web apps). |
| Replay, reorder or cross-session injection | `seq` and code bound into AAD; browser enforces monotonic `seq`. |
| Abuse (spam rooms, DoS) | Rate limits per IP, room and frame size limits, viewer cap, idle expiry. |
| Lost or stolen computer left on the page | Session TTL, idle timeout, visible phone-side indicator, one-tap Disconnect, feed kept only in memory. |
| Sensitive content (OTP, banking) exposed | Per-app allow list, defaults to nothing selected, optional "hide content" mode per app (show only that a notification arrived). |

### 10.2 Privacy Principles

- Notification content is never logged or stored on the server and never written to disk on the phone.
- Server logs contain no codes in full and no payload data (short code prefix at most, plus timestamps and error types).
- `usesCleartextTraffic=false`; WSS only. HTTP is redirected to HTTPS.
- The phone always shows a clear connected indicator while mirroring.
- A short privacy notice in the app explains what is sent, to where, and that the server cannot read it, together with the offline-guessing caveat.

## 11. Deployment

| Environment | Setup |
| --- | --- |
| Development | Server runs locally with Node; exposed to the phone through a tunnel such as `cloudflared` so the app uses `wss://` from day one. Flutter app runs on the S24 over USB from VS Code. |
| Production | Small VPS (for example Hetzner or DigitalOcean) running the Node server under systemd or Docker, with **Caddy** for automatic HTTPS. Long-lived WebSocket connections rule out serverless and sleep-on-idle tiers. |
| Alternatives | Fly.io or Railway (simpler deploys, small monthly cost). Cloudflare Workers with Durable Objects is a strong fit for rooms but is a different programming model. |
| CI/CD | GitHub Actions: lint, unit tests, shared crypto test vectors (Kotlin and JS), Flutter build for a signed APK, server deploy by SSH or container push. |
| Distribution | Signed APK from the website for v1; F-Droid as a possible next step; Google Play only after a dedicated policy review. |
| Domain and DNS | One domain serving the web app, REST and WebSocket. |

## 12. Observability and Operations

- Metrics: active rooms, connected phones and viewers, frames per second, bytes relayed, reconnect rate, rejected requests, room lifetime distribution.
- Logs: structured, content-free (see 10.2). Alerting on error spikes and abnormal room creation rates.
- Health endpoint for uptime checks.
- Graceful restart: because state is in memory, restarting drops all rooms. Clients detect this and the phone offers one-tap re-pairing; deploys should be done at low-traffic times.
- Client diagnostics: in-app "capture test" screen showing exactly what the listener received (title, text, hidden or redacted) and connection status, to separate platform limits from bugs.

## 13. Testing Strategy

1. **Unit tests:** crypto (shared vectors), envelope parsing, room state machine, rate limiter.
2. **Integration tests:** server with a fake phone and fake viewer script (the first thing we build), covering pairing, wrong secret, expiry, reconnect and viewer limits.
3. **Device tests (Samsung S24, Android 17):** permission flow, notification capture, redaction behaviour for OTP and end-to-end encrypted messaging apps, screen-off idle for 1 hour and longer, battery-saver and sleeping-apps behaviour, network switching between Wi-Fi and mobile data.
4. **Compatibility:** at least one non-Samsung device or emulator and one older Android version (API 26 to 29 range) before wider sharing.
5. **Security review:** dependency audit, CSP check, rate-limit and fuzz tests on the WebSocket endpoint.

## 14. Delivery Plan

| Phase | Deliverable | Exit criteria |
| --- | --- | --- |
| 0 | Repo, CI skeleton, shared crypto vectors | Vectors pass on Node and Kotlin |
| 1 | Relay server and web client with a fake phone sender | Full pairing and feed flow working locally and through a tunnel |
| 2 | Android app MVP: permission, connect, secret, listener, encrypted streaming | Real notifications from the S24 appear in the browser |
| 3 | Reliability: foreground service, reconnect, OEM help screen, battery exemption prompt | Survives a long screen-off idle test on the S24 |
| 4 | Privacy features: per-app filters, hidden-content mode, session TTL and idle timeout | Defaults are safe; capture test screen in place |
| 5 | Hardening and release: rate limits, observability, production deployment, APK signing | Staging load test and security checklist passed |
| Later | QR pairing, browser actions (dismiss), PAKE, F-Droid or Play listing | Prioritised after v1 feedback |

## 15. Risks and Open Questions

| Risk or question | Impact | Plan |
| --- | --- | --- |
| Android 17 may hide or freeze notification content or the listener process in ways not yet documented. | Core feature could be degraded on the primary test device. | Build the capture test early; test on the S24 in phase 2 before investing in UI polish. |
| Foreground service type and time limits on Android 14 and later. | Service could be stopped by the system. | Confirm against current official docs before implementation. |
| Weak user-chosen secrets enable offline guessing. | Notification content could be decrypted by an attacker with the code. | Strong minimum, passphrase generator, short pairing window; evaluate QR key and PAKE. |
| Samsung and other OEMs kill background apps. | Silent loss of notifications. | Onboarding guidance, exemption prompt, visible connection state, tests on more devices. |
| In-memory server loses sessions on restart. | Brief interruption for users. | Acceptable for v1; clear re-pair flow. |
| Distribution outside Google Play. | Smaller reach and warning prompts when installing. | Start with APK and F-Droid; plan a policy review for Play. |

**Open questions for the product owner**

1. Is a reload buffer (last 50 frames) wanted, or should the browser start empty every time?
2. What default maximum session length is acceptable (1h, 8h, 24h)?
3. Should the browser be allowed to have more than one viewer at a time?
4. Is the QR option (random key, no typed secret) wanted in v1 or later?
5. Will the app be shared with other people soon (affects testing on other devices and the privacy notice)?

## 16. Implementation Guide for the Coding Agent

This section is written for the engineer or AI agent that will build the product. Read it before writing code.

### 16.1 Ground Rules

1. **Do not guess platform behaviour.** Android 17 behaviour for notification listeners (redaction, process freezing, foreground service rules) is partly undocumented or unverified. Check the current official documentation, write a small test, or ask the product owner. Never invent an API or a constant from memory; if unsure, say so.
2. **Report honestly.** When finishing a task, state what was run and what was not. If you could not test on a device, say "not tested on a device". Never describe untested code as working.
3. **Ask when blocked or when a requirement is ambiguous.** The open questions in section 15 are the product owner's decisions; do not decide them silently. Ask one clear question at a time.
4. **Keep it small.** No extra frameworks, no dependency injection library, no abstractions for a second platform. Single Android module, plain Node server, plain JavaScript web client.
5. **Pin dependency versions** and look up current stable versions from official sources instead of relying on memory. Prefer packages that are actively maintained; check before adopting.
6. **Security defaults are not optional.** Anything in section 10 that is marked as a mitigation is a requirement, not a nice-to-have.
7. **Never log or persist notification content or secrets**, including in debug builds, crash reports and test fixtures with real data.

### 16.2 Repository Layout

```
notification-mirror/
  server/            Node + TypeScript relay (src/, test/)
  web/               Static web client (index.html, app.js, crypto.js, style.css)
  android/           Flutter project (lib/ for Dart, android/ for Kotlin)
  shared/            crypto-vectors.json, protocol.md (single source of truth)
  docs/              HLD and notes
  .github/workflows/ CI
```

`shared/protocol.md` must describe every message and field exactly; server, web and Android must all follow it. Change the protocol there first, then in code, and bump `v` when the wire format changes.

### 16.3 Order of Work

1. **Shared crypto vectors** (`shared/crypto-vectors.json`): generate with a reference script (Node), then make Kotlin and the browser reproduce the exact bytes. Do this before any networking.
2. **Server and web client with a fake phone script** (`server/tools/fake-phone`). Cover pairing, wrong secret, expiry, reconnect, viewer limit and rate limits with automated tests.
3. **Android capture test first**: a minimal listener that shows what the S24 actually receives (title, text, redacted or hidden) before building the full UI. Record findings in `docs/android17-findings.md`.
4. **Native session service**, then the Flutter UI on top of it.
5. **Reliability and privacy features**, then hardening.

Each step ends with passing tests and a short written summary of what was and was not verified.

### 16.4 Cryptography Details That Must Match Everywhere

- **Secret normalisation:** Unicode NFKC, then UTF-8 bytes. Do the same on Kotlin and in the browser. Do not trim or lowercase unless the UI says so.
- **KDF:** PBKDF2-HMAC-SHA256, 16-byte random salt from a secure RNG, iteration count stored in `kdf.iter` (start at 600,000; confirm current guidance and measure derivation time on a mid-range phone and in a browser, because very high counts may be slow on weak devices). The server enforces minimum and maximum bounds on the iteration count it accepts from the phone.
- **Key separation:** derive the master key once, then HKDF-SHA256 with distinct `info` labels (for example `nm-check-v1` and `nm-events-v1`).
- **AES-GCM:** 128-bit tag. WebCrypto returns ciphertext with the tag appended, which should match the JVM output; confirm with the shared vectors rather than assuming.
- **Nonce:** 4-byte random session prefix plus 8-byte big-endian counter equal to `seq`. Never reset the counter within a session, and start a new session (new salt, new prefix) after any restart that loses the counter.
- **AAD:** define one canonical byte encoding (for example UTF-8 of `"nm1|<code>|<seq>"`) and test it on all sides.
- **Encoding:** use base64url without padding on the wire everywhere; do not mix variants.
- **Constant-time comparison** for `hostToken` on the server. Generate codes with a cryptographically secure RNG (`crypto.randomInt`), never `Math.random`.
- **Sequence handling in the browser:** reject any `seq` that is not strictly greater than the last accepted one; show a gap marker if it jumps.

### 16.5 Android Implementation Notes

- Read notification data from `Notification.extras` (title, text, big text, sub text, messaging-style content where present) and from the `StatusBarNotification` key. Treat every extra as nullable. Resolve the app label with the package manager.
- Handle `onListenerConnected`, `onListenerDisconnected` and request a rebind when the system disconnects the listener; test this explicitly.
- Filtering: skip ongoing notifications, group summaries and the app's own notification. Remember that filters are user-controlled; default is nothing selected.
- If content arrives empty or redacted, send an event with `hidden: true` instead of dropping it silently, and show the reason in the capture test screen.
- The foreground service needs a notification with a Disconnect action. **Choose the foreground service type from the current official Android documentation and verify the manifest permissions for the targeted SDK**; do not pick one from memory.
- Network: OkHttp WebSocket with pings, exponential backoff with jitter, and a network callback for reconnecting on connectivity change. No cleartext traffic.
- Put the WebSocket, key and crypto in Kotlin (not in the Dart isolate) so mirroring survives the UI being closed. Flutter talks to Kotlin through a method channel and an event channel only. Write the small native plugin yourself rather than depending on a third-party notification-listener package.
- Do not store the secret or key on disk. Use `FLAG_SECURE` on the secret screen. Keep the allow list in local storage; never store notification text.
- Target and compile SDK: use the current stable levels, and re-read the behaviour-change pages for the targeted level before release (local network permission and TLS changes in Android 17 appear not to affect a public `wss://` connection, but confirm during testing).
- Provide the Samsung "sleeping apps" and battery help screen, and a button that opens the relevant system settings pages with a safe fallback if the intent is unavailable.

### 16.6 Server Implementation Notes

- Validate every inbound frame: JSON parse in a try block, required fields, type and length checks, strict maximum frame size (16 KB), unknown types rejected.
- Set a WebSocket `maxPayload`, monitor `bufferedAmount` for slow viewers, and drop or close a slow viewer instead of growing memory.
- Rate limits: per IP for room creation and `GET /api/rooms/:code`, per room for frame rate. Read the client IP from the proxy header only when the request comes from the trusted proxy (Caddy).
- A timer sweeps expired and idle rooms. Rooms are deleted from memory immediately on close. Never write rooms to disk.
- Security headers on the web app: strict Content-Security-Policy (`default-src 'self'`, no inline scripts), `Referrer-Policy: no-referrer`, `X-Content-Type-Options: nosniff`, HSTS in production, and `Cache-Control: no-store` on API responses.
- Return identical, generic errors for unknown and expired codes to avoid giving attackers extra information.
- Graceful shutdown: notify clients with `closed` and a reason before exiting.
- Logging: structured, no payloads, no full codes, no secrets or tokens.

### 16.7 Web Client Notes

- Build with plain JavaScript and WebCrypto; no CDN scripts. Escape all notification text before rendering (treat it as untrusted input from other apps); use `textContent`, never `innerHTML`, for notification content.
- Keep the key and feed in memory only. Do not use localStorage or cookies for the secret or the feed.
- Handle the states clearly: invalid code, waiting for phone, wrong secret, streaming, phone offline, session ended.
- Make the derivation cancellable and show progress, since high iteration counts take noticeable time on weak machines.

### 16.8 Testing and Definition of Done

A task is done only when:

1. Unit and integration tests pass in CI, including the shared crypto vectors on Node, the browser engine and Kotlin.
2. The behaviour has been exercised on a real device where it involves the Android platform, or the summary explicitly says it has not.
3. No notification content or secret appears in logs, test output or committed files.
4. Lint and static analysis pass; new dependencies are justified in the pull request description.
5. The protocol document and this HLD are updated if the behaviour changed.

Device test checklist for the Samsung S24 (Android 17): grant and revoke Notification Access; mirror a normal notification; an OTP SMS; a messaging app that uses end-to-end encryption; dismiss on the phone and see removal in the browser; lock the screen for 1 hour or more; toggle battery saver; switch Wi-Fi and mobile data; force-stop and relaunch; kill the server and observe reconnect and re-pair behaviour.

### 16.9 What Not To Do

- Do not send the secret, the derived key or any plaintext to the server, even for debugging.
- Do not reuse a nonce, ever; do not generate nonces by hashing the content.
- Do not add accounts, analytics SDKs or third-party trackers.
- Do not store notification history on the phone, the server or in the browser beyond the live in-memory feed.
- Do not silence errors in the listener or the service; surface them in the status UI.
- Do not claim iOS support or promise behaviour on Android versions that have not been tested.

### 16.10 Communication With the Product Owner

After each phase, report: what was built, what was tested and how, what is unverified, any deviations from this HLD (with the reason), and the decisions needed next. If a platform limitation makes a feature impossible or weaker than designed (for example redacted notifications), say so plainly and propose options instead of working around it silently.
