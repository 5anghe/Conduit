part of 'profile_page.dart';

class _ProfileOrderSheet extends StatefulWidget {
  const _ProfileOrderSheet({required this.client, required this.profiles});

  final ConcordClient client;
  final List<_ProfileEntry> profiles;

  @override
  State<_ProfileOrderSheet> createState() => _ProfileOrderSheetState();
}

class _ProfileOrderSheetState extends State<_ProfileOrderSheet> {
  late final _draft = widget.profiles.toList();
  ScrollController? _scroll;
  bool _saving = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _scroll ??= sheetScrollController(context);
  }

  @override
  void dispose() {
    _scroll?.dispose();
    super.dispose();
  }

  void _sort(Comparator<_ProfileEntry> compare) {
    final positions = {
      for (final (index, entry) in _draft.indexed) entry.id: index,
    };
    setState(() {
      _draft.sort((a, b) {
        final result = compare(a, b);
        return result != 0
            ? result
            : positions[a.id]!.compareTo(positions[b.id]!);
      });
    });
  }

  Future<void> _save() async {
    if (_saving || !widget.client.ready) return;
    setState(() => _saving = true);
    try {
      await widget.client.command('saveProfileOrder', {
        'ids': [for (final entry in _draft) entry.id],
        'previousIds': [for (final entry in widget.profiles) entry.id],
      });
      if (mounted && ModalRoute.of(context)?.isCurrent == true) {
        Navigator.of(context).pop();
      }
    } catch (error) {
      if (mounted) {
        showActionError(context, _profileError(error, '无法保存配置排序，请重试'));
      }
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Widget _row(int index) {
    final entry = _draft[index];
    return ReorderDragStartListener(
      key: ValueKey(entry.id),
      index: index,
      enabled: !_saving,
      child: ItemPositionProvider(
        position: ItemPosition.get(index, _draft.length),
        child: DecorationListItem(
          title: Text(entry.name, maxLines: 1, overflow: TextOverflow.ellipsis),
          trailing: SortHandle(index: index),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    const idle = AlwaysStoppedAnimation(false);
    final compact = ScaffoldSurface.of(context).isCompact;
    return PopScope<void>(
      canPop: !_saving,
      child: PrismScaffold(
        bar: ScaffoldBar(
          isCompact: compact,
          listenable: idle,
          loading: idle,
          builder: (context) => TonalButtonTheme(
            glass: LiquidGlassScope.of(context),
            child: AppBar(
              title: const Text('配置排序'),
              titleTextStyle: AppTextStyle.headline.of(context),
              toolbarHeight: compact ? sheetToolbarHeight : null,
              leading: Center(
                child: AppBarActionButton(
                  data: IconButtonData(
                    glyph: Glyphs.close,
                    tooltip: '取消排序',
                    onPressed: _saving
                        ? null
                        : () => Navigator.of(context).maybePop(),
                  ),
                ),
              ),
              actions: genActions([
                ListenableBuilder(
                  listenable: widget.client,
                  builder: (context, _) => AppBarActionButton(
                    data: IconButtonData(
                      glyph: Glyphs.check,
                      tooltip: '保存排序',
                      isLoading: _saving,
                      onPressed: widget.client.ready ? _save : null,
                    ),
                  ),
                ),
              ], edge: AppBarActionEdge.icon),
            ),
          ),
        ),
        body: Builder(
          builder: (context) => PrismReorderableListView(
            controller: _scroll,
            padding: EdgeInsets.fromLTRB(
              16,
              context.contentTopPadding,
              16,
              context.bottomInset + 16,
            ),
            header: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Wrap(
                  spacing: 8,
                  children: [
                    TextButton(
                      onPressed: _saving
                          ? null
                          : () => _sort(
                              (a, b) => a.name.toLowerCase().compareTo(
                                b.name.toLowerCase(),
                              ),
                            ),
                      child: const Text('按名称'),
                    ),
                    TextButton(
                      onPressed: _saving
                          ? null
                          : () => _sort(
                              (a, b) => (b.updatedAt ?? 0).compareTo(
                                a.updatedAt ?? 0,
                              ),
                            ),
                      child: const Text('按最近更新'),
                    ),
                  ],
                ),
                const SectionTitle('长按条目拖动排序'),
              ],
            ),
            itemCount: _draft.length,
            itemBuilder: (_, index) => _row(index),
            onReorderItem: (oldIndex, newIndex) => setState(() {
              _draft.insert(newIndex, _draft.removeAt(oldIndex));
            }),
            proxyDecorator: commonProxyDecorator,
          ),
        ),
      ),
    );
  }
}
