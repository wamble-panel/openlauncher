import 'package:flutter/services.dart';

/// MMI's real fonts for the tests (Flutter's test font is far wider and breaks the layout).
Future<void> loadFonts() async {
  final roboto = FontLoader('Roboto')
    ..addFont(rootBundle.load('assets/fonts/Roboto-400.ttf'))
    ..addFont(rootBundle.load('assets/fonts/Roboto-500.ttf'));
  await roboto.load();
  await (FontLoader('MibSymbols')..addFont(rootBundle.load('assets/fonts/MibSymbols.ttf'))).load();
}
