import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'concord_client.dart';

String? _text(Object? value) =>
    value is String && value.isNotEmpty ? value : null;

enum ProxyGroupKind {
  select('手动选择'),
  urlTest('自动测速'),
  fallback('故障转移'),
  smart('智能选择'),
  loadBalance('负载均衡'),
  other('策略组');

  const ProxyGroupKind(this.label);

  final String label;

  static ProxyGroupKind parse(String type) =>
      switch (type.toLowerCase().replaceAll(RegExp('[-_]'), '')) {
        'select' || 'selector' => select,
        'urltest' => urlTest,
        'fallback' => fallback,
        'smart' => smart,
        'loadbalance' => loadBalance,
        _ => other,
      };

  bool get canSelect => this != loadBalance && this != other;
  bool get canRestoreAuto =>
      this == urlTest || this == fallback || this == smart;
}

class ProxyGroup {
  ProxyGroup(Map row)
    : name = row['name'] as String,
      kind = ProxyGroupKind.parse(row['type'] as String? ?? ''),
      now = _text(row['now']),
      fixed = _text(row['fixed']),
      topLevel = row['topLevel'] == true;

  final String name;
  final ProxyGroupKind kind;
  final String? now;
  final String? fixed;
  final bool topLevel;
  final members = <ProxyMember>[];
}

class ProxyMember {
  ProxyMember(Map row)
    : name = row['name'] as String,
      type = row['type'] as String? ?? '';

  final String name;
  final String type;
}

typedef ProxyMemberState = ({bool? udp, int? delay});

/// Owns the transport, configuration and measurements for a single visible tab.
class ProxySession extends ChangeNotifier {
  ProxySession(this._client, this.epoch)
    : _token = '${DateTime.now().microsecondsSinceEpoch}-${_nextToken++}';

  static int _nextToken = 0;
  static const _pollInterval = Duration(seconds: 2);
  static const _batchSize = 32;
  static const _statePayloadLimit = 30 * 1024;

  final ConcordClient _client;
  final int epoch;
  final String _token;
  final _states = <String, Map<String, ProxyMemberState>>{};
  Timer? _timer;
  bool _closed = false;
  bool _visible = false;
  bool _polling = false;
  bool _pollAgain = false;
  int? _version;
  int? _testVersion;
  int _stateRevision = 0;
  int stateValuesRevision = 0;
  bool _sendingTest = false;
  String? _stateGroup;
  Set<String> _visibleNames = const {};
  List<String> _sortNames = const [];
  bool _readingStates = false;
  bool _refreshStates = false;

  Map<String, ProxyGroup> groups = const {};
  bool _testing = false;
  bool get testing => _testing || _sendingTest;
  bool selecting = false;
  String? testError;
  String? error;
  bool get loading => _version == null && error == null;
  bool get _current =>
      !_closed && _client.ready && _client.state['proxyEpoch'] == epoch;

  ProxyMemberState? stateOf(String group, String member) =>
      _states[group]?[member];

  Future<dynamic> _invoke(String method, Map<String, dynamic> args) =>
      _client.invoke(method, {'token': _token, ...args});

  void start() {
    _timer ??= Timer.periodic(_pollInterval, (_) => unawaited(refresh()));
    unawaited(refresh());
  }

  Future<void> refresh() async {
    if (!_current) return;
    if (_polling) {
      _pollAgain = true;
      return;
    }
    _polling = true;
    try {
      if (!_visible) {
        await _invoke('proxyVisibility', {'visible': true});
        if (!_current) return;
        _visible = true;
      }
      await _readPage();
      if (_current) {
        _refreshStates = true;
        unawaited(_readStates());
      }
    } on PlatformException catch (exception) {
      if (_current) _setError(exception.message ?? '无法读取代理策略组');
    } on MissingPluginException {
      if (_current) _setError('暂时无法读取代理策略组');
    } finally {
      _polling = false;
      if (_pollAgain && _current) {
        _pollAgain = false;
        unawaited(refresh());
      }
    }
  }

  void _setError(String? message) {
    if (error == message) return;
    error = message;
    notifyListeners();
  }

  Future<void> _readPage({bool restart = true}) async {
    final first = await _invoke('proxyPage', {
      'offset': 0,
      if (_version case final version?) 'version': version,
    });
    if (!_current || first is! Map || first['epoch'] != epoch) return;
    if (first['reset'] == true) {
      _version = null;
      if (restart) await _readPage(restart: false);
      return;
    }
    final version = first['version'] as int;
    final testVersion = first['testVersion'] as int?;
    final isTesting = first['testing'] == true;
    final nextTestError = _text(first['testError']);
    final changed = first['unchanged'] != true;
    if (changed) {
      final groups = <String, ProxyGroup>{};
      final members = <String, List<ProxyMember>>{};
      Map page = first;
      while (true) {
        for (final row in page['rows'] as List) {
          if (row['group'] case final Map group) {
            final value = ProxyGroup(group);
            groups[value.name] = value;
          } else if (row['member'] case final Map member) {
            final group = member['group'] as String;
            (members[group] ??= []).add(ProxyMember(member));
          }
        }
        final offset = page['nextOffset'] as int?;
        if (offset == null) break;
        final response = await _invoke('proxyPage', {
          'offset': offset,
          'version': version,
        });
        if (!_current || response is! Map || response['epoch'] != epoch) {
          return;
        }
        if (response['reset'] == true || response['version'] != version) {
          if (restart) await _readPage(restart: false);
          return;
        }
        page = response;
      }
      for (final entry in groups.entries) {
        entry.value.members.addAll(members[entry.key] ?? const []);
      }
      this.groups = groups;
      _version = version;
    }
    final testChanged = testVersion != _testVersion;
    final hasUpdate =
        changed ||
        error != null ||
        _testing != isTesting ||
        testError != nextTestError ||
        testChanged;
    if (testChanged) {
      _testVersion = testVersion;
      if (!isTesting) {
        _stateRevision++;
        stateValuesRevision++;
        _states.clear();
      }
    }
    _testing = isTesting;
    testError = nextTestError;
    error = null;
    if (hasUpdate) notifyListeners();
  }

  bool get isCurrent => _current;
  void watchMembers(
    String? group,
    Set<String> visibleNames, {
    List<String> sortNames = const [],
  }) {
    if (group != _stateGroup) _stateRevision++;
    if (!setEquals(_visibleNames, visibleNames)) _refreshStates = true;
    _stateGroup = group;
    _visibleNames = visibleNames;
    _sortNames = sortNames;
    unawaited(_readStates());
  }

  Iterable<List<String>> _stateBatches(
    String group,
    Iterable<String> names,
  ) sync* {
    final capacity = _statePayloadLimit - jsonEncode(group).length;
    var batch = <String>[];
    var size = 0;
    for (final name in names) {
      final length = jsonEncode(name).length + 1;
      if (length > capacity) continue;
      if (batch.length == _batchSize || size + length > capacity) {
        yield batch;
        batch = [];
        size = 0;
      }
      batch.add(name);
      size += length;
    }
    if (batch.isNotEmpty) yield batch;
  }

  Future<void> _readStates() async {
    final group = _stateGroup;
    if (!_current || !_visible || _readingStates || group == null) return;
    final revision = _stateRevision;
    final values = _states.putIfAbsent(group, () => {});
    final visibleNames = _visibleNames;
    final sortNames = _sortNames;
    final refreshVisible = _refreshStates;
    final pending = visibleNames
        .where((name) => refreshVisible || !values.containsKey(name))
        .followedBy(
          sortNames.where(
            (name) => !visibleNames.contains(name) && !values.containsKey(name),
          ),
        );
    _refreshStates = false;
    _readingStates = true;
    var changed = false;
    try {
      for (final batch in _stateBatches(group, pending)) {
        if (!_current ||
            revision != _stateRevision ||
            !identical(sortNames, _sortNames) ||
            _refreshStates) {
          break;
        }
        final response = await _invoke('proxyStates', {
          'epoch': epoch,
          'group': group,
          'names': batch,
        });
        if (!_current || revision != _stateRevision) break;
        if (response is! Map || response['states'] is! List) continue;
        for (final row in response['states'] as List) {
          if (row case {'name': final String name}) {
            final next = (
              udp: row['udp'] as bool?,
              delay: row['delay'] as int?,
            );
            if (values[name] != next) {
              values[name] = next;
              changed = true;
            }
          }
        }
      }
    } on PlatformException {
      // The next poll retries state reads after a configuration change.
    } on MissingPluginException {
      // The page error comes from the visibility or page command.
    } finally {
      _readingStates = false;
      if (_current && changed) {
        stateValuesRevision++;
        notifyListeners();
      }
      if (_current &&
          (revision != _stateRevision ||
              !identical(sortNames, _sortNames) ||
              _refreshStates)) {
        unawaited(_readStates());
      }
    }
  }

  Future<void> select(String group, String proxy) async {
    if (!_current || !_visible || selecting) return;
    selecting = true;
    notifyListeners();
    try {
      await _invoke('proxySelect', {
        'epoch': epoch,
        'group': group,
        'proxy': proxy,
      });
      await refresh();
    } finally {
      if (_current) {
        selecting = false;
        notifyListeners();
      }
    }
  }

  Future<void> test(String group, [String? proxy]) async {
    if (!_current || !_visible || testing) return;
    _sendingTest = true;
    testError = null;
    notifyListeners();
    try {
      await _invoke('proxyTest', {
        'epoch': epoch,
        'group': group,
        if (proxy != null) 'proxy': proxy,
      });
      _testing = true;
      await refresh();
    } finally {
      _sendingTest = false;
      if (_current) notifyListeners();
    }
  }

  @override
  void dispose() {
    _closed = true;
    _timer?.cancel();
    groups = const {};
    _states.clear();
    _stateGroup = null;
    _visibleNames = const {};
    _sortNames = const [];
    unawaited(_hide());
    super.dispose();
  }

  Future<void> _hide() async {
    try {
      await _invoke('proxyVisibility', {'visible': false});
    } on PlatformException {
      // A lost service already closed the session.
    } on MissingPluginException {
      // No native session was opened.
    }
  }
}
