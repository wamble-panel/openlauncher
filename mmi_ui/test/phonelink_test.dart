import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart' hide Text;
import 'package:flutter_test/flutter_test.dart';
import 'package:mmi_ui/bridge.dart';
import 'package:mmi_ui/main.dart';
import 'fonts.dart';

/// Phone Link: which card is lit, and whether a tap opens CarPlay / Android Auto.
void main() {
  setUpAll(loadFonts);

  Future<int> opens(WidgetTester tester, Map<String, Object?> status, String card) async {
    Bridge.demo = null;
    var n = 0;
    tester.view.physicalSize = const Size(1280, 800);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(const MethodChannel('mmi'), (c) async {
      if (c.method == 'phoneLinkOpen') n++;
      return c.method == 'phoneLinkGet' ? {'installed': true, 'auto': true, ...status} : null;
    });
    await tester.pumpWidget(const MmiApp(initialPage: 'phonelink'));
    await tester.pump(const Duration(milliseconds: 500));
    await tester.tap(find.text(card));
    await tester.pump(const Duration(milliseconds: 500));
    return n;
  }

  Future<void> end(WidgetTester tester) => tester.pumpWidget(const SizedBox());

  testWidgets('nothing heard yet: a tap still opens it', (tester) async {
    expect(await opens(tester, {'connected': false, 'heard': false}, 'Apple CarPlay'), 1);
    expect(find.text('Tap to open'), findsNWidgets(2));
    await end(tester);
  });

  testWidgets('known to be disconnected: nothing opens', (tester) async {
    expect(await opens(tester, {'connected': false, 'heard': true}, 'Android Auto'), 0);
    expect(find.text('Not connected'), findsNWidgets(2));
    await end(tester);
  });

  testWidgets('Android Auto connected: only its card is lit', (tester) async {
    expect(await opens(tester, {'connected': true, 'heard': true, 'kind': 'android_auto'}, 'Android Auto'), 1);
    expect(find.text('Connected · tap to open'), findsOneWidget);
    await end(tester);
  });

  testWidgets('connected without a mode is not shown as disconnected', (tester) async {
    expect(await opens(tester, {'connected': true, 'heard': true}, 'Apple CarPlay'), 1);
    expect(find.text('Connected · tap to open'), findsNWidgets(2));
    await end(tester);
  });
}
