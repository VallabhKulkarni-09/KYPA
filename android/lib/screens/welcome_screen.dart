import 'package:material_ui/material_ui.dart';

import '../native/mirror_control.dart';

/// Explains what is sent and helps grant Notification Access (Req 1).
class WelcomeScreen extends StatefulWidget {
  const WelcomeScreen({
    super.key,
    required this.control,
    required this.onContinue,
    required this.onOpenApps,
    required this.onOpenLicences,
  });

  final MirrorControl control;
  final VoidCallback onContinue;
  final VoidCallback onOpenApps;
  final VoidCallback onOpenLicences;

  @override
  State<WelcomeScreen> createState() => _WelcomeScreenState();
}

class _WelcomeScreenState extends State<WelcomeScreen> with WidgetsBindingObserver {
  Permissions? _perms;
  bool _askedPostNotifications = false; // once per display (Req 1.9)
  bool _postNotificationsDenied = false;
  bool _manualSettingsHint = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _refresh();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) _refresh(); // back from settings (Req 1.2)
  }

  Future<void> _refresh() async {
    final p = await widget.control.getPermissions();
    if (!mounted) return;
    setState(() => _perms = p);
    if (p.sdkInt >= 33 && !p.postNotificationsGranted && !_askedPostNotifications) {
      _askedPostNotifications = true;
      final granted = await widget.control.requestPostNotifications();
      if (!mounted) return;
      setState(() => _postNotificationsDenied = !granted);
    } else if (p.postNotificationsGranted) {
      setState(() => _postNotificationsDenied = false);
    }
  }

  Future<void> _openSettings() async {
    final opened = await widget.control.openListenerSettings();
    if (!mounted) return;
    setState(() => _manualSettingsHint = !opened); // Req 1.6
  }

  @override
  Widget build(BuildContext context) {
    final p = _perms;
    final text = Theme.of(context).textTheme;
    return Scaffold(
      appBar: AppBar(title: const Text('Notification Mirror')),
      body: ListView(
        padding: const EdgeInsets.all(20),
        children: [
          Text('Read your phone notifications in a browser', style: text.titleLarge),
          const SizedBox(height: 12),
          const Text(
            'For each notification from an app you allow, this phone sends: the app name, the package '
            'name, the title, the text, the time it was posted, and whether the content was hidden.',
            key: Key('sentFields'),
          ),
          const SizedBox(height: 8),
          const Text(
            'Everything is encrypted on the phone with a key made from your secret. The relay server '
            'passes the data on but cannot read the notification content.',
          ),
          const SizedBox(height: 8),
          const Text(
            'Anyone who knows the session code can try to guess your secret offline, on their own '
            'computer. Use a long secret or the generated passphrase.',
            key: Key('offlineCaveat'),
          ),
          const Divider(height: 32),
          Text('Notification access', style: text.titleMedium),
          const SizedBox(height: 8),
          if (p == null)
            const LinearProgressIndicator()
          else
            Text(
              p.listenerGranted ? 'Granted' : 'Not granted',
              key: const Key('listenerState'),
              style: TextStyle(color: p.listenerGranted ? Colors.green.shade800 : Colors.red.shade800),
            ),
          const SizedBox(height: 8),
          OutlinedButton(onPressed: _openSettings, child: const Text('Open notification access settings')),
          if (_manualSettingsHint)
            const Padding(
              padding: EdgeInsets.only(top: 8),
              child: Text(
                'This phone could not open the settings screen. Open Settings yourself, search for '
                '"Notification access" and turn on Notification Mirror.',
                key: Key('manualSettings'),
              ),
            ),
          if (p != null && p.sdkInt >= 33) ...[
            const SizedBox(height: 16),
            const Text(
              'If Android says the setting is restricted: this app was installed from an APK file. '
              'Open the app info page, tap the menu (⋮) and choose "Allow restricted settings", then '
              'come back and turn on notification access.',
              key: Key('restrictedGuidance'),
            ),
            TextButton(onPressed: widget.control.openAppDetails, child: const Text('Open app info')),
          ],
          if (_postNotificationsDenied)
            const Padding(
              padding: EdgeInsets.only(top: 8),
              child: Text(
                'Notifications for this app are off, so the "Mirroring" notification with the Disconnect '
                'button may not be visible. Mirroring still works.',
                key: Key('postNotificationsDenied'),
              ),
            ),
          const Divider(height: 32),
          OutlinedButton(onPressed: widget.onOpenApps, child: const Text('Choose apps to mirror')),
          const SizedBox(height: 8),
          FilledButton(
            onPressed: (p?.listenerGranted ?? false) ? widget.onContinue : null,
            child: const Text('Continue'),
          ),
          TextButton(onPressed: widget.onOpenLicences, child: const Text('Licences')),
        ],
      ),
    );
  }
}
