# Implementation Plan: android-mirror-app

## Overview

The plan builds the Android product app in the order of HLD §16.3:

1. A pure-Kotlin core with no `android.*` imports under
   `android/android/app/src/main/kotlin/com/notificationmirror/app/core/`. It covers the
   crypto reuse from `shared/kotlin`, `Wire`, the plaintext builder, `EventEncryptor`,
   `NotificationParser`, `SentKeys`, `EventFilter`, `SecretPolicy`, `PassphraseGenerator`,
   `Backoff`, `RoomClient`, `MirrorSocket` and `SessionController`. Each piece gets JVM
   unit and property tests in the same step.
2. A JVM integration test that drives `SessionController` against the real relay in
   `server/` on loopback and decrypts with `server/tools/fake-viewer.mjs`.
3. The Android layer: foreground service type check (OQ-4), `FilterStore`,
   `SessionRegistry`, `SessionService`, `MirrorListenerService`, `SettingsIntents`,
   `MirrorPlugin`, plus instrumented tests.
4. The Flutter UI (Dart) on top of `nm/control` and `nm/status`.
5. CI jobs in `.github/workflows/ci.yml`.
6. The S24 device checklist, which needs the physical phone. Results go to `docs/` with
   no real notification content.

Languages come from the design: Kotlin for the native layer, Dart for the Flutter UI. The
wire and crypto formats of `shared/protocol.md` v1 stay unchanged. The open questions
OQ-1 to OQ-4 are not answered, so tasks use the documented defaults (server code with a
≥ 10 code point secret, a 60 s JSON ping, a 10-minute pairing window, and an FGS type
chosen only after re-reading the official Android docs). `android/capture-test` stays
unchanged.

## Implementation status (2026-12-27)

All tasks except 18.2 are done. Verified locally and in CI
([run 52086522322](https://github.com/VallabhKulkarni-09/KYPA/actions/runs/52086522322)):

| Check | Result |
| --- | --- |
| JVM unit and property tests (`testDebugUnitTest`) | 101 pass (properties run 100 to 200 cases) |
| JVM host vs real relay (`integrationTest`) | pass, checks (a) to (e) |
| Flutter `analyze` / `test` | no issues / 23 pass |
| Android lint (app and helper app) | 0 issues |
| Instrumented tests | 3 pass on an API 37 emulator. The API 26 to 36 run is in CI (`workflow_dispatch`, API 30) and has not run yet |

Not tested on a device: everything in task 18.2, including the foreground service type
(OQ-4) and the listener delivering each notification once (Req 19.6).

## Tasks

- [x] 1. Scaffold the app project and shared build setup
  - [x] 1.1 Create the Flutter project and Android app module
    - Look up the current stable Flutter version from flutter.dev, pin it, and scaffold the project at `android/` (`pubspec.yaml`, `lib/main.dart` placeholder, `android/android/app`)
    - Set `minSdk` 26, `compileSdk` 37 and `targetSdk` 37. Align AGP, Gradle, Kotlin and JDK 21 with the capture test (AGP 9.5.3, Gradle 9.9.4, Kotlin 2.5.0) where Flutter's Gradle plugin allows it. Check compatibility in the official release notes and record any deviation in `android/README.md`
    - Add `shared/kotlin/src/main/kotlin` as an extra Kotlin source directory of the app module so `CryptoEngine.kt` compiles from the shared file. Check the Gradle DSL for the pinned AGP, and fall back to a Gradle copy task into `build/` if needed. Do not add a second copy to the source tree
    - Manifest: `allowBackup="false"`, `usesCleartextTraffic="false"`, `dataExtractionRules` that exclude every domain from cloud backup and device transfer, and a `networkSecurityConfig` that permits no cleartext for any domain (in both debug and release)
    - Add the build-time relay base URL as a `BuildConfig` constant (`https://` and `wss://` forms). Do not add any runtime override
    - Leave `android/capture-test` untouched
    - _Requirements: 9.11, 17.6, 17.7, 18.4, 18.5, 18.6, 20.1_

  - [x] 1.2 Add JVM test dependencies and the shared crypto vector test
    - Look up current stable versions from official sources and pin them: OkHttp (runtime), OkHttp MockWebServer (test), `org.json:json` (test only, because the Android stub throws on the JVM), and the property-test library. Check that Kotest property (`io.kotest:kotest-property`) works with the pinned JUnit and Kotlin, and use jqwik if it does not
    - Configure the property library for at least 100 cases per property, and make failures print the seed and the shrunk input
    - Add `CryptoVectorsTest` in `android/android/app/src/test/kotlin/...` that loads `shared/crypto-vectors.json` and checks every value byte for byte against the app's compiled `CryptoEngine`. Any single mismatch fails the test
    - _Requirements: 9.9, 9.11, 20.4, 20.7_

  - [x] 1.3 Add `replaced` to the known error codes in `shared/protocol.md` §4
    - Documentation fix only. No wire change and no server change
    - _Requirements: 13.13_

- [x] 2. Core data models and wire JSON
  - [x] 2.1 Create the core models in `core/Models.kt`
    - `RawNotification`, `MessageSnippet`, `ParsedNotification`, `Kind`, `PlainEvent`, `Envelope`, `FilterSnapshot`, `Decision`, `SkipReason`, `SessionConfig` (all defaults from the design, plus `pairingWindowMs = 600_000` for OQ-3), `EndReason`, `SessionState` and `StatusSnapshot` (fields from the design's `nm/status` list plus `listenerWarning` and `lastListenerError`)
    - Injected seams: `Clock`, `SecureRandomSource`, and a `SerialExecutor` with `execute` and cancellable `schedule`. Also provide a deterministic fake executor and fake clock for tests
    - Code point helpers `takeCodePoints(n)` and `codePointCount()` that never split a surrogate pair
    - `StatusSnapshot` holds no field for the secret, keys, host token or notification content
    - _Requirements: 8.1, 8.5, 17.1_

  - [x] 2.2 Implement `core/Wire.kt`
    - `plaintextJson(PlainEvent)` writes exactly the 8 fields, with every string present and `ts` as an integer. Also add `parsePlaintext` for tests, `eventFrame(Envelope)`, `hello(role=host, code, hostToken)`, `ping`, `pong`, the create-room request body, and the create-room response parser
    - `parseServerMessage(text)` returns a sealed `ServerMessage` (`Ready`, `Presence`, `Ping`, `Pong`, `Event`, `Closed(reason)`, `Error(code)`, `Unknown`, `Malformed`). Invalid JSON, or a missing or non-string `type`, gives `Malformed`
    - Escape U+0000 to U+001F, `"` and `\` correctly, and keep non-BMP text intact
    - _Requirements: 4.4, 8.1, 8.9, 13.9, 13.11_

  - [x]* 2.3 Write a property test for plaintext JSON round trip
    - **Property 1: Crypto interop (JSON part)**: for every `PlainEvent`, including strings with control characters, `"`, `\`, surrogate pairs and maximum-length fields, `parsePlaintext(plaintextJson(e)) == e`
    - **Validates: Requirements 8.9**

  - [x]* 2.4 Write unit tests for `Wire` server-message parsing
    - Cover every message type, unknown types, invalid JSON, missing `type`, and a non-string `type`
    - _Requirements: 13.9, 13.11_

- [x] 3. Plaintext builder
  - [x] 3.1 Implement `buildPlaintext` in `core/PlaintextBuilder.kt`
    - Return a sealed `BuildResult`: `Built(PlainEvent)` or `Oversized`. Do not throw for oversize. This is how an oversized event is counted once (see Notes)
    - Set `hidden` for posted or updated events when the parsed content is hidden or the package is in `hiddenPackages`. Removed events always get `hidden=false` and empty title and text
    - Apply the limits of 200 code points for title, 2,000 for text and 100 for app. Then, while the JSON is larger than 8192 UTF-8 bytes, halve the text by code points, and halve the title only once the text is `""`. If the JSON still does not fit with both empty, return `Oversized`
    - `id` and `pkg` are passed through unmodified. `ts` is the injected clock time in epoch ms
    - _Requirements: 6.9, 7.7, 7.8, 7.9, 8.1, 8.2, 8.3, 8.4, 8.5, 8.7, 8.8_

  - [x]* 3.2 Write a property test for the size bound
    - **Property 4: Size**: for arbitrary Unicode input of any length, a `Built` result serialises to at most 8192 UTF-8 bytes with all 8 fields, the padded length is one of 256, 512, 1024, 2048, 4096 or 8192, no surrogate pair is split, and `kind`, `id`, `pkg`, `app`, `ts` and `hidden` are unchanged by shrinking
    - **Validates: Requirements 7.8, 8.1, 8.3, 8.4, 8.5, 9.4**

  - [x]* 3.3 Write unit tests for the plaintext builder
    - Cover strings exactly at the limits, the halving order (text before title), `Oversized` with a huge key, the removed-event rules, and `app=""` when the label is null
    - _Requirements: 8.3, 8.4, 8.6, 8.8_

- [x] 4. Event encryptor
  - [x] 4.1 Implement `core/EventEncryptor.kt`
    - `seq = lastSeq + 1`, committed only after encryption succeeds. Throw when `seq > 2^53 − 1`, when the serialised JSON is larger than 8192 bytes, or after `destroy()`
    - The nonce is `prefix(4) || uint64_be(seq)`. The AAD is `nm1|<code>|<seq>`. Use `CryptoEngine` for padding, AES-GCM and base64url. `destroy()` zero-fills the events key
    - _Requirements: 9.1, 9.2, 9.3, 9.4, 9.5, 9.7, 9.12, 9.13_

  - [x]* 4.2 Write a property test for sequence and nonces
    - **Property 2: Sequence**: for n successful encryptions, the `seq` values are exactly 1..n, all nonces are distinct, and an injected encryption failure leaves `lastSeq` unchanged
    - **Validates: Requirements 9.1, 9.2, 9.6**

  - [x]* 4.3 Write a property test for crypto interop with the Node reference
    - **Property 1: Crypto interop**: for generated events, codes and secrets (including non-ASCII), envelopes decrypt through `server/tools/demo-crypto.mjs` (`decryptEventEnvelope`), called from the JVM test through a small Node helper script under the test directory, to JSON equal to the event once trailing 0x20 bytes are removed. Use a reduced PBKDF2 iteration count within the server bounds to keep the run time low
    - **Validates: Requirements 4.2, 4.3, 9.3, 9.5, 9.8**

  - [x]* 4.4 Write unit tests for the encryptor
    - Cover the padding bucket edges (exactly 256 and so on), the AAD bytes, the nonce layout, the `2^53 − 1` guard, the >8192 guard, and use after `destroy()`
    - _Requirements: 9.4, 9.7, 9.12, 9.13_

- [x] 5. Notification parser
  - [x] 5.1 Implement `core/NotificationParser.kt`
    - Title order: conversation title, title, big title, last message sender. Text order: last message text (with a `sender: ` prefix when the sender differs from the title), big text, text, inbox lines (trimmed, blanks dropped, joined with `\n`), sub text
    - Content is hidden when no candidate is non-blank, or when `rankingSuspended == true` (null counts as not suspended). Hidden means `""` for both title and text
    - The parser is total and never throws
    - _Requirements: 7.1, 7.2, 7.3, 7.4, 7.5, 7.6, 7.10_

  - [x]* 5.2 Write a property test for parser totality
    - **Property 14: Parser totality**: for `RawNotification` values with arbitrary nulls, blanks and Unicode, `parse` returns non-null strings and never throws
    - **Validates: Requirements 7.10**

  - [x]* 5.3 Write a property test for hidden content
    - **Property 5: Hidden**: for all parsed results and built events, `hidden ⇒ title == "" ∧ text == ""`. Inputs with no non-blank candidate, or with `rankingSuspended == true`, give `hidden == true`, and the event is still built for an allowed package
    - Put it in its own test file, separate from 5.2
    - **Validates: Requirements 6.9, 7.5, 7.6, 7.7, 8.7**

  - [x]* 5.4 Write unit tests for the parser with synthetic fixtures
    - Build fixtures from the capture-test field list with synthetic text only: plain, big text, inbox lines, MessagingStyle with the sender equal to and different from the title, all null, all blank, and suspended
    - _Requirements: 7.1, 7.2, 7.3, 7.4_

- [x] 6. Sent keys and event filter
  - [x] 6.1 Implement `core/SentKeys.kt`
    - A bounded LRU of at most 1,000 keys, where use means the most recent posted or updated event. Provide `contains`, `touchOrAdd`, `remove` and `clear`. Store keys only
    - _Requirements: 10.6, 10.7, 10.8_

  - [x] 6.2 Implement `core/EventFilter.kt`
    - `decidePosted` checks skip reasons in this order: `OWN`, `ONGOING`, `FOREGROUND_SERVICE`, `GROUP_SUMMARY`, `NOT_ALLOWED`. It then chooses `POSTED` or `UPDATED` from `SentKeys` and calls `buildPlaintext`
    - `decideRemoved` emits `REMOVED` only for a key in `SentKeys`, whatever the current allow list says. Otherwise it returns `Skip(NOT_SENT_BEFORE)`
    - A skip leaves `SentKeys` unchanged. An `Oversized` build result is passed up as a distinct decision (`Decision.Oversized`) so the controller can count it
    - Take the `FilterSnapshot` per call, so allow-list changes apply to the next callback without touching `SentKeys`
    - _Requirements: 6.4, 6.5, 6.6, 6.7, 6.8, 6.10, 6.11, 6.12, 10.1, 10.2, 10.3, 10.4, 10.5_

  - [x]* 6.3 Write a property test for filtering
    - **Property 6: Filter**: an event is sent only if `pkg ∈ allowed`, `pkg ≠ ownPackage`, and the notification is not ongoing, a foreground service or a group summary. With an empty allow list nothing is sent. When several skip rules match, the reported reason is the first in the fixed order
    - **Validates: Requirements 6.2, 6.4, 6.5, 6.6, 6.7, 6.8, 6.11, 6.12**

  - [x]* 6.4 Write a property test for removal
    - **Property 7: Removal**: for random posted and removed sequences, `removed` for key k is emitted only if a posted or updated event for k was sent earlier in the session and k has not been removed since. `removed` events have empty title and text and `hidden=false`
    - **Validates: Requirements 7.9, 8.8, 10.4, 10.5**

  - [x]* 6.5 Write a property test for event kinds
    - **Property 8: Kind**: the first sent event for a key is `posted` and later ones are `updated`, while the key is still in `SentKeys`. The generator includes runs of more than 1,000 distinct keys, and the model expects `posted` again for an evicted key (Requirement 10.7, see Notes)
    - **Validates: Requirements 10.1, 10.2, 10.3, 10.6, 10.7, 10.8**

  - [x]* 6.6 Write unit tests for the filter and sent keys
    - Cover own package with the app allow-listed, posted→updated→removed, removal of an unknown key, removal after the app was taken off the allow list, and LRU eviction order
    - _Requirements: 6.5, 10.4, 10.5, 10.6_

- [x] 7. Secret policy, passphrase generator and backoff
  - [x] 7.1 Implement `core/SecretPolicy.kt` and bundle a common-secret list
    - Validate on the NFKC form: fewer than 10 code points gives `TooShort` (checked first). A lowercase exact match in the common list gives `TooCommon`. Fewer than 4 distinct code points gives `TooCommon`. Otherwise `Ok`
    - Lowercase only for the lookup. Never trim or change what is hashed. Bundle the list as a resource with its licence recorded
    - _Requirements: 2.1, 2.2, 2.3, 2.4, 2.5_

  - [x] 7.2 Implement `core/PassphraseGenerator.kt` and bundle the word list
    - 5 words chosen with `SecureRandom` and joined with `-`, from a list of at least 7,776 unique entries with no `-` in any entry (for example the EFF large list). Verify the licence from the official source, then add an attribution text resource for the licences screen
    - Add a load-time check that fails on duplicates, entries containing `-`, or fewer than 7,776 entries
    - _Requirements: 2.7, 2.8, 2.11, 2.14_

  - [x] 7.3 Implement `core/Backoff.kt`
    - Full jitter: uniform in [0, min(cap, base·2^(n−1))], with the exponent clamped
    - _Requirements: 12.2_

  - [x]* 7.4 Write a property test for the secret policy
    - **Property 12: Secret policy**: for all strings, `Ok ⇒` the NFKC code point length is ≥ 10, there are ≥ 4 distinct code points, and the lowercase form is not in the common list. Every generator output validates `Ok` and splits on `-` into exactly 5 list entries
    - **Validates: Requirements 2.1, 2.2, 2.3, 2.4, 2.7, 2.8, 2.14**

  - [x]* 7.5 Write a property test for backoff
    - **Property 11: Backoff**: for all n ≥ 1, `0 ≤ delay(n) ≤ min(cap, base·2^(n−1))`
    - **Validates: Requirements 12.2**

- [x] 8. Checkpoint: core pure-Kotlin units
  - Ensure all tests pass, ask the user if questions arise.

- [x] 9. Network clients
  - [x] 9.1 Implement `core/RoomClient.kt` on OkHttp
    - Construction fails for any base URL that is not `https`. A separate test-only factory (`RoomClient.forLoopbackTest`) accepts `http://127.0.0.1` only. The app never calls it
    - `create`: `POST /api/rooms` with a 15 s call timeout. Map 201 with a valid 8-character code from the protocol alphabet and a non-empty token to `Ok`. Map 429 to `RateLimited`. Map everything else, a malformed 201, a network error or a timeout to `Failed`. Never retry
    - `delete`: `DELETE /api/rooms/<code>` with `Authorization: Bearer <token>` and a 10 s timeout. Map 204 or 404 to success and anything else to failure
    - Send only `kdf`, `salt`, `check` and `ttlSeconds`
    - _Requirements: 3.3, 4.4, 4.9, 4.10, 4.15, 4.16, 15.1, 15.2, 15.3, 17.8, 18.1, 18.7_

  - [x] 9.2 Implement `core/MirrorSocket.kt` on OkHttp WebSocket
    - Construction fails for any URL that is not `wss`. A test-only loopback factory accepts `ws://127.0.0.1` only
    - `open` sends `hello` (role `host`, code, host token). Reply to `ping` with exactly one `pong`. Dispatch parsed messages to `Listener`. `send` returns false when the socket is not open or OkHttp rejects the frame
    - Set the OkHttp `pingInterval` to 25 s. Confirm in the current OkHttp docs that a missing pong fails the socket. If it does not, add an explicit 25 s pong watchdog. Report the failure as `onTransportFailure` once per connection
    - Mark a `closed` message or a session-ending `error` so the following close is not reported as a transport failure
    - _Requirements: 12.4, 13.3, 13.4, 14.5, 14.6, 17.8, 18.2, 18.7_

  - [x]* 9.3 Write unit tests for the network clients with MockWebServer
    - Cover URL rejection (http, ws, empty, unparseable, missing scheme), every status mapping, the 15 s and 10 s timeouts, the request body fields, the Bearer header, `hello` contents, the ping→pong reply, and the transport-failure versus server-close distinction
    - _Requirements: 4.10, 4.15, 15.3, 18.1, 18.2_

- [x] 10. Session controller
  - [x] 10.1 Implement the start path and status emission in `core/SessionController.kt`
    - All work runs on the injected `SerialExecutor`. Reject `start` unless the state is Idle or Ended. Validate the TTL and secret again as a defensive check
    - Flow: Deriving, then a fresh 16-byte salt, then PBKDF2 at 600,000 iterations, then the check and events keys, then the check value with a fresh nonce (zero-fill the check key), then CreatingRoom and one `create`, then the 4-byte prefix with `seq` 0, then Connecting and `open`
    - Cancel during Deriving gives `Cancelled`, sends no POST, and zero-fills partial keys. A rejected URL at construction gives a failed start (`CreateFailed`) with no room. Zero-fill the secret and master key on every path. Wipe the events key and drop the salt and token on `RateLimited` or `CreateFailed`
    - `StatusSnapshot` emission: emit one snapshot per change of state, viewers, connection, reconnect attempt or dropped count. Include `displayCode`, the URL, `expiresAt`, and a `pairingDeadline` of session start + `pairingWindowMs`. The snapshot never holds secrets, keys, the token or notification content
    - _Requirements: 2.5, 3.3, 3.5, 4.1, 4.2, 4.3, 4.4, 4.5, 4.6, 4.8, 4.9, 4.10, 4.11, 4.12, 4.13, 4.14, 4.15, 4.16, 4.17, 5.7, 5.8, 17.1, 18.3_

  - [x] 10.2 Implement the send path and outbound queue
    - `submit` discards events unless the state is Live or Reconnecting (and after a Disconnect tap). It encrypts once and sends directly only when Live and the queue is empty. Otherwise it appends the encrypted frame. On overflow above 50 frames, drop from the head and count each drop
    - `onReady` flushes in `seq` order and removes a frame only after `send` accepts it. On a failed send, stop the flush and keep the rest, with no drop counted
    - An encryption exception counts one drop. `reportOversized()` counts one drop for an event the builder rejected. `error(rate_limited)` counts one drop and keeps the socket open
    - _Requirements: 8.6, 8.10, 9.6, 11.1, 11.2, 11.3, 11.4, 11.5, 11.6, 11.7, 11.8, 11.9, 11.10_

  - [x] 10.3 Implement reconnect and keep-alive
    - On a transport failure from Connecting, Live or Reconnecting, enter Reconnecting and set a 110 s grace deadline only if none is set. Schedule attempt n with `Backoff`, capped at the time left before the deadline. `onNetworkAvailable` cancels the pending attempt and connects now
    - Reconnect reuses the code and token and never POSTs. `ready` resets the attempt counter and clears the deadline. At the deadline, cancel, close and end with `PhoneOfflineTooLong`. Emit a snapshot each time the attempt number changes
    - While Live, send a JSON `{"type":"ping"}` every 60 s from entering Live. Stop on leaving Live and restart on re-entry. Pings are outside the queue and `seq`, and are not retried. Ignore inbound `pong`
    - _Requirements: 12.1, 12.2, 12.3, 12.4, 12.5, 12.6, 12.8, 14.1, 14.2, 14.3, 14.4, 14.6_

  - [x] 10.4 Implement server message handling, stop and end/wipe
    - `ready`: Live, set viewers, flush. `presence`: update viewers. `closed(reason)`: map `expired`, `disconnected`, `idle`, `limit` and `shutdown` to their reasons, and unknown reasons to `ServerDisconnected`. `error` codes: `invalid_code`, `unauthorized` and `replaced` map to their reasons, and `bad_message`, `unknown_type`, `frame_too_large`, `not_hello` and `invalid_role` map to `InternalError`. Ignore other codes, unknown types and malformed frames. Ignore everything once Ended
    - `stop(UserStopped)`: block sends from the tap onwards, send one DELETE (none if one is pending or the session has ended), then end with `UserStopped` whatever the result. `stop(ServiceDestroyed)` and `stop(FgsTimeout)` end without a DELETE
    - `end()`: close the socket, cancel timers, destroy the encryptor (zero-fill the events key and any check key), drop the token, clear the queue and `SentKeys`, set Ended and the reason, then emit the snapshot. Make no further connections
    - _Requirements: 12.7, 13.1, 13.2, 13.4, 13.5, 13.6, 13.7, 13.8, 13.9, 13.10, 13.11, 13.12, 15.1, 15.2, 15.3, 15.4, 15.6, 15.7, 15.8, 16.10, 17.9_

  - [x]* 10.5 Write a property test for ordering
    - **Property 9: Ordering**: for random interleavings of submit, send rejection, transport failure, `ready` and `rate_limited` against a fake socket, frames written have strictly increasing `seq`, the queue never holds more than 50 frames, and `droppedCount` equals overflow drops + encryption failures + `rate_limited` messages
    - **Validates: Requirements 11.2, 11.3, 11.4, 11.5, 11.6, 11.7**

  - [x]* 10.6 Write tests for the reconnect bound with a fake clock
    - **Property 10: Reconnect bound**: for random failure timings, the controller either returns to Live with the same code, token, prefix and continuing `seq`, or reaches `PhoneOfflineTooLong` within 110 s of the first failure. `create` is never called during Reconnecting, and network-available never moves the deadline
    - **Validates: Requirements 4.16, 12.1, 12.3, 12.4, 12.5, 12.6, 12.7**

  - [x]* 10.7 Write tests for server close being final
    - **Property 15: Server close is final**: for every `closed(reason)` and every session-ending `error` code, the controller ends with the mapped reason, the following close is not treated as a transport failure, no socket is opened afterwards, and later messages do not change the end reason
    - **Validates: Requirements 12.7, 13.4, 13.5, 13.6, 13.7, 13.8, 13.10, 13.12**

  - [x]* 10.8 Write tests for fresh material per session
    - **Property 3: No nonce reuse across sessions**: across repeated start→end cycles with a real `SecureRandom`, the salt, check nonce, events key and prefix differ every time and `seq` restarts at 1. Nothing is reachable after Ended
    - **Validates: Requirements 4.1, 4.5, 4.14, 12.7**

  - [x]* 10.9 Write JVM tests for status secrecy
    - **Property 13: Secrecy of status and storage (JVM part)**: run a session with marker strings as the secret, title, text, package, app and key. Scan every emitted `StatusSnapshot` (raw, hex and Base64 forms of the markers, keys and token) and find none
    - **Validates: Requirements 4.17, 17.1, 19.2**

  - [x]* 10.10 Write unit tests for the state machine
    - Cover every transition in the design's state diagram, the start rejections, cancel timing, CreateFailed on a malformed 201, the 60 s ping cadence and its restart, no idle end over 60 quiet minutes on the fake clock, double Disconnect, ServiceDestroyed without DELETE, and the wipe postconditions
    - _Requirements: 3.5, 4.8, 4.15, 14.1, 14.2, 14.7, 15.7, 16.10, 17.9_

- [x] 11. JVM integration test against the real relay
  - [x] 11.1 Write `SessionControllerRelayIT` and a Gradle `integrationTest` task
    - Build `server/` (`npm run build`), start `node server/dist/server.js` with `HOST=127.0.0.1` and a free `PORT`, and fail (not skip) if it does not accept connections within 30 s
    - Drive `SessionController` with the loopback `RoomClient` and `MirrorSocket` factories and a reduced iteration count within the server bounds. Run `server/tools/fake-viewer.mjs --base-url ... --code ... --secret ...` and parse its output
    - Checks: (a) Live and viewer pairing, (b) decrypted events equal the submitted events with `seq` 1, 2, 3 and so on, (c) closing the host socket gives Live again with the same code before 110 s and `seq` = Last_Seq + 1, (d) stop sends DELETE and reaches Ended, (e) stopping and restarting the relay gives Ended within 110 s with no new room. Use a 5-minute overall timeout
    - Use synthetic content only. Never print the secret
    - _Requirements: 14.7, 18.7, 20.3, 20.8_

- [x] 12. Checkpoint: core and integration
  - Ensure all tests pass, ask the user if questions arise.

- [x] 13. Android layer
  - [x] 13.1 Choose and declare the foreground service type (OQ-4)
    - Re-read the current official Android docs (FGS types, FGS timeouts, Android 15+ and Android 17 behaviour changes) at implementation time. Do not choose from memory. Record the chosen type, the sources with their dates, and any timeout limits in `docs/decisions.md`
    - Declare `SessionService` in the manifest with that type and the required permissions (`FOREGROUND_SERVICE`, the type-specific permission, and the `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property if `specialUse` is chosen), plus `POST_NOTIFICATIONS`
    - Mark this as "not tested on a device" until task 18.2 confirms it
    - _Requirements: 16.9_

  - [x] 13.2 Implement `SafeLog`, `SessionRegistry` and `FilterStore`
    - `SafeLog` is the only logging entry point. It logs exception class names only and at most the first 2 characters of a code, and has no overload that accepts content
    - `SessionRegistry` is an in-memory `object` that holds the active controller, a `pendingStart` secret handoff and the listener-connected flag
    - `FilterStore` stores only package names (allowed and hidden) in SharedPreferences. It starts empty, `setAllowed` uses `commit()` and reports failure without changing its in-memory state, and `snapshot()` is read on every callback
    - _Requirements: 6.2, 6.3, 6.10, 6.13, 16.7, 17.2, 17.3, 17.4, 17.5_

  - [x] 13.3 Implement `SettingsIntents`
    - Try the listener settings, then the app details page, then `ACTION_SETTINGS`. Return true when one resolves and false when none do
    - _Requirements: 1.3, 1.4, 1.5, 1.6_

  - [x] 13.4 Implement `SessionService`
    - Call `startForeground` with the type from 13.1 and "Mirroring · Connecting" before derivation starts. Take the secret from `SessionRegistry.pendingStart`, never from the `Intent`
    - Build the controller with the production `RoomClient` and `MirrorSocket` (https and wss from `BuildConfig`)
    - Notification content: the display code, the viewer count and a Disconnect action (`ACTION_STOP` `PendingIntent`), updated in place within 1 s of `ready` or `presence`
    - Return `START_NOT_STICKY`. `onTimeout` (API 35+) ends with `FgsTimeout` and calls `stopSelf`. `onDestroy` ends with `ServiceDestroyed` and no DELETE. On Ended, remove the notification and stop within 2 s
    - Register a `ConnectivityManager.NetworkCallback` that calls `onNetworkAvailable`
    - _Requirements: 5.9, 12.3, 13.2, 15.5, 16.1, 16.2, 16.3, 16.4, 16.5, 16.7, 16.8, 16.10, 16.11_

  - [x] 13.5 Implement `MirrorListenerService` and `RawNotification.from`
    - Return immediately, without reading content, when no session is Live or Reconnecting. Override the same callback overloads as the capture test so each delivery is handled once
    - Build the raw snapshot (with `Ranking.isSuspended` on API 28+), then parse, then `EventFilter`, then submit on the controller executor. Pass `Decision.Oversized` to `reportOversized()`
    - Catch every throwable per callback and report only the class name. On disconnect, set the "Notification access lost" warning and call `requestRebind` once. Clear the warning on reconnect
    - Declare the service in the manifest with `BIND_NOTIFICATION_LISTENER_SERVICE`
    - _Requirements: 6.10, 7.11, 19.1, 19.2, 19.3, 19.4, 19.5, 19.6, 19.7_

  - [x] 13.6 Implement `MirrorPlugin` and `MainActivity`
    - Methods on `nm/control`: `getPermissions`, `openListenerSettings`, `validateSecret`, `generatePassphrase`, `start`, `cancel`, `stop`, `listApps` (launcher apps only), `setAllowed` (returns an error when persisting fails), `getStatus`, and `getLicences` (attribution text)
    - `start` rejects in this order: `already_running`, `invalid_ttl`, `invalid_secret`, then `listener_not_granted` (see Notes). It does this before any service start, derivation or POST, and then puts the secret into `SessionRegistry.pendingStart` and calls `startForegroundService` with no extras derived from the secret
    - `nm/status` emits the current snapshot within 1 s of `onListen`, or an Idle snapshot with 0 viewers and 0 dropped when no session exists
    - `MainActivity` registers the plugin and sets `FLAG_SECURE` on its window
    - _Requirements: 1.2, 1.3, 1.11, 2.9, 2.12, 2.13, 3.4, 3.5, 3.6, 3.7, 3.8, 5.7, 5.8, 6.1, 6.13, 16.6, 16.7, 17.1_

  - [x] 13.7 Write instrumented tests and the helper test app
    - Run the shared crypto vectors on Android providers, including the non-ASCII secrets. Any mismatch fails
    - Add a small helper test app module (for example `android/android/helper-test-app`) that posts a notification. Assert that `MirrorListenerService` receives it within 10 s with the expected package and key
    - Assert that `SessionService` runs as a foreground service of the type chosen in 13.1
    - _Requirements: 9.10, 20.5_

  - [x]* 13.8 Write instrumented tests for storage and log secrecy
    - **Property 13: Secrecy of status and storage (device part)**: run with marker strings, then scan the SharedPreferences XML files, the app files directory and captured logcat for the markers and key encodings. Check that start `Intent` extras hold no secret-derived value
    - **Validates: Requirements 2.13, 17.2, 17.3, 17.4, 17.5, 17.8**

- [x] 14. Checkpoint: Android layer
  - Ensure all tests pass, ask the user if questions arise.

- [x] 15. Flutter UI
  - [x] 15.1 Implement the Dart channel client and status model in `lib/native/`
    - Typed wrappers for every `nm/control` method and its error codes. Parse `nm/status` into a `StatusSnapshot` stream. The secret never goes into Dart state beyond the text field
    - _Requirements: 5.7, 5.8_

  - [x] 15.2 Implement the welcome and permission screen
    - Text naming every sent field, stating that the relay cannot read content, and the offline-guessing caveat. Re-read permissions on resume and show granted or not granted within 1 s. Add the open-settings button with the manual fallback message
    - On API 33+, show the restricted-settings guidance and request `POST_NOTIFICATIONS` once per display. If denied, show a note and keep onboarding usable
    - _Requirements: 1.1, 1.2, 1.6, 1.7, 1.8, 1.9, 1.10, 1.11_

  - [x] 15.3 Implement the app allow list screen
    - One row per launcher app, with switches reflecting the allow list. Revert the switch and show an error when saving fails
    - _Requirements: 6.1, 6.3, 6.13_

  - [x] 15.4 Implement the Connect screen
    - TTL choice of 1 h, 8 h or 24 h, with 8 h selected on every open. Secret field with inline too-short or too-common feedback on every change, and Connect disabled unless `Ok`. "Generate passphrase" replaces the field content
    - Clear the field when calling `start`. Show the rejection message and stay on the screen with the TTL kept. Show progress and Cancel while Deriving
    - _Requirements: 2.6, 2.7, 2.10, 3.1, 3.2, 3.8, 4.7, 4.8_

  - [x] 15.5 Implement the Session screen
    - Display code `XXXX-XXXX`, the URL, viewers 0 to 3, and "Connected" or "Reconnecting". The pairing countdown (`MM:SS`, clamped at `00:00`) is hidden for good once the first viewer joins. The session countdown is `HH:MM:SS`, clamped, and ticks every second. Add a Disconnect button
    - _Requirements: 5.1, 5.2, 5.3, 5.4, 5.5, 5.10, 15.1_

  - [x] 15.6 Implement the Ended screen
    - One distinct plain-language sentence per `EndReason`, with no identifiers shown. "Start new session" opens Connect with an empty field
    - _Requirements: 4.9, 4.10, 5.6, 15.8, 16.11_

  - [x] 15.7 Wire the app routing and the licences screen in `lib/main.dart`
    - Route by `StatusSnapshot.state`: Idle goes to welcome or connect, Deriving and CreatingRoom go to connect progress, Connecting, Live and Reconnecting go to the session screen, and Ended goes to the ended screen. After process death the app opens at Idle with no old code
    - Add a licences screen showing the word-list attribution. Offer no relay-URL control
    - _Requirements: 2.11, 5.10, 16.6, 18.6_

  - [x]* 15.8 Write Flutter widget tests
    - Use a fake channel. Cover the TTL default and mapping to seconds, Connect enable/disable, field clearing, countdown formatting and clamping, the pairing countdown hidden after the first viewer, distinct end-reason sentences, allow-list switch revert, and the API ≤ 32 versus ≥ 33 guidance
    - _Requirements: 1.8, 2.6, 3.1, 3.2, 5.3, 5.4, 5.5, 5.6, 6.13_

- [x] 16. Continuous integration
  - [x] 16.1 Extend `.github/workflows/ci.yml`
    - Add jobs for Flutter analyze and test (pinned Flutter), Android `assembleDebug lintDebug testDebugUnitTest`, the JVM integration test (Node 24 + JDK 21, server built first), and the capture-test build and lint
    - Keep the existing jobs unchanged: Node vectors and server tests, browser vectors, Kotlin vectors and web E2E. Pin action versions from their official release pages. Any non-zero step fails the run
    - Optionally add an emulator job for the instrumented tests (API 37 and one API from 26 to 36), for example as `workflow_dispatch`, if the runners support it
    - _Requirements: 20.2, 20.6_

- [x] 17. Final checkpoint: automated suite
  - Ensure all tests pass, ask the user if questions arise.

- [ ] 18. S24 device verification (requires the physical Samsung Galaxy S24 on Android 17)
  - [x] 18.1 Create the device test report template and a synthetic notification helper
    - Add `docs/device-test-report-android-mirror-app.md` with fields for model, Android version, API level, build fingerprint, patch level and app version, plus one row per Requirement 21 criterion (pass/fail and observed behaviour). Record presence, absence, redaction or flags only
    - Extend the helper test app from 13.7 with a mode that posts 20 synthetic notifications 5 s apart with timestamps, for latency measurement against one reference clock
    - _Requirements: 21.1, 21.7, 21.8, 21.9_

  - [ ] 18.2 Run the device checklist on the S24 and record results (needs the physical device)
    - Run the latency, dismissal, 1-hour screen-off (battery start/end, saver and exemption state), 24 h FGS survival (confirms OQ-4), PBKDF2 timing (median and maximum of 3 runs, on the S24 and one mid-range device), OTP SMS and E2E messaging rows, and the restricted-settings flow
    - Record no real titles, texts, senders, OTP digits, secrets or tokens. Mark failures and keep them unverified until a passing re-run. Until this task is done, every report must say "not tested on a device"
    - _Requirements: 1.7, 16.9, 16.12, 19.6, 21.1, 21.2, 21.3, 21.4, 21.5, 21.6, 21.7, 21.8, 21.9_

## Notes

- Tasks marked with `*` are optional and can be skipped for a faster MVP. Tasks 1.2 (JVM vectors), 11.1 (JVM integration test) and 13.7 (instrumented tests) are not optional, because Requirements 9.9, 9.10, 20.3 and 20.5 make them deliverables.
- Property tests run at least 100 cases each and report the seed and shrunk input (Requirements 20.4, 20.7).
- **Spec inconsistency: Property 8 vs Requirement 10.7.** Property 8 says the first event for a key is `posted` and later ones are `updated`. Requirement 10.7 says a key evicted from the 1,000-entry `Sent_Keys` and posted again is `posted` again. This plan follows Requirement 10.7 and tests Property 8 as "while the key is in `Sent_Keys`" (task 6.5). **Developer to confirm**, and then reword Property 8 in `design.md`.
- **Spec inconsistency: oversized events counted twice.** Requirement 8.6 has the Session_Controller drop an event that does not fit and count it. Requirements 9.12 and 9.6 have the encryptor throw on >8192 bytes, which also counts a drop. This plan counts once, in one layer: `buildPlaintext` returns `Oversized` (no exception), `EventFilter` passes it up, and the listener calls `SessionController.reportOversized()`, which adds 1 to `Dropped_Count`. Such an event never reaches the encryptor. The 9.12 guard stays as defence in depth, and its 9.6 count can only fire for events that bypassed the builder. **Developer to confirm.**
- **Unspecified error order:** Requirement 3.7 orders `already_running`, `invalid_ttl` and `invalid_secret` but leaves out `listener_not_granted` (Requirement 1.11). Task 13.6 checks it last. Confirm, or choose another position.
- Open questions use the documented defaults: OQ-1 (server code, ≥ 10 code point secret, generator), OQ-2 (60 s JSON ping), OQ-3 (a 10-minute pairing window held as `SessionConfig.pairingWindowMs`, because the relay does not expose `pairingWindowMs` over the API), OQ-4 (decided in task 13.1 from official docs, verified in 18.2).
- The relay reads only `HOST` and `PORT` from the environment, so the integration test cannot shorten `idleTimeoutMs`. Requirement 14.7 is covered with a fake clock in 10.10, and with the keep-alive running during the integration test.
- Pin Flutter, OkHttp, MockWebServer, the property library, `org.json` and CI action versions from current official sources at implementation time, not from memory.
- `android/capture-test` and the existing CI jobs stay unchanged. The only change to `shared/` is the documentation fix in 1.3.

## Task Dependency Graph

```json
{
  "waves": [
    { "id": 0, "tasks": ["1.1", "1.3"] },
    { "id": 1, "tasks": ["1.2", "2.1"] },
    { "id": 2, "tasks": ["2.2", "5.1", "6.1", "7.1", "7.2", "7.3", "9.1"] },
    { "id": 3, "tasks": ["2.3", "2.4", "3.1", "4.1", "5.2", "5.4", "7.4", "7.5", "9.2"] },
    { "id": 4, "tasks": ["3.2", "3.3", "4.2", "4.3", "4.4", "5.3", "6.2", "9.3"] },
    { "id": 5, "tasks": ["6.3", "6.4", "6.5", "6.6", "10.1"] },
    { "id": 6, "tasks": ["10.2"] },
    { "id": 7, "tasks": ["10.3"] },
    { "id": 8, "tasks": ["10.4"] },
    { "id": 9, "tasks": ["10.5", "10.6", "10.7", "10.8", "10.9", "10.10"] },
    { "id": 10, "tasks": ["11.1"] },
    { "id": 11, "tasks": ["13.1", "13.2", "13.3"] },
    { "id": 12, "tasks": ["13.4"] },
    { "id": 13, "tasks": ["13.5"] },
    { "id": 14, "tasks": ["13.6"] },
    { "id": 15, "tasks": ["13.7", "15.1"] },
    { "id": 16, "tasks": ["13.8", "15.2", "15.3", "15.4", "15.5", "15.6"] },
    { "id": 17, "tasks": ["15.7"] },
    { "id": 18, "tasks": ["15.8", "16.1"] },
    { "id": 19, "tasks": ["18.1"] },
    { "id": 20, "tasks": ["18.2"] }
  ]
}
```
