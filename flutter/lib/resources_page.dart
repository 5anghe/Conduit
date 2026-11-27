import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/icons/icons.dart';
import 'package:prism_ui/prism_ui.dart';

import 'app_glyphs.dart';
import 'concord_client.dart';
import 'concord_page.dart' show formatSnapshotDate;
import 'resource_scope_widgets.dart';

// Sections, per-resource progress, and context menus follow FlClash rs.
// https://github.com/chen08209/FlClash/blob/56a9cf9f9c3aec4bde3a5b50213233904930fed2/lib/views/resources.dart
// https://github.com/chen08209/FlClash/blob/56a9cf9f9c3aec4bde3a5b50213233904930fed2/lib/views/proxies/providers.dart
class ResourcesPage extends StatefulWidget {
  const ResourcesPage({super.key, required this.client});

  final ConcordClient client;

  @override
  State<ResourcesPage> createState() => _ResourcesPageState();
}

enum _ResourceKind {
  geo('地理资源'),
  proxy('代理提供者'),
  rule('规则提供者');

  const _ResourceKind(this.label);

  final String label;

  static _ResourceKind? from(Object? value) => switch (value) {
    'geo' => geo,
    'proxy' => proxy,
    'rule' => rule,
    _ => null,
  };
}

typedef _ResourceKey = ({_ResourceKind kind, String name});

class _Resource {
  _Resource(this.kind, this.name, Map<dynamic, dynamic> data)
    : type = data['type'] as String?,
      phase = data['phase'] as String?,
      count = (data['count'] as num?)?.toInt(),
      updatedAt = (data['updatedAt'] as num?)?.toInt(),
      lastError = _nonempty(data['lastError']),
      url = _nonempty(data['url']),
      path = _nonempty(data['path']),
      format = _nonempty(data['format']),
      behavior = _nonempty(data['behavior']),
      canUpdate = data['canUpdate'] == true,
      canSideLoad = data['canSideLoad'] == true;

  final _ResourceKind kind;
  final String name;
  final String? type;
  final String? phase;
  final int? count;
  final int? updatedAt;
  final String? lastError;
  final String? url;
  final String? path;
  final String? format;
  final String? behavior;
  final bool canUpdate;
  final bool canSideLoad;

  _ResourceKey get key => (kind: kind, name: name);
  Map<String, dynamic> get args => {'kind': kind.name, 'name': name};
  bool get updating => phase == 'updating';
  bool get failed => phase == 'failed' || lastError != null;

  String? get sourceLabel => switch (type) {
    'http' => 'HTTP',
    'file' => '本地文件',
    'inline' => '内联',
    _ => null,
  };

  String? get countLabel => switch ((kind, count)) {
    (_ResourceKind.proxy, final count?) => '$count 个代理',
    (_ResourceKind.rule, final count?) => '$count 条规则',
    _ => null,
  };

  String get timestamp => switch (updatedAt) {
    final time? when time > 0 => '最近更新 ${formatSnapshotDate(time)}',
    _ => '暂无更新时间',
  };

  String get status {
    if (updating) return '更新中';
    if (failed) return '更新失败';
    return switch (phase) {
      'updated' => '已更新',
      'unchanged' => '内容未变',
      _ when updatedAt != null || count != null => '已加载',
      _ => '暂无状态',
    };
  }

  bool matches(List<String> terms) {
    final text = '$name\n${kind.label}\n${sourceLabel ?? ''}'.toLowerCase();
    return terms.every(text.contains);
  }
}

String? _nonempty(Object? value) =>
    value is String && value.trim().isNotEmpty ? value : null;

class _ResourceProfile {
  _ResourceProfile(this.identity);

  final Object identity;

  Map<String, dynamic> get args => {
    if (identity case final String id) 'profileId': id,
  };
}

class _ResourcesPageState extends State<ResourcesPage> {
  final _busy = <_ResourceKey>{};
  final _resources = <_ResourceKey, _Resource>{};
  Object? _resourceVersion;
  late _ResourceProfile _profile;
  int? _nextOffset;
  int _pageRequest = 0;
  bool _pageLoading = false;
  String? _pageError;
  bool _updatingAll = false;
  bool _searching = false;
  bool _failuresOnly = false;
  _ResourceKind? _kind;
  String _query = '';

  ConcordClient get _client => widget.client;

  Object _profileIdentity(Map<String, dynamic> state) =>
      _nonempty(state['profileId']) ?? (state['name'], state['source']);

  @override
  void initState() {
    super.initState();
    _profile = _ResourceProfile(_profileIdentity(_client.state));
    _client.addListener(_clientChanged);
    _readSnapshot();
  }

  @override
  void didUpdateWidget(covariant ResourcesPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.client == _client) return;
    oldWidget.client.removeListener(_clientChanged);
    _client.addListener(_clientChanged);
    _readSnapshot(clientChanged: true);
  }

  @override
  void dispose() {
    _client.removeListener(_clientChanged);
    super.dispose();
  }

  void _clientChanged() => setState(_readSnapshot);

  void _readSnapshot({bool clientChanged = false}) {
    final state = _client.state;
    final identity = _profileIdentity(state);
    final profileChanged = clientChanged || _profile.identity != identity;
    if (profileChanged) {
      _profile = _ResourceProfile(identity);
      _busy.clear();
      _updatingAll = false;
    }
    final version = state['resourceVersion'];
    if (profileChanged || version == null || _resourceVersion != version) {
      _resourceVersion = version;
      _nextOffset = _offset(state['resourcesNextOffset']);
      _pageRequest++;
      _pageLoading = false;
      _pageError = null;
      _resources.clear();
      _addResources(state['resources']);
    }
    if (_pageError == null) _startNextPage();
  }

  void _addResources(Object? values) {
    if (values is! List) return;
    for (final entry in values.whereType<Map>()) {
      if ((_ResourceKind.from(entry['kind']), _nonempty(entry['name'])) case (
        final kind?,
        final name?,
      )) {
        final resource = _Resource(kind, name, entry);
        _resources[resource.key] = resource;
      }
    }
  }

  static int? _offset(Object? value) =>
      value is int && value > 0 ? value : null;

  void _startNextPage() {
    final version = _resourceVersion;
    final offset = _nextOffset;
    if (!_client.ready || _pageLoading || version == null || offset == null)
      return;
    _pageLoading = true;
    unawaited(_loadNextPage(_profile, version, offset, ++_pageRequest));
  }

  Future<void> _loadNextPage(
    _ResourceProfile profile,
    Object version,
    int offset,
    int request,
  ) async {
    try {
      final response = await _client.invoke('resourcesPage', {
        ...profile.args,
        'resourceVersion': version,
        'offset': offset,
      });
      if (!mounted || request != _pageRequest) return;
      if (response is! Map ||
          response['stale'] == true ||
          response['resourceVersion'] != version ||
          (response['profileId'] != null &&
              response['profileId'] != profile.identity) ||
          response['resources'] is! List) {
        throw const FormatException('资源列表已变更，请重试');
      }
      final next = _offset(response['resourcesNextOffset']);
      if (next != null && next <= offset) {
        throw const FormatException('无法读取下一页资源');
      }
      setState(() {
        _addResources(response['resources']);
        _nextOffset = next;
        _pageLoading = false;
        _startNextPage();
      });
    } catch (error) {
      if (!mounted || request != _pageRequest) return;
      setState(() {
        _pageLoading = false;
        _pageError = _message(error);
      });
    }
  }

  void _retryPage() => setState(() {
    _pageError = null;
    _startNextPage();
  });

  void _banner(String message, BannerLevel level) =>
      BannerHost.maybeOf(context)?.show(message, level: level);

  String _message(Object error) => switch (error) {
    PlatformException(:final message?) => message,
    FormatException(:final message) => message,
    _ => error.toString(),
  };

  Future<void> _run(
    _ResourceProfile profile,
    _Resource? resource,
    Future<void> Function(ConcordClient client, Map<String, dynamic> args)
    action,
  ) async {
    final current = resource == null ? null : _resources[resource.key];
    if (!mounted ||
        profile != _profile ||
        !_client.ready ||
        _updatingAll ||
        (resource != null &&
            (current == null ||
                current.updating ||
                _busy.contains(resource.key)))) {
      return;
    }
    setState(() {
      if (resource == null) {
        _updatingAll = true;
      } else {
        _busy.add(resource.key);
      }
    });
    try {
      await action(_client, {...profile.args, ...?resource?.args});
    } catch (error) {
      if (mounted && _profile == profile) {
        final label = resource?.name;
        _banner(
          label == null ? _message(error) : '$label · ${_message(error)}',
          BannerLevel.error,
        );
      }
    } finally {
      if (mounted && _profile == profile) {
        setState(() {
          if (resource == null) {
            _updatingAll = false;
          } else {
            _busy.remove(resource.key);
          }
        });
      }
    }
  }

  Future<void> _updateAll(_ResourceProfile profile) => _run(
    profile,
    null,
    (client, args) => client.command('resourceUpdateAll', args),
  );

  Future<void> _update(_ResourceProfile profile, _Resource resource) => _run(
    profile,
    resource,
    (client, args) => client.command('resourceUpdate', args),
  );

  Future<void> _sideLoad(_ResourceProfile profile, _Resource resource) => _run(
    profile,
    resource,
    (client, args) async => await client.invoke('pickResourceFile', args),
  );

  Future<void> _copyLink(String url) async {
    try {
      await Clipboard.setData(ClipboardData(text: url));
      if (mounted) _banner('链接已复制', BannerLevel.success);
    } catch (error) {
      if (mounted) _banner(_message(error), BannerLevel.error);
    }
  }

  void _showDetails(_Resource resource) {
    showFloatingDialog<void>(
      context: context,
      child: Builder(
        builder: (dialog) => AlertDialog(
          title: resource.name,
          child: SingleChildScrollView(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              spacing: 8,
              children: [
                Text(resource.kind.label),
                if (resource.sourceLabel case final source?) Text(source),
                if (resource.format case final format?) Text('格式 $format'),
                if (resource.behavior case final behavior?)
                  Text('规则类型 $behavior'),
                if (resource.countLabel case final count?) Text(count),
                Text(resource.status),
                Text(resource.timestamp),
                if (resource.path case final path?) Text('本地路径 $path'),
                if (resource.lastError case final failure?)
                  SelectableText(
                    failure,
                    style: TextStyle(color: dialog.colorScheme.error),
                  ),
              ],
            ),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.of(dialog).pop(),
              child: const Text('关闭'),
            ),
          ],
        ),
      ),
    );
  }

  List<PopupMenuItem> _filters() => [
    PopupMenuItem(
      label: '全部类别',
      checked: _kind == null,
      section: const PopupMenuSection(title: '类别'),
      onPressed: () => setState(() => _kind = null),
    ),
    for (final kind in _ResourceKind.values)
      PopupMenuItem(
        label: kind.label,
        checked: _kind == kind,
        onPressed: () => setState(() => _kind = kind),
      ),
    PopupMenuItem(
      label: '仅显示更新失败',
      checked: _failuresOnly,
      section: const PopupMenuSection(title: '状态'),
      keepsOpen: true,
      onPressed: () => setState(() => _failuresOnly = !_failuresOnly),
    ),
  ];

  List<PopupMenuItem> _rowMenu(_ResourceProfile profile, _Resource resource) =>
      [
        if (_client.ready && !_updatingAll) ...[
          if (resource.canUpdate)
            PopupMenuItem(
              glyph: AppGlyphs.sync,
              label: '更新',
              onPressed: () => _update(profile, resource),
            ),
          if (resource.canSideLoad)
            PopupMenuItem(
              glyph: AppGlyphs.importFile,
              label: '从本地文件导入',
              onPressed: () => _sideLoad(profile, resource),
            ),
        ],
        PopupMenuItem(
          glyph: Glyphs.eye,
          label: '资源详情',
          onPressed: () => _showDetails(resource),
        ),
        if (resource.url case final url?)
          PopupMenuItem(
            glyph: Glyphs.copy,
            label: '复制链接',
            onPressed: () => _copyLink(url),
          ),
      ];

  Widget _row(_Resource resource) {
    final busy = _busy.contains(resource.key) || resource.updating;
    final menu = busy ? const <PopupMenuItem>[] : _rowMenu(_profile, resource);
    final error = resource.lastError;
    final scheme = context.colorScheme;
    return ContextMenuRegion(
      key: ValueKey(resource.key),
      menuItems: menu,
      child: DecorationListItem(
        onPressed: busy ? null : () => _showDetails(resource),
        title: Text(
          resource.name,
          maxLines: 1,
          overflow: TextOverflow.ellipsis,
        ),
        subtitle: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          spacing: 3,
          children: [
            Text(
              [
                if (resource.countLabel case final count?) count,
                if (resource.sourceLabel case final source?) source,
                busy && !resource.updating ? '处理中' : resource.status,
              ].join(' · '),
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
            ),
            Text(resource.timestamp, style: context.listCaptionStyle),
            if (error != null && !busy)
              Text(
                error,
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
                style: context.listCaptionStyle.copyWith(color: scheme.error),
              ),
          ],
        ),
        trailing: AnimatedSwitcher(
          duration: context.motionDuration(commonDuration),
          layoutBuilder: (current, previous) => Stack(
            alignment: AlignmentDirectional.centerEnd,
            children: [...previous, ?current],
          ),
          child: busy
              ? const ActivityIndicator(key: ValueKey('updating'), size: 24)
              : AppBarActionButton(
                  key: const ValueKey('actions'),
                  data: IconButtonData(
                    glyph: Glyphs.more,
                    tooltip: '${resource.name}的操作',
                    onPressed: null,
                    menuItems: () => menu,
                  ),
                ),
        ),
      ),
    );
  }

  void _closeSearch() => setState(() {
    _searching = false;
    _query = '';
  });

  @override
  Widget build(BuildContext context) {
    final profile = _profile;
    final all = _resources.values;
    final terms = _query
        .trim()
        .toLowerCase()
        .split(RegExp(r'\s+'))
        .where((term) => term.isNotEmpty)
        .toList();
    final resources = all
        .where(
          (resource) =>
              (_kind == null || resource.kind == _kind) &&
              (!_failuresOnly || resource.failed) &&
              resource.matches(terms),
        )
        .toList();
    final hasProfile = _client.state['hasProfile'] == true;
    final busy =
        _updatingAll ||
        _busy.isNotEmpty ||
        all.any((resource) => resource.updating);
    return PopGuard(
      onPop: _searching
          ? (_) {
              _closeSearch();
              return false;
            }
          : null,
      child: PrismScaffold(
        bar: ResourceScopeBar(
          title: '资源',
          loading: !_client.ready,
          searchHint: '搜索资源',
          onSearch: (query) => setState(() => _query = query),
          onCloseSearch: _searching ? _closeSearch : null,
          actions: [
            if (!_searching && all.isNotEmpty)
              AppBarActionButton(
                data: IconButtonData(
                  glyph: Glyphs.search,
                  tooltip: '搜索资源',
                  onPressed: () => setState(() => _searching = true),
                ),
              ),
            if (all.isNotEmpty)
              AppBarActionButton(
                data: IconButtonData(
                  glyph: AppGlyphs.settings,
                  tooltip: '筛选资源',
                  isSelected: _kind != null || _failuresOnly,
                  onPressed: null,
                  menuItems: _filters,
                ),
              ),
            if (!_searching && all.isNotEmpty)
              AppBarActionButton(
                data: IconButtonData(
                  glyph: AppGlyphs.sync,
                  tooltip: '更新全部资源',
                  isLoading: busy,
                  onPressed:
                      _client.ready && all.any((resource) => resource.canUpdate)
                      ? () => _updateAll(profile)
                      : null,
                ),
              ),
          ],
        ),
        body: NullStatusSwitcher(
          isLoading: (!_client.ready || _pageLoading) && resources.isEmpty,
          isEmpty: resources.isEmpty && _pageError == null,
          isSearching: terms.isNotEmpty,
          nullStatus: NullStatus(
            illustration: const ResourceScopeIllustration(AppGlyphs.resources),
            label: all.isNotEmpty
                ? '没有符合筛选条件的资源'
                : hasProfile
                ? '当前配置没有可管理的资源'
                : '导入配置后可管理资源',
          ),
          child: _resourceList(resources),
        ),
      ),
    );
  }

  Widget _resourceList(List<_Resource> resources) => Builder(
    builder: (context) => CustomScrollView(
      key: const PageStorageKey('profile-resources'),
      keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
      slivers: [
        SliverPadding(
          padding: context.listInsets.page().copyWith(
            top: context.sectionsTopPadding,
            bottom: context.bottomInset + 16,
          ),
          sliver: SliverMainAxisGroup(
            slivers: [
              for (final kind in _ResourceKind.values)
                generateSliverSection(
                  title: kind.label,
                  items: resources
                      .where((resource) => resource.kind == kind)
                      .toList(),
                  itemBuilder: _row,
                ),
              if (_pageLoading)
                const SliverToBoxAdapter(
                  child: Padding(
                    padding: EdgeInsets.all(16),
                    child: Center(child: ActivityIndicator(size: 24)),
                  ),
                ),
              if (_pageError case final error?)
                SliverToBoxAdapter(
                  child: Column(
                    children: [
                      ListFooter(text: error),
                      TonalButton(
                        label: '重试加载资源',
                        glyph: AppGlyphs.sync,
                        onPressed: _client.ready ? _retryPage : null,
                      ),
                    ],
                  ),
                ),
            ],
          ),
        ),
      ],
    ),
  );
}
