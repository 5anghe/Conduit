import 'dart:async';

import 'package:concord_android/concord_client.dart';
import 'package:concord_android/concord_theme.dart';
import 'package:concord_android/profile_page.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:prism_ui/prism_ui.dart';

const _remote = {
  'id': 'remote',
  'name': 'Zulu',
  'source': 'https://owner:key@example.com/list?token=sensitive#fragment',
  'updatedAt': 1750010000000,
  'hasSubscription': true,
  'active': true,
};

const _local = {
  'id': 'local',
  'name': 'alpha',
  'source': 'file',
  'updatedAt': 1750020000000,
  'hasSubscription': false,
  'active': false,
};

const _third = {
  'id': 'third',
  'name': 'Bravo',
  'source': 'file',
  'updatedAt': 1749900000000,
  'hasSubscription': false,
  'active': false,
};

class _Client extends ConcordClient {
  @override
  bool ready = true;

  @override
  Map<String, dynamic> state = {
    'hasProfile': true,
    'profileId': 'remote',
    'profiles': [_remote, _local, _third],
    'running': false,
    'phase': 'stopped',
    'scope': 'all',
  };

  final commands = <(String, Map<String, dynamic>)>[];
  final documents = <(String, Map<String, dynamic>)>[];
  Future<void> Function()? commandResult;
  Future<Object?> Function()? documentResult;

  void emit(Map<String, dynamic> changes) {
    state = {...state, ...changes};
    notifyListeners();
  }

  @override
  Future<void> command(
    String action, [
    Map<String, dynamic> args = const {},
  ]) async {
    commands.add((action, args));
    await commandResult?.call();
  }

  @override
  Future<Object?> invoke(
    String method, [
    Map<String, dynamic> args = const {},
  ]) async {
    documents.add((method, args));
    return await documentResult?.call();
  }
}

Future<void> _open(WidgetTester tester, _Client client) async {
  tester.view.physicalSize = const Size(360, 800);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.resetPhysicalSize);
  addTearDown(tester.view.resetDevicePixelRatio);
  const locale = Locale('zh', 'CN');
  await tester.pumpWidget(
    PrismApp(
      locale: locale,
      supportedLocales: const [locale],
      localizationsDelegates: const [ConcordUiLocalizations.delegate],
      theme: concordTheme(Brightness.light),
      builder: (context, child) => ViewScope(
        size: MediaQuery.sizeOf(context),
        isMobile: true,
        child: child!,
      ),
      home: ProfilePage(client: client, onScope: () {}, onResources: () {}),
    ),
  );
  await tester.pumpAndSettle();
}

Future<void> _tap(WidgetTester tester, Finder target) async {
  await tester.tap(target);
  await tester.pumpAndSettle();
}

Future<void> _menu(WidgetTester tester, String profile, String action) async {
  await tester.longPress(find.text(profile));
  await tester.pumpAndSettle();
  await _tap(tester, find.text(action));
}

void main() {
  testWidgets(
    'shows all profiles and uses the service selection after the command',
    (tester) async {
      final client = _Client();
      await _open(tester, client);
      expect(find.text('Zulu'), findsOneWidget);
      expect(find.text('alpha'), findsOneWidget);
      expect(find.text('Bravo'), findsOneWidget);
      expect(find.textContaining('example.com'), findsOneWidget);
      expect(find.textContaining('当前配置 ·'), findsOneWidget);
      expect(find.textContaining('sensitive'), findsNothing);
      expect(find.textContaining('owner:key'), findsNothing);
      expect(find.text('复制外部控制器地址'), findsNothing);
      expect(find.text('复制控制器密钥'), findsNothing);
      expect(find.byType(SelectionBadge), findsOneWidget);
      expect(find.text('运行时自动刷新配置'), findsOneWidget);
      expect(find.text('资源'), findsOneWidget);
      expect(find.text('分应用代理'), findsOneWidget);

      await _tap(tester, find.text('alpha'));
      expect(client.commands.single.$1, 'selectProfile');
      expect(client.commands.single.$2, {'profileId': 'local'});
      expect(find.text('运行时自动刷新配置'), findsOneWidget);

      client.emit({'profileId': 'local', 'running': true, 'phase': 'running'});
      await tester.pumpAndSettle();
      expect(find.textContaining('本地文件 · 使用中'), findsOneWidget);
      expect(find.text('运行时自动刷新配置'), findsNothing);
      expect(find.byType(SelectionBadge), findsOneWidget);
    },
  );

  testWidgets(
    'replacement and export target the pressed row and keep rows after cancellation or failure',
    (tester) async {
      final client = _Client();
      await _open(tester, client);
      await _menu(tester, 'alpha', '从文件导入到该配置');
      expect(client.documents.single.$1, 'pickProfile');
      expect(client.documents.single.$2, {'profileId': 'local'});
      expect(find.text('alpha'), findsOneWidget);

      client.documentResult = () async => throw PlatformException(
        code: 'failed',
        message: '无法保存 https://owner:key@example.com/list?token=sensitive',
      );
      await _menu(tester, 'Bravo', '导出原始配置');
      expect(client.documents.last.$1, 'exportProfile');
      expect(client.documents.last.$2, {'profileId': 'third'});
      expect(find.textContaining('sensitive'), findsNothing);
      expect(find.text('Bravo'), findsOneWidget);
      expect(client.commands, isEmpty);
    },
  );

  testWidgets('refresh commands target one profile or the full library', (
    tester,
  ) async {
    final client = _Client();
    await _open(tester, client);
    await _menu(tester, 'Zulu', '刷新订阅');
    await _tap(tester, find.byTooltip('刷新全部订阅'));
    await _tap(tester, find.byType(Switch));
    expect(client.commands.map((call) => call.$1), [
      'refreshProfile',
      'refreshAllProfiles',
      'setAutoUpdate',
    ]);
    expect(client.commands.map((call) => call.$2), [
      {'profileId': 'remote'},
      isEmpty,
      {'profileId': 'remote', 'enabled': true},
    ]);
  });

  testWidgets('delete rechecks VPN state and only removes a confirmed target', (
    tester,
  ) async {
    final client = _Client();
    await _open(tester, client);
    await _menu(tester, 'Zulu', '删除配置');
    client.emit({'phase': 'starting'});
    await tester.pumpAndSettle();
    expect(find.textContaining('正在使用'), findsOneWidget);
    expect(
      tester
          .widget<TextButton>(find.widgetWithText(TextButton, '删除'))
          .onPressed,
      isNull,
    );
    await _tap(tester, find.text('取消'));
    expect(client.commands, isEmpty);

    client.emit({'phase': 'running', 'running': true});
    await tester.pumpAndSettle();
    await _menu(tester, 'alpha', '删除配置');
    await _tap(tester, find.text('取消'));
    expect(client.commands, isEmpty);
    await _menu(tester, 'alpha', '删除配置');
    await _tap(tester, find.text('删除'));
    expect(client.commands.single.$1, 'deleteProfile');
    expect(client.commands.single.$2, {'profileId': 'local'});

    client.emit({
      'phase': 'stopped',
      'running': false,
      'profiles': [_remote, _third],
    });
    await tester.pumpAndSettle();
    await _menu(tester, 'Zulu', '删除配置');
    await _tap(tester, find.text('删除'));
    expect(client.commands.last.$2, {'profileId': 'remote'});
  });

  testWidgets(
    'sort shortcuts save one order and cancellation discards the draft',
    (tester) async {
      final client = _Client();
      await _open(tester, client);
      await _tap(tester, find.byTooltip('配置排序'));
      await _tap(tester, find.text('按名称'));
      expect(client.commands, isEmpty);
      await _tap(tester, find.byTooltip('保存排序'));
      expect(client.commands.single.$1, 'saveProfileOrder');
      expect(client.commands.single.$2, {
        'ids': ['local', 'third', 'remote'],
        'previousIds': ['remote', 'local', 'third'],
      });

      await _tap(tester, find.byTooltip('配置排序'));
      await _tap(tester, find.text('按最近更新'));
      await _tap(tester, find.byTooltip('取消排序'));
      expect(client.commands, hasLength(1));
      await _tap(tester, find.byTooltip('配置排序'));
      await _tap(tester, find.text('按最近更新'));
      await _tap(tester, find.byTooltip('保存排序'));
      expect(client.commands.last.$2, {
        'ids': ['local', 'remote', 'third'],
        'previousIds': ['remote', 'local', 'third'],
      });
    },
  );

  testWidgets('drag reorders rows and a stale save preserves the draft', (
    tester,
  ) async {
    final client = _Client();
    await _open(tester, client);
    await _tap(tester, find.byTooltip('配置排序'));
    final draft = find.byType(PrismReorderableListView);
    final first = find.descendant(of: draft, matching: find.text('Zulu'));
    final second = find.descendant(of: draft, matching: find.text('alpha'));
    final start = tester.getCenter(first);
    final distance = tester.getCenter(second).dy - start.dy;
    final handle = find
        .descendant(of: draft, matching: find.byType(SortHandle))
        .first;
    expect(handle.hitTestable(), findsOneWidget);
    final drag = await tester.startGesture(tester.getCenter(handle));
    await tester.pump(const Duration(milliseconds: 550));
    expect(find.byType(ProxyDecoratorProvider), findsOneWidget);
    await drag.moveBy(Offset(0, distance * 0.85));
    await tester.pump(const Duration(milliseconds: 250));
    await drag.up();
    await tester.pumpAndSettle();
    expect(
      tester.getCenter(first).dy,
      greaterThan(tester.getCenter(second).dy),
    );
    expect(client.commands, isEmpty);

    client.emit({
      'profiles': [
        _remote,
        _local,
        _third,
        {'id': 'new', 'name': 'Delta'},
      ],
    });
    client.commandResult = () async =>
        throw PlatformException(code: 'conflict', message: '配置列表已变化，请重新排序');
    await tester.pumpAndSettle();
    await _tap(tester, find.byTooltip('保存排序'));
    expect(client.commands.single.$2, {
      'ids': ['local', 'remote', 'third'],
      'previousIds': ['remote', 'local', 'third'],
    });
    expect(find.text('配置列表已变化，请重新排序'), findsOneWidget);
    expect(
      tester.getCenter(first).dy,
      greaterThan(tester.getCenter(second).dy),
    );
    await _tap(tester, find.byTooltip('取消排序'));
    expect(find.text('Delta'), findsOneWidget);
  });

  testWidgets(
    'a failed subscription import preserves the submitted URL for retry',
    (tester) async {
      final client = _Client();
      await _open(tester, client);
      await _tap(tester, find.byTooltip('添加配置'));
      await _tap(tester, find.text('从订阅链接导入'));
      final input = find.byType(EditableText);
      await tester.enterText(input, 'not a URL');
      await _tap(tester, find.text('导入链接'));
      expect(find.text('请输入完整的 HTTP 或 HTTPS 链接'), findsOneWidget);
      expect(client.commands, isEmpty);

      const url = 'https://example.com/list?token=sensitive';
      await tester.enterText(input, url);
      final pending = Completer<void>();
      client.commandResult = () => pending.future;
      await tester.tap(find.text('导入链接'));
      await tester.pump();
      pending.completeError(PlatformException(code: 'bad_profile'));
      await tester.pumpAndSettle();
      expect(find.text('无法导入链接，请重试'), findsOneWidget);
      expect(tester.widget<EditableText>(input).controller.text, url);
      expect(client.commands.single.$1, 'addProfileUrl');
      expect(client.commands.single.$2, {'url': url});
      await _tap(tester, find.byTooltip('返回'));
      expect(find.text('Zulu'), findsOneWidget);
      expect(find.text('alpha'), findsOneWidget);
    },
  );
}
