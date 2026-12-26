# Android 17 capture test

Minimal native Kotlin diagnostic app for HLD §16.3 step 3. Its only purpose is to
show what a `NotificationListenerService` actually receives on the test device
before we commit to the notification parser, hidden-content handling or UI.

This is **not** the shipping app and not the Flutter project; the Flutter app will
be created separately under `android/` after the capture-test findings are recorded
in [`docs/android17-findings.md`](../../docs/android17-findings.md).

## What it does

- Declares one `NotificationListenerService` with the required
  `BIND_NOTIFICATION_LISTENER_SERVICE` permission and the
  `android.service.notification.NotificationListenerService` intent filter.
- Does not declare `default_filter_types` / `disabled_filter_types`; the API
  reference says an absent `default_filter_types` value means "allow all types",
  which is what diagnostics needs.
- Displays on screen, for each posted notification:
  - package, app label and `StatusBarNotification` key/id/timestamps/flags;
  - channel, visibility, whether `publicVersion` is present;
  - ranking `isSuspended` and lockscreen visibility override (when provided);
  - all documented text extras (title, text, bigText, subText, summaryText,
    infoText, titleBig, conversationTitle, textLines) and MessagingStyle
    messages/historic messages;
  - whether the app would skip it (`own`, `ongoing`, `groupSummary`);
  - whether no readable text is present or the ranking says suspended
    (`hiddenCandidate`, shown as `[NO READABLE CONTENT]`).
- Records listener connected/disconnected transitions and requests a rebind in
  `onListenerDisconnected()`.
- Records notification removals and the callback reason when provided.
- Has buttons to open the notification-listener access screen (with a fallback),
  request a rebind, and clear the on-screen log.

## Privacy constraints

- No `INTERNET` permission and no networking code.
- Notification content is held only in process memory (up to 50 entries) and
  drawn on screen. It is never written to disk, logged to logcat, or included in
  backup/device-transfer rules.
- `allowBackup="false"` and explicit data-extraction exclusions.
- The activity uses `FLAG_SECURE`; the view hierarchy is not saved in
  `onSaveInstanceState`.
- Do not copy real notification text into reports or findings.

## Build

Requires JDK 21 and an Android SDK with Platform 37.0 (`compileSdk = 37`) and
Build-Tools 36.0.0 or newer. Pinned versions: AGP 9.5.3, Gradle 9.9.4.

```sh
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk
cd android/capture-test
./gradlew assembleDebug lintDebug
```

APK: `android/capture-test/app/build/outputs/apk/debug/app-debug.apk`.

## Install and run on the test device

```sh
adb devices -l                       # confirm the S24 is attached/authorized
adb install -r android/capture-test/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.notificationmirror.capturetest/.MainActivity
```

Then in the app:

1. Tap **Notification access**, enable **NM Capture Test**, and return.
2. Confirm the status shows `Access: granted` and `Listener: CONNECTED`.
3. Post the test notifications listed in `docs/android17-findings.md` and record
   what fields arrive; do not copy real message contents into notes.
4. Use **Rebind** / toggle access off/on to test disconnect/rebind handling.
5. Use **Clear** to drop the in-memory entries.

## Automated checks run locally

| Command | Result |
| --- | --- |
| `./gradlew assembleDebug` (JDK 21, Android SDK 37.0) | APK built |
| `./gradlew lintDebug` | 0 errors, 0 warnings |
| `aapt2 dump badging/xmltree` on debug APK | package, minSdk 31, targetSdk 37, listener service + permission present |
| Headless API 37 ATD emulator smoke test | install/launch, listener connect/disconnect, synthetic post/messaging/summary/remove, UI controls |

Not yet run: install/launch/use on the S24 (device was not attached at build time).
