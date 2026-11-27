part of 'scope_page.dart';

enum _ScopeMode {
  all('所有应用使用 VPN', '所有应用'),
  allow('仅所选应用使用 VPN', '白名单'),
  deny('所选应用绕过 VPN', '黑名单');

  const _ScopeMode(this.label, this.shortLabel);

  final String label;
  final String shortLabel;

  static _ScopeMode? from(Object? value) => switch (value) {
    'all' => all,
    'allow' => allow,
    'deny' => deny,
    _ => null,
  };
}

class _ScopeSelection {
  const _ScopeSelection(this.followYaml, this.mode, this.packages);

  factory _ScopeSelection.from(Map<dynamic, dynamic> state) => _ScopeSelection(
    state['followYaml'] == true,
    _ScopeMode.from(state['scope']),
    _packageSet(state['packages']),
  );

  final bool followYaml;
  final _ScopeMode? mode;
  final Set<String> packages;

  bool matches(_ScopeSelection other) =>
      followYaml == other.followYaml && (followYaml || sameSnapshot(other));

  bool sameSnapshot(_ScopeSelection other) =>
      followYaml == other.followYaml &&
      mode == other.mode &&
      setEquals(packages, other.packages);

  Map<String, Object?> toJson() => {
    'followYaml': followYaml,
    'scope': mode?.name,
    'packages': packages.toList()..sort(),
  };

  static _ScopeSelection? read(Object? value) {
    if (value is! Map || value['followYaml'] is! bool) return null;
    final packages = value['packages'];
    if (packages is! List || packages.any((name) => name is! String)) {
      return null;
    }
    final scope = _ScopeSelection.from(value);
    if (scope.mode == null && (!scope.followYaml || value['scope'] != null)) {
      return null;
    }
    return scope;
  }
}

Set<String> _packageSet(Object? value) =>
    value is List ? value.whereType<String>().toSet() : <String>{};

class _ScopeDraft {
  const _ScopeDraft(this.base, this.selection, this.remembered);

  final _ScopeSelection base;
  final _ScopeSelection selection;
  final Map<_ScopeMode, Set<String>> remembered;

  String encode() => jsonEncode({
    'base': base.toJson(),
    'selection': selection.toJson(),
    'remembered': {
      for (final mode in [_ScopeMode.allow, _ScopeMode.deny])
        if (remembered[mode] case final packages?)
          mode.name: packages.toList()..sort(),
    },
  });

  static _ScopeDraft? decode(String encoded) {
    try {
      final data = jsonDecode(encoded);
      if (data is! Map) return null;
      final base = _ScopeSelection.read(data['base']);
      final selection = _ScopeSelection.read(data['selection']);
      if (base == null || selection == null || selection.matches(base)) {
        return null;
      }
      final recalled = data['remembered'];
      return _ScopeDraft(base, selection, {
        if (recalled is Map)
          for (final mode in [_ScopeMode.allow, _ScopeMode.deny])
            if (recalled[mode.name] is List)
              mode: _packageSet(recalled[mode.name]),
      });
    } on FormatException {
      return null;
    }
  }
}
