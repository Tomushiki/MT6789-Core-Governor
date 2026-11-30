# CoreGovernor 5.0.0

Rooted CPU / GPU / power / thermal governor for the MT6789 (Spark 40 Pro). Final release of the 4.x line.

## What's new since 4.0

**Game HUD (new tab on the home page: Live | Presets | HUD)**
- Crosshair: 8 styles, 7 colours, size, thickness, gap, opacity, outline, position. Optional "Only in games".
- Screen filter: tint, warmth (blue-light cut), dim and five quick looks.
- In-game quick panel: a thin red handle on the screen edge while a game is in front. Drag it anywhere, it snaps to the left or right edge. Tap it for quick switches (Crosshair, Filter, Colour, Stats), filter looks, colour presets, sliders, live FPS / watts / temperature and your presets.
- **Display colour matrix (root):** 18 presets (Sharp, Crisp HD, Vivid, HDR pop, AMOLED punch, Competitive, Dark scenes, Night ops, Cinema, Warm, Sunset, Cool, Ice, Soft, Pastel, B&W, High-contrast B&W) and sliders for contrast, saturation, brightness, warmth and red / green / blue. No overlay, so it cannot block touches. It cannot add real resolution; it makes the picture look crisper.

**App Control tab (4.6)**
- Per app: Keep / Freeze / Stop, wake-ups per window, and Normal / Preferred / Favorite priority. Priority apps are registered with Android's low-memory killer (lmkd) and re-registered whenever the system resets them.

**Home page and overlays**
- Presets page with previews, Load / Delete and save-your-own (4.6.5). The Dimensity 8300 preset was removed.
- Launch-boost indicator on every overlay style: cyan wash, rim and bolt, shown at least 2.5 s (4.6.5, improved in 4.7.1).
- Live CPU and GPU temperatures on every overlay style (4.4).

**Control loop and battery (4.0 to 4.5)**
- Game session comparison and per-game auto-tune (4.0). Fewer root round trips for CPU pinning (4.0.5).
- Smooth limiter: fix for kernel overrides, its own root shell, fast root writer (4.1 to 4.3).
- Rebuilt Energy screen, battery history, capacity estimate, battery wear calculator (4.2 to 4.5).

**Stability (5.0.0)**
- Race conditions fixed in the HUD touch unblocker, colour matrix, quick panel and their shutdown restore (details in CHANGELOG.md).

## COLOUR MATRIX: READ BEFORE YOU USE IT

The colour matrix changes the colours of the whole display with a root command. It was tested on one phone (Spark 40 Pro). On other firmware a layout can turn the screen **white, black or unreadable**. It is built so you can always get out, but follow these rules.

1. **Leave "Only in games" ON** until you have used the matrix for a few days and found it stable. If something goes wrong you are then only affected inside a game, and the screen is normal everywhere else.
2. **Try it the first time with "Only in games" OFF, on the HUD page, with the phone in your hand,** so you see the result right away and can tap Keep. Then switch "Only in games" back ON.
3. **Start with Method 3 and a mild preset (Sharp).** Methods 1 and 2 are the ones that can show a white screen on some phones; try them only if Method 3 looks wrong.
4. **Tap Keep within 20 seconds.** A method you have not confirmed on your phone is on trial. If you do not tap Keep, the matrix switches itself off and clears. A white or black screen therefore fixes itself after 20 s: do not touch anything, just wait.
5. **Change one thing at a time** and go in small steps. Extreme values (contrast above about 170 %, brightness near the ends, a colour channel near 50 %) can make parts of the picture unreadable.
6. **Do not rely on it when you must read the screen** (alarms, banking, navigation in an emergency). Switch it off first.
7. **Never run another colour or screen-filter app at the same time.**

**If the screen looks wrong and does not fix itself (recovery ladder):**
1. Wait 20 s.
2. Open CoreGovernor, HUD page, Display colour: tap **Reset colours** or switch Colour matrix off.
3. Swipe away and reopen the app. Starting it clears a matrix a killed app left behind.
4. From a root terminal (or adb shell with su):
   `su -c "service call SurfaceFlinger 1015 i32 0"`
5. **Reboot.** The matrix is not saved across a reboot, so a restart always brings the normal colours back.
6. If you cannot see the screen at all: hold the power button and restart blind, or use adb with the command in step 4.

## Upgrading

- Install over your current version only if it is signed with **the same key**. Otherwise uninstall first; you lose your settings. Back up your keystore file, store password, key alias and key password.
- The HUD settings are saved with your config and are kept when you load a preset.

## Known issues

- In some games, touches can still be dropped while the overlay screen filter, the crosshair or the stats pill is on (Android blocks touches under see-through windows of other apps). The cause on the test phone is not confirmed. **If it happens, turn the overlay filter and crosshair off and use the colour matrix instead**, and keep "Keep touches working" on (root). Please report which game and which HUD parts were on.
- Colour matrix: verified only with Method 3 on the Spark 40 Pro. Other phones may need a different method or may not accept it; the colour card shows the phone's reply.
- Method 3 has no brightness offset, so Brightness has no effect and Contrast makes the picture slightly brighter.
- Still to confirm on the phone: an unplugged in-game log showing the watt limit holds.

Feedback: send the CoreGovernor log from the Log tab plus your phone model and the game you tested.
