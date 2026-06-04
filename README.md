# Slot Switch

Switch your Android **A/B boot slot at runtime** — no custom recovery, no
fastboot, no PC. Ships as both a one-file **Termux script** and a tiny **root
app**, two front ends over the same mechanism: talking straight to the device's
`boot_control` HAL.

> **Requires root** (KernelSU / Magisk / APatch). A/B (seamless-update) device only.

---

## Why this exists

The popular [`Switch-My-Slot-Android`](https://github.com/likeadragonmaid/Switch-My-Slot-Android)
app — and most "switch your slot" guides — shell out to a **`bootctl` binary**
that loads the **HIDL v1.0** `boot_control` module. Modern phones (Android 13+,
e.g. Snapdragon 8 Elite) ship only the **AIDL** HAL, so that lookup dies with:

```
Error getting bootctrl v1.0 module
```

…and the app reports the device as unsupported even though slot switching works
fine. Slot Switch fixes this by **talking to the AIDL HAL directly** (with a
`bootctl` fallback for older devices), and by **verifying the switch took effect**
before claiming success.

The full write-up — HAL generations, the verified binder transaction-code map,
the `getSuffix`-vs-`isSlotBootable` gotcha, and the Parcel parsing — is in
**[docs/BOOT_CONTROL_HAL.md](docs/BOOT_CONTROL_HAL.md)**.

## Two ways to use it

### 1. Termux script (`slot`)

Lightweight, scriptable, no install beyond dropping one file in your `$PATH`.

```sh
install -m755 scripts/slot "$PREFIX/bin/slot"

slot               # status: running / next-boot slot + per-slot flags
slot a             # set next boot to _a
slot b             # set next boot to _b
slot toggle        # set next boot to the other slot
slot reboot        # toggle + reboot now
slot -f b          # skip the "is it bootable?" guard (use with care)
```

Example:

```
$ slot
boot slots   running: 0 (_a)   next boot: 0 (_a)
  slot _a   bootable=yes  successful=yes  [running] [next boot]
  slot _b   bootable=yes  successful=yes
```

### 2. The app

A single-screen root app that shows both slots and their flags and switches with
one tap (optionally rebooting straight after).

- Grab `SlotSwitch.apk` from the [Releases](../../releases) page, **or**
- Build it yourself (below).

## Building the app

**Android Studio / Gradle (desktop):**

```sh
./gradlew assembleRelease     # app/build/outputs/apk/release/
```

**On-device / no Gradle** — a pure SDK-build-tools pipeline (aapt2 → javac → d8 →
zipalign → apksigner), handy under Termux + a Linux container:

```sh
ANDROID_SDK_ROOT=~/android-sdk ./build-apk.sh   # -> ./SlotSwitch.apk (debug-signed)
```

The app has **zero third-party dependencies** — only the Android framework. Root
commands go through `su`; slot operations go through the `boot_control` HAL.

> The released APK is **debug-signed**. For your own distribution, sign with your
> key (`apksigner sign --ks your.keystore ...`).

## How a switch behaves

- It only takes effect **on the next reboot** — your current session is untouched.
- Setting the active slot **clears that slot's "successful" flag and arms the
  retry counter**. Android re-marks it after one good boot. This is normal.
- Switching to an **empty / non-bootable** slot and rebooting will drop you into
  the bootloader. Both front ends refuse a non-bootable target unless forced.

## Safety

This writes to your bootloader's slot metadata. It's the same operation a custom
recovery performs, and it's reversible by switching back — **but** only if the
slot you switch to actually contains a bootable OS. If you're not running a
dual-boot or A/B-OTA setup with both slots populated, switching and rebooting can
leave you at the bootloader until you switch back. You use this at your own risk.

## Credits

- Mechanism reverse-engineered and verified against the AIDL
  `android.hardware.boot.IBootControl` HAL — see [the docs](docs/BOOT_CONTROL_HAL.md).
- Inspired by the original [Switch-My-Slot-Android](https://github.com/likeadragonmaid/Switch-My-Slot-Android)
  by Shou; this is an independent, dependency-free rewrite for the AIDL era.

## License

[MIT](LICENSE).
