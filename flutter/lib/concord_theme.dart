import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/prism_ui.dart';

// FlClash rs defaults from lib/models/config.dart, lib/common/constant.dart,
// lib/providers/state/theme.dart and lib/manager/theme_manager.dart.
ThemeData concordTheme(Brightness brightness) {
  final scheme = seededColorScheme(
    seedColor: const Color(0xFF007AFF),
    brightness: brightness,
    style: ColorStyle.vivid,
  );
  return ThemeData(
    colorScheme: scheme,
    elevatedColorScheme: brightness == Brightness.dark ? scheme.elevated : null,
  );
}

class ConcordUiLocalizations implements UiLocalizations {
  const ConcordUiLocalizations();

  static const delegate = _ConcordUiLocalizationsDelegate();

  @override
  String get back => '返回';
  @override
  String get cancel => '取消';
  @override
  String get clearSearch => '清除搜索';
  @override
  String get close => '关闭';
  @override
  String get copy => '复制';
  @override
  String get cut => '剪切';
  @override
  String get dialog => '对话框';
  @override
  String get hidePassword => '隐藏密码';
  @override
  String get more => '更多';
  @override
  String get noSearchResults => '未找到结果';
  @override
  String get paste => '粘贴';
  @override
  String get reset => '重置';
  @override
  String get select => '选择';
  @override
  String get search => '搜索';
  @override
  String get selectAll => '全选';
  @override
  String get showLess => '收起';
  @override
  String get showMore => '展开';
  @override
  String get showPassword => '显示密码';
  @override
  String get sort => '排序';
  @override
  String get submit => '确定';
}

class _ConcordUiLocalizationsDelegate
    extends LocalizationsDelegate<UiLocalizations> {
  const _ConcordUiLocalizationsDelegate();

  @override
  bool isSupported(Locale locale) => locale.languageCode == 'zh';

  @override
  Future<UiLocalizations> load(Locale locale) =>
      SynchronousFuture(const ConcordUiLocalizations());

  @override
  bool shouldReload(_ConcordUiLocalizationsDelegate old) => false;
}
