# Opel Astra J head unit — full specifications

Pulled from the unit's own system report, the Allwinner A133 datasheets, and the
vendor-app study (`scratchpad/carapps/PROTOCOL.md`). Facts, not guesses.

## Platform
- **SoC:** Allwinner **A133** (board `ceres-b6` / `ceres_b6`), 28 nm
- **Unit type:** TS10 Android head unit, **7-inch** screen (LVDS/MIPI, panel supports up to 1920×1080)
- **Android:** 10 (API 29), build `QP1A.191105.004`, built 2025-05-13
- **Signing:** tagged `test-keys`, but Android and all `com.tw` apps are signed with the **vendor's own key**, not the public one. An app cannot become a system-user app here; it can be a privileged app (docs/FIRMWARE.md)
- **Kernel:** Linux 4.9.170, 32-bit, SMP PREEMPT

## CPU
- 4× ARM **Cortex-A53** up to **1.6 GHz** (ARMv8 silicon, **runs 32-bit only** — abilist `armeabi-v7a, armeabi`, no /system/lib64)
- NEON, AES, SHA1/2, CRC32; 32 KB L1 I + 32 KB L1 D per core, 512 KB shared L2
- 3 thermal sensors (CPU/GPU/DDR). Junction max 110 °C, ambient max 70 °C. Allwinner `aw_thermal` can offline cores when hot.

## GPU
- Imagination **PowerVR GE8300**
- OpenGL ES 1.1/2.0/**3.2**, **Vulkan 1.1**, OpenCL 1.2 (`ro.opengles.version=196610`)

## Memory & storage
- **RAM:** 2 GB DDR3 (`MemTotal 2022712 kB`), 32-bit bus
- **zram swap:** ~1.5 GB (`1517028 kB`)
- **Storage:** ~32 GB eMMC (`mmcblk0`, 30.5 GB)
- Verified boot tables `vbmeta`, `vbmeta_system`, `vbmeta_vendor`; whether they are enforced is not known. **No A/B slots.** Dynamic partitions (`super`)

### Partitions (by-name, from the report)
`boot, dtbo, recovery (32 MB), bootloader, misc, env, cache (768 MB), super (1 GB), system_tw (1 GB), sys_config, empty,
twdataconfig, twupdate, private, media_data, metadata, frp, UDISK, vbmeta, vbmeta_system, vbmeta_vendor`
- Firmware updates land via **`twupdate`** (the unit's own OTA path — the safe flash route).
- `system_tw` + `twdataconfig` hold the vendor's TS10 layer.

## Video / audio
- Decode: H.265 4K@30, H.264 4K@30, VP9 720p, MJPEG 1080p
- Encode: H.264 1080p@60
- Display Engine: 4 overlay layers + independent scaler; Graphic 2D (G2D) up to 2048×2048

## Car integration (vendor-app study)
- **CAN box:** Raise, **Opel Astra J 2011–2017** (`Raise-Opel-11-17 Opel Astra J-Public`)
- **Dash:** CD300
- **Car data path:** TWUtil (`android.tw.john.TWUtil`) + `com.tw.carinfoservice` AIDL (open to apps)
  - CAN frame **0x14** (2 bytes) is the **engine speed** on this car, the same value as 0x32 b0-b1. Not doors
  - Doors: the unit's own door message is **1285** (byte 0: bit 7 front right, 6 front left, 5 rear right, 4 rear left, 3 boot, 2 bonnet); MMI listens to it, not seen in a log yet
  - Speed/rpm/lights/handbrake/steering via CarInfoService; odometer/range/fuel/TPMS per CarServiceTheme
- **Amp:** MCU message 257 — balance idx 43 / fader idx 42 (Rohm) or 7/6 (others), 0..18, 9=centre
- **Radio:** TWUtil 1025/1026/1028/1029; `com.tw.radio` replaceable
- **CarPlay / Android Auto:** ZLink/Tlink5 (`com.zjinnova.zlink`, zjinnova build) — licensed engine, keep hidden
- **Reverse camera:** analogue, Camera API id **4**, TP2850 decoder (vendor app holds it)

## Root
- **Not rooted.**

## Sound chip, unit commands and trip counters (from the vendor apps; not tried in the car yet)

- **Sound chip:** message 266 returns the firmware text; the 4th character of its 4th part is the chip
  (6 = Rohm). **The Astra unit is type 3** (`T13.1.1-100-801-A6F39D-250505`, 25 Dec 2026; this is the version of the car's controller, not of Android), driven by `TwelveBandEq` when switched on (docs/VENDOR-APPS.md). Message 257 with 255 returns its settings. On the Rohm: index 0 = mode (1 = hand-set curve,
  6 and up = presets), 1-16 = level (14 = flat, 1 dB steps, sent with 20 filter bytes), 17-32 = width x 10,
  33 = sample rate (0 = 44.1 kHz, 1 = 48 kHz). MMI only touches a chip that has answered, and saves its levels first
  (the chip does not report each band's exact frequency, so MMI restores the middle one of three).
- **Unit commands:** message 40730 (3, 0, text) runs a system command for the vendor apps. MMI's test copies
  `/proc/self/status` into its own folder to see whether it is accepted and with which rights.
- **Car trip counters:** CAN frame 0x83 with `[96, 1]` or `[96, 2]` resets them.
- **Fuel flow?** Frame 0x32, bytes 2-3: `00 08` at idle. MMI logs it (`FUEL` lines) to work out the unit.
- **Vendor radio and the knob:** `com.tw.radio` answers message 40449 (3 / 4 = next / previous favourite, 9 / 10 =
  seek up / down) whenever its process runs, without checking which screen is in front. While it is enabled it can change the
  station on a knob turn whatever MMI does; MMI only answers 40449 itself once that app is disabled.
