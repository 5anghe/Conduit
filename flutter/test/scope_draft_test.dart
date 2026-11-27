import 'dart:async';
import 'dart:convert';

import 'package:concord_android/main.dart';
import 'package:concord_android/scope_page.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';

import 'scope_resources_test.dart' show FakeConcord, openPage, tooltip;

class _DraftClient extends FakeConcord {
  _DraftClient(this.drafts);

  final Map<String, String> drafts;
  final reads = <String, Completer<String?>>{};

  @override
  Future<dynamic> invoke(
    String method, [
    Map<String, dynamic> args = const {},
  ]) async {
    switch (method) {
      case 'readScopeDraft':
        final profile = args['profileId'] as String;
        return reads[profile]?.future ?? drafts[profile];
      case 'writeScopeDraft':
        final profile = args['profileId'] as String;
        final expected = args['expected'];
        if (expected == null || drafts[profile] == expected) {
          final draft = args['draft'];
          if (draft is String) {
            drafts[profile] = draft;
          } else {
            drafts.remove(profile);
          }
        }
        return null;
      default:
        return super.invoke(method, args);
    }
  }
}

String _storedDraft() => jsonEncode({
  'base': {
    'followYaml': false,
    'scope': 'allow',
    'packages': ['org.hidden.keep'],
  },
  'selection': {
    'followYaml': false,
    'scope': 'allow',
    'packages': ['org.alpha.app', 'org.hidden.keep'],
  },
});

void main() {
  testWidgets('draft survives editor destruction and clears after core reply', (
    tester,
  ) async {
    final drafts = <String, String>{};
    final before = _DraftClient(drafts);
    await openPage(tester, ScopePage(client: before));
    await tooltip(tester, '选择全部可见应用');
    expect(drafts.keys, ['one']);
    expect(before.commands, isEmpty);

    await tester.pumpWidget(const SizedBox.shrink());
    final reopened = _DraftClient(drafts);
    await openPage(tester, ScopePage(client: reopened));
    expect(find.byTooltip('取消选择可见应用'), findsOneWidget);
    expect(reopened.commands, isEmpty);
    final pending = reopened.commandResult = Completer<void>();
    await tester.tap(find.byTooltip('保存分应用设置'));
    await tester.pump();
    expect(drafts.keys, ['one']);
    expect(reopened.commands.single.$2, {
      'profileId': 'one',
      'scope': 'allow',
      'packages': ['org.alpha.app', 'org.beta.app', 'org.hidden.keep'],
    });
    pending.complete();
    await tester.pumpAndSettle();
    expect(drafts, isEmpty);
    expect(find.byTooltip('保存分应用设置'), findsNothing);
  });

  testWidgets('late draft reads cannot cross profiles and stale bases clear', (
    tester,
  ) async {
    final saved = _storedDraft();
    final drafts = {'one': saved};
    final client = _DraftClient(drafts);
    final loading = client.reads['one'] = Completer<String?>();
    await openPage(tester, ScopePage(client: client));
    client.emit({
      'profileId': 'two',
      'packages': ['org.beta.app'],
    });
    loading.complete(saved);
    await tester.pumpAndSettle();
    expect(drafts['one'], saved);
    expect(find.byTooltip('保存分应用设置'), findsNothing);
    expect(client.commands, isEmpty);

    client.reads.clear();
    client.emit({
      'profileId': 'one',
      'packages': ['org.beta.app'],
    });
    await tester.pumpAndSettle();
    expect(drafts, isEmpty);
    expect(find.byTooltip('保存分应用设置'), findsNothing);
    expect(client.commands, isEmpty);
  });

  testWidgets('a cold app restores the scope route and discard clears it', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(360, 800);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    final state = FakeConcord().state;
    String? draft = _storedDraft();
    var active = true;
    final commands = <String>[];
    final messenger = tester.binding.defaultBinaryMessenger;
    const methods = MethodChannel('org.concord.android/commands');
    const events = EventChannel('org.concord.android/state');
    messenger.setMockStreamHandler(
      events,
      MockStreamHandler.inline(
        onListen: (_, sink) => sink.success({'ready': true, 'state': state}),
      ),
    );
    messenger.setMockMethodCallHandler(methods, (call) async {
      switch (call.method) {
        case 'readScopeRoute':
          return active;
        case 'readScopeDraft':
          return draft;
        case 'writeScopeRoute':
          active = call.arguments['active'] == true;
        case 'writeScopeDraft':
          if (call.arguments['expected'] == draft) draft = null;
        case 'installedApps':
          return [
            {'package': 'org.alpha.app', 'name': 'Alpha', 'hasInternet': true},
          ];
        case 'command':
          commands.add(call.arguments['action'] as String);
      }
      return null;
    });
    addTearDown(() {
      messenger.setMockMethodCallHandler(methods, null);
      messenger.setMockStreamHandler(events, null);
    });
    await tester.pumpWidget(const ConcordApp());
    await tester.pumpAndSettle();
    expect(find.byType(ScopePage), findsOneWidget);
    expect(find.byTooltip('保存分应用设置'), findsOneWidget);
    expect(active, isTrue);
    expect(commands, isEmpty);

    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    await tester.tap(find.text('放弃'));
    await tester.pumpAndSettle();
    expect(find.byType(ScopePage), findsNothing);
    expect(draft, isNull);
    expect(active, isFalse);
    expect(commands, isEmpty);
  });
}
