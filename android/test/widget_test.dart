import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:notification_mirror/app.dart';
import 'package:notification_mirror/format.dart';
import 'package:notification_mirror/native/mirror_control.dart';
import 'package:notification_mirror/native/status.dart';
import 'package:notification_mirror/screens/apps_screen.dart';
import 'package:notification_mirror/screens/ended_screen.dart';
import 'package:notification_mirror/screens/session_screen.dart';
import 'package:notification_mirror/screens/welcome_screen.dart';

import 'fake_control.dart';

const t0 = 1765800000000;

Widget host(Widget child) => MaterialApp(home: child);

/// Tall viewport so lazily built list items are on screen.
void tallScreen(WidgetTester tester) {
  tester.view.physicalSize = const Size(1200, 4000);
  tester.view.devicePixelRatio = 1.0;
  addTearDown(tester.view.reset);
}

Future<void> openConnect(WidgetTester tester, FakeControl c) async {
  await tester.pumpWidget(MirrorApp(control: c));
  await tester.pumpAndSettle();
  await tester.tap(find.text('Continue'));
  await tester.pumpAndSettle();
}

StatusSnapshot live({int viewers = 0, int? pairing, int expires = t0 + 8 * 3600 * 1000, SessionState state = SessionState.live}) =>
    StatusSnapshot(
      state: state,
      code: 'K7M2Q9XD',
      displayCode: 'K7M2-Q9XD',
      url: 'https://relay.test/K7M2Q9XD',
      viewers: viewers,
      phoneOnline: state == SessionState.live,
      expiresAt: expires,
      pairingDeadline: pairing,
    );

void main() {
  group('format', () {
    test('countdowns are formatted and clamped', () {
      expect(formatMmSs(t0 + 600000, t0), '10:00');
      expect(formatMmSs(t0 + 61000, t0), '01:01');
      expect(formatMmSs(t0 - 5000, t0), '00:00');
      expect(formatHhMmSs(t0 + 8 * 3600000, t0), '08:00:00');
      expect(formatHhMmSs(t0 + 3661000, t0), '01:01:01');
      expect(formatHhMmSs(t0 - 1, t0), '00:00:00');
    });

    test('lifetimes map to seconds', () {
      expect(Lifetime.values.map((l) => l.seconds), [3600, 28800, 86400]);
      expect(Lifetime.defaultChoice, Lifetime.eightHours);
    });
  });

  group('connect', () {
    testWidgets('8 h is selected by default and Connect is disabled until the secret is ok', (tester) async {
      tallScreen(tester);
      final c = FakeControl();
      await openConnect(tester, c);
      expect(tester.widget<ChoiceChip>(find.byKey(const Key('ttl:28800'))).selected, isTrue);
      expect(tester.widget<ChoiceChip>(find.byKey(const Key('ttl:3600'))).selected, isFalse);
      FilledButton connect() => tester.widget<FilledButton>(find.byKey(const Key('connect')));
      expect(connect().onPressed, isNull);
      await tester.enterText(find.byKey(const Key('secretField')), 'short');
      await tester.pumpAndSettle();
      expect(find.textContaining('Too short'), findsOneWidget);
      expect(connect().onPressed, isNull);
      await tester.enterText(find.byKey(const Key('secretField')), 'password1234');
      await tester.pumpAndSettle();
      expect(find.textContaining('Too common'), findsOneWidget);
      expect(connect().onPressed, isNull);
      await tester.enterText(find.byKey(const Key('secretField')), 'river-plum-quiet-north');
      await tester.pumpAndSettle();
      expect(connect().onPressed, isNotNull);
    });

    testWidgets('Connect sends the selected TTL and clears the field', (tester) async {
      tallScreen(tester);
      final c = FakeControl();
      await openConnect(tester, c);
      await tester.tap(find.byKey(const Key('ttl:86400')));
      await tester.enterText(find.byKey(const Key('secretField')), 'river-plum-quiet-north');
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('connect')));
      await tester.pumpAndSettle();
      expect(c.starts, [('river-plum-quiet-north', 86400)]);
      expect(tester.widget<TextField>(find.byKey(const Key('secretField'))).controller!.text, isEmpty);
    });

    testWidgets('generate replaces the field content', (tester) async {
      tallScreen(tester);
      final c = FakeControl();
      await openConnect(tester, c);
      await tester.enterText(find.byKey(const Key('secretField')), 'old text here');
      await tester.tap(find.text('Generate passphrase'));
      await tester.pumpAndSettle();
      expect(tester.widget<TextField>(find.byKey(const Key('secretField'))).controller!.text, 'alpha-bravo-charlie-delta-echo');
    });

    testWidgets('rejection keeps the TTL and shows the cause', (tester) async {
      tallScreen(tester);
      final c = FakeControl()..startError = StartError.listenerNotGranted;
      await openConnect(tester, c);
      await tester.tap(find.byKey(const Key('ttl:3600')));
      await tester.enterText(find.byKey(const Key('secretField')), 'river-plum-quiet-north');
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('connect')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('startError')), findsOneWidget);
      expect(find.textContaining('Notification access is not granted'), findsOneWidget);
      expect(tester.widget<ChoiceChip>(find.byKey(const Key('ttl:3600'))).selected, isTrue);
    });

    testWidgets('Deriving shows progress and Cancel', (tester) async {
      tallScreen(tester);
      final c = FakeControl();
      await openConnect(tester, c);
      c.emit(const StatusSnapshot(state: SessionState.deriving));
      await tester.pump();
      expect(find.byKey(const Key('deriving')), findsOneWidget);
      expect(find.byKey(const Key('connect')), findsNothing);
      await tester.tap(find.text('Cancel'));
      expect(c.cancels, 1);
    });
  });

  group('session', () {
    testWidgets('shows code, URL, viewers and countdowns', (tester) async {
      tallScreen(tester);
      var now = t0;
      final c = FakeControl();
      await tester.pumpWidget(host(SessionScreen(control: c, status: live(pairing: t0 + 600000), now: () => now)));
      expect(find.text('K7M2-Q9XD'), findsOneWidget);
      expect(find.text('https://relay.test/K7M2Q9XD'), findsOneWidget);
      expect(find.text('Viewers: 0'), findsOneWidget);
      expect(find.text('Connected'), findsOneWidget);
      expect(find.text('Open the website within 10:00'), findsOneWidget);
      expect(find.text('Session ends in 08:00:00'), findsOneWidget);
      now = t0 + 601000;
      await tester.pump(const Duration(seconds: 1));
      expect(find.text('Open the website within 00:00'), findsOneWidget);
      await tester.tap(find.text('Disconnect'));
      expect(c.stops, 1);
    });

    testWidgets('pairing countdown hidden for good after the first viewer', (tester) async {
      tallScreen(tester);
      final c = FakeControl();
      Widget screen(StatusSnapshot s) => host(SessionScreen(control: c, status: s, now: () => t0));
      await tester.pumpWidget(screen(live(pairing: t0 + 600000)));
      expect(find.byKey(const Key('pairingCountdown')), findsOneWidget);
      await tester.pumpWidget(screen(live(viewers: 1, pairing: t0 + 600000)));
      expect(find.byKey(const Key('pairingCountdown')), findsNothing);
      await tester.pumpWidget(screen(live(viewers: 0, pairing: t0 + 600000)));
      expect(find.byKey(const Key('pairingCountdown')), findsNothing);
    });

    testWidgets('reconnecting state is shown', (tester) async {
      tallScreen(tester);
      await tester.pumpWidget(host(SessionScreen(control: FakeControl(), status: live(state: SessionState.reconnecting), now: () => t0)));
      expect(find.text('Reconnecting'), findsOneWidget);
    });

    testWidgets('session countdown clamps at zero', (tester) async {
      tallScreen(tester);
      await tester.pumpWidget(host(SessionScreen(control: FakeControl(), status: live(expires: t0 - 10), now: () => t0)));
      expect(find.text('Session ends in 00:00:00'), findsOneWidget);
    });
  });

  group('ended', () {
    test('every end reason has its own sentence without identifiers', () {
      final sentences = EndReason.values.map(endReasonSentence).toList();
      expect(sentences.toSet().length, EndReason.values.length);
      for (final r in EndReason.values) {
        expect(endReasonSentence(r).contains(r.wire), isFalse);
      }
    });

    testWidgets('Start new session opens Connect with an empty field and 8 h', (tester) async {
      tallScreen(tester);
      final c = FakeControl();
      await openConnect(tester, c);
      await tester.enterText(find.byKey(const Key('secretField')), 'leftover text');
      await tester.tap(find.byKey(const Key('ttl:3600')));
      c.emit(live());
      await tester.pump();
      c.emit(const StatusSnapshot(state: SessionState.ended, endReason: EndReason.userStopped));
      await tester.pump();
      expect(find.byType(EndedScreen), findsOneWidget);
      expect(find.text('You disconnected the session.'), findsOneWidget);
      await tester.tap(find.text('Start new session'));
      await tester.pumpAndSettle();
      expect(tester.widget<TextField>(find.byKey(const Key('secretField'))).controller!.text, isEmpty);
      expect(tester.widget<ChoiceChip>(find.byKey(const Key('ttl:28800'))).selected, isTrue);
    });
  });

  group('routing', () {
    testWidgets('running states show the session screen', (tester) async {
      tallScreen(tester);
      final c = FakeControl();
      await tester.pumpWidget(MirrorApp(control: c));
      await tester.pumpAndSettle();
      for (final st in [SessionState.connecting, SessionState.live, SessionState.reconnecting]) {
        c.emit(live(state: st));
        await tester.pump();
        expect(find.byType(SessionScreen), findsOneWidget);
      }
    });

    testWidgets('idle start shows the welcome screen without any code', (tester) async {
      tallScreen(tester);
      await tester.pumpWidget(MirrorApp(control: FakeControl()));
      await tester.pumpAndSettle();
      expect(find.byType(WelcomeScreen), findsOneWidget);
      expect(find.textContaining('-'), findsNothing);
    });
  });

  group('allow list', () {
    testWidgets('switch reflects the allow list and reverts on failure', (tester) async {
      tallScreen(tester);
      final c = FakeControl()..failPersist = true;
      await tester.pumpWidget(host(AppsScreen(control: c)));
      await tester.pumpAndSettle();
      SwitchListTile tile(String pkg) => tester.widget<SwitchListTile>(find.byKey(Key('app:$pkg')));
      expect(tile('com.bank').value, isFalse);
      expect(tile('com.chat').value, isTrue);
      await tester.tap(find.byKey(const Key('app:com.bank')));
      await tester.pumpAndSettle();
      expect(c.allowedCalls, [('com.bank', true)]);
      expect(tile('com.bank').value, isFalse);
      expect(find.textContaining('was not saved'), findsOneWidget);
    });

    testWidgets('successful change sticks', (tester) async {
      tallScreen(tester);
      final c = FakeControl();
      await tester.pumpWidget(host(AppsScreen(control: c)));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('app:com.bank')));
      await tester.pumpAndSettle();
      expect(tester.widget<SwitchListTile>(find.byKey(const Key('app:com.bank'))).value, isTrue);
    });
  });

  group('welcome', () {
    Future<void> show(WidgetTester tester, FakeControl c) async {
      await tester.pumpWidget(host(WelcomeScreen(control: c, onContinue: () {}, onOpenApps: () {}, onOpenLicences: () {})));
      await tester.pumpAndSettle();
    }

    testWidgets('names the sent fields and the offline-guessing caveat', (tester) async {
      tallScreen(tester);
      await show(tester, FakeControl());
      final fields = tester.widget<Text>(find.byKey(const Key('sentFields'))).data!;
      for (final f in ['app name', 'package', 'title', 'text', 'time', 'hidden']) {
        expect(fields.contains(f), isTrue, reason: f);
      }
      expect(find.byKey(const Key('offlineCaveat')), findsOneWidget);
      expect(find.textContaining('cannot read'), findsOneWidget);
    });

    testWidgets('API 33+ shows restricted-settings guidance and asks once', (tester) async {
      tallScreen(tester);
      final c = FakeControl(sdkInt: 33, postGranted: false);
      await show(tester, c);
      expect(find.byKey(const Key('restrictedGuidance')), findsOneWidget);
      expect(c.postRequests, 1);
      expect(find.byKey(const Key('postNotificationsDenied')), findsOneWidget);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      expect(c.postRequests, 1, reason: 'once per display');
    });

    testWidgets('API 32 and lower shows no guidance and does not ask', (tester) async {
      tallScreen(tester);
      final c = FakeControl(sdkInt: 32, postGranted: true);
      await show(tester, c);
      expect(find.byKey(const Key('restrictedGuidance')), findsNothing);
      expect(c.postRequests, 0);
    });

    testWidgets('not granted state and manual fallback message', (tester) async {
      tallScreen(tester);
      final c = FakeControl(listenerGranted: false)..openSettingsResult = false;
      await show(tester, c);
      expect(find.text('Not granted'), findsOneWidget);
      expect(tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Continue')).onPressed, isNull);
      await tester.tap(find.text('Open notification access settings'));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('manualSettings')), findsOneWidget);
      c.listenerGranted = true;
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      expect(find.text('Granted'), findsOneWidget);
    });
  });

  test('status map parsing', () {
    final s = StatusSnapshot.fromMap({
      'state': 'reconnecting',
      'code': 'K7M2Q9XD',
      'viewers': 2,
      'reconnectAttempt': 3,
      'endReason': null,
      'droppedCount': 4,
      'expiresAt': t0,
    });
    expect(s.state, SessionState.reconnecting);
    expect(s.viewers, 2);
    expect(s.reconnectAttempt, 3);
    expect(s.droppedCount, 4);
    expect(displayCodeOf('K7M2Q9XD'), 'K7M2-Q9XD');
    expect(StatusSnapshot.fromMap({'state': 'ended', 'endReason': 'PhoneOfflineTooLong'}).endReason, EndReason.phoneOfflineTooLong);
  });

  test('start error codes map', () {
    expect(StartException.fromCode('already_running'), StartError.alreadyRunning);
    expect(StartException.fromCode('invalid_ttl'), StartError.invalidTtl);
    expect(StartException.fromCode('invalid_secret'), StartError.invalidSecret);
    expect(StartException.fromCode('listener_not_granted'), StartError.listenerNotGranted);
  });
}
