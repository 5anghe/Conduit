part of 'scope_page.dart';

enum _AppSort {
  original('默认'),
  name('应用名称'),
  recent('安装时间');

  const _AppSort(this.label);

  final String label;
}

class _InstalledApp {
  _InstalledApp(this.package, Map<dynamic, dynamic> app)
    : name = app['name'] as String? ?? package,
      isSystem = app['system'] == true,
      hasInternet = app['hasInternet'] as bool?,
      installedAt = (app['installedAt'] as num?)?.toInt();

  final String package;
  final String name;
  final bool isSystem;
  final bool? hasInternet;
  final int? installedAt;

  late final String searchable = '$name\n$package'.toLowerCase();
}

class _AppRow extends StatelessWidget {
  const _AppRow({
    super.key,
    required this.name,
    required this.subtitle,
    required this.checked,
    required this.icon,
    required this.onChanged,
  });

  final String name;
  final String subtitle;
  final bool checked;
  final Future<Uint8List?>? icon;
  final ValueChanged<bool?>? onChanged;

  @override
  Widget build(BuildContext context) {
    final insets = context.listInsets;
    final change = onChanged;
    return DecorationListItem(
      minHeight: 72,
      contentPadding: EdgeInsetsDirectional.only(
        start: insets.leading,
        end: insets.trailing - Checkbox.edgeInset,
      ),
      leading: _AppIcon(future: icon),
      title: Text(name, maxLines: 1, overflow: TextOverflow.ellipsis),
      subtitle: Text(subtitle, maxLines: 1, overflow: TextOverflow.ellipsis),
      onPressed: change == null ? null : () => change(!checked),
      trailing: Checkbox(value: checked, onChanged: change),
    );
  }
}

class _AppIcon extends StatelessWidget {
  const _AppIcon({required this.future});

  final Future<Uint8List?>? future;

  @override
  Widget build(BuildContext context) => SizedBox.square(
    dimension: 48,
    child: FutureBuilder<Uint8List?>(
      future: future,
      builder: (context, snapshot) {
        const fallback = Center(child: GlyphIcon(AppGlyphs.appsList, size: 24));
        final bytes = snapshot.data;
        return bytes == null
            ? fallback
            : Image.memory(
                bytes,
                fit: BoxFit.contain,
                excludeFromSemantics: true,
                errorBuilder: (_, _, _) => fallback,
              );
      },
    ),
  );
}

class _ScopeImportDialog extends StatefulWidget {
  const _ScopeImportDialog({
    required this.packages,
    required this.missing,
    required this.ignored,
    required this.canApply,
    required this.mode,
    required this.fixedMode,
  });

  final Set<String> packages;
  final Set<String>? missing;
  final Set<String> ignored;
  final bool canApply;
  final _ScopeMode? mode;
  final bool fixedMode;

  @override
  State<_ScopeImportDialog> createState() => _ScopeImportDialogState();
}

class _ScopeImportDialogState extends State<_ScopeImportDialog> {
  late _ScopeMode? _mode = widget.mode;

  @override
  Widget build(BuildContext context) {
    final missing = widget.missing;
    final mode = _mode;
    final noInstalled =
        mode == _ScopeMode.allow &&
        (widget.packages.isEmpty ||
            missing?.containsAll(widget.packages) == true);
    final canApply =
        mode != null &&
        !noInstalled &&
        (mode != _ScopeMode.allow || widget.canApply);
    return AlertDialog(
      title: '预览导入名单',
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 14),
      child: SingleChildScrollView(
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          spacing: 8,
          children: [
            if (widget.fixedMode && mode != null)
              Text(mode.label)
            else ...[
              const Text('选择名单模式'),
              Wrap(
                spacing: 6,
                runSpacing: 6,
                children: [
                  for (final option in [_ScopeMode.allow, _ScopeMode.deny])
                    TonalButton(
                      size: TonalButtonSize.compact,
                      glyph: option == mode ? Glyphs.check : null,
                      label: option.shortLabel,
                      onPressed: () => setState(() => _mode = option),
                    ),
                ],
              ),
              if (mode != null) Text(mode.label),
            ],
            Text('${widget.packages.length} 个有效包名。确认后替换当前名单，保存后生效。'),
            if (noInstalled)
              const Text('名单中没有已安装的应用，无法导入。')
            else if (mode != null && !canApply)
              const Text('这份名单无法导入。')
            else if (missing == null)
              const Text('暂时无法核对安装状态。'),
            for (final package in widget.packages.toList()..sort())
              Text(
                missing?.contains(package) == true ? '$package（未安装）' : package,
              ),
            if (widget.ignored.isNotEmpty)
              Text('已忽略 ${widget.ignored.length} 个无效项'),
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('取消'),
        ),
        TextButton(
          onPressed: canApply ? () => Navigator.of(context).pop(mode) : null,
          child: const Text('应用到名单'),
        ),
      ],
    );
  }
}
