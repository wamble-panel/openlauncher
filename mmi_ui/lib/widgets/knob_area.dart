import 'package:flutter/widgets.dart';

/// Marks the page part of the screen for the knob, so the first turn on a page lands on
/// that page and not on the rail beside it.
class KnobArea extends StatefulWidget {
  const KnobArea({super.key, required this.child});
  final Widget child;

  static _KnobAreaState? _current;

  /// Puts the knob's outline on the page: on [preferred] if it is on screen, else on the
  /// first stop (last stop when turning back). False when the page has nothing to select.
  static bool enter(int dir, {FocusNode? preferred}) => _current?._enter(dir, preferred) ?? false;

  @override
  State<KnobArea> createState() => _KnobAreaState();
}

class _KnobAreaState extends State<KnobArea> {
  final _node = FocusNode(debugLabel: 'page', canRequestFocus: false, skipTraversal: true);

  @override
  void initState() {
    super.initState();
    // While pages cross-fade both are on screen: the newest one has the knob.
    KnobArea._current = this;
  }

  @override
  void dispose() {
    if (KnobArea._current == this) KnobArea._current = null;
    _node.dispose();
    super.dispose();
  }

  bool _enter(int dir, FocusNode? preferred) {
    final stops = _node.traversalDescendants.where((n) => n.context != null && n.canRequestFocus).toList();
    if (stops.isEmpty) return false;
    final FocusNode to;
    if (preferred != null && stops.contains(preferred)) {
      to = preferred;
    } else {
      final rtl = Directionality.of(context) == TextDirection.rtl;
      // Reading order: rows first (a few pixels of difference is still one row), then along the row.
      int order(FocusNode a, FocusNode b) {
        final dy = a.rect.top - b.rect.top;
        if (dy.abs() > 12) return dy.sign.toInt();
        return (rtl ? b.rect.right.compareTo(a.rect.right) : a.rect.left.compareTo(b.rect.left));
      }

      to = stops.reduce((a, b) => (order(a, b) <= 0) == (dir > 0) ? a : b);
    }
    to.requestFocus();
    Scrollable.ensureVisible(to.context!, alignmentPolicy: ScrollPositionAlignmentPolicy.explicit, alignment: 0.5);
    return true;
  }

  @override
  Widget build(BuildContext context) => Focus(focusNode: _node, canRequestFocus: false, skipTraversal: true, child: widget.child);
}
