# Notification Mirror

An Android app + website that streams a phone's notifications live to any modern
desktop browser, paired by a short code and a user-chosen secret. Notification content
is end-to-end encrypted (AES-256-GCM); the relay server only sees ciphertext and keeps
all room state in memory. No accounts, no database, nothing stored on disk.

The authoritative product design is
[Notification Mirror High-Level Design (HLD).md](./Notification%20Mirror%20High-Level%20Design%20%28HLD%29.md)
(in the repository root). The wire protocol and crypto formats are in
[`shared/protocol.md`](shared/protocol.md); resolved product decisions are recorded in
[`docs/decisions.md`](docs/decisions.md).

## Status

Phase 0 (repo, CI skeleton, shared crypto vectors) and Phase 1 (relay server and web
client with a fake phone sender) are complete locally:

- Node reference generator and crypto tests pass.
- Browser WebCrypto vectors run in real headless Chrome/Chromium and pass.
- Server unit/integration tests cover pairing, wrong secret, reload buffer, phone
  reconnect, viewer limit, expiry, rate limits, invalid frames and session deletion.
- An end-to-end browser test drives the real web client in headless Chrome against the
  real server and fake phone.
- Kotlin/JVM implementation tests pass.

See [`docs/project-report.md`](docs/project-report.md) for the cumulative report of
everything built so far, and [`docs/phase-0-report.md`](docs/phase-0-report.md) /
[`docs/phase-1-report.md`](docs/phase-1-report.md) for per-phase detail and what is still
unverified.

Phase 2 is in progress. The first step is the native Kotlin capture test in
[`android/capture-test/`](android/capture-test/README.md) (minimal listener and
on-screen diagnostics, no logs or disk). It builds with JDK 21/Android SDK 37, passes
Android lint locally, and has been smoke-tested on a local API 37 emulator, but has
**not** been run on a physical device yet; the S24 was not attached. Findings will be
recorded in [`docs/android17-findings.md`](docs/android17-findings.md). The Flutter
product app has not been created yet.

## Repository layout

```
server/                 Node relay (src/, test/, tools/) and Node crypto vector tests
web/                    Static web client and browser crypto tests
android/
  capture-test/         Native Kotlin Android 17 capture test (diagnostic probe)
  README.md             Flutter app notes (Flutter project not created yet)
shared/
  protocol.md           Single source of truth for wire protocol and crypto
  crypto-vectors.json   Public cross-platform test vectors
  tools/generate-vectors.mjs
  kotlin/               Kotlin/JVM crypto verifier (Gradle project)
docs/                   Decisions and phase reports
.github/workflows/ci.yml
```

## Run the relay and web client locally

Prerequisites: Node 22+ (CI uses Node 24) and Chrome/Chromium for the browser tests
(`CHROME_BIN` may point to it). For Kotlin: JDK 21 (Gradle wrapper downloads Gradle
9.9.4 and Kotlin 2.5.0).

```sh
npm ci --prefix server
npm run build --prefix server
npm start --prefix server        # http://127.0.0.1:8080 by default

# In another terminal, create a demo room and stream fake notifications.
node server/tools/fake-phone.mjs --base-url http://127.0.0.1:8080
```

The fake phone prints the browser URL, session code and the generated secret. Open the
URL, enter the secret, and fake notifications appear in the feed. The fake viewer
(`node server/tools/fake-viewer.mjs --code CODE --secret SECRET`) does the same checks
without a browser.

Server configuration is environment-only: `HOST`, `PORT`, `LOGGING` (`true`/`false`),
`LOG_LEVEL`, `NODE_ENV=production` (adds HSTS and a production CSP) and `TRUST_PROXY`
(`true` or `loopback`) when running behind a local reverse proxy such as Caddy. Numeric
limits and TTLs live in `server/src/config.ts`.

## Verify locally

```sh
# Regenerate / verify shared vectors
node shared/tools/generate-vectors.mjs --check

# Server build, Node crypto vectors and integration tests (needs npm ci first)
npm test --prefix server

# End-to-end web test in headless Chrome (pairing, wrong secret, live feed, presence)
npm run test:browser --prefix server

# Browser crypto vectors in headless Chrome WebCrypto
node web/test/run-browser-vectors.mjs

# Kotlin crypto vectors
cd shared/kotlin && ./gradlew test
```

Never add real notification content, real secrets or session tokens to fixtures or
tests. The vector file uses deterministic public test data only.
