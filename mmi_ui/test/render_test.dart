// Renders every Flutter page at the car screen's size (1280 × 800, mdpi) into
// goldens/<page>.png with sample data, to compare with the designs:
//   flutter test --update-goldens
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mmi_ui/bridge.dart';
import 'package:mmi_ui/car_art.dart';
import 'package:mmi_ui/unit.dart';
import 'dart:async';
import 'dart:io';
import 'package:mmi_ui/main.dart';
import 'package:mmi_ui/pages/home.dart';
import 'package:mmi_ui/shell/shell.dart';
import 'fonts.dart';


final _demo = <String, Object?>{
  'phoneGet': {'connected': true, 'name': 'iPhone', 'battery': 4, 'signal': 3, 'music': 'Blinding Lights'},
  'phoneLinkGet': {'installed': true, 'connected': true, 'mode': 'carplay_wireless', 'auto': true, 'airplay': {'installed': true, 'running': true, 'name': 'MMI'}},
  'usbGet': {
    'scanning': false, 'count': 214,
    'items': [
      {'key': '1', 'title': 'Track One', 'sub': 'Artist A · Album X', 'song': true},
      {'key': '2', 'title': 'Track Two', 'sub': 'Artist B · Album Y', 'song': true},
      {'key': '3', 'title': 'Track Three', 'sub': 'Artist A · Album X', 'song': true},
    ],
  },
  'healthGet': {
    'temps': [{'name': 'cpu_thermal_zone', 'c': 62.0}, {'name': 'gpu_thermal_zone', 'c': 58.0}, {'name': 'ddr_thermal_zone', 'c': 55.0}],
    'cores': [{'cur': 1416, 'max': 1608}, {'cur': 1416, 'max': 1608}, {'cur': 1008, 'max': 1608}, {'cur': 1008, 'max': 1608}],
    'gpuMhz': 504, 'ramTotalMb': 1964, 'ramFreeMb': 812, 'mmiMb': 186, 'uptimeMin': 42,
  },
  'soundGet': {
    'gains': [1.0, 1.0, -1.5, -2.0, -0.5, 0.0, 1.5, 1.5, 1.0, 0.5],
    'effective': [3.4, 3.0, -0.3, -1.6, -0.5, 0.0, 1.5, 1.9, 2.0, 1.7],
    'centres': [31, 63, 125, 250, 500, 1000, 2000, 4000, 8000, 16000],
    'preset': 'Natural', 'loudness': true, 'enabled': true, 'engine': 'dynamics', 'chipUsable': true, 'chipOn': true,
    'presets': [
      {'name': 'Flat', 'about': 'Nothing changed: the recording as it is.'},
      {'name': 'Natural', 'about': 'Made for a car cabin: tames the boom cars add around 125–250 Hz and lifts voice clarity a little.'},
      {'name': 'Bass', 'about': 'Deeper, fuller low end without muddying voices.'},
      {'name': 'Rock', 'about': 'Punchy drums and bass, forward guitars, crisp cymbals.'},
      {'name': 'Voice', 'about': 'News, podcasts and calls: less rumble, clearer speech over road noise.'},
    ],
  },
  'tripsGet': {
    'price': 1.75, 'carTrips': true,
    'now': {'start': 1793000000000, 'end': 1793001500000, 'km': 18.4, 'minutes': 24.0, 'average': 46.0, 'max': 98, 'litres': 1.29},
    'trips': [
      {'start': 1792910000000, 'end': 1792914500000, 'km': 81.3, 'minutes': 74.0, 'average': 66.0, 'max': 128, 'litres': 5.69},
      {'start': 1792820000000, 'end': 1792820700000, 'km': 6.2, 'minutes': 13.0, 'average': 29.0, 'max': 54, 'litres': null},
    ],
  },
  'vendorGet': {
    'canSwitch': true,
    'apps': [
      {'pkg': 'com.dofun.variety', 'name': 'Vendor home screen', 'status': 'safe', 'note': 'MMI is the home screen', 'enabled': true},
      {'pkg': 'com.tw.radio', 'name': 'Radio', 'status': 'test', 'note': 'MMI is the whole radio; check tuning, names and car buttons first', 'enabled': true},
      {'pkg': 'com.tw.bt', 'name': 'Bluetooth', 'status': 'keep', 'note': 'Calls, phonebook and Bluetooth music', 'enabled': true},
      {'pkg': 'com.tw.video', 'name': 'Video', 'status': 'safe', 'note': 'Use any video app from Apps', 'enabled': false},
    ],
  },
  'ampGet': {'balance': 9, 'fader': 9, 'chip': 'other'},
  'carSettingsGet': {
    'usable': true,
    'items': [
      {'key': 'autoLock', 'label': 'Lock doors when driving off', 'value': 1, 'options': ['Off', 'On']},
      {'key': 'autoUnlock', 'label': 'Unlock doors when parked', 'value': 2, 'options': ['Off', 'Driver door', 'All doors']},
      {'key': 'exitLights', 'label': 'Lights stay on after leaving', 'value': 1, 'options': ['Off', '30 s', '60 s', '120 s']},
      {'key': 'rearWiper', 'label': 'Rear wiper in reverse', 'value': 1, 'options': ['Off', 'On']},
    ],
  },
  'carGet': {'speed': 0, 'rpm': 820, 'voltage': 14.1, 'coolant': 88, 'oilLife': 72, 'range': 412, 'consumption': 7.4, 'outside': 27, 'tyres': [230, 230, 220, 220]},
  'weatherGet': {
    'place': 'Nasr City', 'temp': 27, 'code': 1, 'wind': 14, 'hi': 31, 'lo': 19, 'updated': '12:30',
    'days': [
      {'day': 'Tue', 'code': 0, 'hi': 31, 'lo': 19}, {'day': 'Wed', 'code': 2, 'hi': 30, 'lo': 18}, {'day': 'Thu', 'code': 3, 'hi': 28, 'lo': 18},
      {'day': 'Fri', 'code': 61, 'hi': 25, 'lo': 17}, {'day': 'Sat', 'code': 0, 'hi': 29, 'lo': 18}, {'day': 'Sun', 'code': 1, 'hi': 30, 'lo': 19},
    ],
  },
  'eqGet': {'levels': [200, 200, 200, 200, 200], 'min': -1500, 'max': 1500, 'preset': 'Custom', 'speedVolume': 2},
  'unitGet': {
    'platform': 'TW', 'platformLabel': 'TW (Topway)', 'chip': 'ceres-b6', 'android': '10', 'build': 'V13.2.1',
    'features': {
      for (final k in ['radio', 'phone', 'carinfo', 'camera', 'keys', 'climate', 'sound', 'music', 'nav', 'apps', 'weather']) k: {'mode': 'mmi'},
      'phonelink': {'mode': 'mmi', 'pkg': 'com.zjinnova.zlink'},
    },
  },
  'settingsGet': {'brightness': 0.55, 'dayNight': 0, 'touchSounds': true, 'screenOff': false, 'clock24': true, 'canWrite': true, 'metric': true, 'cameraAlerts': true, 'version': '2.0.0'},
  'radioGet': {
    'am': false, 'freq': 100.6, 'name': 'Nogoum FM', 'genre': 'Pop', 'stereo': true, 'text': 'Now: Morning Show with Ahmed',
    'logo': '../app/src/main/assets/radio_logos/100.6.png',
    'presets': [
      {'freq': 100.6, 'name': 'Nogoum FM', 'logo': '../app/src/main/assets/radio_logos/100.6.png'},
      {'freq': 92.7, 'name': 'Mega FM', 'logo': '../app/src/main/assets/radio_logos/92.7.png'},
      {'freq': 104.2, 'name': 'Nile FM', 'logo': '../app/src/main/assets/radio_logos/104.2.png'},
      {'freq': 90.9, 'name': 'El Radio 9090', 'logo': '../app/src/main/assets/radio_logos/90.9.png'},
      {'freq': 105.3, 'name': 'Nagham FM', 'logo': '../app/src/main/assets/radio_logos/105.3.png'},
      {'freq': 93.7, 'name': 'On Sport FM', 'logo': '../app/src/main/assets/radio_logos/93.7.png'},
    ],
  },
  'appsGet': {'found': ['browser', 'files', 'music', 'video', 'camera', 'calculator', 'calendar', 'clock', 'gallery', 'maps', 'weather', 'settings', 'store', 'notes', 'recorder'], 'others': []},
  'callsGet': {
    'allowed': true,
    'calls': [
      {'name': 'Ahmed', 'number': '01001234567', 'type': 'in', 'when': '10:42'},
      {'name': 'Mum', 'number': '0100', 'type': 'out', 'when': 'Yesterday'},
      {'name': 'Unknown', 'number': '0122', 'type': 'missed', 'when': 'Yesterday'},
      {'name': 'Omar', 'number': '0111', 'type': 'in', 'when': 'Mon'},
      {'name': 'Work', 'number': '0222', 'type': 'out', 'when': 'Sun'},
      {'name': 'Sara', 'number': '0155', 'type': 'missed', 'when': 'Sat'},
      {'name': 'Garage', 'number': '0233', 'type': 'in', 'when': 'Fri'},
    ],
  },
  'mediaGet': {'title': 'Blinding Lights', 'artist': 'The Weeknd', 'album': 'After Hours', 'playing': true, 'pos': 80000, 'dur': 202000, 'source': 'My iPhone'},
  'sourcesGet': {'sources': [{'key': 'bt', 'label': 'Bluetooth audio · My iPhone', 'kind': 'bt', 'playing': true}, {'key': 'usb', 'label': 'USB', 'kind': 'usb'}]},
  'btGet': {
    'scanning': true, 'name': 'MMI 1280',
    'devices': [
      {'name': 'Galaxy S24', 'address': '1'}, {'name': 'iPhone 15', 'address': '2'},
      {'name': 'Pixel 8', 'address': '3'}, {'name': 'OnePlus 12', 'address': '4'},
    ],
  },
};

Future<void> _render(WidgetTester tester, Widget app, String name) async {
  tester.view.physicalSize = const Size(1280, 800);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  await _homeArt(tester);
  await _radioLogos(tester);
  await tester.pumpWidget(app);
  await tester.runAsync(() async {
    for (final e in find.byType(Image).evaluate()) {
      await precacheImage((e.widget as Image).image, e);
    }
  });
  for (var i = 0; i < 10; i++) {
    await tester.pump(const Duration(milliseconds: 100));
  }
  await expectLater(find.byType(MmiApp), matchesGoldenFile('../goldens/$name.png'));
  await tester.pumpWidget(const SizedBox());
}

/// Decodes the home pictures at the size Home asks for (1280-wide screen), as a running
/// unit would have done by the time Home shows; the test clock cannot load files itself.
Future<void> _homeArt(WidgetTester tester) => tester.runAsync(() async {
      final w = (348 * 1280 / 1920).round();
      for (final t in homeTiles) {
        final done = Completer<void>();
        homeArt(t, w).resolve(ImageConfiguration.empty).addListener(ImageStreamListener((_, _) => done.complete(), onError: (_, _) => done.complete()));
        await done.future;
      }
    });

/// The demo station logos, decoded at the sizes the Radio page asks for.
Future<void> _radioLogos(WidgetTester tester) => tester.runAsync(() async {
      for (final f in ['100.6', '87.8', '92.7', '104.2', '90.9', '105.3', '93.7']) {
        for (final w in [256, 128]) {
          final done = Completer<void>();
          ResizeImage.resizeIfNeeded(w, null, FileImage(File('../app/src/main/assets/radio_logos/$f.png')))
              .resolve(ImageConfiguration.empty)
              .addListener(ImageStreamListener((_, _) => done.complete(), onError: (_, _) => done.complete()));
          await done.future;
        }
      }
    });

void main() {
  setUpAll(() async {
    await loadFonts();
    Bridge.demo = _demo;
  });
  for (final page in MmiPage.values) {
    testWidgets('render ${page.name}', (tester) => _render(tester, MmiApp(initialPage: page.name), page.name));
  }
  testWidgets('render boot', (tester) async {
    tester.view.physicalSize = const Size(1280, 800);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(const MmiApp(splash: true));
    await tester.runAsync(() async {
      for (final e in find.byType(Image).evaluate()) {
        await precacheImage((e.widget as Image).image, e);
      }
    });
    await tester.pump(const Duration(milliseconds: 1400));
    await expectLater(find.byType(MmiApp), matchesGoldenFile('../goldens/boot.png'));
    await tester.pump(const Duration(seconds: 2));
    await tester.pumpWidget(const SizedBox());
  });
  testWidgets('render settings on a 7-inch 1024 x 600 screen', (tester) async {
    tester.view.physicalSize = const Size(1024, 600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(const MmiApp(initialPage: 'settings'));
    await tester.runAsync(() async {
      for (final e in find.byType(Image).evaluate()) {
        await precacheImage((e.widget as Image).image, e);
      }
    });
    for (var i = 0; i < 10; i++) {
      await tester.pump(const Duration(milliseconds: 100));
    }
    await expectLater(find.byType(MmiApp), matchesGoldenFile('../goldens/settings_7inch.png'));
    await tester.pumpWidget(const SizedBox());
  });
  testWidgets('render call', (tester) => _render(
      tester,
      MmiApp(initialCall: {'state': 'active', 'name': 'Ahmed', 'number': '0100 123 4567', 'since': DateTime.now().millisecondsSinceEpoch - 151000}),
      'call'));
  // A Nissan Sunny unit: its own car on Home, at start-up and in Car information.
  group('Nissan Sunny', () {
    late Map<String, Object?> saved;
    setUp(() {
      saved = Bridge.demo!;
      Bridge.demo = {
        ...saved,
        'carGet': {'speed': 0, 'rpm': 760, 'voltage': 13.9, 'outside': 31, 'carName': 'Nissan Sunny', 'carArt': 'sunny'},
        'settingsGet': {...saved['settingsGet']! as Map, 'carArt': 'sunny', 'carArtSetting': 'sunny', 'carName': 'Nissan Sunny'},
        'unitGet': _wj,
      };
      carArt.value = 'sunny';
      unit.value = _wj;
    });
    tearDown(() {
      Bridge.demo = saved;
      carArt.value = 'opel';
      unit.value = const {};
    });
    testWidgets('render home', (tester) => _render(tester, const MmiApp(initialPage: 'home'), 'sunny_home'));
    testWidgets('render car information', (tester) => _render(tester, const MmiApp(initialPage: 'carinfo'), 'sunny_carinfo'));
    testWidgets('render car settings', (tester) => _render(tester, const MmiApp(initialPage: 'carset'), 'sunny_carset'));
    testWidgets('render this unit', (tester) => _render(tester, const MmiApp(initialPage: 'unitinfo'), 'sunny_unitinfo'));
  });
}

/// The Sunny's WJ (MediaTek) unit as MMI would find it: the unit's own apps for the
/// radio, phone and car data, the camera handled by the unit, no climate.
const _wj = <String, Object?>{
  'platform': 'WJ', 'platformLabel': 'WJ · MediaTek', 'chip': 'mt8163', 'android': '9', 'build': 'WJ_2025.06.13.16_1224',
  'features': {
    'radio': {'mode': 'app', 'pkg': 'com.hcn.radio'},
    'phone': {'mode': 'app', 'pkg': 'com.hcn.btphone'},
    'carinfo': {'mode': 'app', 'pkg': 'com.hcn.carinfo'},
    'camera': {'mode': 'system', 'pkg': 'com.auto.hcamera'},
    'keys': {'mode': 'app', 'pkg': 'com.hcn.swc'},
    'climate': {'mode': 'none'},
    'phonelink': {'mode': 'app', 'pkg': 'com.zjinnova.zlink'},
    'sound': {'mode': 'mmi'}, 'music': {'mode': 'mmi'}, 'nav': {'mode': 'mmi'}, 'apps': {'mode': 'mmi'}, 'weather': {'mode': 'mmi'},
  },
};
