import 'dart:async';

import 'package:notification_mirror/native/mirror_control.dart';
import 'package:notification_mirror/native/status.dart';

/// Fake `nm/control` + `nm/status` for widget tests.
class FakeControl implements MirrorControl {
  FakeControl({this.sdkInt = 37, this.listenerGranted = true, this.postGranted = true});

  int sdkInt;
  bool listenerGranted;
  bool postGranted;
  bool grantOnRequest = false;
  bool openSettingsResult = true;
  int postRequests = 0;
  final starts = <(String, int)>[];
  StartError? startError;
  int stops = 0;
  int cancels = 0;
  bool failPersist = false;
  final allowedCalls = <(String, bool)>[];
  List<AppEntry> apps = const [
    AppEntry(pkg: 'com.bank', label: 'Bank', allowed: false),
    AppEntry(pkg: 'com.chat', label: 'Chat', allowed: true),
  ];
  final _status = StreamController<StatusSnapshot>.broadcast(sync: true);

  void emit(StatusSnapshot s) => _status.add(s);

  @override
  Future<Permissions> getPermissions() async =>
      Permissions(listenerGranted: listenerGranted, postNotificationsGranted: postGranted, sdkInt: sdkInt);

  @override
  Future<bool> openListenerSettings() async => openSettingsResult;

  @override
  Future<bool> openAppDetails() async => true;

  @override
  Future<bool> requestPostNotifications() async {
    postRequests++;
    postGranted = grantOnRequest;
    return grantOnRequest;
  }

  @override
  Future<SecretProblem?> validateSecret(String secret) async {
    if (secret.runes.length < 10) return SecretProblem.tooShort;
    if (secret.toLowerCase() == 'password1234' || secret.runes.toSet().length < 4) return SecretProblem.tooCommon;
    return null;
  }

  @override
  Future<String> generatePassphrase() async => 'alpha-bravo-charlie-delta-echo';

  @override
  Future<void> start({required String secret, required int ttlSeconds}) async {
    starts.add((secret, ttlSeconds));
    final e = startError;
    if (e != null) throw StartException(e);
  }

  @override
  Future<void> cancel() async => cancels++;

  @override
  Future<void> stop() async => stops++;

  @override
  Future<List<AppEntry>> listApps() async => apps;

  @override
  Future<void> setAllowed(String pkg, bool allowed) async {
    allowedCalls.add((pkg, allowed));
    if (failPersist) throw const PersistException();
  }

  @override
  Future<StatusSnapshot> getStatus() async => StatusSnapshot.idle;

  @override
  Future<String> getLicences() async => 'EFF Large Wordlist, CC BY 4.0';

  @override
  Stream<StatusSnapshot> statusStream() => _status.stream;
}
