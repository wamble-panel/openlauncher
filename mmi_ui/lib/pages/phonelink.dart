import 'package:flutter/widgets.dart' hide Text;
import '../i18n.dart';
import '../bridge.dart';
import '../live.dart';
import '../theme/mib.dart';
import '../theme/mib_icons.dart';
import '../widgets/mib_widgets.dart';
import '../widgets/pressable.dart';

/// Phone Link: MMI's page for the phone. Apple CarPlay and Android Auto run through
/// the unit's licensed engine, hidden: MMI shows the connection and opens the phone's
/// screen only when a phone is connected (Home brings MMI back). Below, the Bluetooth
/// phone: name, battery, signal, and shortcuts to calls, keypad, music and pairing.
class PhoneLinkPage extends StatefulWidget {
  const PhoneLinkPage({super.key, required this.onOpen});
  final ValueChanged<String> onOpen;
  @override
  State<PhoneLinkPage> createState() => _PhoneLinkPageState();
}

class _PhoneLinkPageState extends State<PhoneLinkPage> with Live<PhoneLinkPage> {
  @override
  String get liveMethod => 'phoneLinkGet';
  @override
  String? get liveTopic => 'phonelink';

  @override
  Widget build(BuildContext context) {
    final linked = live?['connected'] == true;
    final kind = (live?['kind'] as String?) ?? 'unknown';
    final apple = kind == 'carplay';
    final android = kind == 'android_auto';
    // Connected without saying as what: either card opens it.
    final either = linked && !apple && !android;
    // Nothing heard from the engine yet (MMI just started): the phone may well be connected.
    final unsure = !linked && live?['heard'] == false;
    final open = linked || unsure ? () => Bridge.call('phoneLinkOpen') : null;
    final unsureText = unsure ? 'Tap to open' : null;
    final available = live?['installed'] != false;
    final ap = (live?['airplay'] as Map?) ?? const {};
    final apInstalled = ap['installed'] == true;
    final apShowing = ap['mirroring'] == true || ap['video'] == true;
    final apMusic = ap['audio'] == true;
    final apTitle = [ap['title'], ap['artist']].whereType<String>().where((t) => t.isNotEmpty).join(' · ');
    return Padding(
      padding: const EdgeInsets.only(left: 8, top: 22, bottom: 20),
      child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
        // CarPlay / Android Auto.
        Expanded(
            child: Row(children: [
              if (available) ...[
              Expanded(child: _Card('Apple CarPlay', active: linked && apple || either, status: unsureText, onTap: open)),
              const SizedBox(width: 18),
              Expanded(child: _Card('Android Auto', active: linked && android || either, status: unsureText, onTap: open)),
              const SizedBox(width: 18),
              ],
              // Screen Mirroring: the iPhone's screen (parked) and music over Wi-Fi, by MMI's
              // built-in AirPlay.
              Expanded(
                child: _Card(
                  'Screen Mirroring',
                  icon: MibIcons.cast_connected,
                  active: apShowing || apMusic,
                  status: !apInstalled
                      ? 'Not available in this build'
                      : apShowing
                          ? 'iPhone screen · tap to open'
                          : apMusic
                              ? (apTitle.isNotEmpty ? apTitle : 'Playing music')
                              : ap['running'] == true
                                  ? 'AirPlay · ready for iPhone'
                                  : 'Starting…',
                  onTap: apShowing ? () => Bridge.call('airplayOpen') : null,
                ),
              ),
            ]),
          ),
        const SizedBox(height: 28),
        if (linked)
          MibRow(label: 'Talk to Siri or Google Assistant', height: 70, onTap: () => Bridge.call('phoneLinkVoice')),
        // Without this right Android ignores the automatic opening while another app is in front.
        if (available && live?['auto'] != false && live?['overApps'] == false)
          MibRow(label: 'Allow opening over other apps', height: 70, onTap: () => Bridge.call('system', {'what': 'overlay'})),
        if (available)
          MibRow(
            label: 'Open CarPlay / Android Auto when the phone connects',
            height: 70,
            trailing: MibToggle(value: live?['auto'] != false, onChanged: (v) async {
              await Bridge.call('settingsSet', {'key': 'phonelinkAuto', 'value': v});
              refresh();
            }),
          ),
      ]),
    );
  }
}

class _Card extends StatelessWidget {
  const _Card(this.title, {required this.active, this.onTap, this.status, this.icon = MibIcons.mobile_share});
  final String title;
  final bool active;
  final VoidCallback? onTap;
  final String? status;
  final IconData icon;
  @override
  Widget build(BuildContext context) => Pressable(
        // Not while no phone is connected: never the engine's own start screen.
        onTap: onTap ?? () {},
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 16),
          decoration: BoxDecoration(
            border: Border.all(color: active ? Mib.white : const Color(0x80FFFFFF), width: active ? 2.5 : 1.2),
            gradient: const LinearGradient(begin: Alignment.topLeft, end: Alignment.bottomRight, colors: [Color(0xFF0B0B0B), Color(0xFF000000)]),
          ),
          child: Column(mainAxisAlignment: MainAxisAlignment.center, children: [
            Icon(icon, size: 96, color: active ? Mib.white : const Color(0xCCFFFFFF)),
            const SizedBox(height: 22),
            Text(title, style: Mib.text(34), maxLines: 1, overflow: TextOverflow.ellipsis),
            const SizedBox(height: 6),
            Text(status ?? (active ? 'Connected · tap to open' : 'Not connected'),
                style: Mib.text(21, color: active ? const Color(0xFF5BD35B) : Mib.grey), maxLines: 2, textAlign: TextAlign.center, overflow: TextOverflow.ellipsis),
          ]),
        ),
      );
}
