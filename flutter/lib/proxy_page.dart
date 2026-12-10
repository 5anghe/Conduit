import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/icons/icons.dart';
import 'package:prism_ui/prism_ui.dart';

import 'app_glyphs.dart';
import 'concord_client.dart';
import 'concord_page.dart';
import 'proxy_session.dart';
import 'resource_scope_widgets.dart';

class ProxyPage extends StatefulWidget {
  const ProxyPage({super.key, required this.client, required this.active});

  final ConcordClient client;
  final bool active;

  @override
  State<ProxyPage> createState() => ProxyPageState();
}

class ProxyPageState extends State<ProxyPage> {
  late final AppLifecycleListener _lifecycle;
  bool _foreground = false;
  bool _routeVisible = false;
  bool _listening = false;
  ProxySession? _session;

  bool handleBack() {
    final session = _session;
    if (session == null) return false;
    return GlobalObjectKey<_ProxyBrowserState>(session).currentState
            ?.handleBack() ??
        false;
  }

  @override
  void initState() {
    super.initState();
    final lifecycle = WidgetsBinding.instance.lifecycleState;
    _foreground = lifecycle == null || lifecycle == AppLifecycleState.resumed;
    _lifecycle = AppLifecycleListener(
      onStateChange: (state) => setState(() {
        _foreground = state == AppLifecycleState.resumed;
        _syncVisibility();
      }),
    );
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _routeVisible = ModalRoute.isCurrentOf(context) ?? true;
    _syncVisibility();
  }

  @override
  void didUpdateWidget(ProxyPage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.client != widget.client) _close(oldWidget.client);
    _syncVisibility();
  }

  void _syncVisibility() {
    if (!widget.active || !_foreground || !_routeVisible) {
      _close(widget.client);
      return;
    }
    if (!_listening) {
      widget.client.addListener(_clientChanged);
      _listening = true;
    }
    _syncSession();
  }

  void _clientChanged() => setState(_syncSession);

  void _syncSession() {
    final client = widget.client;
    final epoch = client.ready ? client.state['proxyEpoch'] : null;
    if (_session?.epoch == epoch) return;
    _session?.dispose();
    _session = epoch is int ? ProxySession(client, epoch) : null;
    _session?.start();
  }

  void _close(ConcordClient client) {
    if (_listening) {
      client.removeListener(_clientChanged);
      _listening = false;
    }
    _session?.dispose();
    _session = null;
  }

  @override
  void dispose() {
    _lifecycle.dispose();
    _close(widget.client);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    if (_session case final session?) {
      // A distinct key also clears the view when two epochs arrive in one frame.
      return _ProxyBrowser(
        key: GlobalObjectKey<_ProxyBrowserState>(session),
        session: session,
      );
    }
    if (!_listening) return const SizedBox.shrink();
    final client = widget.client;
    final message = switch (client.state) {
      _ when !client.ready => '暂未连接服务',
      {'mode': 'direct', 'running': true} => '直连模式不使用代理策略组',
      {'running': true} => '当前运行配置暂未提供代理策略组',
      _ => '连接 VPN 后可管理代理策略组',
    };
    return PrismScaffold(
      bar: const ResourceScopeBar(title: '代理', loading: false, actions: []),
      body: Center(child: _ProxyMessage(message)),
    );
  }
}

enum _ProxySort {
  config('配置顺序'),
  name('名称'),
  delay('延迟');

  const _ProxySort(this.label);

  final String label;
}

class _ProxyBrowser extends StatefulWidget {
  const _ProxyBrowser({super.key, required this.session});

  final ProxySession session;

  @override
  State<_ProxyBrowser> createState() => _ProxyBrowserState();
}

class _ProxyBrowserState extends State<_ProxyBrowser> {
  final _trail = <String>[];

  bool handleBack() {
    if (_trail.isEmpty) return false;
    if (_groupView.currentState?.closeControls() == true) return true;
    setState(_trail.removeLast);
    return true;
  }

  final _groupView = GlobalKey<_ProxyGroupViewState>();
  Map<String, ProxyGroup>? _groupMap;
  List<ProxyGroup> _topGroups = const [];

  void _open(String group) => setState(() => _trail.add(group));

  @override
  Widget build(BuildContext context) {
    final session = widget.session;
    return ListenableBuilder(
      listenable: session,
      builder: (context, _) {
        final groups = session.groups;
        if (!identical(groups, _groupMap)) {
          _groupMap = groups;
          _topGroups = groups.values.where((group) => group.topLevel).toList();
          final removed = _trail.indexWhere(
            (name) => !groups.containsKey(name),
          );
          if (removed >= 0) _trail.removeRange(removed, _trail.length);
        }
        if (_trail.lastOrNull case final current?) {
          return _ProxyGroupView(
            key: _groupView,
            session: session,
            group: groups[current]!,
            trail: _trail,
            onOpen: _open,
            onBack: handleBack,
          );
        }
        return PrismScaffold(
          bar: ResourceScopeBar(
            title: '代理',
            loading: session.loading,
            actions: [],
          ),
          body: _topGroups.isEmpty
              ? Center(
                  child: _ProxyMessage(
                    session.error ??
                        (session.loading ? '正在读取代理策略组…' : '当前模式没有可用的代理策略组'),
                    onRetry: session.error == null ? null : session.refresh,
                  ),
                )
              : _groupList(),
        );
      },
    );
  }

  Widget _groupList() => Builder(
    builder: (context) => ListView.builder(
      padding: _listPadding(context).copyWith(top: context.sectionsTopPadding),
      itemCount: _topGroups.length,
      itemBuilder: (context, index) {
        final group = _topGroups[index];
        return Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 560),
            child: Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: ActionCard(
                glyph: AppGlyphs.proxies,
                title: group.name,
                subtitle: [group.kind.label, ?group.now].join(' · '),
                onPressed: () => _open(group.name),
                opensPage: true,
              ),
            ),
          ),
        );
      },
    ),
  );
}

class _ProxyGroupView extends StatefulWidget {
  const _ProxyGroupView({
    super.key,
    required this.session,
    required this.group,
    required this.trail,
    required this.onOpen,
    required this.onBack,
  });

  final ProxySession session;
  final ProxyGroup group;
  final List<String> trail;
  final ValueChanged<String> onOpen;
  final VoidCallback onBack;

  @override
  State<_ProxyGroupView> createState() => _ProxyGroupViewState();
}

class _ProxyGroupViewState extends State<_ProxyGroupView> {
  final _scroll = ScrollController(keepScrollOffset: false);
  final _nameKeys = <String, String>{};
  _ProxySort _sort = _ProxySort.config;
  String _query = '';
  bool _searching = false;
  bool _choosingSort = false;
  bool _measureQueued = false;
  bool _resetScroll = false;
  bool _locate = false;
  double _itemExtent = 76;
  List<ProxyMember> _rows = const [];
  List<String> _sortNames = const [];
  ProxyGroup? _projectedGroup;
  String? _projectedQuery;
  _ProxySort? _projectedSort;
  int? _projectedStateRevision;

  ProxySession get _session => widget.session;
  ProxyGroup get _group => widget.group;

  @override
  void initState() {
    super.initState();
    _scroll.addListener(_watchVisibleRows);
  }

  @override
  void didUpdateWidget(_ProxyGroupView oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (_group.name != oldWidget.group.name) {
      _searching = false;
      _choosingSort = false;
      _query = '';
      _locate = false;
      _resetScroll = true;
      _nameKeys.clear();
      _session.watchMembers(null, const {});
    }
  }

  @override
  void dispose() {
    _session.watchMembers(null, const {});
    _scroll.dispose();
    super.dispose();
  }

  bool closeControls() {
    if (_choosingSort) {
      setState(() => _choosingSort = false);
      return true;
    }
    return closeSearch();
  }

  bool closeSearch() {
    if (!_searching) return false;
    setState(() {
      _searching = false;
      _query = '';
      _resetScroll = true;
    });
    return true;
  }

  void _setSort(_ProxySort sort) {
    setState(() {
      _choosingSort = false;
      if (_sort != sort) _resetScroll = true;
      _sort = sort;
    });
  }

  void _currentNode() {
    final current = _group.now;
    if (current == null) return;
    FocusManager.instance.primaryFocus?.unfocus();
    setState(() {
      if (!_rows.any((row) => row.name == current)) {
        _searching = false;
        _query = '';
      }
      _locate = true;
    });
  }

  void _projectRows() {
    final groupChanged = !identical(_projectedGroup, _group);
    final sortingChanged = _sort != _projectedSort;
    final revision = _session.stateValuesRevision;
    if (!groupChanged &&
        !sortingChanged &&
        _query == _projectedQuery &&
        (_sort != _ProxySort.delay || revision == _projectedStateRevision)) {
      return;
    }
    if (groupChanged || sortingChanged) {
      _sortNames = _sort == _ProxySort.delay
          ? _group.members.map((member) => member.name).toList(growable: false)
          : const [];
      if (groupChanged) _nameKeys.clear();
    }
    _projectedGroup = _group;
    _projectedQuery = _query;
    _projectedSort = _sort;
    _projectedStateRevision = revision;
    final query = _query.trim().toLowerCase();
    if (_sort == _ProxySort.config && query.isEmpty) {
      _rows = _group.members;
      return;
    }
    final rows = _group.members.indexed.where((entry) {
      final name = entry.$2.name;
      return query.isEmpty ||
          _nameKeys.putIfAbsent(name, name.toLowerCase).contains(query);
    }).toList();
    if (_sort != _ProxySort.config) {
      rows.sort((left, right) {
        final leftName = left.$2.name;
        final rightName = right.$2.name;
        final result = switch (_sort) {
          _ProxySort.name =>
            _nameKeys
                .putIfAbsent(leftName, leftName.toLowerCase)
                .compareTo(
                  _nameKeys.putIfAbsent(rightName, rightName.toLowerCase),
                ),
          _ProxySort.delay => _compareDelay(
            _session.stateOf(_group.name, leftName)?.delay,
            _session.stateOf(_group.name, rightName)?.delay,
          ),
          _ProxySort.config => 0,
        };
        return result == 0 ? left.$1.compareTo(right.$1) : result;
      });
    }
    _rows = [for (final row in rows) row.$2];
  }

  int _compareDelay(int? left, int? right) {
    int rank(int? delay) => switch (delay) {
      null => 1,
      > 0 => 0,
      _ => 2,
    };
    final order = rank(left).compareTo(rank(right));
    return order != 0 || left == null || right == null || left <= 0
        ? order
        : left.compareTo(right);
  }

  void _watchVisibleRows() {
    final total = _rows.length;
    if (!_scroll.hasClients || total == 0) {
      _session.watchMembers(_group.name, const {}, sortNames: _sortNames);
      return;
    }
    final position = _scroll.position;
    if (!position.hasContentDimensions) return;
    final first = math.max(0, (position.pixels / _itemExtent).floor());
    final end = math.min(
      total,
      ((position.pixels + position.viewportDimension) / _itemExtent).ceil(),
    );
    _session.watchMembers(_group.name, {
      for (var index = first; index < end; index++) _rows[index].name,
    }, sortNames: _sortNames);
  }

  void _afterLayout() {
    if (_measureQueued) return;
    _measureQueued = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _measureQueued = false;
      if (!mounted) return;
      if (_scroll.hasClients) {
        final position = _scroll.position;
        if (_resetScroll) position.jumpTo(0);
        if (_locate) {
          final index = _rows.indexWhere((member) => member.name == _group.now);
          if (index >= 0) {
            final center = (position.viewportDimension - _itemExtent) / 2;
            final offset = index * _itemExtent - center;
            position.jumpTo(offset.clamp(0.0, position.maxScrollExtent));
          }
        }
      }
      _resetScroll = false;
      _locate = false;
      _watchVisibleRows();
    });
  }

  Future<void> _run(Future<void> Function() action, String error) async {
    final group = _group.name;
    try {
      await action();
    } on PlatformException catch (exception) {
      if (mounted && _session.isCurrent && _group.name == group) {
        showActionError(context, exception.message ?? error);
      }
    } on MissingPluginException {
      if (mounted && _session.isCurrent && _group.name == group)
        showActionError(context, error);
    }
  }

  void _select(String member) =>
      unawaited(_run(() => _session.select(_group.name, member), '无法切换代理节点'));

  void _test([String? member]) =>
      unawaited(_run(() => _session.test(_group.name, member), '无法启动延迟测试'));

  @override
  Widget build(BuildContext context) {
    _projectRows();
    _itemExtent = MediaQuery.textScalerOf(context).scale(48) + 32;
    _afterLayout();
    final group = _group;
    return PrismScaffold(
      bar: ResourceScopeBar(
        title: group.name,
        loading: _session.testing || _session.selecting,
        searchHint: '搜索节点名称',
        onSearch: (query) => setState(() {
          _query = query;
          _resetScroll = true;
        }),
        onCloseSearch: _searching ? closeSearch : null,
        onBack: widget.onBack,
        actions: [
          if (!_searching && group.members.isNotEmpty)
            AppBarActionButton(
              data: IconButtonData(
                glyph: Glyphs.search,
                tooltip: '搜索节点名称',
                onPressed: () => setState(() => _searching = true),
              ),
            ),
          if (group.members.isNotEmpty)
            AppBarActionButton(
              data: IconButtonData(
                glyph: Glyphs.sort,
                tooltip: '排序 · ${_sort.label}',
                isSelected: _choosingSort,
                onPressed: () => setState(() => _choosingSort = !_choosingSort),
              ),
            ),
        ],
      ),
      body: Builder(
        builder: (context) => Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 560),
            child: Padding(
              padding: EdgeInsets.only(top: context.sectionsTopPadding),
              child: Column(
                children: [
                  _groupSummary(context),
                  Expanded(
                    child: _rows.isEmpty
                        ? Center(
                            child: _ProxyMessage(
                              group.members.isEmpty
                                  ? '此策略组没有节点'
                                  : '没有符合搜索条件的节点',
                            ),
                          )
                        : _memberList(),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _groupSummary(BuildContext context) {
    final group = _group;
    final status = [
      group.kind.label,
      if (group.kind.canRestoreAuto)
        group.fixed == null ? '自动' : '手动目标 ${group.fixed}',
      if (group.now case final current?) '当前节点 $current',
    ].join(' · ');
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            status,
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
            style: AppTextStyle.footnote.of(context),
          ),
          Wrap(
            spacing: 4,
            children: [
              if (group.members.isNotEmpty)
                TextButton(
                  onPressed: _session.testing ? null : () => _test(),
                  child: Text(_session.testing ? '测速中…' : '当前组测速'),
                ),
              if (group.now != null)
                TextButton(
                  onPressed: _currentNode,
                  child: const Text('定位当前节点'),
                ),
              if (group.kind.canRestoreAuto && group.fixed != null)
                TextButton(
                  onPressed: _session.selecting ? null : () => _select(''),
                  child: const Text('恢复自动'),
                ),
            ],
          ),
          if (_choosingSort)
            Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: SegmentedControl<_ProxySort>(
                segments: [
                  for (final sort in _ProxySort.values) (sort, sort.label),
                ],
                value: _sort,
                onChanged: _setSort,
              ),
            ),
          if ((_session.testError ?? _session.error) case final error?)
            Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: Text(
                error,
                style: AppTextStyle.footnote
                    .of(context)
                    .copyWith(color: context.colorScheme.error),
              ),
            ),
        ],
      ),
    );
  }

  Widget _memberList() => Builder(
    builder: (context) => NotificationListener<ScrollMetricsNotification>(
      onNotification: (_) {
        _afterLayout();
        return false;
      },
      child: ListView.builder(
        controller: _scroll,
        itemExtent: _itemExtent,
        padding: _listPadding(context),
        keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
        itemCount: _rows.length,
        itemBuilder: (context, index) => _memberRow(_rows[index]),
      ),
    ),
  );

  Widget _memberRow(ProxyMember member) {
    final group = _group;
    final name = member.name;
    final nested = _session.groups[name];
    final canOpen = nested != null && !widget.trail.contains(name);
    final selected = name == group.now;
    final canSelect =
        group.kind.canSelect &&
        !_session.selecting &&
        (group.kind.canRestoreAuto ? group.fixed != name : !selected);
    final state = _session.stateOf(group.name, name);
    final delay = switch (state?.delay) {
      null => '未测速',
      <= 0 => '测速失败',
      final delay => '$delay ms',
    };
    final udp = switch (state?.udp) {
      null => 'UDP 未知',
      true => '支持 UDP',
      false => '不支持 UDP',
    };
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Card(
        isSelected: selected,
        inert: !canSelect,
        radius: AppCorner.lg,
        onPressed: canSelect ? () => _select(name) : null,
        child: ListRow(
          leading: selected ? const SelectionBadge(size: 20) : null,
          title: Text(name, maxLines: 1, overflow: TextOverflow.ellipsis),
          subtitle: Text(
            [
              nested?.kind.label ?? member.type,
              udp,
              delay,
            ].where((value) => value.isNotEmpty).join(' · '),
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
          ),
          trailing: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              AppBarActionButton(
                data: IconButtonData(
                  glyph: AppGlyphs.latency,
                  tooltip: '测试 $name 的延迟',
                  onPressed: _session.testing ? null : () => _test(name),
                ),
              ),
              if (canOpen)
                AppBarActionButton(
                  data: IconButtonData(
                    glyph: Glyphs.chevronForward,
                    tooltip: '打开策略组 $name',
                    onPressed: () => widget.onOpen(name),
                  ),
                ),
            ],
          ),
        ),
      ),
    );
  }
}

EdgeInsets _listPadding(BuildContext context) {
  final safe = MediaQuery.paddingOf(context);
  return EdgeInsets.fromLTRB(
    16 + safe.left,
    0,
    16 + safe.right,
    math.max(BottomInsetScope.of(context), safe.bottom) + 16,
  );
}

class _ProxyMessage extends StatelessWidget {
  const _ProxyMessage(this.message, {this.onRetry});

  final String message;
  final VoidCallback? onRetry;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.all(24),
    child: Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(message, textAlign: TextAlign.center),
        if (onRetry != null)
          TextButton(onPressed: onRetry, child: const Text('重试')),
      ],
    ),
  );
}
