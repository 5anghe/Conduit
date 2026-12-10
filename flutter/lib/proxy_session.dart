import 'dart:async';
import 'dart:collection';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import 'concord_client.dart';

String? _text(Object? value) =>
    value is String && value.isNotEmpty ? value : null;

enum ProxyGroupKind {
  select,
  urlTest,
  fallback,
  smart,
  loadBalance,
  other;

  static ProxyGroupKind parse(String type) =>
      switch (type.toLowerCase().replaceAll(RegExp('[-_]'), '')) {
        'select' || 'selector' => select,
        'urltest' => urlTest,
        'fallback' => fallback,
        'smart' => smart,
        'loadbalance' => loadBalance,
        _ => other,
      };

  bool get canSelect => this == select || canRestoreAuto;
  bool get canRestoreAuto =>
      this == urlTest || this == fallback || this == smart;
}

class ProxyGroup {
  ProxyGroup(Map row)
    : name = row['name'] as String,
      type = row['type'] as String? ?? '',
      icon = row['icon'] as String? ?? '',
      testUrl = row['testUrl'] as String? ?? '',
      now = _text(row['now']),
      fixed = _text(row['fixed']),
      topLevel = row['topLevel'] == true {
    kind = ProxyGroupKind.parse(type);
  }

  final String name;
  final String type;
  final String icon;
  final String testUrl;
  late final ProxyGroupKind kind;
  final String? now;
  final String? fixed;
  final bool topLevel;
  final members = <ProxyMember>[];

  String? get selected => kind.canRestoreAuto ? now ?? fixed : fixed ?? now;

  String? selectionFor(String proxy) => switch (kind) {
    ProxyGroupKind.select when proxy == selected => null,
    _ when kind.canRestoreAuto && proxy == fixed => '',
    _ => proxy,
  };
}

typedef ProxyMember = ({String name, String type, String? provider});
typedef _TestTarget = ({String group, String? proxy});

enum ProxyTestStatus { running, queued }

/// Owns the transport, catalog and measurements for one foreground proxy page.
class ProxySession extends ChangeNotifier {
  ProxySession(this._client, this.epoch)
    : _token = '${DateTime.now().microsecondsSinceEpoch}-${_nextToken++}';

  static int _nextToken = 0;
  static const _pollInterval = Duration(seconds: 2);
  static const _batchSize = 32;
  static const _statePayloadLimit = 30 * 1024;
  static const _cachedGroups = 16;
  static const _cachedMembers = 256;
  static const _queuedTests = 8;

  final ConcordClient _client;
  final int epoch;
  final String _token;
  final _delays = <String, Map<String, int?>>{};
  final _analysis = <String, _GroupAnalysis>{};
  final _tests = ListQueue<({_TestTarget target, String query})>();
  Timer? _timer;
  Timer? _stateTimer;
  bool _closed = false;
  bool _visible = false;
  bool _polling = false;
  bool _pollAgain = false;
  int? _version;
  int? _testVersion;
  int? _finishedTests;
  int _catalogRevision = 0;
  int _analysisRevision = 0;
  int analysisValuesRevision = 0;
  Map<String, Set<String>> _windows = const {};
  Set<String> _analyzedGroups = const {};
  bool _readingStates = false;
  bool _refreshWindows = false;
  _TestTarget? _nativeTest;
  _TestTarget? _submittingTest;
  int _testRequestRevision = 0;

  Map<String, ProxyGroup> groups = const {};
  bool selecting = false;
  String? _submissionTestError;
  String? _nativeTestError;
  String? get testError => _submissionTestError ?? _nativeTestError;
  String? error;
  bool get loading => _version == null && error == null;
  bool get isCurrent =>
      !_closed && _client.ready && _client.state['proxyEpoch'] == epoch;

  int? delayOf(String group, String member) => _delays[group]?[member];
  Map<String, int?>? analyzedDelays(String group) => _analysis[group]?.values;

  ProxyTestStatus? testStatus(String group, [String? proxy]) {
    final target = (group: group, proxy: proxy);
    if (_nativeTest == target || _submittingTest == target) {
      return ProxyTestStatus.running;
    }
    return _tests.any((test) => test.target == target)
        ? ProxyTestStatus.queued
        : null;
  }

  Future<dynamic> _invoke(String method, Map<String, dynamic> args) =>
      _client.invoke(method, {'token': _token, ...args});

  void start() {
    _timer ??= Timer.periodic(_pollInterval, (_) => unawaited(refresh()));
    unawaited(refresh());
  }

  Future<void> refresh() async {
    if (!isCurrent) return;
    if (_polling) {
      _pollAgain = true;
      return;
    }
    _polling = true;
    try {
      if (!_visible) {
        await _invoke('proxyVisibility', {'visible': true});
        if (!isCurrent) return;
        _visible = true;
      }
      await _readPage();
      if (isCurrent) {
        _refreshWindows = true;
        _scheduleStates();
        unawaited(_startNextTest());
      }
    } on PlatformException catch (exception) {
      if (isCurrent) _setError(exception.message ?? '无法读取代理策略组');
    } on MissingPluginException {
      if (isCurrent) _setError('暂时无法读取代理策略组');
    } finally {
      _polling = false;
      if (_pollAgain && isCurrent) {
        _pollAgain = false;
        unawaited(refresh());
      }
    }
  }

  void _setError(String message) {
    if (error == message) return;
    error = message;
    notifyListeners();
  }

  Future<void> _readPage({bool restart = true}) async {
    final testRequestRevision = _testRequestRevision;
    final first = await _invoke('proxyPage', {
      'offset': 0,
      if (_version case final version?) 'version': version,
    });
    if (!isCurrent || first is! Map || first['epoch'] != epoch) return;
    final version = first['version'] as int;
    final changed = first['unchanged'] != true;
    if (changed) {
      final nextGroups = <String, ProxyGroup>{};
      final members = <String, List<ProxyMember>>{};
      Map page = first;
      while (true) {
        for (final row in page['rows'] as List) {
          if (row['group'] case final Map group) {
            final value = ProxyGroup(group);
            nextGroups[value.name] = value;
          } else if (row['member'] case final Map member) {
            final group = member['group'] as String;
            (members[group] ??= []).add((
              name: member['name'] as String,
              type: member['type'] as String? ?? '',
              provider: _text(member['provider']),
            ));
          }
        }
        final offset = page['nextOffset'] as int?;
        if (offset == null) break;
        final response = await _invoke('proxyPage', {
          'offset': offset,
          'version': version,
        });
        if (!isCurrent || response is! Map || response['epoch'] != epoch) {
          return;
        }
        if (response['reset'] == true || response['version'] != version) {
          if (restart) await _readPage(restart: false);
          return;
        }
        page = response;
      }
      for (final entry in nextGroups.entries) {
        entry.value.members.addAll(members[entry.key] ?? const []);
      }
      _updateCatalog(nextGroups);
      _version = version;
    }
    if (testRequestRevision != _testRequestRevision) {
      _pollAgain = true;
      if (changed) notifyListeners();
      return;
    }
    final testVersion = first['testVersion'] as int?;
    final nextTestError = _text(first['testError']);
    final hasUpdate =
        changed ||
        error != null ||
        testVersion != _testVersion ||
        nextTestError != _nativeTestError;
    _testVersion = testVersion;
    final finishedTests = first['finishedTests'] as int?;
    if (_finishedTests != null && finishedTests != _finishedTests) {
      // Replace each group's sort/filter snapshot after the batch settles.
      _analysisRevision++;
    }
    _finishedTests = finishedTests;
    _nativeTest = switch (first['testGroup']) {
      final String group => (group: group, proxy: _text(first['testProxy'])),
      _ => null,
    };
    _nativeTestError = nextTestError;
    error = null;
    if (hasUpdate) notifyListeners();
  }

  void _updateCatalog(Map<String, ProxyGroup> next) {
    final previous = groups;
    final changedNames = <String>{...previous.keys, ...next.keys};
    changedNames.removeWhere((name) {
      final old = previous[name];
      final group = next[name];
      return old != null &&
          group != null &&
          old.type == group.type &&
          old.testUrl == group.testUrl &&
          listEquals(old.members, group.members);
    });
    final selectionChanged = next.values.any(
      (group) => group.selected != previous[group.name]?.selected,
    );
    if (selectionChanged) _analysisRevision++;
    if (changedNames.isNotEmpty || selectionChanged) {
      // In-flight results can refer to removed members or an older nested pick.
      _catalogRevision++;
      for (final name in changedNames) {
        _delays.remove(name);
        _analysis.remove(name);
      }
      if (selectionChanged) {
        for (final values in _delays.values) {
          values.removeWhere((name, _) => next.containsKey(name));
        }
      }
      analysisValuesRevision++;
    }
    groups = next;
  }

  void watchMembers(
    Map<String, Set<String>> windows, {
    Set<String> analyze = const {},
  }) {
    if (!isCurrent) return;
    final sameWindows =
        windows.length == _windows.length &&
        windows.entries.every(
          (entry) => setEquals(entry.value, _windows[entry.key]),
        );
    if (sameWindows && setEquals(analyze, _analyzedGroups)) return;
    _windows = windows;
    _analyzedGroups = analyze;
    _analysis.removeWhere((group, analysis) {
      if (analyze.contains(group)) return false;
      analysis.clearScan();
      return analysis.values == null;
    });
    _trimCache(_analysis, analyze);
    _trimCache(_delays, windows.keys.toSet());
    _scheduleStates();
  }

  void _trimCache<T>(Map<String, T> cache, Set<String> active) {
    for (final name in cache.keys.toList()) {
      if (cache.length <= _cachedGroups) break;
      if (!active.contains(name)) cache.remove(name);
    }
  }

  void _scheduleStates([Duration delay = Duration.zero]) {
    if (!_visible || !isCurrent || _readingStates) return;
    if (_stateTimer != null) {
      if (delay != Duration.zero) return;
      _stateTimer!.cancel();
    }
    _stateTimer = Timer(delay, () {
      _stateTimer = null;
      unawaited(_readStates());
    });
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

  Future<Map<String, int?>> _loadDelays(
    String group,
    List<String> names,
  ) async {
    final response = await _invoke('proxyStates', {
      'epoch': epoch,
      'group': group,
      'names': names,
    });
    return {
      for (final name in names) name: null,
      if (response is Map && response['states'] is List)
        for (final row in response['states'] as List)
          if (row case {'name': final String name}) name: row['delay'] as int?,
    };
  }

  Future<void> _readStates() async {
    if (!isCurrent || !_visible || _readingStates) return;
    final revision = _catalogRevision;
    final windows = _windows;
    final refresh = _refreshWindows;
    _refreshWindows = false;
    _readingStates = true;
    var changed = false;
    var more = false;
    try {
      final batches = <String, Iterator<List<String>>>{
        for (final entry in windows.entries)
          entry.key: _stateBatches(
            entry.key,
            entry.value.where(
              (name) =>
                  refresh || _delays[entry.key]?.containsKey(name) != true,
            ),
          ).iterator,
      };
      // Round robin across grids, so a large window cannot starve a second group.
      while (batches.isNotEmpty && identical(windows, _windows)) {
        for (final group in batches.keys.toList()) {
          if (!isCurrent || revision != _catalogRevision) return;
          if (!identical(windows, _windows)) break;
          final iterator = batches[group]!;
          if (!iterator.moveNext()) {
            batches.remove(group);
            continue;
          }
          final delays = await _loadDelays(group, iterator.current);
          if (!isCurrent || revision != _catalogRevision) return;
          final visible = _windows[group];
          if (visible == null) continue;
          final values = _delays.remove(group) ?? {};
          _delays[group] = values;
          for (final entry in delays.entries) {
            if (!visible.contains(entry.key)) continue;
            if (values[entry.key] != entry.value) changed = true;
            values.remove(entry.key);
            values[entry.key] = entry.value;
          }
          for (final name in values.keys.toList()) {
            if (values.length <= _cachedMembers) break;
            if (!visible.contains(name)) values.remove(name);
          }
        }
      }
      if (identical(windows, _windows) &&
          _nativeTest == null &&
          _submittingTest == null) {
        // Delay sort and hide-timeout need metadata for the whole active group.
        // Read at most one batch per visible group before yielding to new windows.
        for (final name in _analyzedGroups) {
          if (!isCurrent || revision != _catalogRevision) return;
          if (!identical(windows, _windows) || _refreshWindows) break;
          final group = groups[name];
          if (group == null) continue;
          final analysis = _analysis.remove(name) ?? _GroupAnalysis();
          _analysis[name] = analysis;
          final analysisRevision = _analysisRevision;
          if (analysis.completedRevision == analysisRevision) continue;
          final batch = analysis.nextBatch(
            analysisRevision,
            () =>
                _stateBatches(name, group.members.map((member) => member.name)),
          );
          if (batch != null) {
            final delays = await _loadDelays(name, batch);
            if (!isCurrent || revision != _catalogRevision) return;
            if (!_analyzedGroups.contains(name) ||
                analysisRevision != _analysisRevision)
              continue;
            analysis.pending.addAll(delays);
            more = true;
          } else {
            analysis.finish(analysisRevision);
            analysisValuesRevision++;
            changed = true;
          }
        }
      }
    } on PlatformException {
      // Retry on the next poll. Keep the last complete analysis visible.
      for (final analysis in _analysis.values) {
        analysis.clearScan();
      }
    } on MissingPluginException {
      // Visibility or page reads report an unavailable transport.
    } finally {
      _readingStates = false;
      if (isCurrent) {
        if (changed) notifyListeners();
        if (_refreshWindows ||
            !identical(windows, _windows) ||
            revision != _catalogRevision) {
          _scheduleStates();
        } else if (more) {
          _scheduleStates(const Duration(milliseconds: 16));
        }
      }
    }
  }

  Future<void> select(String group, String proxy) async {
    if (!isCurrent || !_visible || selecting) return;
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
      if (isCurrent) {
        selecting = false;
        notifyListeners();
      }
    }
  }

  void test(String group, {String? proxy, String query = ''}) {
    if (!isCurrent || !_visible || testStatus(group, proxy) != null) return;
    if (_tests.length >= _queuedTests) {
      throw const FormatException('测速队列已满，请稍后重试');
    }
    _tests.add((target: (group: group, proxy: proxy), query: query));
    _submissionTestError = null;
    notifyListeners();
    unawaited(_startNextTest());
  }

  Future<void> _startNextTest() async {
    if (!isCurrent ||
        !_visible ||
        _nativeTest != null ||
        _submittingTest != null ||
        _tests.isEmpty)
      return;
    final test = _tests.removeFirst();
    final target = test.target;
    _submittingTest = target;
    notifyListeners();
    try {
      await _invoke('proxyTest', {
        'epoch': epoch,
        'group': target.group,
        if (target.proxy case final proxy?) 'proxy': proxy,
        if (test.query.isNotEmpty) 'query': test.query,
      });
      if (!isCurrent) return;
      _testRequestRevision++;
      _nativeTest = target;
      await refresh();
    } on PlatformException catch (exception) {
      _submissionTestError = exception.message ?? '无法启动延迟测试';
    } on MissingPluginException {
      _submissionTestError = '暂时无法启动延迟测试';
    } finally {
      _submittingTest = null;
      if (isCurrent) {
        notifyListeners();
        unawaited(_startNextTest());
      }
    }
  }

  @override
  void dispose() {
    _closed = true;
    _timer?.cancel();
    _stateTimer?.cancel();
    groups = const {};
    _delays.clear();
    _analysis.clear();
    _tests.clear();
    _windows = const {};
    _analyzedGroups = const {};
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

class _GroupAnalysis {
  Map<String, int?>? values;
  int? completedRevision;
  final pending = <String, int?>{};
  int? _pendingRevision;
  Iterator<List<String>>? _batches;

  List<String>? nextBatch(
    int revision,
    Iterable<List<String>> Function() batches,
  ) {
    if (_pendingRevision != revision || _batches == null) {
      pending.clear();
      _pendingRevision = revision;
      _batches = batches().iterator;
    }
    final iterator = _batches!;
    return iterator.moveNext() ? iterator.current : null;
  }

  void finish(int revision) {
    completedRevision = revision;
    values = Map.of(pending);
    clearScan();
  }

  void clearScan() {
    _batches = null;
    pending.clear();
  }
}
