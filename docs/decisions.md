# Product decisions

Recorded from the HLD §15 open questions (resolved before Phase 0 coding).

| # | Question | Decision |
| --- | --- | --- |
| 1 | Reload buffer | Keep it: in-memory ring buffer of the last 50 encrypted frames, at most 10 minutes old, ciphertext only. Never written to disk. |
| 2 | Default maximum session length | 8 hours. User can select 1h / 8h / 24h (wire `ttlSeconds` 3600 / 28800 / 86400). |
| 3 | Multiple viewers | Allow up to 3 browser viewers per room. |
| 4 | QR pairing (random key) | Deferred to later; v1 uses the typed-secret flow only. |
| 5 | Sharing plans | Wider public release soon. Prioritise privacy notice, onboarding/OEM help and security review; plan non-Samsung/older Android compatibility testing. |
| 6 | Distribution for v1 | APK first (outside Google Play); Google Play policy review remains future work. |

## Protocol/crypto clarifications made while writing `shared/protocol.md`

These details are under-specified in the HLD; the choices below are recorded here and
in `shared/protocol.md` so server, web and Kotlin match exactly.

- `salt` is carried at the top level alongside `kdf` (`kdf` has `alg` and `iter`), matching
  HLD §6.1's REST field list.
- HKDF-SHA256 uses the RFC 5869 default salt (32 zero bytes) with info labels
  `nm-check-v1` / `nm-events-v1`.
- Check value: plaintext `nm-check-v1`, AAD `nm1|check`, random 12-byte nonce, wire
  `check = base64url(nonce || ciphertext || tag)` (39 bytes). It is created before the
  room code exists, so it is not bound to the code.
- Event AAD is UTF-8 `nm1|<code>|<seq>`; the event nonce is `prefix(4 random bytes) ||
  uint64_be(seq)`.
- Plaintext JSON is padded with trailing ASCII spaces to buckets
  `[256, 512, 1024, 2048, 4096, 8192]` bytes; > 8192 bytes is rejected.
- Code alphabet: 32 unambiguous characters `23456789ABCDEFGHJKLMNPQRSTUVWXYZ`.

If any of these need to change, update `shared/protocol.md` first, regenerate/adjust test
vectors, and bump `v` for wire changes.

## Android app: foreground service type (OQ-4)

Decided 2026-12-26 for `SessionService` (task 13.1 of `.kiro/specs/android-mirror-app`).
**Status: not tested on a device.** Task 18.2 must confirm a 24 h screen-off run on the S24.

| Item | Value |
| --- | --- |
| Chosen type | `specialUse` (`FOREGROUND_SERVICE_TYPE_SPECIAL_USE`) |
| Manifest permissions | `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS` |
| Subtype property | `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE` = "Mirrors notifications the user allowed to the user's own browser session, end-to-end encrypted, until the user disconnects or the session lifetime (max 24 h) ends." |
| Timeout limits | None documented for `specialUse`. `onTimeout` is still implemented (ends the session with `FgsTimeout`) in case a device applies one. |

Sources, read 2026-12-26:

- [Foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types):
  `specialUse` covers valid use cases not covered by other types, needs
  `FOREGROUND_SERVICE_SPECIAL_USE`, has no runtime prerequisites, and should declare the
  use case in a `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property (reviewed by Google Play; v1 is
  APK-only, decision #6).
- [Foreground service timeouts](https://developer.android.com/develop/background-work/services/fgs/timeout):
  for apps targeting Android 15+, `dataSync` and `mediaProcessing` get 6 hours per 24 hours,
  then `Service.onTimeout(int, int)` is called. That rules out `dataSync` for 8 h and 24 h
  sessions. The page says the restriction currently applies only to those two types (and
  the stricter `shortService`).
- [Android 17 behaviour changes for apps targeting 17](https://developer.android.com/about/versions/17/behavior-changes-17):
  no new foreground-service type or timeout change found. The only FGS mention is the
  background audio hardening, which does not apply (the app plays no audio).
