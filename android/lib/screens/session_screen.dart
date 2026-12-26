import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../format.dart';
import '../native/mirror_control.dart';
import '../native/status.dart';

typedef NowMs = int Function();

int systemNowMs() => DateTime.now().millisecondsSinceEpoch;

/// Code, URL, viewers, connection state, countdowns and Disconnect (Req 5).
class SessionScreen extends StatefulWidget {
  const SessionScreen({super.key, required this.control, required this.status, this.now = systemNowMs});

  final MirrorControl control;
  final StatusSnapshot status;
  final NowMs now;

  @override
  State<SessionScreen> createState() => _SessionScreenState();
}

class _SessionScreenState extends State<SessionScreen> {
  Timer? _tick;
  String? _code;
  bool _viewerSeen = false;

  @override
  void initState() {
    super.initState();
    _tick = Timer.periodic(const Duration(seconds: 1), (_) => setState(() {}));
    _track(widget.status);
  }

  @override
  void didUpdateWidget(SessionScreen old) {
    super.didUpdateWidget(old);
    _track(widget.status);
  }

  /// Once a viewer joined, the pairing countdown stays hidden for this session (Req 5.4).
  void _track(StatusSnapshot s) {
    if (s.code != _code) {
      _code = s.code;
      _viewerSeen = false;
    }
    if (s.viewers > 0) _viewerSeen = true;
  }

  @override
  void dispose() {
    _tick?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final s = widget.status;
    final now = widget.now();
    final text = Theme.of(context).textTheme;
    final code = s.displayCode ?? (s.code == null ? '' : displayCodeOf(s.code!));
    final connection = switch (s.state) {
      SessionState.live => 'Connected',
      SessionState.reconnecting => 'Reconnecting',
      _ => 'Connecting',
    };
    return Scaffold(
      appBar: AppBar(title: const Text('Mirroring')),
      body: ListView(
        padding: const EdgeInsets.all(20),
        children: [
          const Text('Code'),
          SelectableText(code, key: const Key('code'), style: text.displaySmall),
          if (s.url != null) ...[
            const SizedBox(height: 8),
            const Text('Open on the computer'),
            SelectableText(s.url!, key: const Key('url'), style: text.titleMedium),
          ],
          const SizedBox(height: 16),
          Text('Viewers: ${s.viewers.clamp(0, 3)}', key: const Key('viewers')),
          Text(connection, key: const Key('connection')),
          if (s.state == SessionState.reconnecting && s.reconnectAttempt != null)
            Text('Attempt ${s.reconnectAttempt}'),
          const SizedBox(height: 16),
          if (!_viewerSeen && s.pairingDeadline != null)
            Text(
              'Open the website within ${formatMmSs(s.pairingDeadline!, now)}',
              key: const Key('pairingCountdown'),
            ),
          if (s.expiresAt != null)
            Text('Session ends in ${formatHhMmSs(s.expiresAt!, now)}', key: const Key('sessionCountdown')),
          if (s.droppedCount > 0) Text('Notifications not delivered: ${s.droppedCount}'),
          if (s.listenerWarning != null)
            Text(s.listenerWarning!, style: TextStyle(color: Theme.of(context).colorScheme.error)),
          if (s.lastListenerError != null) Text('Last listener error: ${s.lastListenerError}'),
          const SizedBox(height: 24),
          FilledButton(onPressed: widget.control.stop, child: const Text('Disconnect')),
        ],
      ),
    );
  }
}
