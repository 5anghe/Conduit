// SPDX-License-Identifier: GPL-3.0-only
// Copyright (c) chen08209 and the FlClash contributors.
// Adapted from https://github.com/concord-net/FlClash/tree/56a9cf9f9c3aec4bde3a5b50213233904930fed2/lib/views/proxies
import 'dart:async';
import 'dart:convert';
import 'dart:math' as math;

import 'package:flutter/services.dart';
import 'package:flutter/rendering.dart';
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
    // The proxy menu and card context menus are popup routes over this page.
    // Tab selection and app lifecycle still release the native feed.
    _routeVisible = ModalRoute.isActiveOf(context) ?? true;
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
        client: widget.client,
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

enum _ProxyStyle { list, tab }

enum _ProxySort { none, delay, name }

enum _ProxyLayout { tight, standard, loose }

enum _ProxyIconStyle { filled, plain, hidden }

enum _ProxyCardSize { compact, standard, loose }

class _ProxyBrowser extends StatefulWidget {
  const _ProxyBrowser({super.key, required this.session, required this.client});

  final ProxySession session;
  final ConcordClient client;

  @override
  State<_ProxyBrowser> createState() => _ProxyBrowserState();
}

class _ProxyBrowserState extends State<_ProxyBrowser>
    with TickerProviderStateMixin {
  _ProxyStyle _style = _ProxyStyle.list;
  _ProxySort _sort = _ProxySort.none;
  _ProxyLayout _layout = _ProxyLayout.standard;
  _ProxyIconStyle _iconStyle = _ProxyIconStyle.filled;
  _ProxyCardSize _cardSize = _ProxyCardSize.standard;
  bool _hideTimeout = false;
  bool _searching = false;
  String _query = '';
  String? _searchTab;
  final _expanded = <String>{};
  final _trail = <String>[];
  final _listScroll = ScrollController();
  final _tabStripScroll = ScrollController();
  List<double> _tabExtents = const [];
  double _tabTotalWidth = 0;
  (String?, double)? _revealedTab;
  Object? _tabExtentKey;
  final _tabScrolls = <String, ScrollController>{};
  final _pageStorage = PageStorageBucket();
  PageController? _pages;
  List<String> _pageNames = const [];
  String? _tab;
  String? _profile;
  bool _styleEdited = false;
  bool _viewEdited = false;
  bool _measureQueued = false;
  int _columns = 2;
  double _height = 88;
  double _headerHeight = 64;
  double _bottomOverlay = 0;
  double _foldViewport = 0;
  final _folds = <String, AnimationController>{};
  static const _gap = 8.0;
  static const _groupInset = 10.0;
  static const _headerButtonInset = 4.0;
  Map<String, ProxyGroup>? _catalog;
  int _analysisVersion = -1;
  final _filtered = <String, List<ProxyMember>>{};
  List<String> _shown = const [];
  ProxySession get _session => widget.session;

  @override
  void initState() {
    super.initState();
    _profile = widget.client.state['profileId'] as String?;
    _session.addListener(_updated);
    _listScroll.addListener(_measure);
    unawaited(_restore());
    _rebuildRows();
  }

  Future<void> _restore() async {
    try {
      final style = await widget.client.invoke('readProxyStyle');
      if (!mounted) return;
      if (!_styleEdited && style is String) {
        final value = jsonDecode(style) as Map;
        setState(() {
          _style = _enumValue(_ProxyStyle.values, value['type'], _style);
          _sort = _enumValue(_ProxySort.values, value['sortType'], _sort);
          _layout = _enumValue(_ProxyLayout.values, value['layout'], _layout);
          _iconStyle = _enumValue(
            _ProxyIconStyle.values,
            value['iconStyle'],
            _iconStyle,
          );
          _cardSize = _enumValue(
            _ProxyCardSize.values,
            value['cardType'],
            _cardSize,
          );
          _hideTimeout = value['hideTimeoutProxies'] == true;
          _rebuildRows();
        });
      }
      final profile = _profile;
      if (profile == null) return;
      final view = await widget.client.invoke('readProxyView', {
        'profileId': profile,
      });
      if (!mounted || _viewEdited || view is! String) return;
      final value = jsonDecode(view) as Map;
      setState(() {
        _expanded.addAll(
          (value['expanded'] as List? ?? []).whereType<String>(),
        );
        _tab = value['tab'] as String?;
        _rebuildRows(syncSelection: true);
      });
      _measure();
    } on PlatformException {
      // Defaults remain available when preference storage is unavailable.
    } on FormatException {
      // Older or invalid preference data uses defaults.
    } on TypeError {
      // Older or invalid preference data uses defaults.
    }
  }

  T _enumValue<T extends Enum>(List<T> values, Object? value, T fallback) =>
      values.where((entry) => entry.name == value).firstOrNull ?? fallback;

  void _changeStyle(VoidCallback change) {
    _styleEdited = true;
    setState(() {
      change();
      _rebuildRows();
    });
    _measure();
    unawaited(
      _persist('writeProxyStyle', {
        'value': jsonEncode({
          'type': _style.name,
          'sortType': _sort.name,
          'layout': _layout.name,
          'iconStyle': _iconStyle.name,
          'cardType': _cardSize.name,
          'hideTimeoutProxies': _hideTimeout,
        }),
      }),
    );
  }

  void _saveView() {
    _viewEdited = true;
    if (_profile case final profile?) {
      unawaited(
        _persist('writeProxyView', {
          'profileId': profile,
          'value': jsonEncode({'expanded': _expanded.toList(), 'tab': _tab}),
        }),
      );
    }
  }

  Future<void> _persist(String method, Map<String, dynamic> args) async {
    try {
      await widget.client.invoke(method, args);
    } on PlatformException catch (exception) {
      if (mounted) showActionError(context, exception.message ?? '无法保存代理页面设置');
    }
  }

  void _updated() {
    if (!mounted) return;
    setState(() {
      if (!identical(_session.groups, _catalog) ||
          _session.analysisValuesRevision != _analysisVersion) {
        _rebuildRows();
      }
    });
    _measure();
  }

  void _rebuildRows({bool syncSelection = false}) {
    _catalog = _session.groups;
    _analysisVersion = _session.analysisValuesRevision;
    final terms = _query
        .toLowerCase()
        .split(RegExp(r'\s+'))
        .where((term) => term.isNotEmpty)
        .toList();
    _filtered.clear();
    for (final group in _session.groups.values) {
      final matches = group.members.where((member) {
        final text = [
          member.name,
          member.type,
          member.provider,
        ].nonNulls.join('\n').toLowerCase();
        return terms.every(text.contains);
      }).toList();
      final delays = _session.analyzedDelays(group.name);
      var rows = matches;
      if (_hideTimeout && delays != null) {
        final visible = matches.where((member) {
          final delay = delays[member.name];
          return group.selected == member.name ||
              _session.groups.containsKey(member.name) ||
              const {
                'reject',
                'rejectdrop',
                'pass',
                'passrule',
                'rematch',
                'compatible',
                'dns',
              }.contains(member.type.toLowerCase().replaceAll('-', '')) ||
              delay == null ||
              delay > 0;
        }).toList();
        if (visible.isNotEmpty) rows = visible;
      }
      if (_sort != _ProxySort.none) {
        final indexed = rows.indexed.toList();
        indexed.sort((left, right) {
          final a = left.$2;
          final b = right.$2;
          final result = _sort == _ProxySort.name
              ? a.name.compareTo(b.name)
              : _compareDelay(a, b, delays);
          return result == 0 ? left.$1.compareTo(right.$1) : result;
        });
        rows = indexed.map((entry) => entry.$2).toList();
      }
      if (terms.isEmpty || matches.isNotEmpty) _filtered[group.name] = rows;
    }
    if (_session.groups.isNotEmpty) {
      _trail.removeWhere((name) => !_session.groups.containsKey(name));
      _expanded.removeWhere((name) => !_session.groups.containsKey(name));
    }
    _shown = _trail.isNotEmpty
        ? [_trail.last]
        : [
            for (final group in _session.groups.values)
              if (group.topLevel && _filtered.containsKey(group.name))
                group.name,
          ];
    _syncPages(syncSelection: syncSelection);
  }

  int _compareDelay(ProxyMember a, ProxyMember b, Map<String, int?>? delays) {
    final left = delays?[a.name] ?? 0;
    final right = delays?[b.name] ?? 0;
    int priority(int delay) =>
        delay > 0 ? 0 : (delay == 0 ? 1 : (delay == -1 ? 2 : 3));
    final rank = priority(left).compareTo(priority(right));
    if (rank != 0) return rank;
    final value = left.compareTo(right);
    if (value != 0) return value;
    final aGroup = _session.groups.containsKey(a.name);
    final bGroup = _session.groups.containsKey(b.name);
    return aGroup == bGroup ? 0 : (aGroup ? -1 : 1);
  }

  String? get _current {
    if (_searching && _shown.contains(_searchTab)) return _searchTab;
    return _shown.contains(_tab) ? _tab : _shown.firstOrNull;
  }

  bool get _tabMode => _style == _ProxyStyle.tab || _trail.isNotEmpty;
  bool get _analyze => _sort == _ProxySort.delay || _hideTimeout;

  void _syncPages({required bool syncSelection}) {
    if (!_tabMode) {
      final old = _pages;
      _pages = null;
      _pageNames = const [];
      if (old != null) {
        WidgetsBinding.instance.addPostFrameCallback((_) => old.dispose());
      }
      return;
    }
    final names = _shown;
    final same =
        names.length == _pageNames.length &&
        names.indexed.every((entry) => entry.$2 == _pageNames[entry.$1]);
    if (same && _pages != null && !syncSelection) return;
    final old = _pages;
    _pageNames = List.of(names);
    _pages = PageController(
      initialPage: math.max(0, names.indexOf(_current ?? '')),
      keepPage: false,
    );
    if (old != null)
      WidgetsBinding.instance.addPostFrameCallback((_) => old.dispose());
    if (_session.groups.isNotEmpty) {
      for (final name in _tabScrolls.keys.toList()) {
        if (!_session.groups.containsKey(name)) {
          final removed = _tabScrolls.remove(name)!;
          WidgetsBinding.instance.addPostFrameCallback(
            (_) => removed.dispose(),
          );
        }
      }
    }
  }

  ScrollController _tabController(String name) => _tabScrolls.putIfAbsent(
    name,
    () => ScrollController()..addListener(_measure),
  );

  void _pickTab(String name) {
    final index = _shown.indexOf(name);
    if (index < 0) return;
    _selectTab(name);
    final pages = _pages;
    if (pages?.hasClients == true) pages!.jumpToPage(index);
  }

  void _revealTab() {
    final name = _current;
    final names = _pageNames;
    final index = names.indexOf(name ?? '');
    if (index < 0 || _tabExtents.length != names.length) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted ||
          !identical(names, _pageNames) ||
          _current != name ||
          !_tabStripScroll.hasClients)
        return;
      final position = _tabStripScroll.position;
      if (!position.hasContentDimensions || _tabExtents.length != _shown.length)
        return;
      final start = _tabExtents
          .take(index)
          .fold(0.0, (sum, width) => sum + width);
      final end = start + _tabExtents[index];
      if (start >= position.pixels &&
          end <= position.pixels + position.viewportDimension)
        return;
      final target = ((start + end - position.viewportDimension) / 2).clamp(
        position.minScrollExtent,
        position.maxScrollExtent,
      );
      if (context.disableAnimations) {
        _tabStripScroll.jumpTo(target);
      } else {
        unawaited(
          _tabStripScroll.animateTo(
            target,
            duration: const Duration(milliseconds: 200),
            curve: Curves.easeOutCubic,
          ),
        );
      }
    });
  }

  void _pageChanged(PageController pages, int index) {
    // Attachment, restoring preferences and jumping from a chip are not swipes.
    if (!identical(pages, _pages) ||
        !pages.hasClients ||
        pages.position.userScrollDirection == ScrollDirection.idle) {
      return;
    }
    _selectTab(_pageNames[index]);
  }

  void _selectTab(String name) {
    if (_trail.isNotEmpty) return;
    if (_searching) {
      if (_searchTab == name) return;
      setState(() => _searchTab = name);
    } else {
      if (_tab == name) return;
      setState(() => _tab = name);
      _saveView();
    }
    _measure();
  }

  bool handleBack() {
    if (_searching) {
      _closeSearch();
      return true;
    }
    if (_trail.isEmpty) return false;
    setState(() {
      _trail.removeLast();
      _rebuildRows();
    });
    _measure();
    return true;
  }

  void _closeSearch() => _search('', close: true);

  void _search(String query, {bool close = false}) {
    setState(() {
      _query = query;
      if (close) {
        _searching = false;
        _searchTab = null;
      }
      _rebuildRows(syncSelection: close);
    });
    _measure();
  }

  void _toggle(String name) {
    final wasExpanded = _expanded.contains(name);
    final start = _listSections()
        .where((section) => section.name == name)
        .firstOrNull;
    if (wasExpanded &&
        start != null &&
        _listScroll.hasClients &&
        _listScroll.offset > start.start) {
      // Keep a pinned header on screen when its remaining rows collapse.
      _listScroll.jumpTo(start.start);
    }
    setState(() {
      if (wasExpanded) {
        _expanded.remove(name);
      } else {
        _expanded.add(name);
      }
      if (context.disableAnimations || _rows(name).isEmpty) return;
      final motion = _folds.putIfAbsent(name, () {
        final controller = AnimationController(
          vsync: this,
          value: wasExpanded ? 1 : 0,
          duration: const Duration(milliseconds: 230),
        )..addListener(_measure);
        controller.addStatusListener((status) {
          if (status == AnimationStatus.completed ||
              status == AnimationStatus.dismissed) {
            setState(() => _folds.remove(name));
            WidgetsBinding.instance.addPostFrameCallback(
              (_) => controller.dispose(),
            );
          }
        });
        return controller;
      });
      if (wasExpanded) {
        motion.animateBack(0, curve: Curves.easeOutCubic);
      } else {
        motion.animateTo(1, curve: Curves.easeOutCubic);
      }
    });
    _saveView();
    _measure();
  }

  void _openNested(String name) {
    if (_shown.contains(name) && _trail.isEmpty) {
      if (_tabMode) {
        _pickTab(name);
      } else {
        setState(() => _expanded.add(name));
        _saveView();
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted) _locate(name, header: true);
        });
      }
      return;
    }
    if (_trail.contains(name)) return;
    setState(() {
      _trail.add(name);
      _rebuildRows();
    });
    _measure();
  }

  double get _rowExtent => _height + _gap;
  List<ProxyMember> _rows(String group) => _filtered[group] ?? const [];
  double _fullListGridExtent(String name) {
    final count = _rows(name).length;
    if (count == 0) return 0;
    final rows = (count + _columns - 1) ~/ _columns;
    return rows * _rowExtent - _gap + _groupInset;
  }

  double _listGridExtent(String name, AnimationController? fold) {
    final extent = _fullListGridExtent(name);
    if (fold == null || context.disableAnimations) {
      return _expanded.contains(name) ? extent : 0;
    }
    if (fold.isCompleted) return extent;
    // Limit the reveal to one screen of rows even for a very large group.
    return math.min(extent, _foldViewport) * fold.value;
  }

  Iterable<({String name, double start, double gridExtent})>
  _listSections() sync* {
    var start = 0.0;
    for (final name in _shown) {
      final extent = _listGridExtent(name, _folds[name]);
      yield (name: name, start: start, gridExtent: extent);
      start += _headerHeight + extent + _gap;
    }
  }

  void _measure() {
    if (_measureQueued || !mounted) return;
    _measureQueued = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _measureQueued = false;
      if (!mounted) return;
      final windows = <String, Set<String>>{};
      final analysis = <String>{};
      void window(String name, double top, double bottom) {
        if (bottom <= top) return;
        final rows = _rows(name);
        // Each row occupies all its columns. The gap after a row is empty.
        final first = math.max(
          0,
          ((top + _gap) / _rowExtent).floor() * _columns,
        );
        final end = math.min(
          rows.length,
          (bottom / _rowExtent).ceil() * _columns,
        );
        if (end <= first) return;
        if (_analyze) analysis.add(name);
        windows[name] = {for (var i = first; i < end; i++) rows[i].name};
      }

      if (_tabMode) {
        if (_current case final name?) {
          final scroll = _tabScrolls[name];
          if (scroll?.hasClients == true &&
              scroll!.position.hasContentDimensions) {
            final position = scroll.position;
            window(
              name,
              position.pixels,
              position.pixels + position.viewportDimension - _bottomOverlay,
            );
            if (_analyze) analysis.add(name);
          }
        }
      } else if (_listScroll.hasClients &&
          _listScroll.position.hasContentDimensions) {
        final position = _listScroll.position;
        final pixels = position.pixels;
        final bottom = pixels + position.viewportDimension - _bottomOverlay;
        for (final section in _listSections()) {
          if (section.start >= bottom) break;
          final gridStart = section.start + _headerHeight;
          final gridEnd = gridStart + section.gridExtent;
          if (section.gridExtent == 0 || gridEnd <= pixels) continue;
          // The header sticks to the viewport top until its group pushes it out.
          final pinnedBottom = math.min(
            math.max(gridStart, pixels + _headerHeight),
            gridEnd,
          );
          window(
            section.name,
            pinnedBottom - gridStart,
            math.min(bottom, gridEnd) - gridStart,
          );
        }
      }
      _session.watchMembers(windows, analyze: analysis);
    });
  }

  void _locate(String name, {bool header = false}) {
    final group = _session.groups[name];
    if (group == null) return;
    final index = _rows(name)
        .indexWhere((member) => member.name == group.selected);
    if (!header && index < 0) return;
    final scroll = _tabMode ? _tabScrolls[name] : _listScroll;
    if (scroll == null ||
        !scroll.hasClients ||
        !scroll.position.hasContentDimensions)
      return;
    if (!_tabMode && _folds.isNotEmpty) {
      // Locate against the settled slivers, including any earlier unfolding group.
      for (final entry in _folds.entries.toList()) {
        entry.value.value = _expanded.contains(entry.key) ? 1 : 0;
      }
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _locate(name, header: header);
      });
      return;
    }
    final position = scroll.position;
    var target = header ? 0.0 : (index ~/ _columns) * _rowExtent;
    if (!_tabMode) {
      final section = _listSections()
          .where((section) => section.name == name)
          .firstOrNull;
      if (section == null || (!header && section.gridExtent == 0)) return;
      // The row starts one header height into its group. Its pinned header
      // occupies the same height at the top of the viewport after scrolling.
      target += section.start;
    }
    final offset = target.clamp(
      position.minScrollExtent,
      position.maxScrollExtent,
    );
    if (context.disableAnimations) {
      scroll.jumpTo(offset);
    } else {
      unawaited(
        scroll.animateTo(
          offset,
          duration: const Duration(milliseconds: 250),
          curve: Curves.easeOutCubic,
        ),
      );
    }
  }

  Future<void> _select(ProxyGroup group, String name) async {
    if (!group.kind.canSelect) {
      showActionError(context, '当前代理组无法选中');
      return;
    }
    final selection = group.selectionFor(name);
    if (selection == null) return;
    try {
      await _session.select(group.name, selection);
    } on PlatformException catch (exception) {
      if (mounted) showActionError(context, exception.message ?? '无法切换代理');
    }
  }

  void _test(String group, [String? member]) {
    try {
      _session.test(group, proxy: member, query: _query);
    } on FormatException catch (exception) {
      showActionError(context, exception.message);
    }
  }

  PopupMenuItem _options<T>(
    String label,
    T value,
    List<(T, String)> choices,
    ValueChanged<T> change, {
    Glyph? glyph,
  }) => PopupMenuItem(
    glyph: glyph,
    label: label,
    subItems: [
      for (final (option, text) in choices)
        PopupMenuItem(
          label: text,
          checked: option == value,
          onPressed: () => _changeStyle(() => change(option)),
        ),
    ],
  );

  List<PopupMenuItem> _menu() => [
    _options(
      '风格',
      _style,
      [(_ProxyStyle.tab, '标签页'), (_ProxyStyle.list, '列表')],
      (value) => _style = value,
      glyph: AppGlyphs.appsList,
    ),
    _options(
      '排序',
      _sort,
      [
        (_ProxySort.none, '默认'),
        (_ProxySort.delay, '延迟'),
        (_ProxySort.name, '名称'),
      ],
      (value) => _sort = value,
      glyph: Glyphs.sort,
    ),
    _options(
      '布局',
      _layout,
      [
        (_ProxyLayout.tight, '紧凑'),
        (_ProxyLayout.standard, '标准'),
        (_ProxyLayout.loose, '宽松'),
      ],
      (value) => _layout = value,
      glyph: AppGlyphs.dashboard,
    ),
    _options('尺寸', _cardSize, [
      (_ProxyCardSize.compact, '紧凑'),
      (_ProxyCardSize.standard, '标准'),
      (_ProxyCardSize.loose, '宽松'),
    ], (value) => _cardSize = value),
    if (_style == _ProxyStyle.list)
      _options('图标样式', _iconStyle, [
        (_ProxyIconStyle.filled, '色块'),
        (_ProxyIconStyle.plain, '纯图标'),
        (_ProxyIconStyle.hidden, '隐藏'),
      ], (value) => _iconStyle = value),
    PopupMenuItem(
      glyph: Glyphs.eyeOff,
      label: '隐藏超时代理',
      checked: _hideTimeout,
      section: const PopupMenuSection(),
      onPressed: () => _changeStyle(() => _hideTimeout = !_hideTimeout),
    ),
  ];

  Widget _action(Glyph glyph, String tooltip, VoidCallback pressed) =>
      AppBarActionButton(
        data: IconButtonData(
          glyph: glyph,
          tooltip: tooltip,
          onPressed: pressed,
        ),
      );

  @override
  Widget build(BuildContext context) {
    final current = _current;
    final keyboard = MediaQuery.viewInsetsOf(context).bottom;
    return PrismScaffold(
      bar: ResourceScopeBar(
        title: _trail.isEmpty ? '代理' : _trail.last,
        loading: _session.loading,
        onBack: _trail.isEmpty ? null : handleBack,
        searchHint: '搜索代理',
        onSearch: _search,
        onCloseSearch: _searching ? _closeSearch : null,
        actions: [
          if (!_searching) ...[
            if (_tabMode && current != null)
              _action(_locateGlyph, '滚动到已选', () => _locate(current)),
            _action(
              Glyphs.search,
              '搜索',
              () => setState(() => _searching = true),
            ),
            AppBarActionButton(
              data: IconButtonData(
                glyph: Glyphs.more,
                tooltip: '代理设置',
                onPressed: null,
                menuItems: _menu,
              ),
            ),
          ],
          if (_tabMode && current != null)
            Padding(
              padding: const EdgeInsetsDirectional.only(end: _gap),
              child: _primaryTest(current),
            ),
        ],
      ),
      body: LayoutBuilder(
        builder: (context, constraints) {
          final safe = MediaQuery.paddingOf(context);
          final width = constraints.maxWidth - safe.left - safe.right - 32;
          final gridWidth = width - (_tabMode ? 0 : 2 * _groupInset);
          final base = math.max((gridWidth / 250).ceil(), 2);
          _columns = switch (_layout) {
            _ProxyLayout.tight => base + 1,
            _ProxyLayout.standard => base,
            _ProxyLayout.loose => base - 1,
          };
          final scale = MediaQuery.textScalerOf(context);
          _height = scale.scale(switch (_cardSize) {
            _ProxyCardSize.compact => 66.0,
            _ProxyCardSize.standard => 86.0,
            _ProxyCardSize.loose => 108.0,
          });
          _headerHeight = math.max(62.0, scale.scale(62));
          _bottomOverlay = math.max(
            safe.bottom,
            BottomInsetScope.of(context) - keyboard,
          );
          final top = context.contentTopPadding;
          _foldViewport = math.max(
            _rowExtent,
            constraints.maxHeight - top - _bottomOverlay,
          );
          _measure();
          return Padding(
            padding: EdgeInsets.only(
              top: top,
              left: 16 + safe.left,
              right: 16 + safe.right,
            ),
            child: Column(
              children: [
                if ((_session.testError ??
                        (_shown.isEmpty ? null : _session.error))
                    case final error?)
                  Padding(
                    padding: const EdgeInsets.only(bottom: _gap),
                    child: Text(
                      error,
                      textAlign: TextAlign.center,
                      style: AppTextStyle.footnote
                          .of(context)
                          .copyWith(color: context.colorScheme.error),
                    ),
                  ),
                Expanded(
                  child: _shown.isEmpty
                      ? Center(
                          child: _ProxyMessage(
                            _session.error ??
                                (_session.loading
                                    ? '正在读取代理策略组…'
                                    : (_searching
                                          ? '没有符合搜索条件的节点'
                                          : '当前没有可用的代理策略组')),
                            onRetry: _session.error == null
                                ? null
                                : _session.refresh,
                          ),
                        )
                      : _tabMode
                      ? _tabs(context, width)
                      : _list(context),
                ),
              ],
            ),
          );
        },
      ),
    );
  }

  Widget _primaryTest(String group) {
    final status = _session.testStatus(group);
    return TonalButtonTheme(
      glass: false,
      size: TonalButtonSize.bar,
      child: AppBarActionButton(
        data: IconButtonData(
          glyph: status == ProxyTestStatus.queued ? _queuedGlyph : _boltGlyph,
          tooltip: _testTooltip(status),
          onPressed: status == null ? () => _test(group) : null,
          isLoading: status == ProxyTestStatus.running,
          isSelected: true,
        ),
      ),
    );
  }

  String _testTooltip(ProxyTestStatus? status) => switch (status) {
    ProxyTestStatus.running => '正在测速',
    ProxyTestStatus.queued => '等待测速',
    null => '延迟测试',
  };

  double get _bottom => _bottomOverlay + 16;

  Widget _list(BuildContext context) =>
      NotificationListener<ScrollMetricsNotification>(
        onNotification: (_) {
          _measure();
          return false;
        },
        child: CustomScrollView(
          controller: _listScroll,
          keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
          slivers: [
            for (final name in _shown)
              SliverPadding(
                key: ValueKey(name),
                padding: const EdgeInsets.only(bottom: _gap),
                sliver: _listGroup(context, _session.groups[name]!),
              ),
            SliverToBoxAdapter(child: SizedBox(height: _bottom)),
          ],
        ),
      );

  Widget _listGroup(BuildContext context, ProxyGroup group) {
    final fold = context.disableAnimations ? null : _folds[group.name];
    final expanded = _expanded.contains(group.name);
    final level = context.raisedSurfaceLevel;
    final radius = AppCorner.xl.ap(context);
    final rows = _rows(group.name);
    final grid = rows.isNotEmpty && (fold != null || expanded)
        ? SurfaceScope(level: level, child: _grid(group.name, inList: true))
        : null;

    Widget section(BuildContext context, Widget? grid) {
      final extent = _listGridExtent(group.name, fold);
      final placeholder = PinnedHeaderSliver(
        child: SizedBox(height: _headerHeight),
      );
      Widget? inlineHeader;
      Widget? floatingHeader;

      Widget buildHeader(bool floating) {
        final header = _header(
          group,
          level: floating
              ? SurfaceLevel.floatingOf(context.colorScheme)
              : level,
          bottomRadius: extent == 0 || floating ? radius : 0,
          turns: (fold?.value ?? (expanded ? 1 : 0)) / 2,
        );
        return PinnedHeaderSliver(
          child: SizedBox(
            height: _headerHeight,
            child: floating
                ? Stack(
                    fit: StackFit.expand,
                    children: [
                      Align(
                        alignment: Alignment.topCenter,
                        child: SizedBox(
                          width: double.infinity,
                          height: _headerHeight / 2,
                          child: ColoredBox(
                            color: context.surfaceLevel.colorOf(
                              context.colorScheme,
                            ),
                          ),
                        ),
                      ),
                      header,
                    ],
                  )
                : header,
          ),
        );
      }

      return SliverMainAxisGroup(
        slivers: [
          SliverLayoutBuilder(
            builder: (context, constraints) {
              if (constraints.remainingCacheExtent <= 0 ||
                  constraints.scrollOffset + constraints.cacheOrigin >=
                      _headerHeight + extent) {
                return placeholder;
              }
              if (extent > 0 && constraints.scrollOffset > 0) {
                return floatingHeader ??= buildHeader(true);
              }
              return inlineHeader ??= buildHeader(false);
            },
          ),
          if (grid != null)
            DecoratedSliver(
              decoration: ShapeDecoration(
                color: level.colorOf(context.colorScheme),
                shape: AppShape.vertical(top: AppCorner.none, bottom: radius),
              ),
              sliver: _ProxyGridReveal(extent: extent, sliver: grid),
            ),
        ],
      );
    }

    return AnimatedBuilder(
      animation: fold ?? kAlwaysDismissedAnimation,
      builder: section,
      child: grid,
    );
  }

  Widget _groupIcon(ProxyGroup group, SurfaceLevel level) {
    final filled = _iconStyle == _ProxyIconStyle.filled;
    final fallback = Text(
      group.name.characters.take(2).toString().toUpperCase(),
      style: AppTextStyle.callout
          .of(context, emphasized: true)
          .copyWith(
            color: filled
                ? context.colorScheme.onSurfaceVariant
                : context.colorScheme.primary,
          ),
    );
    Widget icon = fallback;
    final uri = Uri.tryParse(group.icon);
    if (uri != null &&
        (uri.scheme == 'https' || uri.scheme == 'http') &&
        uri.hasAuthority) {
      icon = Image.network(
        group.icon,
        fit: BoxFit.contain,
        errorBuilder: (_, _, _) => fallback,
      );
    } else if (uri?.scheme == 'data' &&
        uri?.data?.mimeType.startsWith('image/') == true) {
      try {
        icon = Image.memory(
          uri!.data!.contentAsBytes(),
          fit: BoxFit.contain,
          errorBuilder: (_, _, _) => fallback,
        );
      } on FormatException {
        icon = fallback;
      }
    }
    return Container(
      width: 38,
      height: 38,
      padding: EdgeInsets.all(filled ? 6 : 0),
      decoration: BoxDecoration(
        color: filled ? level.next.colorOf(context.colorScheme) : null,
        borderRadius: BorderRadius.circular(10),
      ),
      clipBehavior: Clip.antiAlias,
      alignment: Alignment.center,
      child: icon,
    );
  }

  Widget _header(
    ProxyGroup group, {
    required SurfaceLevel level,
    required double bottomRadius,
    required double turns,
  }) {
    final expanded = _expanded.contains(group.name);
    final radius = AppCorner.xl.ap(context);
    final colors = context.colorScheme;
    final test = _session.testStatus(group.name);
    return DecoratedBox(
      decoration: ShapeDecoration(
        color: level.colorOf(colors),
        shape: AppShape.vertical(top: radius, bottom: bottomRadius),
      ),
      child: Padding(
        padding: const EdgeInsets.all(_headerButtonInset),
        child: SurfaceScope(
          level: SurfaceLevel.values[level.index - 1],
          child: Card(
            fill: const Color(0x00000000),
            radius: radius - _headerButtonInset,
            padding: const EdgeInsets.symmetric(
              horizontal: _groupInset - _headerButtonInset,
            ),
            enterAnimated: false,
            enterActionsOnRight: true,
            onPressed: () => _toggle(group.name),
            child: Row(
              children: [
                if (_iconStyle != _ProxyIconStyle.hidden) ...[
                  _groupIcon(group, level),
                  const SizedBox(width: 12),
                ] else
                  const SizedBox(width: 4),
                Expanded(
                  child: Column(
                    mainAxisAlignment: MainAxisAlignment.center,
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        group.name,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: AppTextStyle.callout.of(
                          context,
                          emphasized: true,
                        ),
                      ),
                      if (group.selected case final selected?) ...[
                        const SizedBox(height: 2),
                        Text(
                          selected,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: AppTextStyle.caption1
                              .of(context, emphasized: true)
                              .copyWith(color: colors.onSurfaceVariant),
                        ),
                      ],
                    ],
                  ),
                ),
                TonalButtonTheme(
                  size: TonalButtonSize.compact,
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      if (expanded)
                        TonalButtonGroup(
                          size: TonalButtonSize.compact,
                          children: [
                            IconButton(
                              tooltip: '滚动到已选',
                              onPressed: () => _locate(group.name),
                              iconSize: 19,
                              icon: const GlyphIcon(_locateGlyph),
                            ),
                            IconButton(
                              tooltip: _testTooltip(test),
                              onPressed: test == null
                                  ? () => _test(group.name)
                                  : null,
                              icon: switch (test) {
                                ProxyTestStatus.running =>
                                  const ActivityIndicator(size: 20),
                                ProxyTestStatus.queued => const GlyphIcon(
                                  _queuedGlyph,
                                ),
                                null => const GlyphIcon(_boltGlyph),
                              },
                            ),
                          ],
                        )
                      else
                        Text(
                          group.type,
                          style: AppTextStyle.caption1
                              .of(context, emphasized: true)
                              .copyWith(color: colors.onSurfaceVariant),
                        ),
                      const SizedBox(width: 6),
                      ElasticPress(
                        child: IconButton(
                          tooltip: expanded ? '收起' : '展开',
                          onPressed: () => _toggle(group.name),
                          icon: Transform.rotate(
                            angle: turns * 2 * math.pi,
                            child: const GlyphIcon(Glyphs.caretDown, fill: 1),
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _tabs(BuildContext context, double width) {
    final pages = _pages!;
    final names = _pageNames;
    final style = AppTextStyle.subheadline.of(context, emphasized: true);
    final direction = Directionality.of(context);
    final scaler = MediaQuery.textScalerOf(context);
    final key = (_pageNames, style, direction, scaler);
    if (_tabExtentKey != key) {
      final painter = TextPainter(
        textDirection: direction,
        textScaler: scaler,
        maxLines: 1,
      );
      final widths = <double>[];
      for (final (index, name) in names.indexed) {
        painter.text = TextSpan(text: name, style: style);
        painter.layout();
        widths.add(
          painter.width.clamp(36.0, 222.0) +
              28 +
              (index + 1 < names.length ? _gap : 0),
        );
      }
      painter.dispose();
      _tabExtents = widths;
      _tabTotalWidth = widths.fold(0.0, (sum, extent) => sum + extent);
      _tabExtentKey = key;
      _revealedTab = null;
    }
    final hasOverflow = _tabTotalWidth > width;
    final reveal = (_current, width);
    if (_trail.isEmpty && _revealedTab != reveal) {
      _revealedTab = reveal;
      _revealTab();
    }
    return Column(
      children: [
        if (_trail.isEmpty)
          SizedBox(
            height: TonalButtonSize.section.button,
            child: Row(
              children: [
                Expanded(
                  child: ListView.builder(
                    padding: EdgeInsets.zero,
                    controller: _tabStripScroll,
                    scrollDirection: Axis.horizontal,
                    itemCount: _shown.length,
                    itemExtentBuilder: (index, _) =>
                        index < _tabExtents.length ? _tabExtents[index] : null,
                    itemBuilder: (context, index) {
                      final name = _shown[index];
                      final selected = name == _current;
                      return Padding(
                        padding: EdgeInsetsDirectional.only(
                          end: index + 1 < names.length ? _gap : 0,
                        ),
                        child: Card(
                          isSelected: selected,
                          fillsSelection: true,
                          shape: AppShape.full,
                          padding: const EdgeInsets.symmetric(horizontal: 14),
                          onPressed: () => _pickTab(name),
                          child: Center(
                            child: Text(
                              name,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: AppTextStyle.subheadline
                                  .of(context, emphasized: true)
                                  .copyWith(
                                    color: selected
                                        ? context.colorScheme.onPrimary
                                        : context.colorScheme.onSurfaceVariant,
                                  ),
                            ),
                          ),
                        ),
                      );
                    },
                  ),
                ),
                if (hasOverflow)
                  Padding(
                    padding: const EdgeInsetsDirectional.only(start: _gap),
                    child: TonalButtonTheme(
                      size: TonalButtonSize.section,
                      child: ElasticPress(
                        child: PopupAnchor(
                          targetBuilder: (open) => IconButton(
                            tooltip: '选择策略组',
                            onPressed: open,
                            icon: const GlyphIcon(Glyphs.chevronDown),
                          ),
                          popupBuilder: (_) => PopupMenu(
                            maxVisibleItems: 7,
                            items: [
                              for (final name in names)
                                PopupMenuItem(
                                  label: name,
                                  checked: name == _current,
                                  onPressed: () => _pickTab(name),
                                ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ),
              ],
            ),
          ),
        if (_trail.isEmpty) const SizedBox(height: 16),
        Expanded(
          child: PageStorage(
            bucket: _pageStorage,
            child: PageView.builder(
              key: ObjectKey(pages),
              controller: pages,
              onPageChanged: (index) => _pageChanged(pages, index),
              itemCount: names.length,
              itemBuilder: (context, index) {
                final name = names[index];
                return NotificationListener<ScrollMetricsNotification>(
                  onNotification: (_) {
                    _measure();
                    return false;
                  },
                  child: CustomScrollView(
                    key: PageStorageKey(name),
                    controller: _tabController(name),
                    keyboardDismissBehavior:
                        ScrollViewKeyboardDismissBehavior.onDrag,
                    slivers: [
                      _grid(name),
                      SliverToBoxAdapter(child: SizedBox(height: _bottom)),
                    ],
                  ),
                );
              },
            ),
          ),
        ),
      ],
    );
  }

  Widget _grid(String name, {bool inList = false}) {
    final group = _session.groups[name]!;
    final rows = _rows(name);
    return SliverPadding(
      padding: EdgeInsets.fromLTRB(
        inList ? _groupInset : 0,
        0,
        inList ? _groupInset : 0,
        rows.isEmpty ? 0 : (inList ? _groupInset : _gap),
      ),
      sliver: SliverGrid(
        gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
          crossAxisCount: _columns,
          mainAxisExtent: _height,
          mainAxisSpacing: _gap,
          crossAxisSpacing: _gap,
        ),
        delegate: SliverChildBuilderDelegate(
          (context, index) => _card(group, rows[index]),
          childCount: rows.length,
        ),
      ),
    );
  }

  String _realMemberName(String name) {
    final visited = <String>{};
    while (visited.add(name)) {
      final selected = _session.groups[name]?.selected;
      if (selected == null) break;
      name = selected;
    }
    return name;
  }

  Widget _card(ProxyGroup group, ProxyMember member) {
    final selected = group.selected == member.name;
    final pinned = group.kind.canRestoreAuto && group.fixed == member.name;
    final delay = _session.delayOf(group.name, member.name);
    final test = _session.testStatus(group.name, member.name);
    final loose = _cardSize == _ProxyCardSize.loose;
    final outlet = loose ? _realMemberName(member.name) : member.name;
    final detail = Text(
      outlet == member.name ? member.type : '${member.type}($outlet)',
      maxLines: 1,
      overflow: TextOverflow.ellipsis,
      style: AppTextStyle.footnote
          .of(context)
          .copyWith(color: context.colorScheme.onSurfaceVariant),
    );
    final delayWidget = GestureDetector(
      behavior: HitTestBehavior.opaque,
      // Keep this tap target active while queued or testing so a tap here
      // cannot select the proxy through the surrounding card.
      onTap: () => _test(group.name, member.name),
      child: Semantics(
        button: true,
        label: '${member.name}，${_testTooltip(test)}',
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 3, vertical: 4),
          child: test == ProxyTestStatus.running
              ? const ActivityIndicator(size: 14)
              : test == ProxyTestStatus.queued
              ? GlyphIcon(
                  _queuedGlyph,
                  size: 15,
                  color: context.colorScheme.onSurfaceVariant,
                )
              : delay == null
              ? GlyphIcon(
                  _boltGlyph,
                  size: 15,
                  color: context.colorScheme.onSurfaceVariant,
                )
              : Text(
                  delay > 0 ? '$delay ms' : (delay == -1 ? '超时' : '失败'),
                  maxLines: 1,
                  style: AppTextStyle.caption2
                      .of(context, emphasized: true)
                      .copyWith(
                        color: delay <= 0
                            ? context.colorScheme.error
                            : delay < 600
                            ? context.colorScheme.success
                            : context.colorScheme.warning,
                      ),
                ),
        ),
      ),
    );
    return ContextMenuRegion(
      menuItems: [
        if (group.kind.canSelect)
          PopupMenuItem(
            label: pinned ? '恢复自动' : '选择',
            checked: selected,
            onPressed: () => _select(group, member.name),
          ),
        if (_session.groups.containsKey(member.name) &&
            !_trail.contains(member.name))
          PopupMenuItem(
            label: '打开策略组',
            onPressed: () => _openNested(member.name),
          ),
      ],
      child: Card(
        radius: AppCorner.lg,
        enterActionsOnRight: true,
        isSelected: selected,
        onPressed: () => _select(group, member.name),
        padding: const EdgeInsets.symmetric(horizontal: 12),
        child: Column(
          mainAxisAlignment: MainAxisAlignment.center,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(
                  child: Text(
                    member.name,
                    maxLines: _cardSize == _ProxyCardSize.compact ? 1 : 2,
                    overflow: TextOverflow.ellipsis,
                    style: AppTextStyle.subheadline.of(
                      context,
                      emphasized: true,
                    ),
                  ),
                ),
                if (pinned)
                  SelectionBadge(glyph: Glyphs.pin, tonal: !selected)
                else if (selected)
                  const SelectionBadge(),
              ],
            ),
            const SizedBox(height: 4),
            if (loose) ...[
              detail,
              delayWidget,
            ] else
              Row(
                children: [
                  Expanded(child: detail),
                  delayWidget,
                ],
              ),
          ],
        ),
      ),
    );
  }

  @override
  void dispose() {
    _session.removeListener(_updated);
    _listScroll.dispose();
    _tabStripScroll.dispose();
    _pages?.dispose();
    for (final fold in _folds.values) fold.dispose();
    for (final scroll in _tabScrolls.values) scroll.dispose();
    super.dispose();
  }
}

/// Clips a folding group to the animated extent while its grid stays lazy.
class _ProxyGridReveal extends SingleChildRenderObjectWidget {
  const _ProxyGridReveal({required this.extent, required Widget sliver})
    : super(child: sliver);

  final double extent;

  @override
  _RenderProxyGridReveal createRenderObject(BuildContext context) =>
      _RenderProxyGridReveal(extent);

  @override
  void updateRenderObject(
    BuildContext context,
    _RenderProxyGridReveal renderObject,
  ) {
    renderObject.extent = extent;
  }
}

class _RenderProxyGridReveal extends RenderProxySliver {
  _RenderProxyGridReveal(this._extent);

  double _extent;
  set extent(double value) {
    if (value == _extent) return;
    _extent = value;
    markNeedsLayout();
  }

  bool get _clipped => _extent < child!.geometry!.scrollExtent;

  @override
  void performLayout() {
    super.performLayout();
    final grid = geometry!;
    if (grid.scrollOffsetCorrection != null || !_clipped) return;
    final paintExtent = calculatePaintOffset(constraints, from: 0, to: _extent);
    geometry = SliverGeometry(
      scrollExtent: _extent,
      maxPaintExtent: _extent,
      paintExtent: paintExtent,
      cacheExtent: calculateCacheOffset(constraints, from: 0, to: _extent),
      hasVisualOverflow: true,
    );
  }

  Rect get _clip =>
      Rect.fromLTWH(0, 0, constraints.crossAxisExtent, geometry!.paintExtent);

  @override
  Rect? describeApproximatePaintClip(RenderObject child) =>
      _clipped ? _clip : null;

  @override
  void paint(PaintingContext context, Offset offset) {
    if (!_clipped) {
      super.paint(context, offset);
      return;
    }
    context.pushClipRect(needsCompositing, offset, _clip, super.paint);
  }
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

const _boltGlyph = Glyph([
  GlyphPolyline([
    GlyphVertex(14.5, 2.8, 1),
    GlyphVertex(5, 13.7, 1),
    GlyphVertex(11.2, 13.7, 0.6),
    GlyphVertex(9.5, 21.2, 1),
    GlyphVertex(19, 10.3, 1),
    GlyphVertex(12.8, 10.3, 0.6),
  ], closed: true),
]);

const _locateGlyph = Glyph([
  GlyphCircle(12, 12, 6.2),
  GlyphCircle(12, 12, 1.8, role: GlyphRole.detail, solid: true),
  GlyphPolyline([
    GlyphVertex(12, 2.9),
    GlyphVertex(12, 5.8),
  ], role: GlyphRole.line),
  GlyphPolyline([
    GlyphVertex(12, 18.2),
    GlyphVertex(12, 21.1),
  ], role: GlyphRole.line),
  GlyphPolyline([
    GlyphVertex(2.9, 12),
    GlyphVertex(5.8, 12),
  ], role: GlyphRole.line),
  GlyphPolyline([
    GlyphVertex(18.2, 12),
    GlyphVertex(21.1, 12),
  ], role: GlyphRole.line),
]);

const _queuedGlyph = Glyph([
  GlyphCircle(12, 12, 8),
  GlyphPolyline([
    GlyphVertex(12, 7),
    GlyphVertex(12, 12),
    GlyphVertex(15, 14),
  ], role: GlyphRole.line),
]);
