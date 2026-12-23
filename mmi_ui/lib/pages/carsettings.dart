import 'package:flutter/widgets.dart';
import '../bridge.dart';
import '../live.dart';
import '../widgets/mib_widgets.dart';

/// Settings · Car · Car settings: the car's own door, light and wiper settings. Only
/// what this car reports is listed, always with the value the car reports. Under it,
/// the buttons of the original Opel display.
class CarSettingsPage extends StatefulWidget {
  const CarSettingsPage({super.key});
  @override
  State<CarSettingsPage> createState() => _CarSettingsPageState();
}

class _CarSettingsPageState extends State<CarSettingsPage> with Live<CarSettingsPage> {
  @override
  String get liveMethod => 'carSettingsGet';
  @override
  Duration get liveEvery => const Duration(seconds: 1);

  Future<void> _set(Object? key, int value) async {
    await Bridge.call('carSettingsSet', {'key': key, 'value': value});
    await Future<void>.delayed(const Duration(milliseconds: 500));
    if (mounted) await refresh();
  }

  static const _panel = [('settings', 'Settings'), ('bc', 'BC'), ('left', 'Left'), ('right', 'Right'), ('ok', 'OK')];

  @override
  Widget build(BuildContext context) {
    final usable = live?['usable'] == true;
    final items = ((live?['items'] as List?) ?? const []).cast<Map<Object?, Object?>>();
    return ListView(padding: const EdgeInsets.only(top: 8, bottom: 24), children: [
      if (items.isEmpty)
        MibRow(
          label: live == null || usable ? 'Asking the car…' : 'Not available on this car',
          sub: usable ? 'Switch the ignition on. Only settings your car reports appear here.' : null,
        ),
      for (final i in items) ..._item(i),
      if (usable) ...[
        const MibCaption('Original Opel display'),
        MibSegmented(
          options: [for (final p in _panel) p.$2],
          selected: -1,
          onSelect: (n) => Bridge.call('carPanelKey', {'key': _panel[n].$1}),
        ),
      ],
    ]);
  }

  List<Widget> _item(Map<Object?, Object?> i) {
    final options = (i['options'] as List).cast<String>();
    final value = i['value'] as int;
    if (options.length == 2 && options[0] == 'Off') {
      return [MibRow(label: '${i['label']}', trailing: MibToggle(value: value == 1, onChanged: (x) => _set(i['key'], x ? 1 : 0)))];
    }
    return [
      MibCaption('${i['label']}', top: 14),
      MibSegmented(options: options, selected: value, onSelect: (n) => _set(i['key'], n)),
      const SizedBox(height: 10),
    ];
  }
}
