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
| `com.tw.bt` | Calls, phone book, Bluetooth music and pairing. The radio part is a separate program, `gocsdk`; the app talks to it through the car library, opened as channel 8 at 115200 with ids 262, 267, 274, 513, 515, 769, 1296, 40456, 40477. Commands seen (some meanings inferred from names): 6 connect / disconnect, 10 call (1 answer, 2 reject or hang up, 3 dial, 4 tone), 20 music, 22 phone book and call lists, 28 pairing, 30 name, 32 PIN, 38 delete a pairing. Most answers still have to be mapped. It must be off before MMI can own the link |
| `com.tw.ac` | Climate pop-up; CAN box climate frames |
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
