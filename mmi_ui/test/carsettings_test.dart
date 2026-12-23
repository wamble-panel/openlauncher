import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart' show SizedBox;
import 'package:flutter_test/flutter_test.dart';
import 'package:mmi_ui/main.dart';
import 'package:mmi_ui/widgets/mib_widgets.dart';

void main() {
  Future<List<MethodCall>> show(WidgetTester tester, Map<String, Object?> state) async {
    final calls = <MethodCall>[];
    tester.view.physicalSize = const Size(1280, 800);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(const MethodChannel('mmi'), (c) async {
      calls.add(c);
      return c.method == 'carSettingsGet' ? state : null;
    });
    await tester.pumpWidget(const MmiApp(initialPage: 'carsettings'));
    await tester.pump(const Duration(milliseconds: 500));
    return calls;
  }

  testWidgets('shows the car\'s settings and sends a change', (tester) async {
    final calls = await show(tester, {
      'usable': true,
      'items': [
        {'key': 'autoLock', 'label': 'Lock doors when driving off', 'value': 1, 'options': ['Off', 'On']},
        {'key': 'exitLights', 'label': 'Lights stay on after leaving', 'value': 0, 'options': ['Off', '30 s', '60 s', '120 s']},
      ],
    });
    await tester.tap(find.byType(MibToggle));
    await tester.tap(find.text('60 s'));
    await tester.tap(find.text('BC'));
    await tester.pump(const Duration(milliseconds: 600));
    final sets = calls.where((c) => c.method == 'carSettingsSet').map((c) => c.arguments).toList();
    expect(sets, [{'key': 'autoLock', 'value': 0}, {'key': 'exitLights', 'value': 2}]);
    expect(calls.where((c) => c.method == 'carPanelKey').single.arguments, {'key': 'bc'});
    // The car still says "on": the page keeps showing the car's value.
    expect(tester.widget<MibToggle>(find.byType(MibToggle)).value, true);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('says so while the car has not answered, and on other cars', (tester) async {
    await show(tester, {'usable': true, 'items': <Object>[]});
    expect(find.text('Asking the car…'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
    await show(tester, {'usable': false, 'items': <Object>[]});
    expect(find.text('Not available on this car'), findsOneWidget);
    expect(find.text('BC'), findsNothing);
    await tester.pumpWidget(const SizedBox());
  });
}
