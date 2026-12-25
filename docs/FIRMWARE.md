# MMI as the unit's firmware

For the Opel Astra J unit (Allwinner A133, Android 10). Read `docs/UNIT-SPECS.md` first. **Nothing here has been flashed yet.**

## The idea

Nearly every vendor app sits in a partition of its own, `system_tw` (1 GB, ext4), apart from Android, the kernel and the boot
loader. The unit's Android treats it as a full system partition: apps in `/system_tw/priv-app` are privileged, and
`/system_tw/etc/permissions` says which rights they get. So MMI becomes the unit's system by changing this one partition:

- vendor apps out, MMI in as a privileged app;
- no vendor signature needed, `super`, `boot` and verified boot are not touched;
- MMI's own updates over Wi-Fi go on working;
- the way back is writing the original `system_tw` again.

## What stays, and why

| Part | Why |
|---|---|
| `com.tw.service`, `.service.xt` | Power with the ignition, sleep, sound source, volume. MMI can take these over step by step, power last |
| `com.tw.reverse` | Draws the reverse camera |
| `com.tw.car`, `.carchoose`, `.carinfoservice`, `.ac`, `.keypad`, `com.dofun.carsetting` | Car choice, CAN box, climate, unit settings and the only update tool |
| ZLink | CarPlay and Android Auto need licences only its maker has. MMI hides it and does everything around it |
| Vendor SystemUI, Settings, `framework.jar`, `services.jar` | Same key; `services.jar` holds a rule ZLink cannot work without |
| `libtwutilcan.so`, the car service `twutilx`, `gocsdk` | Car data and Bluetooth |

ZLink and four car apps run as newer copies in `/data/app`. **Do not wipe the user data**: the older versions would come back and
ZLink would be gone. Ask the seller about ZLink's activation before any wipe.

## Steps

1. **In the car: Developer › Unit command test.** It must answer with full rights.
2. **Developer › Save original firmware** to a USB stick (about 5 GB). MMI checks the size of every copy, whether it starts as it should, and
   writes `SHA256SUMS.txt`. Copy the folder to a computer as well. It belongs to this one unit: keep it private.
3. Try in the car everything MMI is to replace: radio, USB music and video, sound chip, AUX, then Bluetooth.
4. Build, on Linux with `e2fsprogs`:

       python3 tools/firmware/build_system_tw.py list  system_tw.img
       python3 tools/firmware/build_system_tw.py build system_tw.img MMI.apk system_tw-mmi.img --stage 1

   | Stage | Takes out |
   |---|---|
   | 1 | CarMate, the vendor's cloud link (`core`, `coreservice`, `net`), both online updaters, shop, weather, bug report, HDMI helper, 360-degree view: nothing in the car uses them |
   | 2 | also vendor home, radio, USB music and video, equaliser, AUX, boot animation app, HiCar helpers |
   | 3 | also the Bluetooth app |

   The tool never touches the input, refuses to remove what the car needs, checks the finished file system and reads everything back.
5. **Proof of the way back first:** write the *unchanged* `system_tw.img` and see the unit start. Only then the new one.

## Still open, and what answers it

| Question | Answered by |
|---|---|
| How to write the partition | Not decided. The unit's own command runner can write it only while nothing uses it; recovery or the chip's USB mode (FEL, with PhoenixSuit on a PC) is safer. The backup holds the recovery and boot loader needed to find out |
| Is `system_tw` checked at start | `ro.boot.verifiedbootstate`, `ro.boot.flash.locked` and the `vbmeta` copies in the backup |
| Form of the vendor's update files (`V13….zip`) | A real one, or the program that reads them. **Do not make one before that is known** |
| Does FEL work on this unit | A PC with a USB cable to the right port |

## Risks

- A wrong image can leave the unit dead until it is written over USB with a PC. There is no second copy of the system in the unit.
- **Never** write the car controller (MCU) file, the boot loader, `env`, `sys_config` or `twdataconfig`.
- `system_tw` of another unit is not the same, even of the same model.
- Without the vendor home, MMI is the only home screen. Go to stage 2 only after stage 1 has run for some days.

## Boot picture

The first picture is `bootlogo.bmp` inside the FAT partition `bootloader`; the unit's factory page ("LOGO setting") changes it without
flashing. The moving one is `/data/local/bootanimation.zip`: `tools/setup/opel-bootanimation-1280x800.zip`.
