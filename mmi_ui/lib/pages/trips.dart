import 'dart:async';
import 'package:flutter/widgets.dart' hide Text;
import '../bridge.dart';
import '../i18n.dart';
import '../live.dart';
import '../theme/mib.dart';
import '../theme/mib_icons.dart';
import '../widgets/mib_widgets.dart';

/// Settings · Car · Trips: this drive and the last fifty, with fuel and cost (estimated),
/// and the car's own two trip counters. Everything stays on the unit.
class TripsPage extends StatefulWidget {
  const TripsPage({super.key});
  @override
  State<TripsPage> createState() => _TripsPageState();
}

class _TripsPageState extends State<TripsPage> with Live<TripsPage> {
  @override
  String get liveMethod => 'tripsGet';
  @override
  Duration get liveEvery => const Duration(seconds: 5);

  // Resetting cannot be undone, so it takes a second tap within three seconds.
  String? _armed;
  Timer? _disarm;

  @override
  void dispose() {
    _disarm?.cancel();
    super.dispose();
  }

  Future<void> _confirmed(String key, String method, [Map<String, Object?>? args]) async {
    _disarm?.cancel();
    if (_armed != key) {
      setState(() => _armed = key);
      _disarm = Timer(const Duration(seconds: 3), () => setState(() => _armed = null));
      return;
    }
    setState(() => _armed = null);
    await Bridge.call(method, args);
    if (mounted) await refresh();
  }

  double get _price => (live?['price'] as num?)?.toDouble() ?? 0;

  Future<void> _setPrice(double p) async {
    final v = (p.clamp(0, 100) * 100).round() / 100;
    setState(() => live = {...?live, 'price': v});
    await Bridge.call('tripsPrice', {'price': v});
  }

  String _title(Map<Object?, Object?> t) {
    final d = DateTime.fromMillisecondsSinceEpoch((t['start'] as num).toInt());
    String two(int n) => n.toString().padLeft(2, '0');
    return '${two(d.day)}.${two(d.month)}.  ${two(d.hour)}:${two(d.minute)}';
  }

  String _details(Map<Object?, Object?> t) {
    final m = (t['minutes'] as num).round();
    final litres = t['litres'] as num?;
    return [
      m < 60 ? '$m min' : '${m ~/ 60} h ${m % 60} min',
      'avg ${(t['average'] as num).round()} km/h',
      'max ${(t['max'] as num).round()} km/h',
      if (litres != null) '${litres.toStringAsFixed(1)} L',
      if (litres != null && _price > 0) 'cost ${(litres * _price).toStringAsFixed(2)}',
    ].join('   ');
  }

  String _km(Map<Object?, Object?> t) => '${(t['km'] as num).toStringAsFixed(1)} km';

  @override
  Widget build(BuildContext context) {
    final now = live?['now'] as Map<Object?, Object?>?;
    final trips = ((live?['trips'] as List?) ?? const []).cast<Map<Object?, Object?>>();
    return ListView(padding: const EdgeInsets.only(top: 8, bottom: 24), children: [
      const MibCaption('This drive', top: 8),
      if (now == null)
        const MibRow(label: 'No drive yet', sub: 'Starts by itself when you drive off.')
      else
        MibRow(label: _title(now), value: _km(now), sub: _details(now)),
      MibRow(
        label: 'Fuel price per litre',
        sub: 'Fuel is an estimate from the car\'s average consumption',
        trailing: Row(mainAxisSize: MainAxisSize.min, children: [
          MibIconBox(icon: MibIcons.remove, onTap: () => _setPrice(_price - 0.01)),
          SizedBox(width: 96, child: Text(_price == 0 ? '--' : _price.toStringAsFixed(2), textAlign: TextAlign.center, style: Mib.text(26))),
          MibIconBox(icon: MibIcons.add, onTap: () => _setPrice(_price == 0 ? 1 : _price + 0.01)),
        ]),
      ),
      if (live?['carTrips'] == true) ...[
        const MibCaption('Car\'s own trip counters'),
        for (final n in const [1, 2])
          MibRow(
            label: _armed == 'car$n' ? 'Tap again to reset' : 'Reset trip $n',
            onTap: () => _confirmed('car$n', 'carTripReset', {'n': n}),
          ),
      ],
      if (trips.isNotEmpty) ...[
        const MibCaption('Earlier drives'),
        for (final t in trips) MibRow(label: _title(t), value: _km(t), sub: _details(t)),
        MibRow(label: _armed == 'clear' ? 'Tap again to clear' : 'Clear the list', onTap: () => _confirmed('clear', 'tripsClear')),
      ],
    ]);
  }
}
