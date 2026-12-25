# The unit's own apps, and what it takes to run without them

From the Astra unit's apps as sent on 25 Dec 2026 (94 packages, 567 MB). Interface facts only; no vendor code
is copied into MMI. "Not tried" means read in the app, not seen working from MMI in the car.

## Already replaced by MMI (can be switched off)

| App | What it did | In MMI |
|---|---|---|
| `com.tw.radio` + theme | Tuner screen. Process always kept running; once opened it answers the car's radio commands (40449) on every page | Whole radio over the same messages (1025, 1026, 1028, 1029). The car service has its own "hide radio" function for this app |
| `com.tw.music` + theme | USB music | USB page |
| `com.tw.eq` | Equaliser for the sound chip, preset pop-ups | Software equaliser. The Astra unit's chip is type 3, which MMI does not drive |
| `com.dofun.dofunweather.main` | Weather | Weather page |
| `com.dofun.carassistant.car` | Shows Car Info Service data | Car pages read the same service |
| `com.tw.video` + theme | USB video | No player of its own yet: any video app |
| `com.dofun.market` | App shop | Not needed |
| `com.tw.keypad` | Teaches steering keys wired to the unit (messages 258-260, 1539, 1541) | The Astra's keys come over the CAN box; MMI maps those itself |

## Can be replaced, not built yet

| App | What MMI needs |
|---|---|
| `com.tw.bt` | **Built, not tried in the car.** `BtLink` / `BtModel`, see "Bluetooth module" below |
| `com.tw.ac` | MMI already shows its climate data and pop-up through the app's service. To drop the app, MMI needs this car's climate frames; none are in the logs so far |
| `com.tw.auxin` | AUX input: source request plus the video decoder (`tp2850` / `tp9930`) channel |

## Must stay

| App | Why |
|---|---|
| `com.tw.service` | The heart of the unit: power on and off with the ignition, volume, sources, **the reverse camera picture**, sleep. Runs with system rights MMI cannot have as an ordinary app |
| `com.tw.service.xt`, `com.tw.core`, `com.tw.coreservice`, `com.tw.net` | Relay, start-up and authorisation services around it |
| `com.tw.car`, `com.tw.carinfoservice`, `com.tw.carchoose` | Decode the CAN box for the chosen car. Always running, small. MMI reads part of the CAN box itself |
| `com.dofun.carsetting` | Started by the car service at every boot to load the unit's settings |
| `com.tw.reverse` | Mirror camera screens and the parking radar service; not the reverse picture |
| `com.zjinnova.zlink` | CarPlay and Android Auto. Licensed engine; cannot be rebuilt |
| `com.dofun.variety` | Only other home screen: the way back if MMI ever fails |

## Switching apps off

- The apps are signed as part of the system, so Android's own **Disable** button is most likely greyed out.
- The vendor apps do it with the car library's command runner, message 40730 (`pm hide <app>`), which can also mount
  partitions, so it runs with full rights. They send it in two forms, `(3, 0, text)` and `(1, 0, text)`. MMI's
  "Unit command test" tries both with a harmless command first. Not tried in the car yet.
- MMI uses `pm disable-user`, which `pm enable` undoes.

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
