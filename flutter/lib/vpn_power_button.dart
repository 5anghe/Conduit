import 'dart:math' as math;

import 'package:flutter/rendering.dart';
import 'package:flutter/widgets.dart';
import 'package:prism_ui/prism_ui.dart';

class VpnPowerButton extends StatefulWidget {
  const VpnPowerButton({
    super.key,
    required this.running,
    required this.label,
    required this.onPressed,
    this.busyLabel,
  });

  final bool running;
  final String label;
  final String? busyLabel;
  final VoidCallback? onPressed;

  @override
  State<VpnPowerButton> createState() => _VpnPowerButtonState();
}

class _VpnPowerButtonState extends State<VpnPowerButton>
    with TickerProviderStateMixin {
  final _faceKey = GlobalKey();
  late final AnimationController _shape;
  late final AnimationController _spin;
  late final AnimationController _press;
  late final AppLifecycleListener _lifecycle;
  ScrollPosition? _scrollPosition;
  bool _appVisible = true;
  bool _routeVisible = true;
  bool _inViewport = false;
  bool _reduceMotion = false;
  bool _checkingViewport = false;
  bool _pressed = false;
  bool _focused = false;

  bool get _animate =>
      !_reduceMotion && _appVisible && _routeVisible && _inViewport;

  @override
  void initState() {
    super.initState();
    _shape = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 320),
      value: widget.running ? 1 : 0,
    );
    // The nine identical lobes pass a fixed point every four seconds.
    _spin = AnimationController(
      vsync: this,
      duration: const Duration(seconds: 36),
    );
    _press = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 125),
      reverseDuration: const Duration(milliseconds: 175),
    );
    final lifecycleState = WidgetsBinding.instance.lifecycleState;
    _appVisible =
        lifecycleState == null || lifecycleState == AppLifecycleState.resumed;
    _lifecycle = AppLifecycleListener(
      onStateChange: (state) {
        _appVisible = state == AppLifecycleState.resumed;
        if (!_appVisible) _setPressed(false);
        _syncMotion();
      },
    );
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _reduceMotion = MediaQuery.disableAnimationsOf(context);
    _routeVisible =
        TickerMode.valuesOf(context).enabled &&
        (ModalRoute.isCurrentOf(context) ?? true);
    final position = Scrollable.maybeOf(context)?.position;
    if (position != _scrollPosition) {
      _scrollPosition?.removeListener(_checkViewportAfterLayout);
      _scrollPosition = position;
      position?.addListener(_checkViewportAfterLayout);
    }
    _checkViewportAfterLayout();
    _syncMotion();
  }

  @override
  void didUpdateWidget(VpnPowerButton oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.onPressed == null) _pressed = false;
    _checkViewportAfterLayout();
    _syncMotion();
  }

  void _checkViewportAfterLayout() {
    if (_checkingViewport) return;
    _checkingViewport = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _checkingViewport = false;
      if (!mounted) return;
      final face = _faceKey.currentContext?.findRenderObject();
      if (face is! RenderBox || !face.attached || !face.hasSize) return;
      final viewport = RenderAbstractViewport.maybeOf(face);
      final visible =
          viewport == null ||
          MatrixUtils.transformRect(
            face.getTransformTo(viewport),
            Offset.zero & face.size,
          ).overlaps(viewport.paintBounds);
      if (visible == _inViewport) return;
      _inViewport = visible;
      _syncMotion();
    });
  }

  void _syncMotion() {
    if (_animate && widget.running) {
      if (!_spin.isAnimating) _spin.repeat();
    } else if (_spin.isAnimating) {
      _spin.stop();
    }
    if (!_animate) {
      _shape.value = widget.running ? 1 : 0;
      _press.value = 0;
      return;
    }
    if (widget.running) {
      if (_shape.status == AnimationStatus.reverse || _shape.isDismissed) {
        _shape.forward();
      }
    } else if (_shape.status == AnimationStatus.forward || _shape.isCompleted) {
      _shape.reverse();
    }
    _animatePress();
  }

  void _animatePress() {
    if (!_animate) return;
    if (_pressed) {
      if (_press.status == AnimationStatus.reverse || _press.isDismissed) {
        _press.forward();
      }
    } else if (_press.status == AnimationStatus.forward || _press.isCompleted) {
      _press.reverse();
    }
  }

  void _setPressed(bool pressed) {
    if (pressed == _pressed) return;
    setState(() => _pressed = pressed);
    _animatePress();
  }

  @override
  void dispose() {
    _scrollPosition?.removeListener(_checkViewportAfterLayout);
    _lifecycle.dispose();
    _press.dispose();
    _spin.dispose();
    _shape.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final colors = context.colorScheme;
    final windowHeight = MediaQuery.sizeOf(context).height;
    final textScale = MediaQuery.textScalerOf(context).scale(16) / 16;
    final onPressed = widget.onPressed;
    final busyLabel = widget.busyLabel;
    return LayoutBuilder(
      builder: (context, constraints) {
        final width = constraints.maxWidth;
        final faceSize = math
            .min(240.0, math.min(width * 0.64, windowHeight * 0.30))
            .clamp(math.min(64.0, width), width)
            .toDouble();
        final painterSize = math.min(faceSize + 44, width);
        final heroHeight = math.max(
          painterSize,
          math.min(windowHeight * 0.53 / math.max(1.0, textScale), 500.0),
        );
        return SizedBox(
          height: heroHeight,
          child: Center(
            child: FocusableActionDetector(
              enabled: onPressed != null,
              mouseCursor: onPressed == null
                  ? SystemMouseCursors.basic
                  : SystemMouseCursors.click,
              onShowFocusHighlight: (focused) =>
                  setState(() => _focused = focused),
              actions: {
                ActivateIntent: CallbackAction<ActivateIntent>(
                  onInvoke: (_) {
                    onPressed?.call();
                    return null;
                  },
                ),
              },
              child: Semantics(
                container: true,
                button: true,
                enabled: onPressed != null,
                toggled: widget.running,
                label: widget.label,
                value: busyLabel,
                liveRegion: busyLabel != null,
                onTap: onPressed,
                child: GestureDetector(
                  excludeFromSemantics: true,
                  behavior: HitTestBehavior.opaque,
                  onTap: onPressed,
                  onTapDown: onPressed == null
                      ? null
                      : (_) => _setPressed(true),
                  onTapUp: onPressed == null ? null : (_) => _setPressed(false),
                  onTapCancel: onPressed == null
                      ? null
                      : () => _setPressed(false),
                  child: RepaintBoundary(
                    key: _faceKey,
                    child: CustomPaint(
                      size: Size.square(painterSize),
                      painter: _PowerPainter(
                        shape: _shape,
                        spin: _spin,
                        press: _press,
                        radius: faceSize / 2,
                        color: colors.primary,
                        busy: busyLabel != null,
                        focused: _focused && onPressed != null,
                        pressed: _pressed && _reduceMotion,
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
        );
      },
    );
  }
}

class _PowerPainter extends CustomPainter {
  _PowerPainter({
    required this.shape,
    required this.spin,
    required this.press,
    required this.radius,
    required this.color,
    required this.busy,
    required this.focused,
    required this.pressed,
  }) : super(repaint: Listenable.merge([shape, spin, press]));

  static const _white = Color(0xFFFFFFFF);
  static const _roundRadius = 0.962;
  static final _petals = _outline(1);

  final Animation<double> shape;
  final Animation<double> spin;
  final Animation<double> press;
  final double radius;
  final Color color;
  final bool busy;
  final bool focused;
  final bool pressed;

  static Path _outline(double amount) {
    final path = Path();
    for (var i = 0; i < 180; i++) {
      final angle = i * math.pi / 90;
      final distance = _roundRadius + 0.038 * amount * math.cos(9 * angle);
      final x = math.sin(angle) * distance;
      final y = -math.cos(angle) * distance;
      if (i == 0) {
        path.moveTo(x, y);
      } else {
        path.lineTo(x, y);
      }
    }
    return path..close();
  }

  @override
  void paint(Canvas canvas, Size size) {
    final amount = Curves.easeInOutCubic.transform(shape.value);
    final center = size.center(Offset.zero);
    final pressAmount = Curves.easeOutCubic.transform(press.value);
    final fill = Color.lerp(
      color,
      const Color(0xFF000000),
      pressed ? 0.10 : 0,
    )!;
    canvas.drawCircle(
      center.translate(0, radius * 0.08),
      radius * 0.91,
      Paint()
        ..color = color.withValues(alpha: 0.14 + 0.08 * amount)
        ..maskFilter = MaskFilter.blur(BlurStyle.normal, radius * 0.13),
    );
    if (focused) {
      canvas.drawCircle(
        center,
        radius + 5,
        Paint()
          ..color = color
          ..style = PaintingStyle.stroke
          ..strokeWidth = 2,
      );
    }
    canvas.save();
    canvas.translate(center.dx, center.dy);
    canvas.scale(radius * (1 - 0.045 * pressAmount));
    final face = Paint()..color = fill;
    if (amount == 0) {
      canvas.drawCircle(Offset.zero, _roundRadius, face);
    } else {
      canvas.save();
      canvas.rotate(spin.value * 2 * math.pi);
      canvas.drawPath(amount == 1 ? _petals : _outline(amount), face);
      canvas.restore();
    }
    _paintMark(canvas, amount);
    canvas.restore();
  }

  void _paintMark(Canvas canvas, double amount) {
    if (amount < 1) {
      final play = Path()
        ..moveTo(-0.135, -0.163)
        ..quadraticBezierTo(-0.135, -0.220, -0.085, -0.192)
        ..lineTo(0.178, -0.041)
        ..quadraticBezierTo(0.248, 0, 0.178, 0.041)
        ..lineTo(-0.085, 0.192)
        ..quadraticBezierTo(-0.135, 0.220, -0.135, 0.163)
        ..close();
      canvas.drawPath(
        play,
        Paint()..color = _white.withValues(alpha: 1 - amount),
      );
    }
    if (amount > 0) {
      final paint = Paint()..color = _white.withValues(alpha: amount);
      for (final x in [-0.126, 0.126]) {
        canvas.drawRRect(
          RRect.fromRectAndRadius(
            Rect.fromCenter(center: Offset(x, 0), width: 0.114, height: 0.418),
            const Radius.circular(0.057),
          ),
          paint,
        );
      }
    }
    if (busy) {
      canvas.drawArc(
        Rect.fromCircle(center: Offset.zero, radius: 0.315),
        -math.pi / 2,
        1.35 * math.pi,
        false,
        Paint()
          ..color = _white.withValues(alpha: 0.75)
          ..style = PaintingStyle.stroke
          ..strokeWidth = 0.023
          ..strokeCap = StrokeCap.round,
      );
    }
  }

  @override
  bool shouldRepaint(_PowerPainter old) =>
      color != old.color ||
      radius != old.radius ||
      busy != old.busy ||
      focused != old.focused ||
      pressed != old.pressed;
}
