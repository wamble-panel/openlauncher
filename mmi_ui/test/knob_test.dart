import 'dart:async';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart' hide Text;
import 'package:flutter_test/flutter_test.dart';
import 'package:mmi_ui/bridge.dart';
import 'package:mmi_ui/main.dart';
import 'package:mmi_ui/pages/radio.dart';
import 'fonts.dart';

/// The car's knob, as the host sends it: one turn does one thing, on every page.
const _channel = MethodChannel('mmi');
final _calls = <MethodCall>[];

Iterable<String> get _radioCalls => _calls.map((c) => c.method).where((m) => m.startsWith('radio') && m != 'radioGet' && m != 'radioResume');

Future<void> _key(WidgetTester tester, int code) async {
  await tester.binding.defaultBinaryMessenger.handlePlatformMessage(
      'mmi', const StandardMethodCodec().encodeMethodCall(MethodCall('key', {'code': code})), (_) {});
  for (var i = 0; i < 6; i++) {
    await tester.pump(const Duration(milliseconds: 100));
  }
}

Future<void> _start(WidgetTester tester, String page) async {
  tester.view.physicalSize = const Size(1280, 800);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  _calls.clear();
  tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(_channel, (call) async {
    _calls.add(call);
    return call.method == 'radioGet'
        ? {
            'am': false,
            'freq': 98.5,
            'presets': [
              {'freq': 100.6, 'name': 'Nogoum'},
              {'freq': 104.2, 'name': 'Nile'},
            ],
          }
        : null;
  });
  await tester.pumpWidget(MmiApp(initialPage: page));
  await tester.pump(const Duration(milliseconds: 500));
}

Future<void> _end(WidgetTester tester) => tester.pumpWidget(const SizedBox());

/// Left edge of what the knob has outlined, or null.
double? _outlineLeft() {
  final n = FocusManager.instance.primaryFocus;
  return n == null || n is FocusScopeNode ? null : n.rect.left;
}

void main() {
  const right = 5, press = 66, back = 18, radio = 16, settings = 90;
  setUpAll(loadFonts);
  setUp(() => Bridge.demo = null);

  testWidgets('Radio: turning tunes', (tester) async {
    await _start(tester, 'radio');
    await _key(tester, right);
    expect(_radioCalls, ['radioStep']);
    await _end(tester);
  });

  testWidgets('after leaving Radio, turning only moves the outline', (tester) async {
    await _start(tester, 'home');
    await _key(tester, radio);
    await _key(tester, right);
    await _key(tester, settings);
    _calls.clear();
    for (var i = 0; i < 4; i++) {
      await _key(tester, right);
    }
    expect(_radioCalls, isEmpty);
    expect(_outlineLeft(), isNotNull);
    await _end(tester);
  });

  testWidgets('the first turn on a page lands on the page, not the rail', (tester) async {
    await _start(tester, 'settings');
    await _key(tester, right);
    final railEnd = tester.view.physicalSize.width * 0.08;
    expect(_outlineLeft(), greaterThan(railEnd));
    await _end(tester);
  });

  testWidgets('Radio: press, turn, press tunes the second favourite', (tester) async {
    await _start(tester, 'radio');
    await _key(tester, press);
    await _key(tester, right);
    await _key(tester, press);
    expect(_radioCalls, ['radioTune']);
    expect((_calls.lastWhere((c) => c.method == 'radioTune').arguments as Map)['freq'], 104.2);
    await _end(tester);
  });

  testWidgets('Radio: back to tuning by itself, or with BACK', (tester) async {
    await _start(tester, 'radio');
    await _key(tester, press);
    await tester.pump(const Duration(seconds: 7));
    await _key(tester, right);
    expect(_radioCalls, ['radioStep']);

    await _key(tester, press);
    await _key(tester, back);
    expect(find.byType(RadioPage), findsOneWidget);
    await _key(tester, right);
    expect(_radioCalls, ['radioStep', 'radioStep']);
    await _end(tester);
  });

  Future<void> warn(WidgetTester tester, List<Object?> list) async {
    await tester.binding.defaultBinaryMessenger.handlePlatformMessage(
        'mmi', const StandardMethodCodec().encodeMethodCall(MethodCall('warnings', list)), (_) {});
    await tester.pump(const Duration(milliseconds: 300));
  }

  const hot = {'kind': 'coolant', 'value': 119.0, 'wheel': -1};
  const tyre = {'kind': 'tyre', 'value': 160.0, 'wheel': 2};

  testWidgets('car warnings: the worst first, BACK closes it, it stays closed', (tester) async {
    await _start(tester, 'radio');
    await warn(tester, [hot, tyre]);
    expect(find.text('Engine too hot: 119 °C'), findsOneWidget);
    await _key(tester, back);
    expect(find.text('Engine too hot: 119 °C'), findsNothing);
    expect(find.text('Rear left tyre low: 1.6 bar'), findsOneWidget);
    expect(find.byType(RadioPage), findsOneWidget);
    await tester.pump(const Duration(seconds: 13));
    expect(find.text('Rear left tyre low: 1.6 bar'), findsNothing);
    await warn(tester, [hot]);
    expect(find.text('Engine too hot: 119 °C'), findsNothing);
    await warn(tester, []);
    await warn(tester, [hot]);
    expect(find.text('Engine too hot: 119 °C'), findsOneWidget);
    await _end(tester);
  });

  testWidgets('USB music: a slow answer for an earlier tab is not shown', (tester) async {
    await _start(tester, 'usb');
    Bridge.demo = null;
    final waiting = <String, Completer<ByteData?>>{};
    const codec = StandardMethodCodec();
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMessageHandler('mmi', (d) {
      final c = codec.decodeMethodCall(d);
      if (c.method != 'usbGet') return Future.value(codec.encodeSuccessEnvelope(null));
      return (waiting['${(c.arguments as Map)['mode']}'] = Completer<ByteData?>()).future;
    });
    addTearDown(() => messenger.setMockMessageHandler('mmi', null));
    await tester.tap(find.text('Albums'));
    await tester.pump();
    await tester.tap(find.text('Artists'));
    await tester.pump();
    ByteData answer(String t) => codec.encodeSuccessEnvelope({'scanning': false, 'count': 1, 'items': [{'key': t, 'title': t, 'sub': ''}]});
    waiting['artists']!.complete(answer('An artist'));
    await tester.pump();
    waiting['albums']!.complete(answer('An album'));
    await tester.pump();
    expect(find.text('An artist'), findsOneWidget);
    expect(find.text('An album'), findsNothing);
    await _end(tester);
  });
}
