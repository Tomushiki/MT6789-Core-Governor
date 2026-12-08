# 5.3.10 — the redraw fire fix

Built on 5.3.9 (the battery round-trip fix and the no-layer redraw). `CHANGELOG.md` has the
full entries; `app/build.gradle.kts` is now `versionCode 124` / `versionName "5.3.10"`.

## What I did

After you asked for the redraw fix "like Scene does", the pill now only fires its redraw when the
frame really changed:

- the view keeps the last rendered `DisplayData`;
- `setDisplayData` invalidates only when the window structure changed or when the new snapshot
  differs from the last rendered one (through the same display-precision change check);
- when nothing changed, no `invalidate()`, no redraw, no window transaction.

The redraw itself was already a plain pass (no `saveLayerAlpha`, opacity in the paint), so the only
remaining per-update cost was firing redraws that Scene would not fire at all.

## How to check

1. Overlay on, game running, 1000 ms: is the once-per-second stutter gone?
2. Same as 5.3.9: watch for **"Watts: Battery read Nms"**, and the **"Pill resized"** line staying
   silent.
3. The version is now 5.3.10 (versionCode 124) and should show in the System tab.

## Not changed

- The battery read path (framework only, from 5.3.9).
- The opacity / redraw-layer handling (from 5.3.9).

---

# 5.3.9 — the actual per-update cost

Built on 5.3.8. `CHANGELOG.md` has the full entry; `app/build.gradle.kts` is now
`versionCode 123` / `versionName "5.3.9"`.

## What I found

I read Scene's overlay source (Vtools, `com.omarea.vtools`, same author) instead of guessing.
Its floating monitor is **not** doing anything special:

- same `TYPE_APPLICATION_OVERLAY` window (or `TYPE_ACCESSIBILITY_OVERLAY` in its service),
- same `PixelFormat.TRANSLUCENT`, same `WRAP_CONTENT`,
- hardware accelerated, and `FloatFpsWatch` refreshes **every 1000 ms** — the same as ours.

So the window isn't the difference. Two things in its update path are different, and both are
about *cost per update*, not geometry.

### 1. The real one: a root shell command once per overlay update

Verified on this device:

```
cat /sys/class/power_supply/battery/voltage_now
→ Permission denied
```

Android denies the whole `/sys/class/power_supply` directory to apps, so
`readSysfsDirect()` in `startLiveWattsSampler()` always fails. After three failures the old
code did this **on every sampler iteration**:

```kotlin
val sh = liveShell ?: RootShell().also { liveShell = it }
val m = sh.readFilesBatch(listOf(curPath!!, voltPath!!))
```

and the sampler loop ends with

```kotlin
delay(maxOf(LIVE_SAMPLER_PERIOD_MS, cfg.overlayRefreshMs.toLong()))
```

`LIVE_SAMPLER_PERIOD_MS` is 120 ms, so on any normal interval the period **is** the overlay
update interval. One `su` round-trip per update: shell write, `echo`/`cat` forks, pipe read,
while holding the shared root-shell mutex. That is easily a dropped frame, it happens exactly
once per update, it gets rarer when you raise the interval, and it disappears when you turn the
overlay off — which is exactly the symptom.

Scene reads the battery with `BatteryManager.getLongProperty(BATTERY_PROPERTY_CURRENT_NOW)`, a
framework call, and gets the voltage from the battery broadcast. No shell.

**Now:** the sampler uses `BatteryManager` for current (µA) and `cachedBattVoltMv` from the
sticky `ACTION_BATTERY_CHANGED` broadcast for voltage, converting to whatever unit the
`PowerUnitScale` setting expects. The root shell is gone from this path entirely. If
`CURRENT_NOW` is unsupported (`0`, `Long.MIN_VALUE` or a sentinel beyond ±20 A), nothing is
published and the overlay keeps the control loop's value.

### 2. The per-redraw offscreen layer

`view.alpha` (before 5.3.7) and `canvas.saveLayerAlpha` (5.3.7–5.3.8) both make the renderer
allocate and composite an offscreen buffer on **every** redraw. Scene never does that: its
translucency is a shape drawable (`#55000000`) and fully opaque text.

**Now:** opacity multiplies the background paint only. One plain draw pass, no layer. Text is
fully opaque, which is also more legible at low opacity. The visual difference at the default
85% is small; the box looks the same, the text is a little crisper.

## How to check

1. Overlay on, game running, 1000 ms: is the once-per-second stutter gone?
2. Log screen, look for **"Watts: Battery read Nms"**. If it never appears, the read is under
   8 ms. If it appears with a big number, the read is still slow and I'll cut its frequency.
3. The **"Pill resized"** log from 5.3.8 is still there; it should stay silent during play.

If the stutter is still there after this, the remaining per-update work is the redraw itself,
and the next step is to stop driving it from the telemetry stream at all (Scene's timer only
posts text, it never triggers a full custom `onDraw`).

## Not changed

- The FPS helper / TimeStats work from 5.3.7.
- The fixed-size measurement from 5.3.8.
- The pill's layout, all settings, everything in the power / thermal path.
