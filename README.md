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

- **Relay server and web client** (`server/`, `web/`): done and tested. Covers pairing,
  wrong secret, reload buffer, phone reconnect, limits, expiry and deletion. The
  end-to-end browser test uses headless Chrome.
- **Android app** (`android/`): Flutter UI plus a Kotlin native layer. Implemented to the
  spec in `.kiro/specs/android-mirror-app/`. Covered by JVM unit and property tests, a JVM
  host test against the real relay, Flutter widget tests and instrumented tests on an
  API 37 emulator. See `android/README.md`.
- **Not tested on a physical device yet.** The S24 checklist is task 18.2. Results go in
  [`docs/device-test-report-android-mirror-app.md`](docs/device-test-report-android-mirror-app.md).
- **CI:** every job in `.github/workflows/ci.yml` passes on push. The emulator job runs
  only when started manually.

## Repository layout

```
server/                 Node relay (src/, test/, tools/) and Node crypto vector tests
web/                    Static web client and browser crypto tests
android/
  lib/, test/           Flutter UI and widget tests
  android/              Gradle project: app (Kotlin native layer) and helper-test-app
  capture-test/         Native Kotlin Android 17 capture test (diagnostic probe)
  README.md             Android build, test and relay-host notes
shared/
  protocol.md           Single source of truth for wire protocol and crypto
  crypto-vectors.json   Public cross-platform test vectors
  tools/generate-vectors.mjs
  kotlin/               Kotlin/JVM crypto verifier (Gradle project)
docs/                   Decisions, Android 17 findings, device test report
render.yaml             Render Blueprint for the relay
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

## Deploy the relay (Render)

`render.yaml` deploys `server/` as one Render web service. That service also serves the web
client. In the Render dashboard, choose New > Blueprint and pick this repository. Render
then gives the service a URL such as `https://kypa-relay.onrender.com`.

Build the app against that host. The host is fixed at build time:
`./gradlew assembleRelease -Pnm.relayHost=kypa-relay.onrender.com` (see `android/README.md`).

The relay keeps rooms in memory only. Every restart or redeploy ends all sessions.
Render's free plan also sleeps after 15 minutes without inbound traffic. Vercel does not
fit this server: its functions are short-lived and cannot hold the relay's WebSocket
connections.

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
