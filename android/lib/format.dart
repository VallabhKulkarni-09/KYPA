String _two(int n) => n.toString().padLeft(2, '0');

/// `MM:SS` until [deadlineMs], clamped at `00:00` (Req 5.3).
String formatMmSs(int deadlineMs, int nowMs) {
  final s = ((deadlineMs - nowMs) / 1000).ceil().clamp(0, 99 * 60 + 59);
  return '${_two(s ~/ 60)}:${_two(s % 60)}';
}

/// `HH:MM:SS` until [deadlineMs], clamped at `00:00:00` (Req 5.5).
String formatHhMmSs(int deadlineMs, int nowMs) {
  final s = ((deadlineMs - nowMs) / 1000).ceil().clamp(0, 99 * 3600 + 59 * 60 + 59);
  return '${_two(s ~/ 3600)}:${_two((s % 3600) ~/ 60)}:${_two(s % 60)}';
}

/// Session lifetimes offered on the Connect screen (Req 3.1, 3.2).
enum Lifetime {
  oneHour('1 hour', 3600),
  eightHours('8 hours', 28800),
  twentyFourHours('24 hours', 86400);

  const Lifetime(this.label, this.seconds);
  final String label;
  final int seconds;

  static const defaultChoice = Lifetime.eightHours;
}
