# The unit's own apps, and what it takes to run without them

From the Astra unit's apps as sent on 25 Dec 2026 (94 packages, 567 MB). Interface facts only; no vendor code
is copied into MMI. "Not tried" means read in the app, not seen working from MMI in the car.

## Already replaced by MMI (can be switched off)

| App | What it did | In MMI |
|---|---|---|
| `com.tw.radio` + theme | Tuner screen. Process always kept running; once opened it answers the car's radio commands (40449) on every page | Whole radio over the same messages (1025, 1026, 1028, 1029). The car service has its own "hide radio" function for this app |
| `com.tw.music` + theme | USB music | USB page |
| `com.tw.eq` | Equaliser for the sound chip, preset pop-ups | Software equaliser, or the sound chip itself (types 3 and 6); balance and fader read back from the chip. Type 3, the Astra's, not tried yet |
| `com.dofun.dofunweather.main` | Weather | Weather page |
| `com.dofun.carassistant.car` | Shows Car Info Service data. Also follows its own server, which can switch on sending the position and ask for photos: **switch this one off first** | Car pages read the same service |
| `com.tw.video` + theme | USB video | `MmiVideoActivity`: USB and SD videos, picture hidden while driving |
| `com.dofun.market` | App shop | Not needed |
| `com.tw.core`, `com.tw.coreservice`, `com.tw.net` | **Not car links**: the vendor's cloud connection, the watchdog that restarts and updates it, and the check of paid themes | Not needed. Switch `coreservice` off before `core` |
| `com.tw.keypad` | Teaches steering keys wired to the unit (messages 258-260, 1539, 1541) | The Astra's keys come over the CAN box; MMI maps those itself |

## Can be replaced, not built yet

| App | What MMI needs |
|---|---|
| `com.tw.bt` | **Built, not tried in the car.** `BtLink` / `BtModel`, see "Bluetooth module" below |
| `com.tw.ac` | MMI shows its climate data and pop-up through the app's service. How the messages are laid out for this car is in a separate file, `AirConditionTheme.apk` (`assets`), which the move-over button now collects. For some cars the unit sends climate in one plain form (1289), which MMI reads by itself; whether the Astra is one is not known |
| `com.tw.carinfoservice` | **Built, not tried in the car.** `CarBus` reads the same messages, see "Car data" below. MMI offers the switch only after it has heard the speed from the car itself |
| `com.tw.auxin` | **Sound built, not tried in the car:** (769, 192, 7) on, (40465, 192, 135) off. The picture needs the video decoder's system files, which only the car library's command runner can write |

## Must stay

| App | Why |
|---|---|
| `com.tw.service` | The heart of the unit: power on and off with the ignition, volume, sources, sleep, clock. Runs with system rights MMI cannot have as an ordinary app |
| `com.tw.service.xt` | Command relay beside it |
| `com.tw.car`, `com.tw.carchoose` | Settings for the chosen car. Always running, small. MMI reads part of the CAN box itself |
| `com.dofun.carsetting` | Started by the car service at every boot to load the unit's settings |
| `com.tw.reverse` | **Draws the reverse camera picture** (`RadarService`) and the radar pop-up. Never switch it off |
| `com.zjinnova.zlink` | CarPlay and Android Auto. Licensed engine; cannot be rebuilt |
| `com.dofun.variety` | Only other home screen: the way back if MMI ever fails |

## Switching apps off

- The apps are signed as part of the system, so Android's own **Disable** button is most likely greyed out.
- The vendor apps do it with the car library's command runner, message 40730 (`pm hide <app>`), which can also mount
  partitions, so it runs with full rights. They send it in two forms, `(3, 0, text)` mostly for files and `(1, 0, text)` for `pm` and the like. MMI's
  "Unit command test" tries both with a harmless command first. Not tried in the car yet.
- MMI uses `pm disable-user`, which `pm enable` undoes.

## Car data without the vendor service

The unit sends these in one form for every car; `com.tw.carinfoservice` only passes them on.

| Message | Meaning |
|---|---|
| 267 | Unit settings; byte 1 not 0 = the handbrake wire is in use |
| 516 | arg1 1 = lights on |
| 517 | arg1 1 = handbrake on |
| 524 | arg1 0 off, 1 right, 2 left, 3 hazard |
| 1286 or 34054 | Steering: position and maximum, two bytes each, low byte first |
| 1288 | Byte 1 = outside temperature, signed |
| 1291 | arg1 = speed x 100, arg2 = engine speed; 65535 = no value. Write (3, 0) to get it all the time, (0, 0) now and then |
| 1292 | arg1 0: battery in 1/100 V, two bytes, high byte first; top bit = no value |
| 1289 | Climate, plain form: byte 0 bits 7 on, 6 A/C, 5 recirculation, 3 auto, 2 dual; byte 1 bits 7 up, 6 face, 5 down, 3-0 fan; bytes 2 and 3 left and right (0 LO, 47 HI, else 13.5 + n x 0.5); byte 4 bits 7 front, 6 rear defrost, 0 Fahrenheit. The bits for up, face and down follow the box maker's usual order, not the app's code |

For this car the service's own file also asks the CAN box (1281, id 0x90) for `4A 00` and `7D 04`. Page 4 of frame
0x7D is the total distance: three bytes, low byte first. Not seen in a log yet.

## Sound chip type 3

Message 257, 23 bytes: 0 = mode (0 hand-set, 1-8 presets), 6 = fader, 7 = balance (0..18), 11-22 = twelve levels
(0..6, 3 = flat) at 60, 80, 100, 120, 500 Hz, 1, 1.5, 2, 7.5, 10, 12 and 15 kHz. Written one by one as
(257, index, value). What one step is worth is not written anywhere; MMI takes 2 dB. The Astra's report in the log of
25 Dec 2026 has this form.

## Bluetooth module

The Bluetooth itself is a separate program, `gocsdk`. Apps talk to it through the car library opened as channel 8,
speed 115200, ids 262, 267, 274, 513, 515, 769, 1296, 40456, 40477. The unit's radio, music and video apps open the same
channel next to the Bluetooth app. ZLink has its own connection to `gocsdk`. Strings arrive as a pair (first, second).

| From the module | Meaning |
|---|---|
| 4 | Device (address, name): arg1 0 the connected one, 1 an entry of the paired list |
| 7 | Hands-free link, 2 = connected |
| 9 | Link state: 2 connecting, 3-6 connected |
| 11 | Call (number, name): 0 none, 1 incoming, 2 talking, 3 dialling, 4 ringing there. `++++` = withheld |
| 21 / 55 / 71 | Playing / song (title, `artist-#album`) / position and length in ms |
| 24 | Phone book entry (number, name): top byte 0 phone, 1 SIM; index 0 starts the list again |
| 27, or 69 with 68 as end | Call lists, older and newer module |
| 29 | Search result: number, (address, name); 0 = search over |
| 31 / 33 | The unit's Bluetooth name / PIN |
| 47 | The unit must ring itself (1) or stop (0) |
| 65 | Signal, battery |

| To the module | Meaning |
|---|---|
| 6 | 1 + address connects, 0 disconnects |
| 10 | 0 hang up, 1 answer, 2 refuse, 3 + number dials, 4 + tone |
| 20 | Music: 0 play / pause, 2 next, 3 previous |
| 22 | Phone book: 255 and 127 load the stored one, 1 fetches it from the phone |
| 26 (255), 67 (0-2) | Call lists, older and newer module |
| 28 | 255 search, 0 stop, n connects result n |
| **49** | **Module firmware update. Never send** |

To the car: 1283 with the call state (0 none, 1 incoming, 2 dialling, 3 talking) or 16 + link state; 40465 (192, 8) asks for
the Bluetooth sound source; 46 tells the module whether it is the source.

Safety in MMI: the switch only appears after both tests on the Developer page have worked. If the module is silent for 20
seconds after the change (90 after a start), MMI switches the original app back on.

## Radio

| Command | Meaning |
|---|---|
| (1025, 0, 0) | Stores the strong stations in the tuner's own memory, **over what was there**; there is no "stop" command |
| (1025, 1, 0 / 1) | Seek up / down |
| (1025, 2, 0 / 1) | One step up / down |
| (1025, 4, 1 / 0) | Strong stations only, on / off |
| (1025, 5, 0-2) | FM1, FM2, AM |

Status (1025, arg1 0), arg2 bits: 4 stereo, 3 strong stations only, 7 storing. 40449: 3 / 4 next / previous favourite, 9 seek
up, 10 seek down.

## Volume and sources

Android's own volume is held at full; the real one is in the car's controller. 515 reports it: arg1 = level (top bit = muted),
arg2 = highest level. (515, 1, n) sets it, (515, 255) asks. 769 reports what the speakers play: 0 Android sound (CarPlay,
Android Auto, navigation), 1 radio, 3 USB music, 7 AUX, 8 Bluetooth, 9 USB video. An app asks for n with (40465, 192, n), **at every
start of playing, also after a pause**, and gives it back with n + 128.

## CarPlay / Android Auto (ZLink)

Starting its service needs the permission `zjinnova.android.permission.ZLINK_SERVICE`. It reports on the action
`com.zjinnova.zlink`, extras `status` and `phoneMode` (or `phoneType`):

| status | Meaning |
|---|---|
| `CONNECTED`, `DISCONNECT` | Phone there, gone. There is no way to ask, so an app that starts later must also take sound or a call as proof |
| `MAIN_AUDIO_START` / `STOP`, `ALT_AUDIO_START` / `STOP` | Music or call sound; guidance and assistant |
| `PHONE_CALL_ON` / `OFF` | A call through the link |

Modes: `carplay_*`, `ios_carplay`; `auto_*`; `airplay_wired` and `android_mirror_*` are mirroring, with the sound over Bluetooth.
Wireless links **begin** with a Bluetooth connection: whoever then switches the speakers to Bluetooth silences them. Day and night
colours (`OUT_DARK_START` / `STOP`) have to be sent at every connection. In a call the unit mutes Android's sound unless ZLink is
chosen as the navigation app in the unit's settings; not checked in the car.
