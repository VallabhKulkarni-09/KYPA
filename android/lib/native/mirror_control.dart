import 'package:flutter/services.dart';

import 'status.dart';

/// Errors returned by `nm/control` `start` (Req 1.11, 3.4 to 3.7).
enum StartError { alreadyRunning, invalidTtl, invalidSecret, listenerNotGranted, other }

class StartException implements Exception {
  const StartException(this.error);
  final StartError error;

  static StartError fromCode(String code) => switch (code) {
        'already_running' => StartError.alreadyRunning,
        'invalid_ttl' => StartError.invalidTtl,
        'invalid_secret' => StartError.invalidSecret,
        'listener_not_granted' => StartError.listenerNotGranted,
        _ => StartError.other,
      };
}

class PersistException implements Exception {
  const PersistException();
}

enum SecretProblem { tooShort, tooCommon }

class Permissions {
  const Permissions({required this.listenerGranted, required this.postNotificationsGranted, required this.sdkInt});
  final bool listenerGranted;
  final bool postNotificationsGranted;
  final int sdkInt;
}

class AppEntry {
  const AppEntry({required this.pkg, required this.label, required this.allowed});
  final String pkg;
  final String label;
  final bool allowed;
}

/// Typed wrapper of every `nm/control` method plus the `nm/status` stream.
/// The secret passes through [start] once and is never stored on the Dart side.
abstract class MirrorControl {
  Future<Permissions> getPermissions();
  Future<bool> openListenerSettings();
  Future<bool> openAppDetails();
  Future<bool> requestPostNotifications();

  /// Null when the secret is acceptable.
  Future<SecretProblem?> validateSecret(String secret);
  Future<String> generatePassphrase();

  /// Throws [StartException] on rejection.
  Future<void> start({required String secret, required int ttlSeconds});
  Future<void> cancel();
  Future<void> stop();
  Future<List<AppEntry>> listApps();

  /// Throws [PersistException] when the change was not saved (Req 6.13).
  Future<void> setAllowed(String pkg, bool allowed);
  Future<StatusSnapshot> getStatus();
  Future<String> getLicences();
  Stream<StatusSnapshot> statusStream();
}

class ChannelMirrorControl implements MirrorControl {
  ChannelMirrorControl({MethodChannel? control, EventChannel? status})
      : _control = control ?? const MethodChannel('nm/control'),
        _status = status ?? const EventChannel('nm/status');

  final MethodChannel _control;
  final EventChannel _status;

  @override
  Future<Permissions> getPermissions() async {
    final m = await _control.invokeMapMethod<String, Object?>('getPermissions') ?? const {};
    return Permissions(
      listenerGranted: m['listenerGranted'] == true,
      postNotificationsGranted: m['postNotificationsGranted'] == true,
      sdkInt: (m['sdkInt'] as int?) ?? 0,
    );
  }

  @override
  Future<bool> openListenerSettings() async => await _control.invokeMethod<bool>('openListenerSettings') ?? false;

  @override
  Future<bool> openAppDetails() async => await _control.invokeMethod<bool>('openAppDetails') ?? false;

  @override
  Future<bool> requestPostNotifications() async =>
      await _control.invokeMethod<bool>('requestPostNotifications') ?? false;

  @override
  Future<SecretProblem?> validateSecret(String secret) async {
    final m = await _control.invokeMapMethod<String, Object?>('validateSecret', {'secret': secret}) ?? const {};
    if (m['ok'] == true) return null;
    return m['reason'] == 'too_common' ? SecretProblem.tooCommon : SecretProblem.tooShort;
  }

  @override
  Future<String> generatePassphrase() async => await _control.invokeMethod<String>('generatePassphrase') ?? '';

  @override
  Future<void> start({required String secret, required int ttlSeconds}) async {
    try {
      await _control.invokeMethod<void>('start', {'secret': secret, 'ttlSeconds': ttlSeconds});
    } on PlatformException catch (e) {
      throw StartException(StartException.fromCode(e.code));
    }
  }

  @override
  Future<void> cancel() => _control.invokeMethod<void>('cancel');

  @override
  Future<void> stop() => _control.invokeMethod<void>('stop');

  @override
  Future<List<AppEntry>> listApps() async {
    final list = await _control.invokeListMethod<Object?>('listApps') ?? const [];
    return [
      for (final e in list.cast<Map<Object?, Object?>>())
        AppEntry(pkg: e['pkg'] as String, label: e['label'] as String, allowed: e['allowed'] == true),
    ];
  }

  @override
  Future<void> setAllowed(String pkg, bool allowed) async {
    try {
      await _control.invokeMethod<void>('setAllowed', {'pkg': pkg, 'allowed': allowed});
    } on PlatformException {
      throw const PersistException();
    }
  }

  @override
  Future<StatusSnapshot> getStatus() async {
    final m = await _control.invokeMapMethod<Object?, Object?>('getStatus');
    return m == null ? StatusSnapshot.idle : StatusSnapshot.fromMap(m);
  }

  @override
  Future<String> getLicences() async => await _control.invokeMethod<String>('getLicences') ?? '';

  @override
  Stream<StatusSnapshot> statusStream() =>
      _status.receiveBroadcastStream().map((e) => StatusSnapshot.fromMap(e as Map<Object?, Object?>));
}
