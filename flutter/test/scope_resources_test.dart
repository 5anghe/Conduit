import 'dart:async';

import 'package:concord_android/concord_client.dart';
import 'package:concord_android/concord_theme.dart';
import 'package:concord_android/profile_page.dart';
import 'package:concord_android/resources_page.dart';
import 'package:concord_android/scope_page.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:prism_ui/prism_ui.dart';

class FakeConcord extends ConcordClient {
  @override
  bool get ready => true;

  @override
  Map<String, dynamic> state = {
    'hasProfile': true,
    'profileId': 'one',
    'scope': 'allow',
    'followYaml': false,
    'packages': ['org.hidden.keep'],
  };

  final commands = <(String, Map<String, dynamic>)>[];
  final invokes = <(String, Map<String, dynamic>)>[];
  Map<String, dynamic> preview = {};
  final extraApps = <Map<String, Object>>[];
  Completer<Map<String, bool>>? smartResult;
  Completer<void>? commandResult;
  Completer<Object?>? resourcePicker;
  final resourcePages =
      <(Object?, Object?, int), Completer<Map<String, dynamic>>>{};

  void emit(Map<String, dynamic> changes) {
    state = {...state, ...changes};
    notifyListeners();
  }

  @override
  Future<dynamic> invoke(
    String method, [
    Map<String, dynamic> args = const {},
  ]) async {
    invokes.add((method, args));
    return switch (method) {
      'installedApps' => [
        {'package': 'org.alpha.app', 'name': 'Alpha', 'hasInternet': true},
        {'package': 'org.beta.app', 'name': 'Beta', 'hasInternet': true},
        {'package': 'org.hidden.keep', 'name': 'Hidden', 'system': true},
        ...extraApps,
      ],
      'smartScopePackages' when args['cancel'] != true =>
        await smartResult?.future,
      'previewScopeClipboard' => preview,
      'pickResourceFile' => await resourcePicker?.future,
      'resourcesPage' =>
        await resourcePages[(
              args['profileId'],
              args['resourceVersion'],
              args['offset'] as int,
            )]
            ?.future,
      _ => null,
    };
  }

  @override
  Future<void> command(
    String action, [
    Map<String, dynamic> args = const {},
  ]) async {
    commands.add((action, args));
    await commandResult?.future;
  }
}

Future<void> openPage(
  WidgetTester tester,
  Widget page, {
  bool settle = true,
}) async {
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
      home: page,
    ),
  );
  if (settle) {
    await tester.pumpAndSettle();
  } else {
    await tester.pump();
  }
}

Future<void> tooltip(WidgetTester tester, String label) async {
  await tester.tap(find.byTooltip(label));
  await tester.pumpAndSettle();
}

Future<void> startSmartSelection(
  WidgetTester tester, {
  bool searching = false,
}) async {
  await tooltip(tester, '分应用选项');
  if (!searching) {
    await tester.tap(find.text('名单操作'));
    await tester.pumpAndSettle();
  }
  await tester.tap(find.text('智能选择'));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 600));
  await tester.pump(const Duration(milliseconds: 100));
}

void main() {
  testWidgets('profile supports YAML import, replacement and links', (
    tester,
  ) async {
    final client = FakeConcord()..emit({'hasProfile': false});
    await openPage(
      tester,
      ProfilePage(client: client, onScope: () {}, onResources: () {}),
    );
    expect(find.text('连同配套目录导入'), findsNothing);
    expect(find.text('也可在文件管理器中分享 YAML 文件到 Conduit。'), findsOneWidget);
    await tooltip(tester, '添加配置');
    await tester.tap(find.text('从文件导入'));
    await tester.pumpAndSettle();
    client.emit({'hasProfile': true});
    await tester.pumpAndSettle();
    await tooltip(tester, '未命名配置的操作');
    await tester.tap(find.text('从文件导入到该配置'));
    await tester.pumpAndSettle();
    expect(client.invokes.map((call) => call.$1), [
      'pickProfile',
      'pickProfile',
    ]);
    expect(client.invokes.map((call) => call.$2), [
      isEmpty,
      {'profileId': 'one'},
    ]);
    expect(find.text('连同配套目录导入'), findsNothing);
    await tooltip(tester, '添加配置');
    await tester.tap(find.text('从订阅链接导入'));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.byType(EditableText),
      'https://example.com/config',
    );
    await tester.tap(find.text('导入链接'));
    await tester.pumpAndSettle();
    expect(client.commands.single.$1, 'addProfileUrl');
    expect(client.commands.single.$2, {'url': 'https://example.com/config'});
  });

  testWidgets('profile counts typed resources only for complete snapshots', (
    tester,
  ) async {
    final client = FakeConcord()
      ..emit({
        'providers': [],
        'resources': [
          {'name': 'shared', 'kind': 'proxy'},
          {'name': 'shared', 'kind': 'rule'},
          {'name': 'second', 'kind': 'rule'},
          {'name': 'MMDB', 'kind': 'geo'},
        ],
      });
    await openPage(
      tester,
      ProfilePage(client: client, onScope: () {}, onResources: () {}),
    );
    expect(find.text('1 个节点源 · 2 个规则集'), findsOneWidget);
    client.emit({'resourcesNextOffset': 4});
    await tester.pumpAndSettle();
    expect(find.text('1 个节点源 · 2 个规则集'), findsNothing);
    expect(find.text('资源'), findsOneWidget);
  });
  testWidgets(
    'filtered bulk selection preserves hidden packages and pending save',
    (tester) async {
      final client = FakeConcord();
      await openPage(tester, ScopePage(client: client));
      expect(find.text('Alpha'), findsOneWidget);
      expect(find.text('Hidden'), findsNothing);
      await tooltip(tester, '搜索应用');
      await tester.enterText(find.byType(EditableText), 'ALPHA org.alpha');
      await tester.pumpAndSettle();
      expect(find.text('Alpha'), findsOneWidget);
      expect(find.text('Beta'), findsNothing);
      await tooltip(tester, '选择全部可见应用');
      await tooltip(tester, '关闭搜索');
      final pending = client.commandResult = Completer<void>();
      await tester.tap(find.byTooltip('保存分应用设置'));
      await tester.pump();
      expect(client.commands.single.$1, 'scope');
      expect(client.commands.single.$2, {
        'profileId': 'one',
        'scope': 'allow',
        'packages': ['org.alpha.app', 'org.hidden.keep'],
      });
      expect(find.text('已保存分应用设置'), findsNothing);
      client.emit({
        'packages': ['org.alpha.app', 'org.hidden.keep'],
      });
      pending.complete();
      await tester.pumpAndSettle();
      expect(find.byTooltip('保存分应用设置'), findsNothing);
      expect(tester.takeException(), isNull);
    },
  );

  for (final mode in ['allow', 'deny']) {
    testWidgets(
      'smart selection replaces only classified visible apps in $mode',
      (tester) async {
        final client = FakeConcord();
        final old = mode == 'allow' ? 'org.beta.app' : 'org.alpha.app';
        final selected = mode == 'allow' ? 'org.alpha.app' : 'org.beta.app';
        client.state.addAll({
          'scope': mode,
          'packages': [
            old,
            'org.filtered.keep',
            'org.hidden.keep',
            'org.missing.app',
            'org.no.network.app',
            'org.stale.app',
          ],
        });
        client.extraApps.addAll([
          {'package': 'org.filtered.keep', 'name': 'Filtered'},
          {'package': 'org.stale.app', 'name': 'Stale'},
          {
            'package': 'org.no.network.app',
            'name': 'Offline',
            'hasInternet': false,
          },
        ]);
        final pending = client.smartResult = Completer<Map<String, bool>>();
        await openPage(tester, ScopePage(client: client));
        expect(
          client.invokes.where((call) => call.$1 == 'smartScopePackages'),
          isEmpty,
        );
        await tooltip(tester, '搜索应用');
        await tester.enterText(find.byType(EditableText), 'org app');
        await tester.pumpAndSettle();
        await startSmartSelection(tester, searching: true);
        final scan = client.invokes.singleWhere(
          (call) => call.$1 == 'smartScopePackages',
        );
        expect(
          scan.$2['packages'],
          unorderedEquals(['org.alpha.app', 'org.beta.app', 'org.stale.app']),
        );
        expect(find.byTooltip('取消智能选择'), findsOneWidget);
        expect(client.commands, isEmpty);
        pending.complete({'org.alpha.app': false, 'org.beta.app': true});
        await tester.pumpAndSettle();
        await tooltip(tester, '关闭搜索');
        expect(client.commands, isEmpty);
        await tooltip(tester, '保存分应用设置');
        expect(client.commands.single.$1, 'scope');
        expect(client.commands.single.$2, {
          'profileId': 'one',
          'scope': mode,
          'packages': [
            selected,
            'org.filtered.keep',
            'org.hidden.keep',
            'org.missing.app',
            'org.no.network.app',
            'org.stale.app',
          ],
        });
      },
    );
  }

  testWidgets('cancelled or replaced smart scans cannot change a draft', (
    tester,
  ) async {
    final client = FakeConcord();
    final first = client.smartResult = Completer<Map<String, bool>>();
    await openPage(tester, ScopePage(client: client));
    await startSmartSelection(tester);
    final request = client.invokes.last.$2['request'];
    await tester.tap(find.byTooltip('取消智能选择'));
    await tester.pumpAndSettle();
    expect(client.invokes.last.$1, 'smartScopePackages');
    expect(client.invokes.last.$2, {'request': request, 'cancel': true});
    final second = client.smartResult = Completer<Map<String, bool>>();
    await startSmartSelection(tester);
    first.complete({'org.alpha.app': false});
    await tester.pump();
    expect(find.byTooltip('取消智能选择'), findsOneWidget);
    client.emit({
      'profileId': 'two',
      'packages': ['org.beta.app'],
    });
    second.complete({'org.alpha.app': false, 'org.beta.app': true});
    await tester.pumpAndSettle();
    expect(find.byTooltip('保存分应用设置'), findsNothing);
    expect(find.byTooltip('取消智能选择'), findsNothing);
    expect(client.commands, isEmpty);
    expect(tester.takeException(), isNull);
  });

  testWidgets('smart scan failure leaves the draft and allows a retry', (
    tester,
  ) async {
    final client = FakeConcord();
    final pending = client.smartResult = Completer<Map<String, bool>>();
    await openPage(tester, ScopePage(client: client));
    await startSmartSelection(tester);
    pending.completeError(
      PlatformException(code: 'android_error', message: '扫描失败'),
    );
    await tester.pumpAndSettle();
    expect(find.text('扫描失败'), findsOneWidget);
    expect(find.byTooltip('取消智能选择'), findsNothing);
    expect(find.byTooltip('保存分应用设置'), findsNothing);
    expect(client.commands, isEmpty);
    client.smartResult = Completer<Map<String, bool>>()
      ..complete({'org.alpha.app': true, 'org.beta.app': true});
    client.emit({
      'packages': ['org.beta.app'],
    });
    await tester.pump(BannerLevel.error.duration);
    await tester.pumpAndSettle();
    await startSmartSelection(tester);
    await tester.pumpAndSettle();
    expect(find.text('请选择至少一个已安装的应用'), findsOneWidget);
    expect(client.commands, isEmpty);
    expect(tester.takeException(), isNull);
  });

  testWidgets('leaving scope cancels an in-flight smart scan', (tester) async {
    final client = FakeConcord();
    final pending = client.smartResult = Completer<Map<String, bool>>();
    await openPage(tester, ScopePage(client: client));
    await startSmartSelection(tester);
    expect(find.byTooltip('取消智能选择'), findsOneWidget);
    await tester.pumpWidget(const SizedBox.shrink());
    expect(client.invokes.last.$2['cancel'], true);
    pending.complete({'org.alpha.app': false});
    await tester.pumpAndSettle();
    expect(client.commands, isEmpty);
    expect(tester.takeException(), isNull);
  });

  testWidgets(
    'explicit clipboard mode previews missing packages and needs save',
    (tester) async {
      final client = FakeConcord();
      client.preview = {
        'scope': 'deny',
        'hasExplicitMode': true,
        'packages': ['org.alpha.app', 'org.missing.app'],
        'uninstalled': ['org.missing.app'],
        'canApply': true,
      };
      await openPage(tester, ScopePage(client: client));
      expect(
        client.invokes.where((call) => call.$1 == 'previewScopeClipboard'),
        isEmpty,
      );
      await tooltip(tester, '分应用选项');
      await tester.tap(find.text('名单操作'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('从剪贴板导入'));
      await tester.pumpAndSettle();
      expect(find.text('预览导入名单'), findsOneWidget);
      expect(find.text('org.missing.app（未安装）'), findsOneWidget);
      expect(find.text('所选应用绕过 VPN'), findsOneWidget);
      expect(client.commands, isEmpty);
      await tester.tap(find.text('应用到名单'));
      await tester.pumpAndSettle();
      await tester.pump(const Duration(milliseconds: 500));
      await tester.pumpAndSettle();
      expect(find.text('预览导入名单'), findsNothing);
      expect(client.commands, isEmpty);
      await tooltip(tester, '保存分应用设置');
      expect(client.commands.single.$1, 'scope');
      expect(client.commands.single.$2, {
        'profileId': 'one',
        'scope': 'deny',
        'packages': ['org.alpha.app', 'org.missing.app'],
      });
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets('a fully missing clipboard list can be saved in deny mode only', (
    tester,
  ) async {
    final client = FakeConcord();
    client.preview = {
      'scope': 'allow',
      'hasExplicitMode': false,
      'packages': ['org.missing.app'],
      'uninstalled': ['org.missing.app'],
      'canApply': false,
    };
    await openPage(tester, ScopePage(client: client));
    await tooltip(tester, '分应用选项');
    await tester.tap(find.text('名单操作'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('从剪贴板导入'));
    await tester.pumpAndSettle();
    final confirm = find.ancestor(
      of: find.text('应用到名单'),
      matching: find.byType(TextButton),
    );
    expect(tester.widget<TextButton>(confirm).onPressed, isNull);
    await tester.tap(find.text('黑名单'));
    await tester.pumpAndSettle();
    expect(tester.widget<TextButton>(confirm).onPressed, isNotNull);
    await tester.tap(confirm);
    await tester.pumpAndSettle();
    await tester.pump(const Duration(milliseconds: 500));
    await tester.pumpAndSettle();
    expect(client.commands, isEmpty);
    await tooltip(tester, '保存分应用设置');
    expect(client.commands.single.$2, {
      'profileId': 'one',
      'scope': 'deny',
      'packages': ['org.missing.app'],
    });
    expect(tester.takeException(), isNull);
  });

  for (final mode in ['all', 'deny']) {
    testWidgets('explicit clipboard mode $mode accepts an empty list', (
      tester,
    ) async {
      final client = FakeConcord();
      client.preview = {
        'scope': mode,
        'hasExplicitMode': true,
        'packages': <String>[],
        'uninstalled': <String>[],
        'canApply': true,
      };
      await openPage(tester, ScopePage(client: client));
      await tooltip(tester, '分应用选项');
      await tester.tap(find.text('名单操作'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('从剪贴板导入'));
      await tester.pumpAndSettle();
      expect(find.text('预览导入名单'), findsOneWidget);
      await tester.tap(find.text('应用到名单'));
      await tester.pumpAndSettle();
      await tester.pump(const Duration(milliseconds: 500));
      await tester.pumpAndSettle();
      await tooltip(tester, '保存分应用设置');
      expect(client.commands.single.$2, {
        'profileId': 'one',
        'scope': mode,
        'packages': <String>[],
      });
    });
  }

  testWidgets(
    'late resource pages from an old snapshot never replace current rows',
    (tester) async {
      final client = FakeConcord();
      client.state.remove('profileId');
      final oldPage = client.resourcePages[(null, 1, 1)] =
          Completer<Map<String, dynamic>>();
      final newPage = client.resourcePages[(null, 2, 1)] =
          Completer<Map<String, dynamic>>();
      final lastPage = client.resourcePages[(null, 2, 2)] =
          Completer<Map<String, dynamic>>();
      Map<String, dynamic> row(String name) => {
        'kind': 'proxy',
        'name': name,
        'type': 'inline',
        'canUpdate': false,
        'canSideLoad': false,
      };
      client.state.addAll({
        'resourceVersion': 1,
        'resourcesNextOffset': 1,
        'resources': [row('before')],
      });
      await openPage(tester, ResourcesPage(client: client), settle: false);
      expect(client.invokes.single.$2, {'resourceVersion': 1, 'offset': 1});
      client.emit({
        'resourceVersion': 2,
        'resources': [row('current')],
      });
      await tester.pump();
      oldPage.complete({
        'resourceVersion': 1,
        'resources': [row('late')],
      });
      newPage.complete({
        'resourceVersion': 2,
        'resources': [row('next')],
        'resourcesNextOffset': 2,
      });
      await tester.pump();
      expect(client.invokes.last.$2, {'resourceVersion': 2, 'offset': 2});
      lastPage.complete({
        'resourceVersion': 2,
        'resources': [row('last')],
      });
      await tester.pumpAndSettle();
      expect(find.text('before'), findsNothing);
      expect(find.text('late'), findsNothing);
      expect(find.text('current'), findsOneWidget);
      expect(find.text('next'), findsOneWidget);
      expect(find.text('last'), findsOneWidget);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets('resources route same names by kind and update from snapshots', (
    tester,
  ) async {
    final client = FakeConcord();
    final proxy = {
      'kind': 'proxy',
      'name': 'same',
      'type': 'http',
      'canUpdate': true,
      'canSideLoad': true,
      'count': 2,
    };
    final rule = {
      'kind': 'rule',
      'name': 'same',
      'type': 'file',
      'canUpdate': false,
      'canSideLoad': true,
      'count': 8,
    };
    final geo = {
      'kind': 'geo',
      'name': 'MMDB',
      'type': 'geo',
      'canUpdate': true,
      'canSideLoad': false,
    };
    client.state['resources'] = [proxy, rule, geo];
    await openPage(tester, ResourcesPage(client: client));
    expect(find.text('代理提供者'), findsOneWidget);
    expect(find.text('规则提供者'), findsOneWidget);
    expect(find.text('地理资源'), findsOneWidget);
    expect(find.text('same'), findsNWidgets(2));
    final menus = find.byTooltip('same的操作');
    await tester.tap(menus.at(0));
    await tester.pumpAndSettle();
    await tester.tap(find.text('更新'));
    await tester.pumpAndSettle();
    expect(client.commands.single.$1, 'resourceUpdate');
    expect(client.commands.single.$2, {
      'kind': 'proxy',
      'name': 'same',
      'profileId': 'one',
    });
    await tester.tap(menus.at(1));
    await tester.pumpAndSettle();
    await tester.tap(find.text('从本地文件导入'));
    await tester.pumpAndSettle();
    expect(client.invokes.single.$1, 'pickResourceFile');
    expect(client.invokes.single.$2, {
      'kind': 'rule',
      'name': 'same',
      'profileId': 'one',
    });
    await tooltip(tester, '更新全部资源');
    expect(client.commands.last.$1, 'resourceUpdateAll');
    expect(client.commands.last.$2, {'profileId': 'one'});
    client.emit({
      'resources': [
        proxy,
        {
          ...rule,
          'phase': 'failed',
          'lastError': '规则文件内容无效',
          'updatedAt': 1730000000000,
        },
        geo,
      ],
    });
    await tester.pumpAndSettle();
    expect(find.text('规则文件内容无效'), findsOneWidget);
    expect(find.textContaining('最近更新 '), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets('pagination discards rows from a different profile ID', (
    tester,
  ) async {
    final client = FakeConcord();
    final oldPage = client.resourcePages[('one', 1, 1)] =
        Completer<Map<String, dynamic>>();
    final newPage = client.resourcePages[('two', 1, 1)] =
        Completer<Map<String, dynamic>>();
    const row = {'kind': 'proxy', 'name': 'same', 'type': 'inline'};
    client.state.addAll({
      'resourceVersion': 1,
      'resourcesNextOffset': 1,
      'resources': [
        {...row, 'count': 1},
      ],
    });
    await openPage(tester, ResourcesPage(client: client), settle: false);
    expect(client.invokes.single.$2, {
      'profileId': 'one',
      'resourceVersion': 1,
      'offset': 1,
    });
    client.emit({
      'profileId': 'two',
      'resources': [
        {...row, 'count': 2},
      ],
    });
    await tester.pump();
    expect(client.invokes.last.$2, {
      'profileId': 'two',
      'resourceVersion': 1,
      'offset': 1,
    });
    oldPage.complete({
      'profileId': 'one',
      'resourceVersion': 1,
      'resources': [
        {...row, 'count': 3},
      ],
    });
    await tester.pump();
    expect(find.textContaining('2 个代理'), findsOneWidget);
    expect(find.textContaining('3 个代理'), findsNothing);
    newPage.complete({
      'profileId': 'one',
      'resourceVersion': 1,
      'resources': [
        {...row, 'count': 4},
      ],
    });
    await tester.pumpAndSettle();
    expect(find.textContaining('2 个代理'), findsOneWidget);
    expect(find.textContaining('4 个代理'), findsNothing);
    expect(find.text('重试加载资源'), findsOneWidget);

    final retry = client.resourcePages[('two', 1, 1)] =
        Completer<Map<String, dynamic>>();
    await tester.tap(find.text('重试加载资源'));
    retry.complete({
      'profileId': 'two',
      'resourceVersion': 1,
      'resources': [
        {...row, 'name': 'next'},
      ],
    });
    await tester.pumpAndSettle();
    expect(find.text('next'), findsOneWidget);
    expect(find.text('重试加载资源'), findsNothing);
  });

  testWidgets('old menus and picker replies cannot act on new rows', (
    tester,
  ) async {
    final client = FakeConcord();
    const row = {
      'kind': 'proxy',
      'name': 'same',
      'type': 'http',
      'canUpdate': true,
      'canSideLoad': true,
    };
    client.state['resources'] = [
      {...row, 'count': 1},
    ];
    await openPage(tester, ResourcesPage(client: client));
    await tooltip(tester, 'same的操作');
    client.emit({
      'profileId': 'two',
      'resources': [
        {...row, 'count': 2},
      ],
    });
    await tester.pumpAndSettle();
    await tester.tap(find.text('更新'));
    await tester.pumpAndSettle();
    expect(client.commands, isEmpty);

    final picker = client.resourcePicker = Completer<Object?>();
    await tooltip(tester, 'same的操作');
    await tester.tap(find.text('从本地文件导入'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 600));
    await tester.pump();
    expect(client.invokes.single.$1, 'pickResourceFile');
    expect(client.invokes.single.$2, {
      'profileId': 'two',
      'kind': 'proxy',
      'name': 'same',
    });

    client.emit({
      'profileId': 'one',
      'resources': [
        {...row, 'count': 1},
      ],
    });
    await tester.pumpAndSettle();
    final update = client.commandResult = Completer<void>();
    await tooltip(tester, 'same的操作');
    await tester.tap(find.text('更新'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 600));
    await tester.pump();
    expect(client.commands.single.$1, 'resourceUpdate');
    expect(client.commands.single.$2, {
      'profileId': 'one',
      'kind': 'proxy',
      'name': 'same',
    });
    picker.completeError(
      PlatformException(code: 'stale_profile', message: '配置已切换'),
    );
    await tester.pump();
    expect(find.textContaining('处理中'), findsOneWidget);
    expect(find.textContaining('配置已切换'), findsNothing);
    update.complete();
    await tester.pumpAndSettle();
    expect(find.textContaining('处理中'), findsNothing);
  });
}
