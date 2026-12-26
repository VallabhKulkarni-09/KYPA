# Android 17 capture-test findings

Status as of 2026-12-16: **capture-test app built, linted and smoke-tested on
a local Android 17 API 37 emulator image; not yet run on a physical device.**
The S24 was not attached when this was written. No emulator result below is
claimed as S24/Samsung/Android 17 device behaviour; the results table rows stay
`not tested` until observed on the S24.

## Why this test exists

HLD §15/§16.3 require verifying on the S24 (Android 17) what a
`NotificationListenerService` actually receives before building the product
parser, hidden-content handling and UI. Android 15 introduced OTP redaction for
untrusted listeners, and Android 17 behaviour is only partly documented. Do not
guess; record actual observations and keep real notification text out of this
file and all fixtures.

## Official documentation checked (2026-12-16)

- **Android 15 OTP redaction** (still relevant baseline):
  <https://developer.android.com/about/versions/15/behavior-changes-all#security-and-privacy>
  says Android stops untrusted apps implementing `NotificationListenerService`
  from reading unredacted content from notifications where an OTP has been
  detected; trusted apps such as companion device manager associations are
  exempt. The same section documents screenshare protection using
  `setPublicVersion()` or redacting content.
- **Android 17 behaviour-change pages**:
  <https://developer.android.com/about/versions/17/behavior-changes-all> and
  <https://developer.android.com/about/versions/17/behavior-changes-17>.
  Searching both pages found no `NotificationListenerService` redaction/freeze
  change documented there. The Android 17 release notes mention a custom
  notification-view size limit, which is not listener redaction.
- **`NotificationListenerService` reference**:
  <https://developer.android.com/reference/android/service/notification/NotificationListenerService>
  - Service must declare `android.permission.BIND_NOTIFICATION_LISTENER_SERVICE`
    and the `android.service.notification.NotificationListenerService` filter.
  - Wait for `onListenerConnected()` before operations; `requestRebind()` is the
    only method safe before connected / after disconnected.
  - `META_DATA_DEFAULT_FILTER_TYPES`: absent value means "allow all types";
    present-but-empty means "allow no types". `META_DATA_DISABLED_FILTER_TYPES`
    types appear off/disabled.
  - `Ranking.isSuspended()` requires API 28;
    `Ranking.getLockscreenVisibilityOverride()` requires API 31.
- **Notification extras / visibility**:
  <https://developer.android.com/reference/android/app/Notification>
  documents `visibility` (`VISIBILITY_PUBLIC/PRIVATE/SECRET`), `publicVersion`,
  and the `EXTRA_*` keys used by the capture app. The reference does not expose a
  dedicated "redacted" extra; the capture app reports exact fields and marks
  `hiddenCandidate` when no readable text arrives or `Ranking.isSuspended()` is
  true.

For Phase 3 (reliability), the foreground-service type is not chosen yet. Current
official docs (`developer.android.com/develop/background-work/services/fgs/service-types`)
require a declared type and permission on Android 14+; `specialUse` needs
`FOREGROUND_SERVICE_SPECIAL_USE` plus the
`android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property, while `dataSync` has
Android 15+ start/time limits. Verify current rules on the S24 before choosing.

## Build and installation (local)

- Project: `android/capture-test/`
- Versions: AGP 9.5.3, Gradle 9.9.4, JDK 21, `compileSdk=37`, `targetSdk=37`,
  `minSdk=31`.
- `./gradlew assembleDebug lintDebug`: passed (0 lint errors/warnings).
- `aapt2 dump badging`: confirms package
  `com.notificationmirror.capturetest`, target SDK 37, notification-listener
  component, no network permission.

## Emulator smoke test (local, not product findings)

Run on a local headless AVD `nm-capture-api37` (system image
`system-images;android-37.0;aosp_atd;x86_64`, emulator 37.3.10, build
`CE2A.260420.051.A3/16571990`, fingerprint
`Android/sdk_slim_x86_64/emu64x:17/CE2A.260420.051.A3/16571990:userdebug/test-keys`).
This only checks that the diagnostic app installs, displays fields, and handles
callbacks on a generic API 37 image.

- `adb install -r app-debug.apk` and launch of `.MainActivity`: succeeded.
- `cmd notification allow_listener` for `CaptureListenerService`: status showed
  `Access: granted` / `Listener: CONNECTED`; `CONNECTED` entry recorded
  `activeNotifications=3`.
- `cmd notification post` synthetic normal, big-text and messaging-style
  notifications: `POSTED` entries showed title/text/bigText/channel/visibility/
  flags/key and `MessagingStyle` sender/text/timestamp; `hiddenCandidate=false`.
- System-generated shell group summary: recorded with
  `wouldSkip=groupSummary`, `hiddenCandidate=true` (no text extras), and
  `FLAG_GROUP_SUMMARY`.
- `REBIND` button: logged `NOTE requestRebind() called from UI`.
- `cmd notification disallow_listener` then `allow_listener`: recorded
  `DISCONNECTED` (then `requestRebind()`), followed by `CONNECTED`.
- `cmd notification snooze` on a posted notification: one `REMOVED` entry from
  the 3-argument removal callback with `reason=SNOOZED (18)`, no duplicate.
- `CLEAR` button: emptied the in-memory list.

Not covered by this emulator run: the app's own `wouldSkip=own` and `ongoing`
flags (the `cmd notification post` CLI cannot set those notification flags),
OTP/SMS redaction, E2E messaging apps, real lock-screen/DND behaviour, or any
Samsung-specific behaviour. Those remain rows 5-12 for the S24.

## Implementation note before device testing

AOSP `NotificationListenerService` source (main branch, checked 2026-12-16)
dispatches `onNotificationPosted(sbn, rankingMap)` and the hidden 4-argument
`onNotificationRemoved(...)` overload, whose default chains to the public
3-argument `onNotificationRemoved(sbn, rankingMap, reason)`. The capture service
overrides both posted overloads and the 3-argument removal overload without
calling `super`, so each event is recorded once with the callback reason. This is
source inspection, not yet confirmed on the S24.

## Device under test

- Model: _pending (Samsung Galaxy S24 expected)_
- Android version / API level / build fingerprint / security patch: _pending_
- Build type (user/release-keys etc.): _pending_

## Test results

Fill each row from the capture app's on-screen display. Describe presence,
absence, redaction or flags; **never copy real OTPs, messages or other content**.

| # | Scenario | Expected thing to record | Result |
| --- | --- | --- | --- |
| 1 | Grant notification access in Settings, return to app | Access granted; `onListenerConnected`; listener CONNECTED | _not tested_ |
| 2 | Revoke access while app open | `onListenerDisconnected`; CONNECTED -> DISCONNECTED; rebind request logged | _not tested_ |
| 3 | Tap Rebind / re-grant access | listener reconnects; events resume | _not tested_ |
| 4 | Post a normal local notification (app-controlled fixture) | title/text extras received; key/package/flags shown; hiddenCandidate=false | _not tested_ |
| 5 | Receive an OTP SMS (synthetic/test sender; do not record the code) | Record whether title/text/bigText arrive, are empty, or are masked; hiddenCandidate value | _not tested_ |
| 6 | Messaging app with E2E encryption (synthetic test message) | Record whether title/text and MessagingStyle extras arrive or are redacted | _not tested_ |
| 7 | Post an ongoing notification | `ongoing=true`; wouldSkip includes `ongoing` | _not tested_ |
| 8 | Post a group summary notification | `FLAG_GROUP_SUMMARY`; wouldSkip includes `groupSummary` | _not tested_ |
| 9 | Post a notification from the capture-test app itself | wouldSkip includes `own` | _not tested_ |
| 10 | Update an existing notification (same key) | second POSTED event with same key and updated fields | _not tested_ |
| 11 | Dismiss a notification on the phone | REMOVED event with key/package and reason (if provided) | _not tested_ |
| 12 | Toggle screen off/lock, battery saver, network changes | Phase 3 reliability checks; record only what applies to listener lifetime now | _not tested_ |

## Open questions for the product/implementation

- What exactly arrives for OTP SMS and E2E messaging notifications on this Samsung
  Android 17 build (empty extras, masked strings, publicVersion, or full text)?
- Which removal callback signature/reason does the device use?
- Does the listener stay bound across screen-off/doze on the S24 without a
  foreground service? (Phase 3 will test the chosen FGS type and battery help.)
- How should "redacted" be detected in the shipping parser? Decide only after
  rows 5-6 are observed; until then treat any missing/blank content as hidden
  with a visible reason and never drop it silently.
