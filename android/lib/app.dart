import 'dart:async';

import 'package:material_ui/material_ui.dart';

import 'native/mirror_control.dart';
import 'native/status.dart';
import 'screens/apps_screen.dart';
import 'screens/connect_screen.dart';
import 'screens/ended_screen.dart';
import 'screens/licences_screen.dart';
import 'screens/session_screen.dart';
import 'screens/welcome_screen.dart';

class MirrorApp extends StatelessWidget {
  const MirrorApp({super.key, required this.control, this.now = systemNowMs});

  final MirrorControl control;
  final NowMs now;

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Notification Mirror',
      theme: ThemeData(colorScheme: ColorScheme.fromSeed(seedColor: Colors.indigo)),
      home: AppShell(control: control, now: now),
    );
  }
}

/// Routes by the native session state (task 15.7). There is no relay-URL setting (Req 18.6).
class AppShell extends StatefulWidget {
  const AppShell({super.key, required this.control, this.now = systemNowMs});

  final MirrorControl control;
  final NowMs now;

  @override
  State<AppShell> createState() => _AppShellState();
}

class _AppShellState extends State<AppShell> {
  StatusSnapshot _status = StatusSnapshot.idle;
  StreamSubscription<StatusSnapshot>? _sub;
  bool _welcomeDone = false;
  bool _startNew = false;
  int _connectGeneration = 0;

  @override
  void initState() {
    super.initState();
    _sub = widget.control.statusStream().listen((s) {
      if (!mounted) return;
      setState(() {
        if (s.state != SessionState.ended) _startNew = false;
        _status = s;
      });
    });
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  void _push(Widget page) => Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => page));

  void _openApps() => _push(AppsScreen(control: widget.control));

  void _openLicences() => _push(LicencesScreen(control: widget.control));

  @override
  Widget build(BuildContext context) {
    final s = _status;
    if (s.isRunning) {
      return SessionScreen(control: widget.control, status: s, now: widget.now);
    }
    if (s.state == SessionState.ended && !_startNew) {
      return EndedScreen(
        reason: s.endReason,
        onStartNew: () => setState(() {
          _startNew = true;
          _connectGeneration++; // fresh Connect screen: empty field, 8 h (Req 5.6)
        }),
      );
    }
    if (!_welcomeDone && !s.isStarting) {
      return WelcomeScreen(
        control: widget.control,
        onContinue: () => setState(() => _welcomeDone = true),
        onOpenApps: _openApps,
        onOpenLicences: _openLicences,
      );
    }
    return ConnectScreen(
      key: ValueKey('connect$_connectGeneration'),
      control: widget.control,
      busy: s.isStarting,
      onOpenApps: _openApps,
      onOpenWelcome: () => setState(() => _welcomeDone = false),
    );
  }
}
