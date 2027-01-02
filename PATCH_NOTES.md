# 13.0.0 - everything since 12.3.0

### Phoenix Boost and power
- Power throttling is now part of Phoenix Boost. It works with Phoenix Boost on, on a calibrated phone, with the
  screen on and on battery. A saved watt limit turns Phoenix Boost on once after updating.
- The power limit wins over the base clock: clocks go under base when nothing else fits.
- Phoenix climbs to the watt limit about four times faster, remembers steady moments to correct its estimates,
  and holds its clocks once the draw settles near the limit.
- Sustain time above limit is back (50 ms to 5 s), with up to 1.5x the watt limit allowed for that long.
- Busy parts can borrow watts from relaxed ones, quiet parts hand their share over faster, and the cluster
  running the on-screen app is favoured (App focus switch, on by default).
- App profiles no longer lower ceilings while Phoenix holds a watt limit.
- Launch and GPU bursts only follow real new load. New "Burst overshoot" slider (default 15%).
- Past the temperature limit the base clock is released gradually over 3 C and returns slowly on cooling.
- Extended calibration measures more clocks and CPU/GPU mixes in about 10 minutes. Recalibrate to use it.
- Removed: Smart power priority, the smooth power limit, the step-down power controller and their settings.

### New features
- Resources tab: CPU, memory, swap, disk, network and GPU graphs, per-core use, a Hardware card with chipset and
  GPU names, optional 5 or 10 minute history, and a Task Manager style process list.
- Floodgate: charge limit (20-100%), bypass or power-input cut, and a separate limit while chosen apps are open.
  The charging method is based on a community module whose author I couldn't reach.
- Updates can be downloaded and installed from inside the app.
- Minimal overlay: optional clock speeds in large text, lined up with the bars.

### Device support
- GPU support for older MediaTek chips with the legacy /proc/gpufreq driver (e.g. Helio G90).

---

# 9.3.1 - touch wake, GPU spikes/overrides/governor, base governors

Not fully built locally (no Android SDK/Gradle cache in the working environment); pure policy/object files and
their checks compile and pass, and all source files are included in `CoreGovernor-9_3_1-full-source.zip`. See
`CHANGELOG.md` 9.3.1 for the full behavior list. Device-only sysfs paths need checking on the phone.

## Files

- `governor/StretchWakePolicy.kt`, `GpuSpikeDetector.kt`, `GpuOverrideVerifier.kt`, `WriteRetryPolicy.kt`,
  `GovernorSelectionPolicy.kt` (BaseGovernorPolicy/GpuGovernorPolicy/ForegroundQueryPolicy),
  `GpuGovernorStabilityTest.kt`: new small pure decision objects.
- `governor/InteractionSignal.kt`: adaptive-polling touch need, immediate stretched-sleep wake channel, additive
  listeners, direct IRQ -> blocking event stream -> dedicated-shell fallback, 50 ms callback throttle, restart.
- `governor/ForegroundDetector.kt`: 250 ms UsageStats gap for 1.5 s after a touch; root fallback unchanged.
- `governor/GovernorEngine.kt`: integrated all 8 sections (stretch probe via fast reader, GPU early read/reuse,
  GPU-only burst, override verification/rewrites, 750 ms GPU retry with throttled failure logs, GPU devfreq
  governor auto/specific, startup/stop/crash/sleep restore, Auto stability test, CPU/GPU base governor settings,
  warnings/resolved telemetry).
- `governor/HardwareDiscovery.kt`, `governor/GovernorModels.kt`, `governor/SysfsParsers.kt`: GPU devfreq
  discovery (never DDR/dvfsrc), CPU available governors, exact OPP index parsing, new model/telemetry fields.
- `data/ConfigStorage.kt`: `cpuBaseGovernor`/`gpuBaseGovernor` defaults/export/import and hardware backup GPU
  governor fields.
- `ui/TuningScreen.kt`, `ui/CoreGovernorViewModel.kt`, `MainActivity.kt`: base governor dropdowns, warnings,
  resolved status, GPU devfreq info and stability result.
- `res/values*/strings.xml` (all 11 languages): 20 new strings.
- `app/build.gradle.kts`: 9.3.1 / 184.
- Tests: `GpuOverrideVerifierTest`, `GpuSpikeDetectorTest`, `StretchWakeDecisionTest`, `BaseGovernorPolicyTest`,
  `GovernorConfigBaseFieldsTest`.

## Check on device

- Touch wakes a stretched adaptive-poll sleep immediately in the Log; touch listener source line appears once.
- A GPU-only load jump triggers the GPU burst without a CPU burst; clock drops do not self-retrigger it.
- `gpufreq_status` OPP overrides are rewritten (max once per 400 ms, summary once a minute), backing off 5 s after
  3 failed rewrites.
- GPU devfreq node/current/available show in Tuning; Auto sets/restores `performance`; sleep reaches lowest GPU
  clock and wake restores; stop/crash restores original governors.
- With >= 5 GPU overrides/30 s under Auto, stability test logs each 30 s candidate and final choice; saved choice
  is reused until the kernel release changes.
- CPU/GPU base governor changes while running apply immediately; specific CPU governor warnings appear when the
  kernel ignores `scaling_min_freq` or writes fail; choice survives config export/import and old configs load Auto.

---

# 5.5.1 - process monitor moved to Apps

NOT compiled or tested yet (UI change; no Android SDK in the working environment). See `CHANGELOG.md` 5.5.1.
All four changed files parse cleanly (kotlinc reports no syntax errors), but they are not fully compiled.

## Files

- New `ui/ProcessMonitorScreen.kt`: the process monitor card (culprit sensitivity, notes), the row list and the
  stop dialog, moved out of `SystemScreen.kt` together with `localizedProtectedReason`.
- `ui/SystemScreen.kt`: lost `rows`, `error`, `note`, `thresholdPct`, `appLabels`, `onThreshold`, `onKill`,
  `onDismissNote` and the row/dialog items; it now only shows the rating, score history, leaderboard and appearance.
- `ui/AppsControlScreen.kt`: third page (`processContent`), chip "Process monitor", `requestedPage` range 0..2.
- `MainActivity.kt`: the process state is collected in the Apps branch and passed as `processContent`; the System
  branch passes only rating/history/channel/reset.
- `res/values/strings.xml`: `nav_process` (English only, other languages fall back to it).
- `app/build.gradle.kts`: 5.5.1 / 135.

## Check on device

System tab: only the rating, history and leaderboard. Apps tab: three chips; "Process monitor" shows the same rows
and stop action as before, and the three-chip row still fits on a narrow screen.

---

# 5.5.0 - device ID for scores + correct rank total

The leaderboard logic compiles and its unit tests pass (`ChannelScoresTest`, 11 tests). The Compose UI change is
NOT compiled (no Android SDK in the working environment). See `CHANGELOG.md` 5.5.0.

## Files

- `governor/ChannelScores.kt`:
  - `deviceId(ctx, info)` / `deviceIdFrom(seed)`: stable 10-hex-char hash (ANDROID_ID + device + SoC + RAM).
  - `ScoreEntry.devId` (parsed from `DevID`, `Device ID` or `DeviceId`) and `identityKey` (DevID, else
    device + SoC + ROM). `entriesFrom` de-duplicates by it, newest post wins.
  - `isMine(entry, info, myDevId)`: DevID when both sides have one, device + ROM otherwise.
  - `compare(..., info, myDevId)`: total no longer adds one when your device is already listed.
  - `buildPost(..., devId)`: writes `DevID: <id>`.
  - `allEntriesFrom` / `myUploads`: the full parsed list and this device's uploads, newest first;
    `ChannelState.Loaded.allEntries` carries them for the UI timeline.
- `ui/SystemScreen.kt`: computes `myDevId` once, passes it to compare/buildPost, uses `isMine` for the "•" row,
  and shows "Your uploads (newest first)" when there is more than one.
- `app/build.gradle.kts`: 5.5.0 / 134.
- `ChannelScoresTest`: DevID parsing, per-device de-duplication (new and legacy posts), rank total, ID stability.

## Check on device

The rank line should read "#1 of 1" while yours is the only uploaded score. Send a new score: the post should
contain `DevID: ...`, and re-sending later should update your entry rather than add another.

---

# 5.4.9 - send device score straight to the score channel

NOT compiled or tested yet (UI change; no Android SDK in the working environment). See `CHANGELOG.md` 5.4.9.

## Files

- `governor/ChannelScores.kt`: `CLIP_LABEL` and `submitUrl()` (the score channel, one source of truth).
- `ui/SystemScreen.kt`: "Send in Telegram" copies the post and opens `submitUrl()` with `ACTION_VIEW` instead
  of `ACTION_SEND` + chooser; a toast confirms the copy.
- `res/values/strings.xml`: `scores_submit`, `scores_note` updated; new `scores_copied` (English only, other
  languages fall back to it).
- `app/build.gradle.kts`: 5.4.9 / 133.
- `ChannelScoresTest`: the submit target is the channel URL.

## Check on device

Tap "Send in Telegram" in the leaderboard card: the post should be on the clipboard and Telegram should open
on @coregovernorscores; paste and send. Without Telegram installed the t.me page opens in the browser.

---

# 5.4.8 - device profile, sensor freshness, capacity-based selection

The pure logic compiles and its unit tests pass: 63 tests over `DeviceProfile`, `SensorFreshness`, `ThermalArbiter`,
capacity selection and the existing `SysfsParsersTest` cases. The `GovernorEngine` / `HardwareDiscovery`
wiring is NOT compiled (no Android SDK in the working environment). See `CHANGELOG.md` 5.4.8.

## Files

- New `governor/DeviceProfile.kt`: rank-based cluster roles from the real top OPP, irregular/thin ladder detection,
  capacity weights, `resolveFreqLadder`, `capabilitiesFrom` + `capabilityProbes`, and `FloorBook` (learned kernel
  frequency floor, cleared on a lower accepted value or after a 30 s TTL).
- New `governor/SensorFreshness.kt`: per-node `Gate` that resolves the temperature divisor from the node's own
  values, learns its update cadence and reports `changed` / `fresh` / `ageMs`; a repeated value is not integrated
  into the filters again.
- `model/GovernorModels.kt`: `DeviceCapabilities` and `HardwareSpec.capabilities` (defaulted, so old constructions
  and saved data are unaffected).
- `governor/HardwareDiscovery.kt`: one capability probe call; merged frequency ladder; profile-based cluster names;
  adaptive temperature divisor for battery and thermal zones; more gauge nodes; KGSL GPU fallback; DDR skipped when
  there is no devfreq.
- `governor/SysfsParsers.kt`: capacity-based CPU target (`capacityTargetKhz`), capacity-based GPU target
  (`capacityTargetPos`), `stepTempCap(sampleChanged, sampleTicks)`, `timeScaledAlpha`,
  `combineClusterLoad`, multi-unit `parseCapacityMah`.
- `governor/ThermalArbiter.kt`: cutoff dwell timer, stale-sample trip/release rules, unchanged samples no longer
  integrate the cap EMA, one shared heat span for CPU and GPU, per-part time-corrected smoothing.
- `governor/GovernorEngine.kt`: thermal reads through the gate, dwell/freshness/ticks passed to the arbiter,
  `FloorBook` used around the min-frequency pin, loop tick spacing tracked, all reset with the loop state.
- Tests: new `DeviceProfileTest`, `SensorFreshnessTest`, `CapacitySelectionTest`; extended `ThermalArbiterTest`
  and `SysfsParsersTest`.

## Check on device

Watch the discovery log (cluster names, "Kernel capabilities", thermal step count), then a game session: the
thermal cap should rise/fall with the sensor's own updates instead of overshooting, and the `CpuPin` log should show
a learned floor only when the kernel really refuses a lower min.

---

# 5.4.5 - fused tabs + Tuning home page

NOT compiled or tested yet. See `CHANGELOG.md` 5.4.5. Files: `MainActivity.kt` (NavTab lost METRICS and CONTROL, legacy
names map to Monitor page 3 / Apps page 1, `monitorPage` tracks when Metrics is visible), `PresetsScreen.kt`
(`MonitorHomeScreen` gets `metricsContent`, `onPageChanged`), new `AppsControlScreen.kt`, `TuningScreen.kt` (hub tiles,
`TuningCategory` has title/description/icon), new `res/values/tuning_hub_strings.xml` (English only, other languages fall
back to it).

Check: Monitor > Metrics chip shows graphs and recording works (sessions still save); open a session, Back returns to the
list; Apps > Control chip shows App Control; Apps > a game's Auto-tune opens full screen with no switch; Tuning opens on tiles,
each tile shows its old content, Back returns to tiles; Afterburn/Stutter hunter are under Game boosts & extras.

---

# 5.4.3 - kswapd core picker + throttle relief + ART compile process monitor (Memory tab)

Built on 5.3.10 (5.4.0 = core picker, 5.4.1 = throttle relief, 5.4.2 = ART compile cores). `CHANGELOG.md` has the full entry; `app/build.gradle.kts` is now `versionCode 127` / `versionName "5.4.2"`.
NOT compiled or tested yet.

## What changed

- Memory tab > new card "Memory daemon cores (kswapd)": per-core chips, quick choices (All / Little / Big), an
  "also kcompactd" switch, a "Keep it pinned" switch, Apply and "Reset to all cores".
- `MemoryTuning`: `kswapdScript(mask, includeKcompactd)` (finds the threads by name through `/proc/*/comm`, runs
  `taskset -p <hex> <pid>`; exit 41 = no thread found, 42 = taskset refused all), mask/list helpers, `coreGroups`,
  and two new sections in `READ_SCRIPT` (`##MEMD`, `##CPUS`).
- `MemoryStore.kswapd/saveKswapd`, `KswapdKeeper` (service, every 60 s while the screen is on), and the boot script
  now ends with the pin when apply-on-boot is on.

## Throttle relief (5.4.1)

- New `KswapdRelief` object (cached cores + percent). The engine's per-cluster cap step runs `relieve()` on the
  thermal cap and the power cap of each cluster that contains a pinned core, then merges and feeds the same values to
  the smooth power limiter. `MemoryStore.syncRelief` loads it at app start and after every save.
- Slider in the kswapd card: 0-80%, default 50% (a 50% cut becomes 25%).

## ART compile cores (5.4.3, replaces the 5.4.2 property approach)

- Process monitor only. `MemoryTuning.artPinScript(mask)` (subshell; exit 7 = found and pinned, 0 = none) runs
  `taskset -ap` on every `dex2oat*` / `odrefresh*` process. `ArtWatcher` (service) polls 2 s while busy, 5 s idle with
  screen on, 15 s idle with screen off. No `setprop`, no boot apply, no saved originals.
- `ArtPrefs(mask, keep)`; Memory tab card lost the thread slider and property line.

## How to check

1. Memory tab > Refresh: the new card lists kswapd0 and kcompactd0 with their current CPUs.
2. Pick Little, Apply: the card shows "CPU 0-5" after the refresh. In a root shell,
   `grep Cpus_allowed_list /proc/$(ps -A | grep kswapd0 | awk '{print $2}')/status` should say 0-5.
3. Toggle the screen off and on, wait 2 minutes, Refresh: still 0-5 (the keeper is working).
4. Reset to all cores: back to 0-7.
5. Relief: with a game or load that throttles, pin to Little at 50%, then look in the Log tab for
   "kswapd relief on ...: thermal cap A% -> B%, power cap C% -> D%". Little cluster frequency should stay higher than the
   big cluster's relative cap. Set the slider to Off to compare.
6. ART: Memory tab > ART compile cores > Little > Apply, Keep watching on. Start a compile with
   `cmd package compile -m speed -f com.android.settings`, and while it runs, Refresh: the dex2oat line should say
   CPU 0-5, and the Log shows "compile process found". `getprop dalvik.vm.dex2oat-cpu-set` stays untouched.

## Not changed

- ZRAM, swap file, priority and VM tunables behave as before.
