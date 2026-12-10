import 'package:flutter/widgets.dart';
import 'package:prism_ui/icons/icons.dart';
import 'package:prism_ui/prism_ui.dart';

class ResourceScopeBar extends StatelessWidget implements PreferredSizeWidget {
  const ResourceScopeBar({
    super.key,
    required this.title,
    required this.loading,
    required this.actions,
    this.searchHint,
    this.onSearch,
    this.onCloseSearch,
    this.onBack,
  });

  final String title;
  final bool loading;
  final List<Widget> actions;
  final String? searchHint;
  final ValueChanged<String>? onSearch;
  final VoidCallback? onCloseSearch;
  final VoidCallback? onBack;

  @override
  Size get preferredSize => const Size.fromHeight(pageToolbarHeight);

  @override
  Widget build(BuildContext context) {
    final searching = onCloseSearch != null;
    final canPop = onBack != null || ModalRoute.of(context)?.canPop == true;
    final activity = AlwaysStoppedAnimation(loading);
    return ScaffoldBar(
      isCompact: false,
      listenable: activity,
      loading: activity,
      builder: (context) => TonalButtonTheme(
        glass: LiquidGlassScope.of(context),
        child: AppBar(
          titleSpacing: canPop || searching ? 0 : null,
          leading: canPop || searching
              ? Center(
                  child: AppBarActionButton(
                    data: IconButtonData(
                      glyph: searching ? Glyphs.close : Glyphs.chevronBack,
                      tooltip: searching ? '关闭搜索' : '返回',
                      onPressed:
                          onCloseSearch ??
                          onBack ??
                          () => Navigator.of(context).maybePop(),
                    ),
                  ),
                )
              : null,
          title: searching
              ? SearchField(
                  autofocus: true,
                  hintText: searchHint,
                  fill: context.raisedSurfaceLevel.colorOf(context.colorScheme),
                  onChanged: onSearch,
                )
              : Text(title),
          actions: genActions(actions, edge: AppBarActionEdge.icon),
        ),
      ),
    );
  }
}

class ResourceScopeIllustration implements Illustration {
  const ResourceScopeIllustration(this.glyph, {this.isError = false});

  @override
  final Glyph glyph;

  @override
  final bool isError;
}
