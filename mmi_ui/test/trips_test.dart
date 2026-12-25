import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart' show SizedBox;
import 'package:flutter_test/flutter_test.dart';
import 'package:mmi_ui/main.dart';
import 'package:mmi_ui/widgets/mib_widgets.dart';

void main() {
  Future<List<MethodCall>> show(WidgetTester tester, String page, Map<String, Object?> answers) async {
    final calls = <MethodCall>[];
    tester.view.physicalSize = const Size(1280, 800);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(const MethodChannel('mmi'), (c) async {
      calls.add(c);
      return answers[c.method];
    });
    await tester.pumpWidget(MmiApp(initialPage: page));
    await tester.pump(const Duration(milliseconds: 500));
    return calls;
  }

  testWidgets('a car trip counter is reset only by a second tap', (tester) async {
    final calls = await show(tester, 'trips', {
      'tripsGet': {'now': null, 'trips': <Object>[], 'price': 0.0, 'carTrips': true},
    });
    expect(find.text('No drive yet'), findsOneWidget);
    await tester.tap(find.text('Reset trip 1'));
    await tester.pump(const Duration(seconds: 4));
    await tester.tap(find.text('Reset trip 1'));
    await tester.pump(const Duration(milliseconds: 100));
    expect(calls.where((c) => c.method == 'carTripReset'), isEmpty);
    await tester.tap(find.text('Tap again to reset'));
    await tester.pump(const Duration(milliseconds: 300));
    expect(calls.singleWhere((c) => c.method == 'carTripReset').arguments, {'n': 1});
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('vendor app switches only after the command test, and only for replaced apps', (tester) async {
    final apps = [
      {'pkg': 'com.tw.video', 'name': 'Video', 'status': 'safe', 'note': '', 'enabled': true},
      {'pkg': 'com.tw.radio', 'name': 'Radio', 'status': 'test', 'note': '', 'enabled': true},
      {'pkg': 'com.tw.bt', 'name': 'Bluetooth', 'status': 'keep', 'note': '', 'enabled': true},
    ];
    await show(tester, 'vendor', {'vendorGet': {'canSwitch': false, 'apps': apps}});
    expect(find.byType(MibToggle), findsNothing);
    await tester.pumpWidget(const SizedBox());
    final calls = await show(tester, 'vendor', {'vendorGet': {'canSwitch': true, 'apps': apps}});
    // Not for Bluetooth: that one has to stay.
    expect(find.byType(MibToggle), findsNWidgets(2));
    await tester.tap(find.byType(MibToggle).first);
    await tester.pump(const Duration(milliseconds: 300));
    expect(calls.singleWhere((c) => c.method == 'vendorSwitch').arguments, {'pkg': 'com.tw.video', 'on': false});
    await tester.pumpWidget(const SizedBox());
  });
}
