// SPDX-License-Identifier: GPL-3.0-only
// Tab fade adapted from FlClash rs, copyright (c) chen08209 and contributors.
// https://github.com/chen08209/FlClash/blob/56a9cf9f9c3aec4bde3a5b50213233904930fed2/lib/pages/home.dart

import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/prism_ui.dart';

import 'app_glyphs.dart';
import 'app_name.dart';
import 'concord_client.dart';
import 'concord_page.dart';
import 'concord_theme.dart';
import 'home_page.dart';
import 'profile_page.dart';
import 'proxy_page.dart';
import 'resources_page.dart';
import 'scope_page.dart';

void main() => runApp(const ConcordApp());

class ConcordApp extends StatefulWidget {
  const ConcordApp({super.key});

  @override
  State<ConcordApp> createState() => _ConcordAppState();
}

class _ConcordAppState extends State<ConcordApp> {
  final _client = ConcordClient();
  final _lightTheme = concordTheme(Brightness.light);
  final _darkTheme = concordTheme(Brightness.dark);

  @override
  void initState() {
    super.initState();
    unawaited(_attach());
  }

  Future<void> _attach() async {
    try {
      await _client.attach();
    } on PlatformException {
      // The home screen stays available for another bind attempt.
    } on MissingPluginException {
      // The same screen is used before a host has installed its channel.
    }
  }

  @override
  void dispose() {
    _client.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    const locale = Locale('zh', 'CN');
    return PrismApp(
      title: appName,
      debugShowCheckedModeBanner: false,
      locale: locale,
      supportedLocales: const [locale],
      localizationsDelegates: const [ConcordUiLocalizations.delegate],
      theme: _lightTheme,
      darkTheme: _darkTheme,
      themeMode: ThemeMode.system,
      minTextScale: 0.8,
      maxTextScale: 1.4,
      builder: (context, child) {
        final iconBrightness = context.colorScheme.brightness == Brightness.dark
            ? Brightness.light
            : Brightness.dark;
        return ViewScope(
          size: MediaQuery.sizeOf(context),
          isMobile: true,
          child: AnnotatedRegion<SystemUiOverlayStyle>(
            value: SystemUiOverlayStyle(
              statusBarColor: const Color(0x00000000),
              statusBarIconBrightness: iconBrightness,
              systemNavigationBarColor: const Color(0x00000000),
              systemNavigationBarDividerColor: const Color(0x00000000),
              systemNavigationBarIconBrightness: iconBrightness,
              systemNavigationBarContrastEnforced: true,
            ),
            sized: false,
            child: child!,
          ),
        );
      },
      onGenerateRoute: (settings) => HomeRoute<void>(
        settings: settings,
        builder: (_) => KeyboardInsetHold(child: _HomeShell(client: _client)),
      ),
    );
  }
}

class _HomeShell extends StatefulWidget {
  const _HomeShell({required this.client});

  final ConcordClient client;

  @override
  State<_HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<_HomeShell> {
  static const _destinations = [
    NavigationDockDestination(glyph: AppGlyphs.dashboard, label: '首页'),
    NavigationDockDestination(glyph: AppGlyphs.profiles, label: '配置'),
    NavigationDockDestination(glyph: AppGlyphs.proxies, label: '代理'),
  ];

  final _pageController = PageController();
  final _proxyPage = GlobalKey<ProxyPageState>();
  int _selectedIndex = 0;
  bool _restoreScope = true;
  bool _scopeOpen = false;

  @override
  void initState() {
    super.initState();
    unawaited(_restoreScopeRoute());
  }

  void _select(int index) {
    _restoreScope = false;
    if (index == _selectedIndex) return;
    setState(() => _selectedIndex = index);
    if (context.disableAnimations) {
      _pageController.jumpToPage(index);
    } else {
      unawaited(
        _pageController.animateToPage(
          index,
          duration: fadeTabDuration,
          curve: fadeTabCurve,
        ),
      );
    }
  }

  Future<void> _restoreScopeRoute() async {
    try {
      if (await widget.client.invoke('readScopeRoute') != true) return;
    } on PlatformException {
      return;
    } on MissingPluginException {
      return;
    }
    await WidgetsBinding.instance.endOfFrame;
    if (!mounted ||
        !_restoreScope ||
        ModalRoute.of(context)?.isCurrent != true) {
      return;
    }
    setState(() => _selectedIndex = 1);
    if (_pageController.hasClients) _pageController.jumpToPage(1);
    await _showScope(restored: true);
  }

  Future<void> _saveScopeRoute(bool active) async {
    try {
      await widget.client.invoke('writeScopeRoute', {'active': active});
    } on PlatformException {
      // Navigation remains available if the saved route cannot be written.
    } on MissingPluginException {
      // The app also runs without the Android host in widget tests.
    }
  }

  void _openScope() => unawaited(_showScope());

  Future<void> _showScope({bool restored = false}) async {
    _restoreScope = false;
    if (_scopeOpen) return;
    _scopeOpen = true;
    if (!restored) unawaited(_saveScopeRoute(true));
    await Navigator.of(context)
        .push(concordRoute<void>((_) => ScopePage(client: widget.client)));
    _scopeOpen = false;
    if (mounted) await _saveScopeRoute(false);
  }

  void _openResources() {
    _restoreScope = false;
    unawaited(
      Navigator.of(
        context,
      ).push(concordRoute<void>((_) => ResourcesPage(client: widget.client))),
    );
  }

  @override
  void dispose() {
    _pageController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final pages = [
      HomePage(client: widget.client, onProfiles: () => _select(1)),
      ProfilePage(
        client: widget.client,
        onScope: _openScope,
        onResources: _openResources,
      ),
      ProxyPage(
        key: _proxyPage,
        client: widget.client,
        active: _selectedIndex == 2,
      ),
    ];
    return PopScope<void>(
      canPop: _selectedIndex == 0,
      onPopInvokedWithResult: (didPop, _) {
        if (didPop || _selectedIndex == 0) return;
        if (_selectedIndex == 2 &&
            _proxyPage.currentState?.handleBack() == true) {
          return;
        }
        _select(0);
      },
      child: Surface(
        color: SurfaceLevel.page.colorOf(context.colorScheme),
        child: Stack(
          alignment: Alignment.bottomCenter,
          children: [
            Positioned.fill(
              child: BottomInsetScope(
                inset: NavigationDock.insetOf(context),
                child: PageView(
                  controller: _pageController,
                  physics: const NeverScrollableScrollPhysics(),
                  children: [
                    for (final (index, page) in pages.indexed)
                      _FadingTab(
                        controller: _pageController,
                        position: index,
                        child: _TabActivity(
                          isActive: index == _selectedIndex,
                          child: page,
                        ),
                      ),
                  ],
                ),
              ),
            ),
            BarItemPresence.held(
              child: NavigationDock(
                destinations: _destinations,
                selectedIndex: _selectedIndex,
                onSelected: _select,
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _TabActivity extends StatelessWidget {
  const _TabActivity({required this.isActive, required this.child});

  final bool isActive;
  final Widget child;

  @override
  Widget build(BuildContext context) => KeepScope(
    child: PageActivityScope(
      isActive: isActive,
      child: TickerMode(
        enabled: isActive,
        child: ExcludeFocus(
          excluding: !isActive,
          child: IgnorePointer(ignoring: !isActive, child: child),
        ),
      ),
    ),
  );
}

class _FadingTab extends StatefulWidget {
  const _FadingTab({
    required this.controller,
    required this.position,
    required this.child,
  });

  final PageController controller;
  final int position;
  final Widget child;

  @override
  State<_FadingTab> createState() => _FadingTabState();
}

class _FadingTabState extends State<_FadingTab> {
  final _snapshot = SnapshotController();

  double get _delta {
    if (!widget.controller.hasClients) return 0;
    final metrics = widget.controller.position;
    if (!metrics.hasContentDimensions || metrics.viewportDimension == 0) {
      return 0;
    }
    final page = metrics.pixels / metrics.viewportDimension;
    return (widget.position - page).clamp(-1.0, 1.0);
  }

  @override
  void dispose() {
    _snapshot.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.controller,
      builder: (_, child) {
        final offset = _delta;
        _snapshot.allowSnapshotting = offset.abs() > 0.001;
        return FractionalTranslation(
          translation: Offset(-offset, 0),
          child: Opacity(opacity: 1 - offset.abs(), child: child),
        );
      },
      child: SnapshotWidget(
        controller: _snapshot,
        mode: SnapshotMode.permissive,
        autoresize: true,
        child: widget.child,
      ),
    );
  }
}
