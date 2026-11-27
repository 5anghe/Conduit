import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

class ConcordClient extends ChangeNotifier {
  ConcordClient();

  static const _methods = MethodChannel('org.concord.android/commands');
  static const _events = EventChannel('org.concord.android/state');

  StreamSubscription<dynamic>? _subscription;
  Map<String, dynamic> _state = const {};
  String _binding = 'connecting';
  bool _ready = false;
  bool _disposed = false;

  Map<String, dynamic> get state => _state;
  bool get ready => _ready;
  String get binding => _binding;

  Future<void> attach() async {
    if (_disposed || _subscription != null) return;
    _subscription = _events.receiveBroadcastStream().listen(
      _receive,
      onError: (Object _) => _connectionClosed(),
      onDone: () {
        _subscription = null;
        _connectionClosed();
      },
    );
  }

  /// Completes when the VPN service finishes the command.
  Future<void> command(
    String action, [
    Map<String, dynamic> args = const {},
  ]) async {
    await invoke('command', {'action': action, 'args': args});
  }

  Future<dynamic> invoke(
    String method, [
    Map<String, dynamic> args = const {},
  ]) async {
    return _decode(await _methods.invokeMethod<dynamic>(method, args));
  }

  void _receive(dynamic event) {
    if (_disposed || event is! Map) return;
    final state = _decode(event['state']);
    if (state is! Map<String, dynamic>) return;
    _state = state;
    _ready = event['ready'] == true;
    _binding = event['binding'] as String? ?? (_ready ? 'ready' : 'connecting');
    notifyListeners();
  }

  void _connectionClosed() {
    if (_disposed) return;
    _ready = false;
    _binding = 'unavailable';
    notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    final subscription = _subscription;
    _subscription = null;
    if (subscription != null) unawaited(subscription.cancel());
    super.dispose();
  }
}

Object? _decode(Object? value) => switch (value) {
  Uint8List() => value,
  Map() => Map<String, dynamic>.unmodifiable({
    for (final entry in value.entries)
      if (entry.key is String) entry.key as String: _decode(entry.value),
  }),
  List() => List<dynamic>.unmodifiable(value.map(_decode)),
  _ => value,
};
