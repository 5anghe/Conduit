import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/icons/icons.dart';
import 'package:prism_ui/prism_ui.dart';

import 'app_glyphs.dart';
import 'app_name.dart';
import 'concord_client.dart';
import 'concord_page.dart';
import 'listener_status.dart';
import 'vpn_power_button.dart';

class HomePage extends StatefulWidget {
  const HomePage({super.key, required this.client, required this.onProfiles});

  final ConcordClient client;
  final VoidCallback onProfiles;

  @override
  State<HomePage> createState() => _HomePageState();
}

enum _PowerAction {
  start('start', '正在启动 VPN'),
  stop('stop', '正在关闭 VPN'),
  settings('stop', '正在打开系统 VPN 设置');

  const _PowerAction(this.method, this.busyLabel);

  final String method;
  final String busyLabel;
}

class _HomePageState extends State<HomePage> {
  static const _modes = [('rule', '规则'), ('direct', '直连'), ('global', '全局')];

  _PowerAction? _sendingPower;
  ({bool running, Object? phase})? _awaitingPowerState;
  Timer? _powerStateTimeout;
  bool _retryPending = false;
  Object? _systemProxyCommand;

  ({bool running, Object? phase}) get _powerState {
    final state = widget.client.state;
    return (running: state['running'] == true, phase: state['phase']);
  }

  _PowerAction? get _powerAction =>
      _sendingPower ??
      switch (_awaitingPowerState?.running) {
        true => _PowerAction.stop,
        false => _PowerAction.start,
        null => null,
      };

  @override
  void initState() {
    super.initState();
    widget.client.addListener(_snapshotChanged);
  }

  @override
  void didUpdateWidget(HomePage oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.client != widget.client) {
      oldWidget.client.removeListener(_snapshotChanged);
      _systemProxyCommand = null;
      _clearPowerStateWait();
      widget.client.addListener(_snapshotChanged);
    }
  }

  @override
  void dispose() {
    widget.client.removeListener(_snapshotChanged);
    _clearPowerStateWait();
    super.dispose();
  }

  void _clearPowerStateWait() {
    _awaitingPowerState = null;
    _powerStateTimeout?.cancel();
    _powerStateTimeout = null;
  }

  void _snapshotChanged() {
    if (!widget.client.ready) _systemProxyCommand = null;
    if (!widget.client.ready || _powerState != _awaitingPowerState) {
      _clearPowerStateWait();
    }
    setState(() {});
  }

  Future<void> _onPowerPressed() async {
    final client = widget.client;
    final power = _powerState;
    if (!client.ready || _powerAction != null || power.phase == 'starting') {
      return;
    }
    if (!power.running && client.state['hasProfile'] != true) {
      widget.onProfiles();
      return;
    }
    final action = switch ((power.running, client.state['alwaysOn'] == true)) {
      (true, true) => _PowerAction.settings,
      (true, false) => _PowerAction.stop,
      (false, _) => _PowerAction.start,
    };
    setState(() {
      _sendingPower = action;
      if (action != _PowerAction.settings) _awaitingPowerState = power;
    });
    try {
      await client.invoke(action.method);
      if (mounted && _awaitingPowerState != null) {
        // The native reply acknowledges dispatch before the service publishes its state.
        _powerStateTimeout = Timer(const Duration(seconds: 5), () {
          setState(_clearPowerStateWait);
          showActionError(context, '未收到 VPN 状态更新，请重试');
        });
      }
    } on PlatformException catch (error) {
      _clearPowerStateWait();
      if (mounted) {
        showActionError(
          context,
          error.message ?? (power.running ? '无法关闭 VPN' : '无法启动 VPN'),
        );
      }
    } on MissingPluginException {
      _clearPowerStateWait();
      if (mounted) showActionError(context, '暂未连接服务，请重试');
    } finally {
      if (mounted) setState(() => _sendingPower = null);
    }
  }

  Future<void> _retry() async {
    if (_retryPending) return;
    setState(() => _retryPending = true);
    try {
      await widget.client.invoke('retry');
    } catch (_) {
      if (mounted) showActionError(context, '无法连接服务，请重试');
    } finally {
      if (mounted) setState(() => _retryPending = false);
    }
  }

  Future<void> _setMode(
    ConcordClient client,
    String? profileId,
    String mode,
  ) async {
    bool isCurrent() =>
        mounted &&
        client == widget.client &&
        client.state['profileId'] == profileId;
    if (!isCurrent() || !client.ready || client.state['hasProfile'] != true) {
      return;
    }
    try {
      await client.command('mode', {
        'mode': mode,
        if (profileId != null) 'profileId': profileId,
      });
    } catch (_) {
      if (isCurrent()) showActionError(context, '无法切换出站模式，请重试');
    }
  }

  Future<void> _setSystemProxy(bool enabled) async {
    final client = widget.client;
    if (!client.ready || _systemProxyCommand != null) return;
    final command = Object();
    setState(() => _systemProxyCommand = command);
    bool isCurrent() => mounted && _systemProxyCommand == command;
    try {
      await client.command('setSystemProxy', {'enabled': enabled});
    } on PlatformException catch (error) {
      if (isCurrent()) {
        showActionError(context, error.message ?? '无法更新系统代理，请重试');
      }
    } on MissingPluginException {
      if (isCurrent()) showActionError(context, '暂未连接服务，请重试');
    } finally {
      if (isCurrent()) setState(() => _systemProxyCommand = null);
    }
  }

  Widget _systemProxyCard({required bool running, required bool starting}) {
    final client = widget.client;
    final state = client.ready ? client.state['systemProxy'] : null;
    final settings = state is Map<String, dynamic> ? state : null;
    final supported = settings?['supported'] == true;
    final enabled = settings?['enabled'] == true;
    final active = settings?['active'] == true;
    final port = settings?['port'];
    final reason = settings?['reason'];
    final pending = _systemProxyCommand != null;
    final status = switch ((
      settings != null,
      supported,
      active,
      enabled,
      running,
    )) {
      (false, _, _, _, _) => client.ready ? '正在读取系统代理状态…' : '连接服务后可调整',
      (_, false, _, _, _) => '系统代理不可用',
      (_, _, true, _, _) => port is int ? '已生效 · 端口 $port' : '已生效',
      (_, _, _, true, true) => '期望开启 · 未生效',
      (_, _, _, true, false) => '期望开启 · VPN 启动后应用',
      _ => '已关闭',
    };
    return Card(
      inert: true,
      radius: AppCorner.lg,
      child: ListRow(
        title: const Text('系统代理'),
        subtitle: Text(
          [
            if (pending) '正在更新系统代理…' else status,
            if (reason is String && reason.isNotEmpty) reason,
            if (supported && (running || starting)) '切换时 VPN 可能短暂中断',
          ].join('\n'),
        ),
        trailing: Switch(
          value: enabled,
          onChanged: supported && !pending && !starting
              ? _setSystemProxy
              : null,
          semanticLabel: '系统代理',
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final client = widget.client;
    final state = client.state;
    final ready = client.ready;
    final running = _powerState.running;
    final alwaysOn = running && state['alwaysOn'] == true;
    final phase = state['phase'];
    final hasProfile = state['hasProfile'] == true;
    final profileId = state['profileId'] as String?;
    final name = snapshotText(state, 'name');
    final mode = snapshotText(state, 'mode');
    final warnings = snapshotMessages(state, 'warnings');
    final messages = snapshotMessages(state, 'message');
    final canSetMode = ready && hasProfile;
    final busyLabel =
        _powerAction?.busyLabel ??
        (ready && phase == 'starting' ? _PowerAction.start.busyLabel : null);
    final vpnAction = switch ((alwaysOn, running, ready && !hasProfile)) {
      (true, _, _) => '打开系统 VPN 设置',
      (_, true, _) => '关闭 VPN',
      (_, _, true) => '添加配置以开启 VPN',
      _ => '开启 VPN',
    };
    final detail = warnings.isNotEmpty
        ? '${warnings.length} 条配置提示'
        : hasProfile
        ? '当前配置'
        : '从本地文件或订阅链接导入';

    return ConcordPage(
      title: appName,
      storageKey: const PageStorageKey('home'),
      children: [
        if (!ready) ...[
          Card(
            inert: true,
            radius: AppCorner.lg,
            child: ListRow(
              leading: _retryPending
                  ? const ActivityIndicator(size: 20)
                  : const GlyphIcon(AppGlyphs.sync, size: 20),
              title: Semantics(
                liveRegion: true,
                child: Text(
                  client.binding == 'unavailable' ? '暂未连接服务' : '正在连接服务…',
                ),
              ),
              trailing: TextButton(
                onPressed: _retryPending ? null : _retry,
                child: const Text('重试'),
              ),
            ),
          ),
          const SizedBox(height: 12),
        ],
        VpnPowerButton(
          running: running,
          label: vpnAction,
          busyLabel: busyLabel,
          onPressed: ready && busyLabel == null ? _onPowerPressed : null,
        ),
        if (ready && alwaysOn) const _HomeNote('始终开启 · 在系统 VPN 设置中关闭'),
        if (messages.isNotEmpty)
          _HomeNote(messages.join('\n'), isError: phase == 'error'),
        const SizedBox(height: 12),
        ListenerStatusCard(client: client),
        const SectionTitle('出站模式'),
        ExcludeFocus(
          excluding: !canSetMode,
          child: IgnorePointer(
            ignoring: !canSetMode,
            child: Opacity(
              opacity: canSetMode ? 1 : 0.45,
              child: SegmentedControl<String>(
                segments: _modes,
                value: mode,
                onChanged: (mode) => _setMode(client, profileId, mode),
              ),
            ),
          ),
        ),
        const SizedBox(height: 16),
        _systemProxyCard(running: running, starting: phase == 'starting'),
        const SizedBox(height: 8),
        ActionCard(
          glyph: AppGlyphs.profiles,
          title: hasProfile ? (name.isEmpty ? '当前配置' : name) : '添加配置',
          subtitle: detail,
          onPressed: widget.onProfiles,
          opensPage: true,
        ),
      ],
    );
  }
}

class _HomeNote extends StatelessWidget {
  const _HomeNote(this.text, {this.isError = false});

  final String text;
  final bool isError;

  @override
  Widget build(BuildContext context) {
    final colors = context.colorScheme;
    return Padding(
      padding: const EdgeInsets.fromLTRB(4, 8, 4, 0),
      child: Semantics(
        liveRegion: isError,
        child: Text(
          text,
          style: AppTextStyle.footnote
              .of(context)
              .copyWith(
                color: isError ? colors.error : colors.onSurfaceVariant,
              ),
        ),
      ),
    );
  }
}
