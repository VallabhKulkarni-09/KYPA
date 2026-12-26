import 'package:material_ui/material_ui.dart';

import '../format.dart';
import '../native/mirror_control.dart';

/// Lifetime choice, secret entry and Connect (Req 2, 3, 4.7, 4.8).
class ConnectScreen extends StatefulWidget {
  const ConnectScreen({
    super.key,
    required this.control,
    required this.busy,
    required this.onOpenApps,
    required this.onOpenWelcome,
  });

  final MirrorControl control;

  /// True while the session is Deriving or CreatingRoom.
  final bool busy;
  final VoidCallback onOpenApps;
  final VoidCallback onOpenWelcome;

  @override
  State<ConnectScreen> createState() => _ConnectScreenState();
}

class _ConnectScreenState extends State<ConnectScreen> {
  Lifetime _lifetime = Lifetime.defaultChoice; // 8 h on every open (Req 3.1)
  final _secret = TextEditingController();
  SecretProblem? _problem = SecretProblem.tooShort;
  int _validation = 0;
  bool _starting = false;
  bool _obscure = true;
  StartError? _error;

  @override
  void dispose() {
    _secret.dispose();
    super.dispose();
  }

  Future<void> _onChanged(String value) async {
    final ticket = ++_validation;
    final problem = await widget.control.validateSecret(value);
    if (!mounted || ticket != _validation) return; // only the latest check counts
    setState(() => _problem = problem);
  }

  Future<void> _generate() async {
    final p = await widget.control.generatePassphrase();
    if (!mounted) return;
    setState(() {
      _secret.text = p; // replaces the previous content (Req 2.7)
      _obscure = false;
    });
    await _onChanged(p);
  }

  Future<void> _connect() async {
    final secret = _secret.text;
    final ttl = _lifetime.seconds;
    setState(() {
      _starting = true;
      _error = null;
      _secret.clear(); // cleared when passed to native (Req 2.10)
      _problem = SecretProblem.tooShort;
    });
    try {
      await widget.control.start(secret: secret, ttlSeconds: ttl);
    } on StartException catch (e) {
      if (!mounted) return;
      setState(() => _error = e.error); // stay here, keep the lifetime (Req 3.8)
    } finally {
      if (mounted) setState(() => _starting = false);
    }
  }

  String _errorText(StartError e) => switch (e) {
        StartError.alreadyRunning => 'A session is already running.',
        StartError.invalidTtl => 'That session length is not available. Choose 1, 8 or 24 hours.',
        StartError.invalidSecret => 'The secret is too short or too common. Choose another one.',
        StartError.listenerNotGranted => 'Notification access is not granted. Turn it on first.',
        StartError.other => 'The session could not be started.',
      };

  @override
  Widget build(BuildContext context) {
    final busy = widget.busy;
    final canConnect = !busy && !_starting && _problem == null;
    return Scaffold(
      appBar: AppBar(
        title: const Text('Start a session'),
        actions: [IconButton(onPressed: widget.onOpenApps, icon: const Icon(Icons.apps), tooltip: 'Apps to mirror')],
      ),
      body: ListView(
        padding: const EdgeInsets.all(20),
        children: [
          const Text('Session length'),
          const SizedBox(height: 8),
          Wrap(
            spacing: 8,
            children: [
              for (final l in Lifetime.values)
                ChoiceChip(
                  key: Key('ttl:${l.seconds}'),
                  label: Text(l.label),
                  selected: _lifetime == l,
                  onSelected: busy ? null : (_) => setState(() => _lifetime = l),
                ),
            ],
          ),
          const SizedBox(height: 20),
          TextField(
            key: const Key('secretField'),
            controller: _secret,
            enabled: !busy,
            obscureText: _obscure,
            autocorrect: false,
            enableSuggestions: false,
            enableIMEPersonalizedLearning: false,
            keyboardType: TextInputType.visiblePassword,
            decoration: InputDecoration(
              labelText: 'Secret',
              helperText: 'At least 10 characters. You type the same secret in the browser.',
              errorText: _secret.text.isEmpty
                  ? null
                  : switch (_problem) {
                      SecretProblem.tooShort => 'Too short: use at least 10 characters.',
                      SecretProblem.tooCommon => 'Too common: this secret is easy to guess.',
                      null => null,
                    },
              suffixIcon: IconButton(
                icon: Icon(_obscure ? Icons.visibility : Icons.visibility_off),
                tooltip: _obscure ? 'Show secret' : 'Hide secret',
                onPressed: () => setState(() => _obscure = !_obscure),
              ),
            ),
            onChanged: (v) {
              setState(() {}); // refresh the inline message immediately
              _onChanged(v);
            },
          ),
          const SizedBox(height: 8),
          Align(
            alignment: Alignment.centerLeft,
            child: TextButton.icon(
              onPressed: busy ? null : _generate,
              icon: const Icon(Icons.casino_outlined),
              label: const Text('Generate passphrase'),
            ),
          ),
          if (_error != null) ...[
            const SizedBox(height: 8),
            Text(_errorText(_error!), key: const Key('startError'), style: TextStyle(color: Theme.of(context).colorScheme.error)),
            if (_error == StartError.listenerNotGranted)
              TextButton(onPressed: widget.onOpenWelcome, child: const Text('Open notification access settings')),
          ],
          const SizedBox(height: 20),
          if (busy) ...[
            const LinearProgressIndicator(key: Key('deriving')),
            const SizedBox(height: 8),
            const Text('Preparing the encryption keys…'),
            const SizedBox(height: 8),
            OutlinedButton(onPressed: widget.control.cancel, child: const Text('Cancel')),
          ] else
            FilledButton(key: const Key('connect'), onPressed: canConnect ? _connect : null, child: const Text('Connect')),
        ],
      ),
    );
  }
}
