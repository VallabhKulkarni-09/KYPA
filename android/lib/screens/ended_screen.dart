import 'package:material_ui/material_ui.dart';

import '../native/status.dart';

/// One plain-language sentence per end reason, all distinct, no identifiers (Req 5.6).
String endReasonSentence(EndReason? reason) => switch (reason) {
      EndReason.userStopped => 'You disconnected the session.',
      EndReason.cancelled => 'You cancelled before the session started.',
      EndReason.serverExpired => 'The session reached its time limit, or no browser joined in time.',
      EndReason.serverDisconnected => 'The relay closed the session.',
      EndReason.serverIdle => 'The session closed after a long time without activity.',
      EndReason.serverLimit => 'The session closed because a relay limit was reached.',
      EndReason.serverShutdown => 'The relay restarted, so the session had to end.',
      EndReason.replaced => 'Another connection for this session took over from this phone.',
      EndReason.unauthorized => 'The relay did not accept this phone for the session.',
      EndReason.invalidCode => 'The relay no longer knows this session.',
      EndReason.phoneOfflineTooLong => 'The phone was offline for too long to keep the session.',
      EndReason.createFailed => 'The session could not be created. Check the internet connection and try again.',
      EndReason.rateLimited => 'Too many sessions were started recently. Wait a few minutes and try again.',
      EndReason.fgsTimeout => 'Android stopped the background mirroring service.',
      EndReason.serviceDestroyed => 'The mirroring service was stopped on the phone.',
      EndReason.internalError => 'Something went wrong in the app, so the session was ended.',
      null => 'The session ended.',
    };

class EndedScreen extends StatelessWidget {
  const EndedScreen({super.key, required this.reason, required this.onStartNew});

  final EndReason? reason;
  final VoidCallback onStartNew;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Session ended')),
      body: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(endReasonSentence(reason), key: const Key('endReason'), style: Theme.of(context).textTheme.titleMedium),
            const SizedBox(height: 24),
            FilledButton(onPressed: onStartNew, child: const Text('Start new session')),
          ],
        ),
      ),
    );
  }
}
