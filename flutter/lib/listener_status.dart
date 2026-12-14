import 'dart:async';

import 'package:flutter/widgets.dart';
import 'package:prism_ui/icons/icons.dart';
import 'package:prism_ui/prism_ui.dart';

import 'app_glyphs.dart';
import 'concord_client.dart';
import 'concord_page.dart';

Map<String, dynamic> _snapshot(ConcordClient client) {
  final data = client.state['listeners'];
  return data is Map<String, dynamic> ? data : const {};
}

List<Map<String, dynamic>> _rows(Object? data) => data is List
    ? data.whereType<Map<String, dynamic>>().toList(growable: false)
    : const [];

class ListenerStatusCard extends StatelessWidget {
  const ListenerStatusCard({super.key, required this.client});

  final ConcordClient client;

  @override
  Widget build(BuildContext context) {
    final snapshot = _snapshot(client);
    final failures = snapshotMessages(snapshot, 'failures');
    final alarm = client.ready && failures.isNotEmpty;
    final color = alarm ? context.colorScheme.error : null;
    final retrying = snapshot['retrying'] == true;
    final summary = !client.ready
        ? '等待服务连接'
        : alarm
        ? (retrying ? '正在重试 DNS 监听' : failures.first.split('\n').first)
        : '查看监听端口和故障历史';
    return Semantics(
      liveRegion: alarm,
      child: Card(
        onPressed: () => unawaited(
          Navigator.of(context).push(
            concordRoute<void>((_) => _ListenerStatusPage(client: client)),
          ),
        ),
        radius: AppCorner.lg,
        child: ListRow(
          leading: GlyphIcon(
            alarm ? AppGlyphs.warning : AppGlyphs.latency,
            size: 21,
            color: color,
          ),
          title: Text(
            alarm ? '${failures.length} 项服务异常' : '服务状态',
            style: TextStyle(color: color),
          ),
          subtitle: Text(summary, maxLines: 2, overflow: TextOverflow.ellipsis),
          trailing: const GlyphIcon(Glyphs.chevronForward, size: 16),
        ),
      ),
    );
  }
}

class _ListenerStatusPage extends StatelessWidget {
  const _ListenerStatusPage({required this.client});

  final ConcordClient client;

  Future<void> _clear(BuildContext context) async {
    final confirmed = await showFloatingDialog<bool>(
      context: context,
      child: Builder(
        builder: (dialog) => AlertDialog(
          title: '清空故障历史',
          destructive: true,
          child: const Text('删除本机保存的全部故障记录？当前故障会继续显示。'),
          actions: [
            TextButton(
              onPressed: () => Navigator.of(dialog).pop(false),
              child: const Text('取消'),
            ),
            TextButton(
              onPressed: () => Navigator.of(dialog).pop(true),
              child: const Text('清空'),
            ),
          ],
        ),
      ),
    );
    if (!context.mounted || confirmed != true) return;
    try {
      await client.command('clearListenerHistory');
    } catch (_) {
      if (context.mounted) showActionError(context, '清空失败，请重试');
    }
  }

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: client,
    builder: (context, _) {
      final data = _snapshot(client);
      final history = _rows(data['history']);
      final failures = snapshotMessages(data, 'failures');
      final services = _rows(data['services']);
      final note = AppTextStyle.footnote
          .of(context)
          .copyWith(color: context.colorScheme.onSurfaceVariant);
      return ConcordPage(
        title: '服务状态',
        onBack: () => Navigator.of(context).pop(),
        children: [
          if (!client.ready || services.isEmpty)
            const Text('等待核心上报服务状态…')
          else ...[
            if (failures.isNotEmpty) ...[
              const SectionTitle('当前故障'),
              if (data['retrying'] == true) const Text('正在重试 DNS 监听…'),
              for (final message in failures)
                _detail(context, message, active: true),
            ],
            const SectionTitle('监听服务'),
            Card(
              inert: true,
              radius: AppCorner.lg,
              child: Column(
                children: [for (final row in services) _service(context, row)],
              ),
            ),
            const SizedBox(height: 8),
            Text('状态来自内核。未报告异常时，节点仍可能因网络问题无法连接。', style: note),
          ],
          const SectionTitle('故障历史'),
          if (data['saveFailed'] == true)
            Text(
              '故障历史未能保存，重启后可能丢失。',
              style: note.copyWith(color: context.colorScheme.error),
            ),
          if (history.isEmpty)
            Text('暂无故障记录', style: note)
          else ...[
            for (final row in history)
              _detail(context, snapshotText(row, 'message'), record: row),
            TextButton(
              onPressed: client.ready ? () => _clear(context) : null,
              child: const Text('清空故障历史'),
            ),
          ],
        ],
      );
    },
  );

  Widget _service(BuildContext context, Map<String, dynamic> row) {
    final name = switch (row['service']) {
      'dns' => 'DNS',
      'mixed' => 'Mixed',
      'http' => 'HTTP',
      'socks' => 'SOCKS',
      _ => '其他',
    };
    final status = switch (row['status']) {
      'failed' => '监听失败',
      'configured' => '未报告异常',
      'disabled' => '未启用',
      'stopped' => 'VPN 已停止',
      'starting' => '启动中',
      _ => '状态未知',
    };
    final port = row['port'];
    return ListRow(
      title: Text(port is int ? '$name · $port' : name),
      trailing: Text(
        status,
        style: AppTextStyle.footnote
            .of(context)
            .copyWith(
              color: row['status'] == 'failed'
                  ? context.colorScheme.error
                  : context.colorScheme.onSurfaceVariant,
            ),
      ),
    );
  }

  Widget _detail(
    BuildContext context,
    String message, {
    Map<String, dynamic>? record,
    bool active = false,
  }) {
    final at = record?['at'];
    final recovered = record?['recoveredAt'];
    final note = AppTextStyle.footnote.of(context);
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Card(
        inert: true,
        radius: AppCorner.lg,
        child: Padding(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              if (at is int) ...[
                Text(
                  _time(at),
                  style: note.copyWith(
                    color: context.colorScheme.onSurfaceVariant,
                  ),
                ),
                const SizedBox(height: 6),
              ],
              SelectableText(
                message,
                style: active
                    ? note.copyWith(color: context.colorScheme.error)
                    : note,
              ),
              if (recovered is int) ...[
                const SizedBox(height: 6),
                Text(
                  '已恢复 · ${_time(recovered)}',
                  style: note.copyWith(color: context.colorScheme.success),
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }

  String _time(int value) {
    final seconds = DateTime.fromMillisecondsSinceEpoch(value).second;
    return '${formatSnapshotDate(value)}:${seconds.toString().padLeft(2, '0')}';
  }
}
