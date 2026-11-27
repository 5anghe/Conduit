// SPDX-License-Identifier: GPL-3.0-only
// Profile cards and menus follow FlClash rs, copyright (c) chen08209 and contributors.
// https://github.com/chen08209/FlClash/blob/56a9cf9f9c3aec4bde3a5b50213233904930fed2/lib/views/profiles/profiles.dart
// https://github.com/chen08209/FlClash/blob/56a9cf9f9c3aec4bde3a5b50213233904930fed2/lib/views/profiles/add.dart

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/icons/icons.dart';
import 'package:prism_ui/prism_ui.dart';

import 'app_glyphs.dart';
import 'app_name.dart';
import 'concord_client.dart';
import 'concord_page.dart';
import 'subscription_page.dart';

part 'profile_order_sheet.dart';

class ProfilePage extends StatefulWidget {
  const ProfilePage({
    super.key,
    required this.client,
    required this.onScope,
    required this.onResources,
  });

  final ConcordClient client;
  final VoidCallback onScope;
  final VoidCallback onResources;

  @override
  State<ProfilePage> createState() => _ProfilePageState();
}

class _ProfilePageState extends State<ProfilePage> {
  ({String action, String? id})? _pending;

  ConcordClient get _client => widget.client;
  bool get _canAct => _client.ready && _pending == null;

  Future<void> _perform(
    String action,
    String error, {
    String? id,
    bool document = false,
    Map<String, dynamic> args = const {},
  }) async {
    if (_pending != null || (!_client.ready && (!document || id != null))) {
      return;
    }
    final payload = {if (id != null) 'profileId': id, ...args};
    setState(() => _pending = (action: action, id: id));
    try {
      if (document) {
        await _client.invoke(action, payload);
      } else {
        await _client.command(action, payload);
      }
    } catch (failure) {
      if (mounted) showActionError(context, _profileError(failure, error));
    } finally {
      if (mounted) setState(() => _pending = null);
    }
  }

  void _openSubscription() {
    if (_pending != null) return;
    Navigator.of(context)
        .push(concordRoute<void>((_) => SubscriptionPage(client: _client)));
  }

  void _openOrder(List<_ProfileEntry> profiles) {
    if (!_canAct) return;
    showSheet<void>(
      context: context,
      builder: (_) => _ProfileOrderSheet(client: _client, profiles: profiles),
    );
  }

  Future<void> _delete(_ProfileEntry profile) async {
    if (!_canAct) return;
    final confirmed = await showFloatingDialog<bool>(
      context: context,
      child: Builder(
        builder: (dialog) => ListenableBuilder(
          listenable: _client,
          builder: (context, _) {
            final state = _client.state;
            final current = _profilesFrom(state)
                .where((entry) => entry.id == profile.id)
                .firstOrNull;
            final protected = current?.active == true && _profileInUse(state);
            return AlertDialog(
              title: '删除配置',
              destructive: true,
              child: Text(
                protected
                    ? '「${profile.name}」正在使用。请先切换配置或关闭 VPN。'
                    : '确定删除「${profile.name}」？',
              ),
              actions: [
                TextButton(
                  onPressed: () => Navigator.of(dialog).pop(false),
                  child: const Text('取消'),
                ),
                TextButton(
                  onPressed: !protected && current != null && _canAct
                      ? () => Navigator.of(dialog).pop(true)
                      : null,
                  child: const Text('删除'),
                ),
              ],
            );
          },
        ),
      ),
    );
    if (!mounted || confirmed != true) return;
    final state = _client.state;
    final current = _profilesFrom(state)
        .where((entry) => entry.id == profile.id)
        .firstOrNull;
    if (current == null || (current.active && _profileInUse(state))) return;
    await _perform('deleteProfile', '无法删除配置，请重试', id: profile.id);
  }

  List<PopupMenuItem> _addMenu() => [
    PopupMenuItem(
      glyph: AppGlyphs.importFile,
      label: '从文件导入',
      onPressed: () => _perform('pickProfile', '无法导入配置文件，请重试', document: true),
    ),
    PopupMenuItem(
      glyph: AppGlyphs.link,
      label: '从订阅链接导入',
      onPressed: _openSubscription,
    ),
  ];

  List<PopupMenuItem> _profileMenu(_ProfileEntry profile) => [
    PopupMenuItem(
      glyph: AppGlyphs.importFile,
      label: '从文件导入到该配置',
      onPressed: () => _perform(
        'pickProfile',
        '无法替换配置文件，请重试',
        id: profile.id,
        document: true,
      ),
    ),
    if (profile.hasSubscription)
      PopupMenuItem(
        glyph: AppGlyphs.sync,
        label: '刷新订阅',
        onPressed: () =>
            _perform('refreshProfile', '无法刷新订阅，请重试', id: profile.id),
      ),
    PopupMenuItem(
      glyph: _exportGlyph,
      label: '导出原始配置',
      onPressed: () => _perform(
        'exportProfile',
        '无法导出配置原文，请重试',
        id: profile.id,
        document: true,
      ),
    ),
    PopupMenuItem(
      danger: true,
      label: '删除配置',
      onPressed: () => _delete(profile),
    ),
  ];

  Widget _profileCard(_ProfileEntry profile, {required bool running}) {
    final menu = _canAct ? _profileMenu(profile) : null;
    final busy =
        _pending?.id == profile.id ||
        (_pending?.action == 'refreshAllProfiles' && profile.hasSubscription);
    return ContextMenuRegion(
      menuItems: menu,
      child: Card(
        radius: AppCorner.xl,
        inert: profile.active,
        isSelected: profile.active,
        enterActionsOnRight: true,
        onPressed: _canAct && !profile.active
            ? () => _perform('selectProfile', '无法切换配置，请重试', id: profile.id)
            : null,
        child: ListRow(
          leading: GlyphIcon(
            profile.hasSubscription ? AppGlyphs.link : AppGlyphs.profiles,
            size: 22,
          ),
          title: Text(
            profile.name,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
          ),
          subtitle: Text(
            [
              profile.sourceLabel,
              if (profile.active) (running ? '使用中' : '当前配置'),
              if (profile.updatedAt case final time?) formatSnapshotDate(time),
            ].join(' · '),
            maxLines: 2,
            overflow: TextOverflow.ellipsis,
          ),
          trailing: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              if (profile.active) const SelectionBadge(size: 20),
              AnimatedSwitcher(
                duration: context.motionDuration(commonDuration),
                child: busy
                    ? const SizedBox.square(
                        dimension: 40,
                        child: Center(child: ActivityIndicator(size: 20)),
                      )
                    : AppBarActionButton(
                        data: IconButtonData(
                          glyph: Glyphs.more,
                          tooltip: '${profile.name}的操作',
                          onPressed: null,
                          menuItems: menu == null ? null : () => menu,
                        ),
                      ),
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _profileCards(List<_ProfileEntry> profiles, bool running) {
    return LayoutBuilder(
      builder: (context, constraints) {
        const gap = 8.0;
        final width = constraints.maxWidth >= 520
            ? (constraints.maxWidth - gap) / 2
            : constraints.maxWidth;
        return Wrap(
          spacing: gap,
          runSpacing: gap,
          children: [
            for (final profile in profiles)
              SizedBox(
                key: ValueKey(profile.id),
                width: width,
                child: _profileCard(profile, running: running),
              ),
          ],
        );
      },
    );
  }

  List<Widget> _settings(Map<String, dynamic> state, _ProfileEntry? active) {
    final resources = state['resources'];
    String? resourceSummary;
    if (resources is List && state['resourcesNextOffset'] == null) {
      final rows = resources.whereType<Map>();
      final proxies = rows.where((row) => row['kind'] == 'proxy').length;
      final rules = rows.where((row) => row['kind'] == 'rule').length;
      resourceSummary = '$proxies 个节点源 · $rules 个规则集';
    }
    final scope = [
      if (state['followYaml'] == true) '跟随 YAML',
      if (switch (state['scope']) {
            'allow' => '白名单',
            'deny' => '黑名单',
            'all' => '全部应用',
            _ => null,
          }
          case final label?)
        label,
    ];
    return [
      const SectionTitle('当前配置设置'),
      if (active != null && active.hasSubscription) ...[
        Card(
          inert: true,
          radius: AppCorner.lg,
          child: ListRow(
            title: const Text('运行时自动刷新配置'),
            trailing: Switch(
              value: state['autoUpdate'] == true,
              onChanged: _canAct
                  ? (enabled) => _perform(
                      'setAutoUpdate',
                      '无法更改自动刷新设置，请重试',
                      id: active.id,
                      args: {'enabled': enabled},
                    )
                  : null,
              semanticLabel: '运行时自动刷新配置',
            ),
          ),
        ),
        const SizedBox(height: 8),
      ],
      ActionCard(
        title: '分应用代理',
        subtitle: scope.isEmpty ? null : scope.join(' · '),
        glyph: AppGlyphs.appsList,
        opensPage: true,
        onPressed: widget.onScope,
      ),
      const SizedBox(height: 8),
      ActionCard(
        title: '资源',
        subtitle: resourceSummary,
        glyph: AppGlyphs.resources,
        opensPage: true,
        onPressed: widget.onResources,
      ),
    ];
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: _client,
      builder: (context, _) {
        final state = _client.state;
        final profiles = _profilesFrom(state);
        final active = profiles.where((entry) => entry.active).firstOrNull;
        final hasProfile =
            active != null ||
            (state['profiles'] is! List && state['hasProfile'] == true);
        final feedback = {
          for (final message in [
            ...snapshotMessages(state, 'message'),
            ...snapshotMessages(state, 'warnings'),
          ])
            _hideProfileLinks(message),
        };
        return ConcordPage(
          title: '配置',
          storageKey: const PageStorageKey('profile'),
          actions: [
            if (profiles.isNotEmpty) ...[
              AppBarActionButton(
                data: IconButtonData(
                  glyph: AppGlyphs.sync,
                  tooltip: '刷新全部订阅',
                  isLoading: _pending?.action == 'refreshAllProfiles',
                  onPressed:
                      _canAct && profiles.any((entry) => entry.hasSubscription)
                      ? () => _perform('refreshAllProfiles', '部分或全部订阅刷新失败，请重试')
                      : null,
                ),
              ),
              AppBarActionButton(
                data: IconButtonData(
                  glyph: Glyphs.sort,
                  tooltip: '配置排序',
                  onPressed: _canAct && profiles.length > 1
                      ? () => _openOrder(profiles)
                      : null,
                ),
              ),
            ],
            AppBarActionButton(
              data: IconButtonData(
                glyph: _addGlyph,
                tooltip: '添加配置',
                onPressed: null,
                menuItems: _pending == null ? _addMenu : null,
              ),
            ),
          ],
          children: [
            if (profiles.isNotEmpty)
              _profileCards(profiles, state['running'] == true)
            else if (_client.ready)
              Card(
                inert: true,
                radius: AppCorner.xl,
                child: ListRow(
                  leading: const GlyphIcon(AppGlyphs.profiles, size: 24),
                  title: const Text('暂无配置'),
                  subtitle: const Text('也可在文件管理器中分享 YAML 文件到 $appName。'),
                ),
              )
            else
              const ListRow(
                leading: ActivityIndicator(size: 20),
                title: Text('等待配置状态…'),
              ),
            if (feedback.isNotEmpty)
              Padding(
                padding: const EdgeInsets.fromLTRB(4, 12, 4, 0),
                child: Semantics(
                  liveRegion: true,
                  child: SelectableText(
                    feedback.join('\n'),
                    style: AppTextStyle.footnote
                        .of(context)
                        .copyWith(color: context.colorScheme.onSurfaceVariant),
                  ),
                ),
              ),
            if (hasProfile) ..._settings(state, active),
          ],
        );
      },
    );
  }
}

class _ProfileEntry {
  _ProfileEntry(this.id, Map<dynamic, dynamic> values, {required this.active})
    : name = _profileName(values['name']),
      hasSubscription = values['hasSubscription'] == true,
      sourceLabel = _profileSourceLabel(values),
      updatedAt = switch (values['updatedAt']) {
        final int time when time > 0 && time <= 8640000000000000 => time,
        _ => null,
      };

  final String id;
  final String name;
  final bool active;
  final bool hasSubscription;
  final String sourceLabel;
  final int? updatedAt;
}

List<_ProfileEntry> _profilesFrom(Map<String, dynamic> state) {
  final active = state['profileId'];
  final entries = state['profiles'];
  if (entries is! List) {
    if (state['hasProfile'] != true || active is! String || active.isEmpty) {
      return const [];
    }
    final source = snapshotText(state, 'source').toLowerCase();
    return [
      _ProfileEntry(active, {
        ...state,
        'hasSubscription':
            state['hasSubscription'] == true ||
            source.startsWith('http://') ||
            source.startsWith('https://'),
      }, active: true),
    ];
  }
  return [
    for (final row in entries.whereType<Map>())
      if (row['id'] case final String id when id.isNotEmpty)
        _ProfileEntry(
          id,
          row,
          active: active is String ? active == id : row['active'] == true,
        ),
  ];
}

bool _profileInUse(Map<String, dynamic> state) =>
    state['running'] == true ||
    switch (state['phase']) {
      'starting' || 'running' || 'switching' || 'stopping' => true,
      _ => false,
    };

String _profileSourceLabel(Map<dynamic, dynamic> values) {
  if (values['source'] == 'localReplacement') return '本地替换';
  if (values['hasSubscription'] != true) return '本地文件';
  final source = values['source'];
  final uri = source is String ? Uri.tryParse(source) : null;
  if (uri != null &&
      (uri.scheme == 'http' || uri.scheme == 'https') &&
      uri.host.isNotEmpty) {
    return '订阅 · ${uri.host}';
  }
  return '订阅';
}

final _profileLink = RegExp(
  r'''[a-z][a-z0-9+.-]*://[^\s<>"'，。；、）]+''',
  caseSensitive: false,
);

String _hideProfileLinks(String text) =>
    text.replaceAll(_profileLink, '[链接已隐藏]');

String _profileName(Object? name) =>
    name is String && name.trim().isNotEmpty && !_profileLink.hasMatch(name)
    ? name.trim()
    : '未命名配置';

String _profileError(Object error, String fallback) {
  final message = error is PlatformException ? error.message : null;
  return message == null || message.trim().isEmpty
      ? fallback
      : _hideProfileLinks(message);
}

const _addGlyph = Glyph([
  GlyphCircle(12, 12, 8.5),
  GlyphPolyline([
    GlyphVertex(8, 12),
    GlyphVertex(16, 12),
  ], role: GlyphRole.detail),
  GlyphPolyline([
    GlyphVertex(12, 8),
    GlyphVertex(12, 16),
  ], role: GlyphRole.detail),
]);

const _exportGlyph = Glyph([
  GlyphPolyline([
    GlyphVertex(5, 13),
    GlyphVertex(5, 20, 2),
    GlyphVertex(19, 20, 2),
    GlyphVertex(19, 13),
  ], role: GlyphRole.line),
  GlyphPolyline([
    GlyphVertex(8, 8),
    GlyphVertex(12, 4, 0.5),
    GlyphVertex(16, 8),
  ], role: GlyphRole.line),
  GlyphPolyline([
    GlyphVertex(12, 4),
    GlyphVertex(12, 15),
  ], role: GlyphRole.line),
]);
