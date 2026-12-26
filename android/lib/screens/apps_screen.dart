import 'package:material_ui/material_ui.dart';

import '../native/mirror_control.dart';

/// App allow list: one switch per launcher app, all off until the user opts in (Req 6.1, 6.13).
class AppsScreen extends StatefulWidget {
  const AppsScreen({super.key, required this.control});

  final MirrorControl control;

  @override
  State<AppsScreen> createState() => _AppsScreenState();
}

class _AppsScreenState extends State<AppsScreen> {
  List<AppEntry>? _apps;
  final Map<String, bool> _allowed = {};
  final Set<String> _saving = {};

  @override
  void initState() {
    super.initState();
    widget.control.listApps().then((apps) {
      if (!mounted) return;
      setState(() {
        _apps = apps;
        for (final a in apps) {
          _allowed[a.pkg] = a.allowed;
        }
      });
    });
  }

  Future<void> _toggle(AppEntry app, bool value) async {
    final previous = _allowed[app.pkg] ?? false;
    setState(() {
      _allowed[app.pkg] = value;
      _saving.add(app.pkg);
    });
    try {
      await widget.control.setAllowed(app.pkg, value);
    } on PersistException {
      if (!mounted) return;
      setState(() => _allowed[app.pkg] = previous); // revert (Req 6.13)
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('The change for ${app.label} was not saved. Try again.')),
      );
    } finally {
      if (mounted) setState(() => _saving.remove(app.pkg));
    }
  }

  @override
  Widget build(BuildContext context) {
    final apps = _apps;
    return Scaffold(
      appBar: AppBar(title: const Text('Apps to mirror')),
      body: apps == null
          ? const Center(child: CircularProgressIndicator())
          : ListView(
              children: [
                const Padding(
                  padding: EdgeInsets.all(16),
                  child: Text(
                    'Only apps you switch on are mirrored. Think twice before turning on banking or '
                    'messaging apps: their notifications can contain codes and private messages.',
                  ),
                ),
                for (final app in apps)
                  SwitchListTile(
                    key: Key('app:${app.pkg}'),
                    title: Text(app.label),
                    subtitle: Text(app.pkg),
                    value: _allowed[app.pkg] ?? false,
                    onChanged: _saving.contains(app.pkg) ? null : (v) => _toggle(app, v),
                  ),
              ],
            ),
    );
  }
}
