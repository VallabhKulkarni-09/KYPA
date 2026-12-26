/// Session status as emitted on `nm/status`. Holds no secret, key, token or
/// notification content (the native side never sends them).
enum SessionState {
  idle('idle'),
  deriving('deriving'),
  creatingRoom('creatingRoom'),
  connecting('connecting'),
  live('live'),
  reconnecting('reconnecting'),
  ended('ended');

  const SessionState(this.wire);
  final String wire;

  static SessionState fromWire(Object? value) =>
      SessionState.values.firstWhere((s) => s.wire == value, orElse: () => SessionState.idle);
}

enum EndReason {
  userStopped('UserStopped'),
  cancelled('Cancelled'),
  serverExpired('ServerExpired'),
  serverDisconnected('ServerDisconnected'),
  serverIdle('ServerIdle'),
  serverLimit('ServerLimit'),
  serverShutdown('ServerShutdown'),
  replaced('Replaced'),
  unauthorized('Unauthorized'),
  invalidCode('InvalidCode'),
  phoneOfflineTooLong('PhoneOfflineTooLong'),
  createFailed('CreateFailed'),
  rateLimited('RateLimited'),
  fgsTimeout('FgsTimeout'),
  serviceDestroyed('ServiceDestroyed'),
  internalError('InternalError');

  const EndReason(this.wire);
  final String wire;

  static EndReason? fromWire(Object? value) {
    for (final r in EndReason.values) {
      if (r.wire == value) return r;
    }
    return null;
  }
}

class StatusSnapshot {
  const StatusSnapshot({
    required this.state,
    this.code,
    this.displayCode,
    this.url,
    this.viewers = 0,
    this.phoneOnline = false,
    this.expiresAt,
    this.pairingDeadline,
    this.reconnectAttempt,
    this.endReason,
    this.droppedCount = 0,
    this.listenerWarning,
    this.lastListenerError,
  });

  static const idle = StatusSnapshot(state: SessionState.idle);

  final SessionState state;
  final String? code;
  final String? displayCode;
  final String? url;
  final int viewers;
  final bool phoneOnline;
  final int? expiresAt;
  final int? pairingDeadline;
  final int? reconnectAttempt;
  final EndReason? endReason;
  final int droppedCount;
  final String? listenerWarning;
  final String? lastListenerError;

  bool get isRunning =>
      state == SessionState.connecting || state == SessionState.live || state == SessionState.reconnecting;

  bool get isStarting => state == SessionState.deriving || state == SessionState.creatingRoom;

  factory StatusSnapshot.fromMap(Map<Object?, Object?> m) {
    int? asInt(Object? v) => v is int ? v : (v is num ? v.toInt() : null);
    return StatusSnapshot(
      state: SessionState.fromWire(m['state']),
      code: m['code'] as String?,
      displayCode: m['displayCode'] as String?,
      url: m['url'] as String?,
      viewers: asInt(m['viewers']) ?? 0,
      phoneOnline: m['phoneOnline'] == true,
      expiresAt: asInt(m['expiresAt']),
      pairingDeadline: asInt(m['pairingDeadline']),
      reconnectAttempt: asInt(m['reconnectAttempt']),
      endReason: EndReason.fromWire(m['endReason']),
      droppedCount: asInt(m['droppedCount']) ?? 0,
      listenerWarning: m['listenerWarning'] as String?,
      lastListenerError: m['lastListenerError'] as String?,
    );
  }
}

/// `XXXX-XXXX` from the 8-character wire code (Req 5.1).
String displayCodeOf(String code) =>
    code.length == 8 ? '${code.substring(0, 4)}-${code.substring(4)}' : code;
