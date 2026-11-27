import 'package:flutter/widgets.dart';
import 'package:prism_ui/icons/icons.dart';
import 'package:prism_ui/prism_ui.dart';

class ConcordPage extends StatelessWidget {
  const ConcordPage({
    super.key,
    required this.title,
    required this.children,
    this.onBack,
    this.actions = const [],
    this.storageKey,
  });

  final String title;
  final List<Widget> children;
  final VoidCallback? onBack;
  final List<Widget> actions;
  final PageStorageKey<String>? storageKey;

  @override
  Widget build(BuildContext context) {
    const idle = AlwaysStoppedAnimation(false);
    final back = onBack;
    return PrismScaffold(
      bar: ScaffoldBar(
        isCompact: false,
        listenable: idle,
        loading: idle,
        builder: (context) => TonalButtonTheme(
          glass: LiquidGlassScope.of(context),
          child: AppBar(
            title: Text(title),
            titleTextStyle:
                (back == null ? AppTextStyle.pageTitle : AppTextStyle.headline)
                    .of(context),
            leading: back == null
                ? null
                : Center(
                    child: AppBarActionButton(
                      data: IconButtonData(
                        glyph: Glyphs.chevronBack,
                        tooltip: '返回',
                        onPressed: back,
                      ),
                    ),
                  ),
            titleSpacing: back == null ? null : 0,
            actions: genActions(actions, edge: AppBarActionEdge.icon),
          ),
        ),
      ),
      body: Builder(
        builder: (context) {
          final safe = MediaQuery.paddingOf(context);
          final inset = BottomInsetScope.of(context);
          return ListView(
            key: storageKey,
            padding: EdgeInsets.only(
              top: safe.top + 12,
              bottom: (inset > safe.bottom ? inset : safe.bottom) + 16,
            ),
            keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
            children: [
              Center(
                child: ConstrainedBox(
                  constraints: const BoxConstraints(maxWidth: 560),
                  child: Padding(
                    padding: const EdgeInsets.symmetric(horizontal: 16),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: children,
                    ),
                  ),
                ),
              ),
            ],
          );
        },
      ),
    );
  }
}

class SectionTitle extends StatelessWidget {
  const SectionTitle(this.title, {super.key});

  final String title;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.fromLTRB(4, 18, 4, 8),
      child: Semantics(
        header: true,
        child: Text(
          title,
          style: AppTextStyle.footnote
              .of(context, emphasized: true)
              .copyWith(color: context.colorScheme.onSurfaceVariant),
        ),
      ),
    );
  }
}

class ActionCard extends StatelessWidget {
  const ActionCard({
    super.key,
    required this.title,
    required this.glyph,
    this.subtitle,
    this.onPressed,
    this.opensPage = false,
  });

  final String title;
  final Glyph glyph;
  final String? subtitle;
  final VoidCallback? onPressed;
  final bool opensPage;

  @override
  Widget build(BuildContext context) {
    final detail = subtitle;
    return Card(
      onPressed: onPressed,
      radius: AppCorner.lg,
      child: ListRow(
        leading: GlyphIcon(glyph, size: 21),
        title: Text(title),
        subtitle: detail == null ? null : Text(detail),
        trailing: opensPage
            ? const GlyphIcon(Glyphs.chevronForward, size: 16)
            : null,
      ),
    );
  }
}

void showActionError(BuildContext context, String message) {
  if (context.mounted) {
    BannerHost.maybeOf(context)?.show(message, level: BannerLevel.error);
  }
}

String snapshotText(Map<String, dynamic> state, String key) =>
    state[key] is String ? state[key] as String : '';

List<String> snapshotMessages(Map<String, dynamic> state, String key) {
  final value = state[key];
  if (value is String) return value.trim().isEmpty ? const [] : [value];
  if (value is! List) return const [];
  return value
      .map((entry) => entry is Map ? entry['message'] : entry)
      .whereType<String>()
      .where((message) => message.trim().isNotEmpty)
      .toList(growable: false);
}

String formatSnapshotDate(int milliseconds) {
  final date = DateTime.fromMillisecondsSinceEpoch(milliseconds);
  String pad(int value) => value.toString().padLeft(2, '0');
  return '${date.year}-${pad(date.month)}-${pad(date.day)} '
      '${pad(date.hour)}:${pad(date.minute)}';
}

Route<T> concordRoute<T>(WidgetBuilder builder) => CardPageRoute<T>(
  builder: (context) => KeyboardInsetHold(child: builder(context)),
);
