# PocketNode – Stage 5: Dedicated server operation

Based on: [main design](2026-11-27-pocketnode-design.md), [device profiles](2026-11-30-pocketnode-geraeteprofile-design.md).
Marks: **[Jan]** = decided by Jan, **[Proposal]** = design decision, **[Implementer]** = deliberately left open.

## 1. Purpose

PocketNode runs on phones nobody uses for anything else anymore. They lie in a corner on a charger and only serve. They may run at their performance limit as long as the temperature stays reasonable. **[Jan]**

So far the app was tuned conservatively, for a phone that is still used on the side. This stage shifts the defaults towards sustained performance. The Pixel 7 Pro stays the reference device; its Tensor G2 is considered thermally weak. The device test shows what works. **[Jan]**

### Goals

1. **Server mode with the screen on:** a black, strongly dimmed screen that stays on, so the low-latency Wi-Fi lock applies and Android does not throttle the app.
2. **Heat limits for continuous operation:** reject only from `CRITICAL` instead of `SEVERE`, plus a limit on battery temperature. **[Jan]**
3. **More CPU variants in the optimization:** also measure all cores, not only the fast ones.
4. **Recommend a charge limit:** a hint to limit charging to 80 % in the Android settings.

### Non-goals

- Heat limits per device in the profile. The device test shows first whether that is needed. **[Proposal]**
- `setSustainedPerformanceMode`: it trades peak performance for steady values; whether that helps is open. Only after a measurement. **[Proposal]**
- Setting the charge limit ourselves. Android does not allow that for normal apps.

### Anti-goals

- A battery that sits hot on the charger permanently (risk of swelling).
- Burn-in of the OLED screen from a static display.
- A server mode you cannot get out of.

## 2. Server mode

- **Start:** "Server mode" button on the overview, only while the server runs. Setting "Server mode on start" (off by default) opens it after the server started and after the autostart after boot, as soon as the app is visible. **[Proposal]**
- **Display:** full screen, black background, system bars hidden, window brightness at the minimum (`screenBrightness` ≈ 0.01), screen stays on (`FLAG_KEEP_SCREEN_ON`). Small grey status lines: address, model and accelerator, queue, thermal level and battery temperature, tokens/s of the last answer. **[Proposal]**
- **Against burn-in:** the status lines move to a random position inside the screen every minute. **[Proposal]**
- **Exit:** a tap anywhere shows "Double-tap to exit" for 5 s; a double tap or the back gesture leaves the mode. The server keeps running. **[Proposal]**
- **Effect:** while the server mode is visible, the app is in the foreground with the screen on. The `WIFI_MODE_FULL_LOW_LATENCY` lock applies, and Doze does not kick in.

## 3. Heat limits

| Condition | Before | New |
|---|---|---|
| Reject new requests (503 `too_hot`) | from `SEVERE` | from `CRITICAL` **or** battery ≥ 45 °C **[Jan / Proposal 45 °C]** |
| Abort the running answer | from `CRITICAL` | from `EMERGENCY` **or** battery ≥ 50 °C **[Proposal]** |
| Admit again | level drops below `SEVERE` | level below `CRITICAL` **and** battery ≤ 42 °C (3 °C gap against flapping) **[Proposal]** |

- The battery temperature comes from the battery broadcast (`EXTRA_TEMPERATURE`), as the overview shows today, and is re-evaluated on every change.
- The optimization (stage 4) waits until the level is below `MODERATE` **and** the battery is below 45 °C (`BATTERY_REJECT_C`; unknown battery: only the level counts); it only measures a cool device. Same 2-minute limit as before. **[Decided by Jan, 2026-12-02]**
- Log: one line when a limit kicks in or releases, with level and battery temperature.
- The values are constants in one place; there are no settings for them yet. The device test decides whether they move. **[Proposal]**

## 4. CPU variants

Before: recommended threads (fast cores only) and all cores except the slowest. On the Pixel 7 Pro both gave 4.

New, additionally: **all cores**, at most 8. On the Pixel 7 Pro that means 4 and 8. Duplicates are dropped. **[Proposal]**

An existing measured profile stays valid; the new variant is measured with the next optimization.

## 5. Charge limit

- Hint card on the overview when the device is charging and the battery is at least 90 %: "For continuous operation, limit charging: Settings → Battery → Charging optimization → Limit to 80 %." A "Battery settings" button opens the battery settings; "Hide" hides the hint permanently. **[Proposal]**
- If Android can report the "limited" charging state (`BatteryManager`, charging policy), the hint is dropped in that case. Whether that is readable without special permissions is checked by the implementer. **[Implementer]**

## 6. Left to the implementer

- Layout of the server mode display, as long as it stays dark, small and moving.
- How the server mode is built (own activity or a full-screen state of the existing one), as long as back and double tap reliably lead out.
- Where the battery temperature enters the heat evaluation (own flow next to `ThermalMonitor` or merged there); the rules themselves are pure functions in `:core` and tested there.
