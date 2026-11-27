import 'dart:io';
import 'dart:ui' as ui;

import 'package:concord_android/main.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';

Future<void> _writePng(
  WidgetTester tester,
  GlobalKey boundaryKey,
  File file, {
  double pixelRatio = 2,
}) async {
  final boundary =
      boundaryKey.currentContext!.findRenderObject()! as RenderRepaintBoundary;
  await tester.runAsync(() async {
    final image = await boundary.toImage(pixelRatio: pixelRatio);
    try {
      final bytes = await image.toByteData(format: ui.ImageByteFormat.png);
      file.writeAsBytesSync(bytes!.buffer.asUint8List());
    } finally {
      image.dispose();
    }
  });
  expect(file.existsSync(), isTrue);
}

void main() {
  final env = Platform.environment;
  testWidgets('renders the real Flutter home for visual verification', (
    tester,
  ) async {
    final output = Directory('../app/build/outputs/verification/v0.3')
      ..createSync(recursive: true);
    final framePath = env['CONCORD_WIDGET_RENDER_FRAMES'];
    final frames = framePath == null
        ? null
        : (Directory(framePath)..createSync(recursive: true));
    final fontPath = env['CONCORD_WIDGET_RENDER_FONT'];
    if (fontPath != null) {
      await tester.runAsync(() async {
        final font = FontLoader('Roboto')
          ..addFont(File(fontPath).readAsBytes().then(ByteData.sublistView));
        await font.load();
      });
    }

    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(390, 844);
    tester.view.padding = const FakeViewPadding(top: 24, bottom: 20);
    tester.platformDispatcher.platformBrightnessTestValue = Brightness.light;
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetPadding);
    addTearDown(tester.platformDispatcher.clearPlatformBrightnessTestValue);

    const channel = MethodChannel('org.concord.android/state');
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (_) async => null);
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    Future<void> publish({required bool running}) async {
      await messenger.handlePlatformMessage(
        channel.name,
        const StandardMethodCodec().encodeSuccessEnvelope({
          'ready': true,
          'binding': 'ready',
          'state': {
            'hasProfile': true,
            'name': '个人配置.yaml',
            'mode': 'rule',
            'running': running,
            'phase': running ? 'running' : 'stopped',
            'canOpenPanel': running,
          },
        }),
        null,
      );
      await tester.pump();
    }

    final boundary = GlobalKey();
    await tester.pumpWidget(
      RepaintBoundary(key: boundary, child: const ConcordApp()),
    );
    await publish(running: false);
    await tester.pumpAndSettle();
    expect(find.text('个人配置.yaml'), findsOneWidget);
    await _writePng(
      tester,
      boundary,
      File('${output.path}/home-vpn-off-widget-render.png'),
    );

    await publish(running: true);
    await tester.pump(const Duration(milliseconds: 600));
    expect(find.byTooltip('打开外部管理面板'), findsOneWidget);
    await _writePng(
      tester,
      boundary,
      File('${output.path}/home-vpn-on-widget-render.png'),
    );
    if (frames != null) {
      for (var frame = 0; frame < 40; frame++) {
        await _writePng(
          tester,
          boundary,
          File('${frames.path}/${frame.toString().padLeft(2, '0')}.png'),
          pixelRatio: 1,
        );
        await tester.pump(const Duration(milliseconds: 100));
      }
    }

    tester.platformDispatcher.platformBrightnessTestValue = Brightness.dark;
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 600));
    await _writePng(
      tester,
      boundary,
      File('${output.path}/home-vpn-on-dark-widget-render.png'),
    );
  }, skip: env['CONCORD_WIDGET_RENDER'] != '1');
}
