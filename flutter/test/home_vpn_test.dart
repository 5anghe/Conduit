import 'dart:async';
import 'dart:ui' as ui;

import 'package:concord_android/concord_client.dart';
import 'package:concord_android/concord_theme.dart';
import 'package:concord_android/home_page.dart';
import 'package:concord_android/vpn_power_button.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:prism_ui/prism_ui.dart';

class _Client extends ConcordClient {
  @override
  bool ready = true;

  @override
  Map<String, dynamic> state = {
    'hasProfile': true,
    'name': '个人配置.yaml',
    'mode': 'rule',
    'running': false,
    'phase': 'stopped',
  };

  final methods = <String>[];
  final commandArgs = <Map<String, dynamic>>[];
  Future<void>? reply;

  void emit(Map<String, dynamic> changes) {
    state = {...state, ...changes};
    notifyListeners();
  }

  @override
  Future<dynamic> invoke(
    String method, [
    Map<String, dynamic> args = const {},
  ]) {
    methods.add(method);
    if (method == 'command') commandArgs.add(args);
    return reply ?? Future<void>.value();
  }
}

final _power = find.byType(VpnPowerButton);

Future<void> _show(
  WidgetTester tester,
  Widget page, {
  Size screen = const Size(390, 844),
  double scale = 1,
  bool reduceMotion = false,
  GlobalKey<NavigatorState>? navigatorKey,
}) async {
  tester.view.physicalSize = screen;
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.resetPhysicalSize);
  addTearDown(tester.view.resetDevicePixelRatio);
  const locale = Locale('zh', 'CN');
  await tester.pumpWidget(
    PrismApp(
      navigatorKey: navigatorKey,
      locale: locale,
      supportedLocales: const [locale],
      localizationsDelegates: const [ConcordUiLocalizations.delegate],
      theme: concordTheme(Brightness.light),
      minTextScale: 0.8,
      maxTextScale: 2,
      builder: (context, child) => ViewScope(
        size: MediaQuery.sizeOf(context),
        isMobile: true,
        child: MediaQuery(
          data: MediaQuery.of(context).copyWith(
            disableAnimations: reduceMotion,
            textScaler: TextScaler.linear(scale),
          ),
          child: child!,
        ),
      ),
      home: page,
    ),
  );
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 400));
}

void _expectPower(
  WidgetTester tester, {
  required String label,
  bool on = false,
  bool active = true,
  String? busy,
}) {
  final node = tester.getSemantics(find.bySemanticsLabel(label));
  expect(
    node,
    isSemantics(
      label: label,
      value: busy,
      isButton: true,
      hasToggledState: true,
      isToggled: on,
      hasEnabledState: true,
      isEnabled: active,
      isLiveRegion: busy != null,
      hasTapAction: active,
    ),
  );
}

Future<({int width, Uint8List data})> _readPower(WidgetTester tester) async {
  final boundary = tester.renderObject<RenderRepaintBoundary>(
    find.descendant(of: _power, matching: find.byType(RepaintBoundary)),
  );
  return (await tester.runAsync(() async {
    final image = await boundary.toImage();
    try {
      final data = await image.toByteData(format: ui.ImageByteFormat.rawRgba);
      return (width: image.width, data: data!.buffer.asUint8List());
    } finally {
      image.dispose();
    }
  }))!;
}

void main() {
  testWidgets('listener failures are live and history survives recovery', (
    tester,
  ) async {
    const error = 'DNS 监听失败 · 0.0.0.0:1053\nos error 98';
    const record = {'at': 1000, 'message': error};
    final client = _Client();
    void publish({required bool failed}) {
      client.emit({
        'running': true,
        'phase': 'running',
        'listeners': {
          'failures': [if (failed) error],
          'services': [
            {
              'service': 'dns',
              'port': 1053,
              'status': failed ? 'failed' : 'configured',
            },
            {'service': 'http', 'status': 'disabled'},
          ],
          'history': [
            {...record, if (!failed) 'recoveredAt': 2000},
          ],
        },
      });
    }

    publish(failed: true);
    await _show(
      tester,
      HomePage(client: client, onProfiles: () {}),
      reduceMotion: true,
    );
    expect(find.text('DNS 监听失败 · 0.0.0.0:1053'), findsOneWidget);
    await tester.tap(find.text('1 项服务异常'));
    await tester.pumpAndSettle();
    expect(find.text('当前故障'), findsOneWidget);
    expect(find.text('DNS · 1053'), findsOneWidget);
    expect(find.text('监听失败'), findsOneWidget);
    expect(find.text('未启用'), findsOneWidget);
    publish(failed: false);
    await tester.pump();
    expect(find.text('当前故障'), findsNothing);
    expect(find.text('未报告异常'), findsOneWidget);
    expect(find.textContaining('已恢复 · '), findsOneWidget);
    expect(find.byType(SelectableText), findsOneWidget);
    await tester.ensureVisible(find.text('清空故障历史'));
    await tester.tap(find.text('清空故障历史'));
    await tester.pumpAndSettle();
    expect(client.commandArgs, isEmpty);
    await tester.tap(find.text('清空'));
    await tester.pumpAndSettle();
    expect(client.commandArgs.single['action'], 'clearListenerHistory');
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(find.text('1 项服务异常'), findsNothing);
    expect(find.text('服务状态'), findsOneWidget);
  });

  testWidgets('power without a profile navigates to configuration', (
    tester,
  ) async {
    final client = _Client()..state['hasProfile'] = false;
    var profileVisits = 0;
    await _show(
      tester,
      HomePage(client: client, onProfiles: () => profileVisits++),
    );
    _expectPower(tester, label: '添加配置以开启 VPN');
    await tester.tap(_power);
    expect(profileVisits, 1);
    expect(client.methods, isEmpty);
    expect(find.text('添加配置'), findsOneWidget);
    expect(find.byTooltip('更多'), findsNothing);
  });

  testWidgets('power waits for both native reply and confirmed state', (
    tester,
  ) async {
    final client = _Client();
    final authorization = Completer<void>();
    client.reply = authorization.future;
    await _show(tester, HomePage(client: client, onProfiles: () {}));
    _expectPower(tester, label: '开启 VPN');
    await tester.tap(_power);
    await tester.tap(_power);
    await tester.pump();
    _expectPower(tester, label: '开启 VPN', active: false, busy: '正在启动 VPN');
    authorization.complete();
    await tester.pump();
    await tester.tap(_power);
    client.emit({'mode': 'global'});
    await tester.pump();
    expect(client.methods, ['start']);
    _expectPower(tester, label: '开启 VPN', active: false, busy: '正在启动 VPN');

    client.emit({'phase': 'starting'});
    await tester.pump();
    _expectPower(tester, label: '开启 VPN', active: false, busy: '正在启动 VPN');
    client.emit({'phase': 'running', 'running': true});
    await tester.pump();
    _expectPower(tester, label: '关闭 VPN', on: true);

    client.reply = null;
    await tester.tap(_power);
    await tester.pump();
    _expectPower(
      tester,
      label: '关闭 VPN',
      on: true,
      active: false,
      busy: '正在关闭 VPN',
    );
    await tester.tap(_power);
    expect(client.methods, ['start', 'stop']);
    client.emit({'phase': 'stopped', 'running': false});
    await tester.pump();
    _expectPower(tester, label: '开启 VPN');
  });

  testWidgets(
    'reports authorization errors and delegates always-on to Android',
    (tester) async {
      final client = _Client();
      final failure = Completer<void>();
      client.reply = failure.future;
      await _show(tester, HomePage(client: client, onProfiles: () {}));
      await tester.tap(_power);
      failure.completeError(
        PlatformException(code: 'vpn', message: '系统 VPN 授权已取消'),
      );
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 350));
      expect(find.text('系统 VPN 授权已取消'), findsOneWidget);
      _expectPower(tester, label: '开启 VPN');

      client.reply = null;
      client.emit({'phase': 'running', 'running': true, 'alwaysOn': true});
      await tester.pump();
      _expectPower(tester, label: '打开系统 VPN 设置', on: true);
      await tester.tap(_power);
      await tester.pump();
      _expectPower(tester, label: '打开系统 VPN 设置', on: true);
      expect(client.methods, ['start', 'stop']);
    },
  );

  testWidgets('mode uses the profile shown by its control', (tester) async {
    final client = _Client();
    client.state['profileId'] = 'one';
    await _show(tester, HomePage(client: client, onProfiles: () {}));
    SegmentedControl<String> control() =>
        tester.widget(find.byType(SegmentedControl<String>));
    final oldControl = control();
    client.emit({'profileId': 'two'});
    oldControl.onChanged('direct');
    expect(client.commandArgs, isEmpty);
    await tester.pump();
    control().onChanged('global');
    expect(client.commandArgs.single, {
      'action': 'mode',
      'args': {'mode': 'global', 'profileId': 'two'},
    });

    client.emit({'profileId': null});
    await tester.pump();
    control().onChanged('direct');
    expect(client.commandArgs.last, {
      'action': 'mode',
      'args': {'mode': 'direct'},
    });
  });

  testWidgets(
    'running outline moves while the central pause mark stays pixel-still',
    (tester) async {
      final client = _Client()..emit({'phase': 'running', 'running': true});
      await _show(tester, HomePage(client: client, onProfiles: () {}));
      final first = await _readPower(tester);
      await tester.pump(const Duration(milliseconds: 850));
      final second = await _readPower(tester);
      expect(second.data, isNot(equals(first.data)));
      final center = first.width ~/ 2;
      for (var y = center - 27; y < center + 27; y++) {
        final start = (y * first.width + center - 27) * 4;
        final end = start + 54 * 4;
        expect(second.data.sublist(start, end), first.data.sublist(start, end));
      }
      expect(tester.binding.hasScheduledFrame, isTrue);
    },
  );

  testWidgets('ticker stops for reduced motion on a short wide display', (
    tester,
  ) async {
    final client = _Client()..emit({'phase': 'running', 'running': true});
    await _show(
      tester,
      HomePage(client: client, onProfiles: () {}),
      screen: const Size(740, 320),
      scale: 1.8,
      reduceMotion: true,
    );
    final first = await _readPower(tester);
    await tester.pump(const Duration(seconds: 1));
    final second = await _readPower(tester);
    expect(second.data, first.data);
    expect(tester.binding.hasScheduledFrame, isFalse);
    await tester.scrollUntilVisible(find.text('个人配置.yaml'), 120);
    expect(find.text('个人配置.yaml'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets('ticker stops when covered, scrolled away, or app is inactive', (
    tester,
  ) async {
    final nav = GlobalKey<NavigatorState>();
    final scroll = ScrollController();
    addTearDown(scroll.dispose);
    await _show(
      tester,
      ListView(
        controller: scroll,
        scrollCacheExtent: const ScrollCacheExtent.pixels(1800),
        children: const [
          VpnPowerButton(running: true, label: '关闭 VPN', onPressed: null),
          SizedBox(height: 1300),
        ],
      ),
      navigatorKey: nav,
    );
    expect(tester.binding.hasScheduledFrame, isTrue);
    scroll.jumpTo(scroll.position.maxScrollExtent);
    await tester.pump();
    await tester.pump();
    expect(tester.binding.hasScheduledFrame, isFalse);
    scroll.jumpTo(0);
    await tester.pump();
    expect(tester.binding.hasScheduledFrame, isTrue);

    unawaited(
      nav.currentState!.push(
        PageRouteBuilder<void>(
          opaque: false,
          transitionDuration: Duration.zero,
          reverseTransitionDuration: Duration.zero,
          pageBuilder: (_, _, _) => const SizedBox.expand(),
        ),
      ),
    );
    await tester.pump();
    await tester.pump();
    expect(tester.binding.hasScheduledFrame, isFalse);
    nav.currentState!.pop();
    await tester.pump();
    await tester.pump();
    expect(tester.binding.hasScheduledFrame, isTrue);

    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await tester.pump();
    expect(tester.binding.hasScheduledFrame, isFalse);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump();
    expect(tester.binding.hasScheduledFrame, isTrue);
  });
}
