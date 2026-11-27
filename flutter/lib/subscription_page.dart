import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/icons/icons.dart';
import 'package:prism_ui/prism_ui.dart';

import 'app_glyphs.dart';
import 'concord_client.dart';
import 'concord_page.dart';

class SubscriptionPage extends StatefulWidget {
  const SubscriptionPage({super.key, required this.client});

  final ConcordClient client;

  @override
  State<SubscriptionPage> createState() => _SubscriptionPageState();
}

class _SubscriptionPageState extends State<SubscriptionPage> {
  final _link = TextEditingController();
  String? _validationError;
  bool _submitting = false;

  @override
  void dispose() {
    _link.dispose();
    super.dispose();
  }

  Future<void> _submit() async {
    if (_submitting || !widget.client.ready) return;
    final address = _link.text.trim();
    final uri = Uri.tryParse(address);
    if (uri == null ||
        (uri.scheme != 'http' && uri.scheme != 'https') ||
        uri.host.isEmpty ||
        RegExp(r'\s').hasMatch(address)) {
      setState(() => _validationError = '请输入完整的 HTTP 或 HTTPS 链接');
      return;
    }
    setState(() {
      _validationError = null;
      _submitting = true;
    });
    FocusScope.of(context).unfocus();
    try {
      await widget.client.command('addProfileUrl', {'url': address});
      if (mounted && ModalRoute.of(context)?.isCurrent == true) {
        Navigator.of(context).pop();
      }
    } catch (_) {
      if (mounted) setState(() => _validationError = '无法导入链接，请重试');
    } finally {
      if (mounted) setState(() => _submitting = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.client,
      builder: (context, _) => PopScope<void>(
        canPop: !_submitting,
        child: ConcordPage(
          title: '从订阅链接导入',
          onBack: () => Navigator.of(context).maybePop(),
          children: [
            TextField(
              controller: _link,
              enabled: !_submitting,
              keyboardType: TextInputType.url,
              textInputAction: TextInputAction.go,
              autocorrect: false,
              enableSuggestions: false,
              enableIMEPersonalizedLearning: false,
              onChanged: (_) {
                if (_validationError != null) {
                  setState(() => _validationError = null);
                }
              },
              onSubmitted: (_) => _submit(),
              decoration: InputDecoration(
                hintText: '配置或订阅的 HTTP(S) 链接',
                errorText: _validationError,
              ),
            ),
            const SizedBox(height: 16),
            FilledButton.icon(
              onPressed: widget.client.ready && !_submitting ? _submit : null,
              icon: _submitting
                  ? const ActivityIndicator(size: 20)
                  : const GlyphIcon(AppGlyphs.importFile, size: 20),
              label: const Text('导入链接'),
            ),
            if (!widget.client.ready)
              Padding(
                padding: const EdgeInsets.only(top: 8),
                child: Semantics(
                  liveRegion: true,
                  child: Text(
                    '正在连接服务…',
                    style: AppTextStyle.footnote.of(context),
                    textAlign: TextAlign.center,
                  ),
                ),
              ),
          ],
        ),
      ),
    );
  }
}
