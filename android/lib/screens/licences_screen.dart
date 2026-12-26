import 'package:material_ui/material_ui.dart';

import '../native/mirror_control.dart';

/// Word list and library attributions (Req 2.11).
class LicencesScreen extends StatelessWidget {
  const LicencesScreen({super.key, required this.control});

  final MirrorControl control;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Licences')),
      body: FutureBuilder<String>(
        future: control.getLicences(),
        builder: (context, snap) {
          if (!snap.hasData) return const Center(child: CircularProgressIndicator());
          return SingleChildScrollView(padding: const EdgeInsets.all(16), child: SelectableText(snap.data!));
        },
      ),
    );
  }
}
