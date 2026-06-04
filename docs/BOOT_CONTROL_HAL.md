# Switching Android A/B boot slots at runtime — the boot_control HAL

A field guide to flipping the active boot slot **from a running system**, with
no custom recovery, no fastboot, and no PC. This documents the mechanism behind
both the `slot` Termux script and the Slot Switch app in this repo.

> All of this requires **root** (KernelSU / Magisk / APatch). The boot_control
> HAL is not reachable by an unprivileged app or shell.

---

## TL;DR

```sh
# next boot -> _b   (0 = _a, 1 = _b)
su -c "service call android.hardware.boot.IBootControl/default 9 i32 1"
# read it back (active slot)
su -c "service call android.hardware.boot.IBootControl/default 1"
```

Transaction code **9** is `setActiveBootSlot(int)`. The switch only takes effect
on the next reboot.

---

## Background: A/B (seamless) partitions

A/B devices carry two copies of every boot-critical partition — `boot_a`/`boot_b`,
`system_a`/`system_b`, … — distinguished by a slot **suffix** (`_a`, `_b`). One
slot is *active* (boots next) and one is *current* (running now). The bootloader
picks the active slot, and a small set of per-slot flags governs failover:

- **bootable** — the bootloader is willing to boot this slot.
- **successful** — the slot booted all the way to a healthy system at least once.
- **retry counter** — decremented on each failed attempt; at zero the bootloader
  falls back to the other slot.

Switching slots is just *changing which slot is marked active* in the bootloader
control block (the `misc`/BCB metadata). That write is brokered by a hardware
abstraction layer: **boot_control**.

## Two generations of the HAL

| | Old (HIDL) | New (AIDL) |
|---|---|---|
| Interface | `android.hardware.boot@1.0::IBootControl` | `android.hardware.boot.IBootControl` |
| Era | Android 8–12 era devices | Android 13+ (and all SD8-Gen2/Elite-class) |
| Reached by | `bootctl` binary → `hw_get_module()` | binder service `…/default` |

This split is the whole reason older tools break on new phones.

## Why `bootctl` and the old apps fail on modern devices

The classic recipe — used by the original *Switch-My-Slot-Android* app and by
most guides — shells out to a **`bootctl`** binary:

```sh
bootctl set-active-boot-slot 1
```

That binary tries to load the **HIDL v1.0** module via `hw_get_module()`. On a
device that ships only the **AIDL** HAL, there is no v1.0 module to load, so you
get:

```
Error getting bootctrl v1.0 module
```

On top of that, the binary usually isn't even present — the old app gated itself
on `checkUtilExecutable("bootctl")` and required a separate Magisk module to
install one. Two failure points, both fatal on a modern phone.

**The fix is to stop going through a binary** and talk to whatever HAL the device
actually registered with `servicemanager`.

## Driving the AIDL HAL directly

On Android 13+ the service is live as:

```
android.hardware.boot.IBootControl/default
```

You can confirm it exists:

```sh
su -c "service list | grep android.hardware.boot"
```

…and call any method on it with `service call <name> <code> [args]`. The binder
reply is printed as a `Parcel(...)` of 32-bit words.

### Verified transaction-code map

Binder numbers transactions from `FIRST_CALL_TRANSACTION` (= 1) in the order the
methods are declared in `IBootControl.aidl`:

| Code | Method | Notes |
|-----:|--------|-------|
| 1 | `getActiveBootSlot()` | slot that boots next |
| 2 | `getCurrentSlot()` | slot running right now |
| 3 | `getNumberSlots()` | normally 2 |
| 4 | `getSnapshotMergeStatus()` | virtual-A/B merge state |
| 5 | `getSuffix(int)` | returns `_a` / `_b` |
| 6 | `isSlotBootable(int)` | |
| 7 | `isSlotMarkedSuccessful(int)` | |
| 8 | `markBootSuccessful()` | marks the **current** slot good |
| 9 | **`setActiveBootSlot(int)`** | **the switch** |
| 10 | `setSlotAsUnbootable(int)` | |
| 11 | `setSnapshotMergeStatus(...)` | |

> **Gotcha that bites everyone:** code **5 is `getSuffix`, not `isSlotBootable`**.
> People assume the HIDL ordering (where the predicates come earlier) and end up
> off-by-a-few, silently calling the wrong method. Codes 4 (`getSnapshotMergeStatus`)
> and 5 (`getSuffix`) shift everything after them down by two versus naïve guesses.
> This map was confirmed empirically: calling code 5 returns the `_a`/`_b` strings,
> not a boolean.

### Reading the reply

A method that returns a value replies as two words: `[exceptionCode][value]`.
A `void` method replies with the exception word only. `0` means no exception.

```
Result: Parcel(00000000 00000001   '........')
            └ exception=0  └ value=1     -> returned 1
```

So to parse an int result, take the **second** hex word; to check a `void` call
succeeded, confirm the **first** word is `00000000`.

### The switch, safely

```sh
HAL=android.hardware.boot.IBootControl/default

# Is the target bootable before we commit?
su -c "service call $HAL 6 i32 1"      # isSlotBootable(_b)

# Set _b active, then verify it stuck
su -c "service call $HAL 9 i32 1"      # setActiveBootSlot(_b)
su -c "service call $HAL 1"            # getActiveBootSlot -> should be 1
```

Both the script and the app **always read the active slot back** after setting it
and treat a non-matching value as failure.

## Side effects of a switch (this is normal)

Setting the active slot **clears that slot's "successful" flag and re-arms the
bootloader retry counter** (standard Qualcomm behavior). After the slot boots to
a healthy system once, the framework calls `markBootSuccessful()` automatically
and the flag returns. You don't need to do anything — but the tools here will
opportunistically mark the *current* slot successful to keep state tidy.

## Safety checklist

- **A switch only applies on reboot.** Your running session is untouched until then.
- **Only switch to a populated slot.** If the target slot was never flashed (empty
  `boot`), switching + rebooting drops you to the bootloader / fastboot. Both tools
  refuse a non-bootable target unless you explicitly force it.
- **Dual-boot setups:** the inactive slot must contain a complete, bootable OS.
- **Verify, don't assume.** Read `getActiveBootSlot` back after every switch.

## Backend fallback (older devices)

On devices that predate the AIDL HAL but *do* have a working `bootctl` binary,
the same operations map to:

```sh
bootctl get-current-slot
bootctl get-number-slots
bootctl set-active-boot-slot <n>
bootctl mark-boot-successful
```

Slot Switch auto-detects this: it probes the AIDL service first and falls back to
`bootctl` only if the service isn't registered.

## References

- AOSP boot_control AIDL: `hardware/interfaces/boot/aidl/.../IBootControl.aidl`
- A/B (seamless) updates: <https://source.android.com/docs/core/ota/ab>
- `bootctl` source: <https://android.googlesource.com/platform/system/extras/+/master/bootctl>
