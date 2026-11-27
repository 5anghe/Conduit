import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/icons/icons.dart';
import 'package:prism_ui/prism_ui.dart';

import 'app_glyphs.dart';
import 'concord_client.dart';
import 'resource_scope_widgets.dart';

part 'scope_draft.dart';
part 'scope_widgets.dart';

// Page structure, selected-app pinning, and menu grouping adapted from
// FlClash rs at 56a9cf9f9c3aec4bde3a5b50213233904930fed2.
// https://github.com/chen08209/FlClash/blob/56a9cf9f9c3aec4bde3a5b50213233904930fed2/lib/views/access.dart
class ScopePage extends StatefulWidget {
  const ScopePage({super.key, required this.client});

  final ConcordClient client;

  @override
  State<ScopePage> createState() => _ScopePageState();
}

class _ScopePageState extends State<ScopePage> {
  static final _termSeparator = RegExp(r'\s+');
  static int _nextSmartRequest = 0;

  _ScopeSelection? _saved;
  _ScopeSelection? _draft;
  _ScopeSelection? _draftBase;
  String? _profile;
  String? _storedDraft;
  int _draftRead = 0;
  bool _restoringDraft = false;
  String? _appsError;
  List<_InstalledApp>? _apps;
  Set<String>? _installed;
  int _appsRequest = 0;
  int? _smartRequest;
  bool _appsLoading = false;
  bool _saving = false;
  bool _clipboardBusy = false;
  bool _leaving = false;
  bool _searching = false;
  bool _showSystem = false;
  bool _showWithoutInternet = false;
  String _query = '';
  _AppSort _sort = _AppSort.original;
  Set<String> _pinned = const {};
  final _remembered = <_ScopeMode, Set<String>>{};
  final _icons = <String, Future<Uint8List?>>{};

  ConcordClient get _client => widget.client;
  bool get _hasChanges => _draft != null && !_draft!.matches(_saved!);
  bool get _canEdit =>
      _client.ready &&
      !_saving &&
      !_restoringDraft &&
      _smartRequest == null &&
      _draft != null;
  bool get _canSelect =>
      _canEdit &&
      !_draft!.followYaml &&
      _draft!.mode != null &&
      _draft!.mode != _ScopeMode.all;

  @override
  void initState() {
    super.initState();
    _client.addListener(_clientChanged);
    _readClient();
  }

  @override
  void didUpdateWidget(covariant ScopePage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.client == _client) return;
    _cancelSmart(oldWidget.client);
    oldWidget.client.removeListener(_clientChanged);
    _client.addListener(_clientChanged);
    _appsRequest++;
    _apps = null;
    _installed = null;
    _appsError = null;
    _appsLoading = false;
    _icons.clear();
    _switchProfile(null, null);
    _readClient();
  }

  @override
  void dispose() {
    _cancelSmart(_client);
    _client.removeListener(_clientChanged);
    super.dispose();
  }

  void _clientChanged() => setState(_readClient);

  void _readClient() {
    if (!_client.ready) {
      _cancelSmart(_client);
      return;
    }
    final state = _client.state;
    final id = state['profileId'];
    final profile = state['hasProfile'] == true && id is String && id.isNotEmpty
        ? id
        : null;
    if (profile == null || _profile != profile) {
      _cancelSmart(_client);
      _switchProfile(
        profile,
        profile == null ? null : _ScopeSelection.from(state),
      );
    } else {
      final saved = _ScopeSelection.from(state);
      _saved = saved;
      final base = _draftBase;
      if (!_saving && base != null && !base.sameSnapshot(saved)) {
        final stale = _storedDraft;
        _cancelSmart(_client);
        _resetDraft();
        if (stale != null)
          unawaited(_persistDraft(_client, profile, expected: stale));
      } else if (base == null && _draft?.sameSnapshot(saved) != true) {
        _draft = saved;
        _pinned = saved.packages;
      }
    }
    if (profile != null &&
        _apps == null &&
        !_appsLoading &&
        _appsError == null) {
      unawaited(_loadApps());
    }
  }

  void _switchProfile(String? profile, _ScopeSelection? saved) {
    final read = ++_draftRead;
    _profile = profile;
    _saved = saved;
    _resetDraft();
    _restoringDraft = profile != null;
    if (profile != null) unawaited(_restoreDraft(_client, profile, read));
  }

  void _resetDraft() {
    _storedDraft = null;
    _draftBase = null;
    _draft = _saved;
    _pinned = _saved?.packages ?? const {};
    _remembered.clear();
  }

  Future<void> _restoreDraft(
    ConcordClient client,
    String profile,
    int read,
  ) async {
    try {
      final encoded = await client.invoke('readScopeDraft', {
        'profileId': profile,
      });
      if (!mounted || _draftRead != read || encoded is! String) return;
      final restored = _ScopeDraft.decode(encoded);
      if (restored == null || !restored.base.sameSnapshot(_saved!)) {
        await _persistDraft(client, profile, expected: encoded);
        return;
      }
      setState(() {
        _storedDraft = encoded;
        _draftBase = restored.base;
        _draft = restored.selection.followYaml
            ? _yamlScope()
            : restored.selection;
        _remembered.addAll(restored.remembered);
        _pinned = _draft!.packages;
      });
    } on PlatformException catch (error) {
      if (mounted && _draftRead == read)
        _banner(_message(error), level: BannerLevel.error);
    } on MissingPluginException {
      // The editor can run before an Android host is attached.
    } finally {
      if (mounted && _draftRead == read)
        setState(() => _restoringDraft = false);
    }
  }

  void _recordDraft() {
    final profile = _profile;
    if (profile == null) return;
    final previous = _storedDraft;
    if (!_hasChanges) {
      _draftBase = null;
      _storedDraft = null;
      if (previous != null)
        unawaited(_persistDraft(_client, profile, expected: previous));
      return;
    }
    final base = _draftBase ??= _saved!;
    final encoded = _ScopeDraft(base, _draft!, _remembered).encode();
    if (encoded == previous) return;
    _storedDraft = encoded;
    unawaited(_persistDraft(_client, profile, draft: encoded));
  }

  Future<bool> _persistDraft(
    ConcordClient client,
    String profile, {
    String? draft,
    String? expected,
  }) async {
    try {
      await client.invoke('writeScopeDraft', {
        'profileId': profile,
        'draft': draft,
        'expected': expected,
      });
      return true;
    } catch (error) {
      if (mounted && _client == client && _profile == profile) {
        _banner('无法保存分应用草稿', level: BannerLevel.error);
      }
      return false;
    }
  }

  bool _draftMatchesSnapshot(_ScopeSelection saved) =>
      _draft?.sameSnapshot(saved) == true;

  Future<void> _loadApps() async {
    final request = ++_appsRequest;
    _appsLoading = true;
    try {
      final response = await _client.invoke('installedApps');
      if (response is! List) throw const FormatException('无法读取 Android 应用列表');
      final apps = <String, _InstalledApp>{};
      for (final app in response.whereType<Map>()) {
        if (app['package'] case final String package when package.isNotEmpty) {
          apps[package] = _InstalledApp(package, app);
        }
      }
      if (!mounted || request != _appsRequest) return;
      setState(() {
        _apps = apps.values.toList();
        _installed = apps.keys.toSet();
        _appsError = null;
        _appsLoading = false;
      });
    } catch (error) {
      if (!mounted || request != _appsRequest) return;
      setState(() {
        _appsError = _message(error);
        _appsLoading = false;
      });
    }
  }

  Future<Uint8List?> _appIcon(String package) async {
    try {
      final value = await _client.invoke('appIcon', {'package': package});
      return value is Uint8List ? value : null;
    } catch (_) {
      return null;
    }
  }

  void _refreshApps() {
    if (!_client.ready || _appsLoading || _smartRequest != null) return;
    setState(() {
      _icons.clear();
      _appsError = null;
      unawaited(_loadApps());
    });
  }

  _ScopeSelection _yamlScope() {
    final yaml = _client.state['yamlScope'];
    if (yaml is Map) {
      return _ScopeSelection(
        true,
        _ScopeMode.from(yaml['scope']),
        _packageSet(yaml['packages']),
      );
    }
    final saved = _saved!;
    return saved.followYaml ? saved : const _ScopeSelection(true, null, {});
  }

  void _chooseMode(_ScopeMode? mode) {
    final draft = _draft!;
    if (draft.mode case final mode? when mode != _ScopeMode.all) {
      _remembered[mode] = draft.packages;
    }
    setState(() {
      _draft = mode == null
          ? _yamlScope()
          : _ScopeSelection(false, mode, _remembered[mode] ?? const {});
      _pinned = _draft!.packages;
    });
    _recordDraft();
  }

  void _setPackages(Iterable<String> names, {required bool checked}) {
    final draft = _draft!;
    final packages = {...draft.packages};
    if (checked) {
      packages.addAll(names);
    } else {
      packages.removeAll(names);
    }
    setState(() => _draft = _ScopeSelection(false, draft.mode, packages));
    _recordDraft();
  }

  String _message(Object error) => switch (error) {
    PlatformException(:final message?) => message,
    FormatException(:final message) => message,
    _ => error.toString(),
  };

  void _banner(String text, {BannerLevel level = BannerLevel.success}) =>
      BannerHost.maybeOf(context)?.show(text, level: level);

  bool _validForSave(_ScopeSelection draft) {
    if (draft.followYaml) return true;
    if (draft.mode != _ScopeMode.allow) return draft.mode != null;
    if (draft.packages.isEmpty) return false;
    final installed = _installed;
    return installed == null || draft.packages.any(installed.contains);
  }

  Future<bool> _save() async {
    final draft = _draft;
    if (!_canEdit || draft == null || !_validForSave(draft)) return false;
    final profile = _profile!;
    final client = _client;
    final read = _draftRead;
    final stored = _storedDraft;
    final baseline = _saved!;
    var committed = false;
    setState(() => _saving = true);
    try {
      await client.command('scope', {
        'profileId': profile,
        if (draft.followYaml)
          'followYaml': true
        else ...{
          'scope': draft.mode!.name,
          'packages': draft.packages.toList()..sort(),
        },
      });
      committed = true;
      if (stored != null)
        await _persistDraft(client, profile, expected: stored);
      if (!mounted || _draftRead != read) return false;
      setState(() {
        if (_saved!.sameSnapshot(baseline)) _saved = draft;
        _resetDraft();
      });
      _banner('已保存分应用设置');
      return true;
    } catch (error) {
      if (mounted && _client == client && _profile == profile) {
        _banner(_message(error), level: BannerLevel.error);
      }
      return false;
    } finally {
      if (mounted) {
        setState(() {
          _saving = false;
          if (!committed) _readClient();
        });
      }
    }
  }

  Future<bool> _confirmLeave() async {
    if (_saving || _leaving) return false;
    if (_smartRequest != null) setState(() => _cancelSmart(_client));
    if (_searching) {
      _closeSearch();
      return false;
    }
    if (!_hasChanges) return true;
    _leaving = true;
    final profile = _profile!;
    final read = _draftRead;
    try {
      final answer = await showFloatingDialog<String>(
        context: context,
        child: Builder(
          builder: (dialog) => AlertDialog(
            title: '保存分应用设置？',
            actions: [
              TextButton(
                onPressed: () => Navigator.of(dialog).pop(),
                child: const Text('取消'),
              ),
              TextButton(
                onPressed: () => Navigator.of(dialog).pop('discard'),
                child: const Text('放弃'),
              ),
              ListenableBuilder(
                listenable: _client,
                builder: (_, _) => TextButton(
                  onPressed:
                      _draftRead != read || !_canEdit || !_validForSave(_draft!)
                      ? null
                      : () => Navigator.of(dialog).pop('save'),
                  child: const Text('保存'),
                ),
              ),
            ],
          ),
        ),
      );
      if (!mounted || _draftRead != read) return false;
      if (answer == 'discard') {
        final stored = _storedDraft;
        if (stored != null &&
            !await _persistDraft(_client, profile, expected: stored)) {
          return false;
        }
        if (!mounted || _draftRead != read) return false;
        setState(_resetDraft);
        return true;
      }
      return answer == 'save' && await _save();
    } finally {
      _leaving = false;
    }
  }

  Future<void> _copy({required bool includeMode}) async {
    final draft = _draft;
    final client = _client;
    final profile = _profile;
    if (draft == null ||
        draft.packages.isEmpty ||
        draft.mode == null ||
        _clipboardBusy) {
      return;
    }
    setState(() => _clipboardBusy = true);
    try {
      await client.invoke('copyScope', {
        'scope': draft.mode!.name,
        'packages': draft.packages.toList()..sort(),
        'withMode': includeMode,
      });
      if (mounted && _client == client && _profile == profile) _banner('名单已复制');
    } catch (error) {
      if (mounted && _client == client && _profile == profile) {
        _banner(_message(error), level: BannerLevel.error);
      }
    } finally {
      if (mounted) setState(() => _clipboardBusy = false);
    }
  }

  Future<void> _import() async {
    if (!_canEdit || _clipboardBusy) return;
    final client = _client;
    final profile = _profile;
    final read = _draftRead;
    final before = _draft!;
    final current = before.mode;
    final fallback = current == _ScopeMode.allow
        ? _ScopeMode.allow
        : _ScopeMode.deny;
    setState(() => _clipboardBusy = true);
    try {
      final response = await client.invoke('previewScopeClipboard', {
        'scope': fallback.name,
      });
      if (!mounted || _draftRead != read || !_draftMatchesSnapshot(before))
        return;
      if (response is! Map) throw const FormatException('剪贴板中没有有效包名');
      final packages = _packageSet(response['packages']);
      final installed = _installed;
      final missing = response['uninstalled'] is List
          ? _packageSet(response['uninstalled'])
          : installed == null
          ? null
          : packages.difference(installed);
      final mode = _ScopeMode.from(response['scope']);
      final explicitMode =
          response['hasExplicitMode'] == true ||
          (response['hasExplicitMode'] == null &&
              mode != null &&
              mode != fallback);
      if (explicitMode && mode == null) {
        throw const FormatException('剪贴板中没有有效的分应用名单模式');
      }
      if (!explicitMode && packages.isEmpty) {
        throw const FormatException('剪贴板中没有有效包名');
      }
      final selected = await showFloatingDialog<_ScopeMode>(
        context: context,
        child: _ScopeImportDialog(
          packages: packages,
          missing: missing,
          ignored: _packageSet(response['ignored']),
          canApply: !explicitMode || response['canApply'] != false,
          fixedMode: explicitMode,
          mode: explicitMode
              ? mode
              : current == _ScopeMode.all
              ? null
              : current,
        ),
      );
      if (!mounted ||
          _draftRead != read ||
          !_draftMatchesSnapshot(before) ||
          selected == null) {
        return;
      }
      setState(() {
        _draft = _ScopeSelection(false, selected, packages);
        _remembered[selected] = packages;
        _pinned = packages;
      });
      _recordDraft();
    } catch (error) {
      if (mounted && _client == client && _profile == profile) {
        _banner(_message(error), level: BannerLevel.error);
      }
    } finally {
      if (mounted) setState(() => _clipboardBusy = false);
    }
  }

  Future<void> _smartSelect(Set<String> visible) async {
    if (!mounted ||
        !_canSelect ||
        _appsLoading ||
        _clipboardBusy ||
        visible.isEmpty) {
      return;
    }
    final route = ModalRoute.of(context);
    if (route?.isCurrent == false) return;
    final draft = _draft!;
    final client = _client;
    final profile = _profile;
    final request = ++_nextSmartRequest;
    bool canApply() =>
        mounted &&
        _smartRequest == request &&
        _client == client &&
        client.ready &&
        _profile == profile &&
        _draftMatchesSnapshot(draft) &&
        route?.isCurrent != false;

    setState(() => _smartRequest = request);
    try {
      final response = await client.invoke('smartScopePackages', {
        'request': request,
        'packages': visible.toList(),
      });
      if (!canApply()) return;
      if (response is! Map ||
          response.entries.any(
            (entry) => !visible.contains(entry.key) || entry.value is! bool,
          )) {
        throw const FormatException('无法读取智能选择结果');
      }
      final classified = response.cast<String, bool>();
      if (classified.isEmpty) return;

      setState(() {
        for (final mode in [_ScopeMode.allow, _ScopeMode.deny]) {
          final previous = mode == draft.mode
              ? draft.packages
              : _remembered[mode] ?? const <String>{};
          _remembered[mode] = {
            ...previous.where((name) => !classified.containsKey(name)),
            for (final entry in classified.entries)
              if (entry.value == (mode == _ScopeMode.deny)) entry.key,
          };
        }
        _draft = _ScopeSelection(false, draft.mode, _remembered[draft.mode]!);
      });
      _recordDraft();
    } catch (error) {
      if (!canApply() ||
          (error is PlatformException && error.code == 'cancelled')) {
        return;
      }
      _banner(
        error is MissingPluginException ? '当前版本暂不支持智能选择' : _message(error),
        level: BannerLevel.error,
      );
    } finally {
      if (mounted && _smartRequest == request) {
        setState(() => _smartRequest = null);
      }
    }
  }

  void _cancelSmart(ConcordClient client) {
    final request = _smartRequest;
    if (request == null) return;
    _smartRequest = null;
    unawaited(
      client
          .invoke('smartScopePackages', {'request': request, 'cancel': true})
          .then<void>((_) {}, onError: (Object _) {}),
    );
  }

  List<PopupMenuItem> _menu(Set<String> visible) {
    final smart = PopupMenuItem(
      label: '智能选择',
      onPressed:
          _canSelect && !_appsLoading && !_clipboardBusy && visible.isNotEmpty
          ? () => _smartSelect(visible)
          : null,
    );
    if (_searching) return [smart];
    final draft = _draft!;
    final canCopy = !_clipboardBusy && draft.packages.isNotEmpty;
    final apps = _apps ?? const <_InstalledApp>[];
    return [
      PopupMenuItem(
        label: '跟随配置 YAML',
        checked: draft.followYaml,
        section: const PopupMenuSection(title: '分应用范围'),
        onPressed: () => _chooseMode(null),
      ),
      for (final mode in _ScopeMode.values)
        PopupMenuItem(
          label: mode.label,
          checked: !draft.followYaml && draft.mode == mode,
          onPressed: () => _chooseMode(mode),
        ),
      PopupMenuItem(
        label: '显示设置',
        subtitle: _sort.label,
        glyph: AppGlyphs.settings,
        section: const PopupMenuSection(),
        subItems: [
          for (final sort in _AppSort.values)
            if (sort != _AppSort.recent ||
                apps.any((app) => app.installedAt != null))
              PopupMenuItem(
                label: sort.label,
                checked: _sort == sort,
                section: sort == _AppSort.original
                    ? const PopupMenuSection(title: '排序')
                    : null,
                onPressed: () => setState(() => _sort = sort),
              ),
          PopupMenuItem(
            label: '显示系统应用',
            checked: _showSystem,
            keepsOpen: true,
            section: const PopupMenuSection(title: '应用来源'),
            onPressed: () => setState(() => _showSystem = !_showSystem),
          ),
          if (apps.any((app) => app.hasInternet != null))
            PopupMenuItem(
              label: '显示无网络权限的应用',
              checked: _showWithoutInternet,
              keepsOpen: true,
              onPressed: () =>
                  setState(() => _showWithoutInternet = !_showWithoutInternet),
            ),
        ],
      ),
      PopupMenuItem(
        label: '名单操作',
        glyph: AppGlyphs.appsList,
        subItems: [
          smart,
          if (!_clipboardBusy)
            PopupMenuItem(
              label: '从剪贴板导入',
              glyph: Glyphs.paste,
              onPressed: _import,
            ),
          if (canCopy) ...[
            PopupMenuItem(
              label: '复制包名名单',
              glyph: Glyphs.copy,
              onPressed: () => _copy(includeMode: false),
            ),
            PopupMenuItem(
              label: '复制带模式的名单',
              glyph: Glyphs.copy,
              onPressed: () => _copy(includeMode: true),
            ),
          ],
          if (!_appsLoading)
            PopupMenuItem(
              label: '刷新应用列表',
              glyph: AppGlyphs.sync,
              onPressed: _refreshApps,
            ),
        ],
      ),
    ];
  }

  List<_InstalledApp> _visibleApps(List<String> terms) {
    final apps = [
      for (final app in _apps ?? const <_InstalledApp>[])
        if ((_showSystem || !app.isSystem) &&
            (_showWithoutInternet || app.hasInternet != false) &&
            terms.every(app.searchable.contains))
          app,
    ];
    if (_sort != _AppSort.original) {
      apps.sort((a, b) {
        if (_sort == _AppSort.recent) {
          final newest = (b.installedAt ?? 0).compareTo(a.installedAt ?? 0);
          if (newest != 0) return newest;
        }
        final byName = a.name.toLowerCase().compareTo(b.name.toLowerCase());
        return byName == 0 ? a.package.compareTo(b.package) : byName;
      });
    }
    return [
      ...apps.where((app) => _pinned.contains(app.package)),
      ...apps.where((app) => !_pinned.contains(app.package)),
    ];
  }

  void _closeSearch() => setState(() {
    _cancelSmart(_client);
    _searching = false;
    _query = '';
    _pinned = _draft?.packages ?? const {};
  });

  @override
  Widget build(BuildContext context) {
    final draft = _draft;
    final terms = _query
        .toLowerCase()
        .split(_termSeparator)
        .where((term) => term.isNotEmpty)
        .toList();
    final apps = _visibleApps(terms);
    final visible = apps.map((app) => app.package).toSet();
    final selected = draft?.packages ?? const <String>{};
    final installed = _installed;
    final missing =
        installed == null || (draft?.followYaml == true && draft?.mode == null)
        ? const <String>[]
        : (selected
              .difference(installed)
              .where((name) => terms.every(name.toLowerCase().contains))
              .toList()
            ..sort());
    final all = visible.isNotEmpty && selected.containsAll(visible);
    final actions = [
      if (_canSelect)
        AppBarActionButton(
          data: IconButtonData(
            glyph: Glyphs.selectAll,
            tooltip: all ? '取消选择可见应用' : '选择全部可见应用',
            isSelected: all,
            onPressed: visible.isEmpty
                ? null
                : () => _setPackages(visible, checked: !all),
          ),
        ),
      if (_smartRequest != null)
        AppBarActionButton(
          data: IconButtonData(
            glyph: Glyphs.close,
            tooltip: '取消智能选择',
            onPressed: () => setState(() => _cancelSmart(_client)),
          ),
        ),
      if (_searching && _canSelect)
        AppBarActionButton(
          data: IconButtonData(
            glyph: Glyphs.more,
            tooltip: '分应用选项',
            onPressed: null,
            menuItems: () => _menu(visible),
          ),
        ),
      if (!_searching && draft != null) ...[
        AppBarActionButton(
          data: IconButtonData(
            glyph: Glyphs.search,
            tooltip: '搜索应用',
            onPressed: () => setState(() => _searching = true),
          ),
        ),
        if (_canEdit)
          AppBarActionButton(
            data: IconButtonData(
              glyph: Glyphs.more,
              tooltip: '分应用选项',
              onPressed: null,
              menuItems: () => _menu(visible),
            ),
          ),
        if (_hasChanges || _saving)
          AppBarActionButton(
            data: IconButtonData(
              glyph: Glyphs.check,
              tooltip: '保存分应用设置',
              isLoading: _saving,
              onPressed: _canEdit && _validForSave(draft) ? _save : null,
            ),
          ),
      ],
    ];
    return PopGuard(
      onPop: _hasChanges || _searching || _saving || _smartRequest != null
          ? (_) => _confirmLeave()
          : null,
      child: PrismScaffold(
        bar: ResourceScopeBar(
          title: '分应用代理',
          loading: _saving || _appsLoading || _smartRequest != null,
          actions: actions,
          searchHint: '搜索应用名称或包名',
          onCloseSearch: _searching ? _closeSearch : null,
          onSearch: (query) => setState(() {
            _cancelSmart(_client);
            _query = query;
            _pinned = selected;
          }),
        ),
        body: draft == null
            ? NullStatusSwitcher(
                isLoading: !_client.ready,
                isEmpty: _client.ready,
                nullStatus: const NullStatus(
                  label: '导入配置后可设置分应用代理',
                  illustration: ResourceScopeIllustration(AppGlyphs.appsList),
                ),
                child: const SizedBox.shrink(),
              )
            : FloatingFootBar(
                bar: _status(draft, installed),
                body: _appList(apps, missing, selected, _canSelect),
              ),
      ),
    );
  }

  Widget _status(_ScopeSelection draft, Set<String>? installed) {
    final invalid = _hasChanges && !_validForSave(draft);
    final count = installed == null
        ? null
        : draft.packages.intersection(installed).length;
    final description = invalid
        ? '请选择至少一个已安装的应用'
        : draft.followYaml
        ? '跟随配置 YAML'
        : draft.mode?.label ?? '请选择分应用范围';
    final scheme = context.colorScheme;
    return Padding(
      padding: const EdgeInsetsDirectional.fromSTEB(16, 6, 10, 6),
      child: Row(
        spacing: 10,
        children: [
          GlyphIcon(
            invalid ? AppGlyphs.warning : AppGlyphs.appsList,
            size: 20,
            color: invalid ? scheme.error : scheme.onSurfaceVariant,
          ),
          Expanded(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  description,
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                  style: AppTextStyle.footnote.of(context),
                ),
                if (draft.followYaml && draft.mode != null)
                  Text(
                    draft.mode!.label,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: context.listCaptionStyle,
                  ),
              ],
            ),
          ),
          if (_canEdit && (draft.followYaml || draft.mode == _ScopeMode.all))
            TonalButton(
              size: TonalButtonSize.compact,
              label: draft.followYaml ? '覆盖' : '选择应用',
              onPressed: () => _chooseMode(
                draft.mode == _ScopeMode.deny
                    ? _ScopeMode.deny
                    : _ScopeMode.allow,
              ),
            )
          else if (count != null &&
              draft.mode != _ScopeMode.all &&
              draft.mode != null)
            TonalChip(
              label: '已选 $count',
              color: scheme.primary.opacity15,
              foregroundColor: scheme.primary,
            ),
        ],
      ),
    );
  }

  Widget _appList(
    List<_InstalledApp> apps,
    List<String> missing,
    Set<String> selected,
    bool editable,
  ) {
    final error = _appsError;
    return NullStatusSwitcher(
      isLoading: _apps == null && _appsLoading,
      isEmpty: apps.isEmpty && missing.isEmpty,
      isSearching: _searching && _query.trim().isNotEmpty && error == null,
      nullStatus: NullStatus(
        label: error ?? '没有可显示的应用',
        illustration: ResourceScopeIllustration(
          error == null ? AppGlyphs.appsList : AppGlyphs.warning,
          isError: error != null,
        ),
        action: error == null
            ? null
            : TonalButton(
                label: '重试',
                glyph: AppGlyphs.sync,
                onPressed: _refreshApps,
              ),
      ),
      child: Builder(
        builder: (context) => CustomScrollView(
          key: const PageStorageKey('scope-apps'),
          keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
          slivers: [
            SliverPadding(
              padding: context.listInsets.page().copyWith(
                top: context.contentTopPadding,
                bottom: context.bottomInset + 16,
              ),
              sliver: SliverMainAxisGroup(
                slivers: [
                  if (error != null)
                    SliverToBoxAdapter(child: ListFooter(text: error)),
                  generateSliverSection(
                    atTop: true,
                    items: apps,
                    itemBuilder: (app) => _appRow(
                      app.package,
                      app.name,
                      selected,
                      editable,
                      app: app,
                    ),
                  ),
                  generateSliverSection(
                    title: '未安装的名单应用',
                    items: missing,
                    itemBuilder: (package) =>
                        _appRow(package, package, selected, editable),
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _appRow(
    String package,
    String name,
    Set<String> selected,
    bool editable, {
    _InstalledApp? app,
  }) => _AppRow(
    key: ValueKey(package),
    name: name,
    subtitle: app == null ? '未安装' : package,
    checked: selected.contains(package),
    icon: app == null
        ? null
        : _icons.putIfAbsent(package, () => _appIcon(package)),
    onChanged: editable
        ? (value) => _setPackages([package], checked: value == true)
        : null,
  );
}
