## 13.0.0 (versionCode 242) — everything since 12.3.0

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

## 12.3.0 (versionCode 201) — Afterburn and Safety Floor removed, startup
- Removed Afterburn: its card, app list, per-game strength, alert pill, overlay dot and session setting. Phoenix Boost covers its job.
- The game panel's Afterburn tile is now a Phoenix Boost switch. The Ultra touch response buttons are removed.
- Removed the Safety Floor. Throttling may now go down to 5% of the clock range unless Phoenix Boost holds a base clock.
- Start after opening the app reuses the hardware scan just made, re-reading only the GPU table.
- The Logs tab now shows how long each hardware scan step takes.

## 12.2.0 (versionCode 200) — Charging speed on the Minimal overlay
- While plugged in, the Minimal overlay power bar shows the watts going into the battery instead of "CHG".
- Speed grade by name and colour, with one lit segment per step: Slow (under 5 W), Moderate (5), Fast (10), Quick (16), Super (22), Ultra (30), Extreme (40 W and up).
- Shows FULL when the battery is full.

## 12.1.0 (versionCode 199) — Phoenix Boost drives the power limit
- With a power limit on battery, Phoenix Boost picks the CPU and GPU clock ceilings from your calibration and the current load. Smooth power limit and its slicing stand down while it does.
- Ceilings drop at once when over the limit and rise one step at a time, to stop the draw bouncing.

## 12.0.0 (versionCode 198) — Phoenix Boost, app usage history, cleanup
Covers all changes since 11.2.5.

**New**
- Phoenix Boost (Tuning, off by default). Base clocks come from your calibration and a sustained watt budget; clocks boost above them on demand. Throttling stops at base, except at the CPU/GPU safety cutoff or 3 C above the full-throttle temperature.
- App usage card on the System tab: average CPU cluster and GPU load per app over the last 1, 6, 12 or 24 hours.
- Extended calibration, with 1.5x longer settle and measure times.

**Changed**
- Calibrated parts use the calibration only. Uncalibrated parts fall back to the earlier estimates, and previously saved samples are still read.
- The orchestrator has its own switch (off by default) and runs only on a calibrated phone.
- Smooth limit slice length is ten times the typical write time (30-400 ms). Watt trim is unchanged.

**Performance**
- The power model sampler runs only while the Energy tab is on screen or the orchestrator is on.
- Minimal overlay bars redraw at the overlay update interval (at least 500 ms), and changes under about 5% no longer cause a redraw.
- The Minimal overlay no longer stops the control loop from slowing down when the phone is calm.

**Deprecated**
- Safety floor (now has a switch) and Afterburn (inactive while Phoenix Boost runs).

**Removed**
- Power model learning.
- The efficiency governor: selector, exploration, backoff and their controls.
- The automatic slice learner, the slice slider and their settings.
- Unused code, imports and strings.
- The GitHub Actions workflow, Codespaces files and release script.

**Fixed**
- Unclosed license comments in two unit test files.

## 11.2.5 (versionCode 191) — Power bar and temperatures
- Minimal overlay: horizontal power bar on top, green to red, with watt markers and a session peak that stretches the scale.
- Minimal overlay: temperature bars with numbers for CPU + GPU, battery, or all three in one row.
- Rounder, slimmer power bar with larger outlined text.
- Each has its own switch under Tuning > Overlay > Minimal.

## 11.2.0 (versionCode 190) — Minimal overlay and Mini FPS overlay
- New overlay: one bar per CPU core and one for the GPU. Height follows the clock, colour follows the load (green, yellow, red).
- It is the fourth style on the Quick Settings tile (before Off) and has its own tab in Tuning > Overlay: size, position, background, scaling.
- Big cores on the left, then little cores, then the GPU.
- Touches pass through it.
- Fix: after an app update, opening the app restarts the governor at once instead of waiting for Android.
- The log now shows how long each start step took.
- Fix: the Minimal overlay now shows in landscape, with its own size and position there.
- Startup no longer scans the hardware twice when the app is opened.
- Fix: Scheduler card choices are now included in autosave, restore and JSON export.
- New in Tuning > Overlay > Minimal: a tiny FPS pill with a dark background.
- Drag it anywhere; optional snap to the nearest edge. Portrait and landscape positions are separate.
- Dims after 2, 3, 5 or 10 s to a visibility you choose, or stays clear. Touching it brings it back.
- Lock option lets touches pass through to the game.
- Only in games option: the pill appears in game mode and hides elsewhere.
- Loading a preset keeps the pill's settings.

## 11.1.0 (versionCode 189) — Scheduler card
- New on the System tab: force CASS (needs a kernel with cass_force), foreground minimum boost (up to 75%).
- Saved choices are re-applied after a reboot; all are off by default.

## 11.0.1 (versionCode 188) — Benchmark integrity
- A CPU test whose threads left their cores no longer counts: the run gets no total score.
- GPU peak is checked against the clock actually reached. Unsupported or failed control is shown, and the run gets no total score.
- Total score is now the geometric mean of all scores times 10, so CPU and GPU units cannot outweigh each other. Totals differ from 11.0.0.
- Each result shows how many power readings were taken and how many changed.
- Custom accent colours pick black or white text by contrast.

## 11.0.0 (versionCode 187) — Benchmark and Calibration

### Benchmark
- **New: More > Benchmark.** Fixed loads for one core, each CPU cluster, all cores and the GPU (offscreen OpenGL ES 2.0). About 2 s warm-up and 10 s measured per test, with a 5-60 s cool-down between tests.
- **CPU + GPU together at 50% load**, the sixth test.
- **CPU + GPU together**, the last test: every CPU core and the GPU loaded at once at peak clocks, with separate CPU and GPU scores.
- **The benchmark always runs at peak clocks:** governor paused, CPU and GPU set to maximum during each test, then restored. The "My settings" choice is gone.
- **Total system score:** all scores of a finished run added together, shown under the results and in run comparison.
- Shows score, mean clock as reported by the kernel, mean battery power, peak CPU/GPU temperature and score per watt. CPU score = work chunks per second; GPU score = frames per second x 10. Scores compare only within the same test.
- Stops at your CPU/GPU safety cutoffs (read live), 45 C battery (38 C to start), lost sensor, charging, screen off, call, leaving the app or starting/stopping the governor. "Ignore thermal safety" skips the CPU/GPU and battery limits, needs confirmation, resets after the run and marks it. Kernel and hardware protection stay on.
- Screen brightness, keep-screen-on and rotation lock are released when a run finishes, fails or is cancelled.
- Keeps the newest 50 runs (at most 256 KB); tap two to compare.
- **Limits of the numbers:** power is the whole phone including the screen, from the fuel gauge, which may update slowly. A missing reading shows as "—".

### Calibration
- Every clock now shows its score, power above idle and score per watt above idle, per CPU cluster and for the GPU. Recalibrate once to fill in the new numbers.
- Load threads are placed in their own cpuset under `top-app`, limited to the cores under test (with `taskset` as before). Applies to the benchmark and calibration.
- Benchmark results now list only the clocks of the clusters that were tested.
- **New: Calibration** on More > Benchmark, about 3-5 minutes with progress and cancel: settled idle, each CPU cluster alone at up to 4 clocks, the GPU alone at up to 4, then both together, with cool-downs. Same start and stop rules as the benchmark. The governor is paused and restored afterwards.
- Shows performance per GHz for each CPU cluster (per core) and the GPU.
- Idle is subtracted, untested clocks are interpolated, and clocks the phone did not reach are recorded as the clock it did reach (marked *).
- 50% load is measured for each CPU cluster, the GPU and both together; it shapes the part-load estimate.
- The combined CPU + GPU check now includes peak clocks. Measured and predicted combined power are saved and shown, and the gap corrects estimates while CPU and GPU are both busy (30% load or more). Recalibrate to use this.
- A valid result is the base of the existing power model (CPU and GPU), stored per kernel and device. Without one, the model behaves as before. Invalid results are not saved and the reason is shown.
- **Clear old power model samples** (keeps calibration and settings), offered once after the first calibration. **Remove calibration** returns to the old behaviour.
- Limits: 1,024 global and 384 per-scenario buckets, 24 scenarios, counters capped at 1,000,000,000, model file 1.5 MB, 4 calibrations in 32 KB.
- Clock restore: on finish, cancel and crash, on next app start, and by a small root watchdog if the app is killed. A reboot resets these kernel limits itself.
- **Assumptions:** load below 100% keeps the model's old load shape; above the highest reached clock the last measured slope is continued with low confidence. Power is whole-phone battery power and the fuel gauge may update slowly.

## 10.0.0 — CoreGovernor: Phoenix (versionCode 185)
- **Material 3 Expressive + HyperOS 4 polish:** migrated to `MaterialExpressiveTheme` with `MotionScheme.expressive()` spring physics, calm neutral graphite surfaces (`#101114` canvas, `#191B1F` cards, `#22252A` elevated surfaces), and no wallpaper dynamic color by default. Single Ember accent (`#E8602C`) applies only when the user has not chosen a custom accent.
- **Build upgrade:** upgraded Compose BOM to `2026.11.01` (stable `material3 1.5.0`, no alpha libraries) and `compileSdk` to `37.1` (`release(37) { minorApiLevel = 1 }`). Kept `targetSdk 36`, `minSdk 24`, `applicationId`, `namespace`, signing setup, preference keys, and config format unchanged.
- **`SliderState` migration:** migrated all `Slider` usages across shared components and screens (`GovernorComponents`, `AppearanceCard`, `AutoTuneScreen`, `BatteryWearCard`, `PerformanceScreen`, `SmartFeatureCards`, `TuningScreen`) to Material 3 1.5.0 `SliderState` via `PhoenixExpressiveSlider` with safe external state sync.
- **Thermal & error cues:** muted semantic severity colors at 38 C (warm), 41 C (hot), and 43 C (very hot / errors).
- **Large collapsing header & floating soft-glass nav bar:** `LargeTopAppBar` with `exitUntilCollapsedScrollBehavior` showing `CoreGovernor` + `Phoenix` badge and clickable update line; floating translucent rounded 5-tab navigation bar (**Home**, **Tune**, **Energy**, **Apps**, **More** hosting **Memory**, **System**, **Log**) with no expensive live blur. Launcher label (`CoreGovernor`), adaptive phoenix icon, `NavTab` enum, and all HUD/notification deep links remain unchanged.
- **Expressive components:** connected `ButtonGroup`/`ToggleButton` switchers for modes and sub-pages, grouped rounded containers (large outer corners, small inner corners) on Tune, expressive switches with thumb checks, bold hero metrics and pill primary toggle on Home, and wavy progress indicators strictly for real running/loading tasks (`DexOptCard`, app-list loading, leaderboard loading).
- **System / About:** added the **CoreGovernor: Phoenix** edition card (`10.0.0 · Build 185`).
- **Localization:** updated `phoenix_strings.xml` across English and all 10 existing locales (`ar`, `es`, `fa`, `fr`, `hi`, `in`, `pt-rBR`, `ru`, `tr`, `vi`).

## 9.3.1 (versionCode 184)

- **Touch wakes adaptive polling immediately (Section 1):** touch tracking is now also enabled when Adaptive polling is on. A stretched sleep wakes at once through a conflated wake channel and the additive touch-listener API no longer overwrites or drops `InteractionSignal.onTouch`. Touch source order is direct `/proc/interrupts` -> blocking root event stream (`su -c exec cat /dev/input/eventN`, restarted if it dies) -> dedicated-shell polled root read only when no event node exists (never the control shell). Listener callbacks are throttled to at most one per 50 ms while `lastTouchMs` updates on every event, and the chosen source is logged once.
- **Stretched-sleep probe and launch burst (Section 2):** the probe reads `/proc/stat` (and the locked GED GPU load node in the same helper request) through the existing root fast reader only when it is ready, with no shell fallback and a single log line if unavailable. It checks the busiest cluster against a named 60% threshold instead of total CPU at 40%, includes GPU load/rise so GPU-only spikes wake it, and passes the probe's previous snapshot into the next tick as `prevCpuTicks`/previous load so the spike can trigger the launch burst.
- **GPU-only spike burst (Section 3):** raw GPU load/status is read once early in the tick and reused. A GPU spike (rise >= 30 points and load >= 60%) starts a separate GPU-only burst with its own end time, while existing CPU/foreground bursts still boost both. Thermal, power, battery, temperature and mode gates apply unchanged. Rises after a GPU clock reduction or burst end are ignored briefly to avoid a feedback loop.
- **GPU override verification (Section 4):** live `gpufreq_status` OPP index is compared with the last written index only on reads at least 300 ms after a write; a mismatch rewrites the same index at most once per 400 ms. Status without a real OPP index is ignored. After three failed rewrites while the live clock is lower, it backs off 5 s, logs once, and retries later; summaries log at most once a minute. Fast-switcher GPU ownership, sleep saving and stop suppress rewrites.
- **Faster GPU retries (Section 5):** retry delay is 750 ms instead of 6 s for the GPU fix-OPP node and GPU devfreq governor nodes (including async writer callbacks and safe-write helpers); other non-CPU paths keep 6 s. Permanent failure error logs are throttled.
- **GPU devfreq governor discovery and handling (Section 6):** discovers the GPU devfreq node under `/sys/class/devfreq` matching `mali`/`gpu` or `/sys/class/kgsl/kgsl-3d0/devfreq` and never picks DDR/dvfsrc nodes. Node, current governor and available governors appear in GpuSpec and Tuning. Auto uses/holds `performance` when offered, saves the original governor before the first write and restores it on stop, crash and startup. A changed governor is verified against the requested OPP and Auto falls back to the previous governor with a log note if it does not follow. Sleep saving reaches the lowest GPU clock (temporarily using the original governor when `performance` blocks it) and restores the chosen governor on wake. With no devfreq node, fix-OPP control still works.
- **Auto GPU stability test (Section 6):** when Auto sees >= 5 overrides in 30 s, it tests the available `performance`, `dummy` and `simple_ondemand` governors for 30 s active time each, skips idle/thermal/power-capped windows, picks the fewest overrides (`performance` wins ties), saves the choice keyed by kernel release, reuses it until the kernel changes, runs at most once per boot, and logs each step and the final choice. `powersave` and `userspace` are never auto-tested.
- **Configurable CPU and GPU base governors (Section 7):** new Tuning settings "CPU base governor" and "GPU base governor" (`cpuBaseGovernor`/`gpuBaseGovernor`, default `"auto"`), with Auto plus the governors actually offered. Auto keeps today's behavior; a specific choice is strict, re-asserted, never auto-switched, and still has frequency limits written on top. If the CPU kernel ignores `scaling_min_freq` under a specific governor, only max is written and the UI warns (including the slow CPU note for `powersave`). Failed governor writes are logged and shown in the UI while retrying after 750 ms. Changes while running apply immediately and reset pin/fast-plan/override state. Old configs load `"auto"`; fields travel in JSON export/import, autosave and backups; original governors are restored on stop.
- **Faster foreground lookup right after touch (Section 8):** the UsageStats query gap drops from 1000 ms to 250 ms for 1.5 s after a touch; otherwise it is unchanged, and root `dumpsys` frequency is not increased.
- **Tests:** added unit tests for GPU override verification, GPU spike detection (including no retrigger after a clock drop), stretched-sleep wake decisions, base/GPU governor policy and stability state machine, and config defaults/import.
- **UI:** new base governor controls, resolved/warning text, GPU devfreq info and stability result, with strings in all 11 languages.

## 9.3.0 (versionCode 183)

- New (off by default): **System UI priority** on the Energy tab, nice `-20..-1` (default `-10`). Applies to `com.android.systemui` threads with nice <= 0; background and real-time threads are never touched, and stronger values are kept.
- Hardware Composer nice range widened from `-15..-1` to `-20..-1` (default unchanged).
- Fixed doubled Hardware Composer slider titles in several languages.

## 9.2.0 (versionCode 182)

- **Removed Foreground priority:** the Energy tab's Foreground priority switch, foreground nice slider, heavy-background (hog) nice slider, their strings in all 11 languages, and the `fgPriorityEnabled`, `fgPriorityNice` and `fgHogNice` config/export fields are gone. The foreground/launcher/hog nice tiers were deprecated and removed. Hardware Composer priority, experimental Demote background user apps, FramePacer, Game Thread Controller, HogPinner, LauncherPinner and the shared launcher/foreground lookup helpers remain. Old configs, presets, imports and autosaves containing the removed keys still load without error and the keys are ignored and dropped on the next save.
- **Fixed demoted apps staying slow after reopening:** on the first demotion of a process, CoreGovernor now persists a watermark with the highest thread starttime seen, the applied demote nice, the process's original main-thread nice, and the process comm/main starttime. When the app is restored (foreground, no longer eligible, feature off, screen off, sleep saving, service stop or startup recovery), every thread is scanned; an unrecorded thread created after the watermark that still carries the applied demote nice is restored to the original main-thread nice. Threads at or below the watermark, pre-existing `+10` threads, real-time threads, FramePacer-owned threads and reused PIDs are never touched. The process record is kept until this check succeeds.
- **Same-boot upgrade restore:** on service start, saved nice records from 9.1.0 (v2) and 9.0.0 (legacy) are restored once, even when every remaining priority feature is off. The restore finishes before any new priority work or the control loop starts. Records are still discarded when the boot ID changes.
- **Fail closed on system app lookup:** if `getPackagesForUid` returns no packages or `getApplicationInfo` throws for any package of a UID (including `NameNotFoundException`), that UID is not eligible for background demotion. Failed lookups are not cached and are retried later, so a temporary PackageManager failure can never demote a system app.
- **Tests:** removed tests for the deleted roles and added coverage for inherited-thread restore, pre-existing `+10` threads left alone, failed package lookup ineligibility, legacy/v2 upgrade restore and old config/preset keys ignored.
- **Docs:** README and User Guide now state that Foreground priority was deprecated and removed, and describe the remaining Hardware Composer and background-demotion controls.

## 9.1.0 (versionCode 181)

- **Safer priority changes:** foreground/launcher boosts only lower nice on threads whose current nice is above the target and never raise the nice of a thread that already has a lower value. Heavy background process and background user app demotion only raises nice on threads with current nice >= 0 that are below the target; negative-nice threads are never touched. `SCHED_FIFO` / `SCHED_RR` threads are skipped.
- **Per-thread saved records:** each saved nice now stores pid, tid, starttime, original nice, the value applied and the process name. Restore only writes back when the thread's starttime matches and its current nice still equals the value applied; externally changed threads are left alone and their record dropped. Records are written with the boot ID, and every saved record is discarded if the phone rebooted into a different boot. Records saved by 9.0.0 still load without crashing.
- **Priority off the control loop:** the priority controller runs on its own job with a dedicated root shell and never overlaps itself. Turning a feature off, turning the master switch off, screen off, sleep saving or stopping the service cancels the in-flight run and restores everything; a cancelled run can no longer apply new values afterwards. On a foreground app change, its previously demoted processes are restored first before any other priority work.
- **Batched, guarded renice:** changes are grouped by the delta needed and run as one `renice -n <delta> -p id1 id2 ...` per delta. Immediately before each renice the thread's starttime and current nice are re-checked, and results are verified on the next scan. `AppControlStore.priorityPackages()` is cached and only re-read when its JSON file changes.
- **Foreground nice range widened to -15..-1** (default `-6`). Values below -10 apply only to the foreground app's main thread and RenderThread; all other app threads and the launcher are capped at -10. A thread is never lowered below a value it already has.
- **New experimental, off by default: Demote background user apps** on the Energy tab, nice `+1..+19` (default `+10`). Eligible only when all of these hold: UID app id is in 10000..19999 and isolated/sandbox UIDs are never used; no package sharing the UID has `FLAG_SYSTEM` or `FLAG_UPDATED_SYSTEM_APP`; `/proc/<pid>/oom_score_adj` is greater than 200; and the app is not the foreground app, default launcher, current keyboard, an enabled accessibility service, CoreGovernor, a configured game or an App Control Preferred/Favorite app. Demoted with the demote rules above, restored when it stops being eligible or when the foreground changes, and rescanned at most every 6 seconds plus immediately on foreground change. One full scan is read in a single shell exchange using shell builtins.
- **Logging:** one summary line per change (processes and threads demoted, boosted, HWC-updated or restored), not one line per thread.
- New settings are included in config export/import, autosave and the backup allowlist. New and updated slider/switch texts are present in all 11 supported languages.
- **Tests:** 24 `ForegroundPriorityTest` cases, adding audio thread at -16 untouched, directional boost/demote rules, -15 only on main/RenderThread, restore skipping externally changed threads, boot ID mismatch, background demote eligibility (system app, oom_score_adj 200/201, shared UID, keyboard, priority app), relative renice grouping and full-scan parsing.

## 9.0.0 (versionCode 180)

- New (experimental, off by default): **FramePacer**, an event-driven frame-pacing priority controller on the Energy tab, with a one-tap enable confirmation, warning, status and "Restore all now".
- Boosts only threads producing the next frame (foreground main/RenderThread/hwuiTask/GPU submit, games, display, input/animation, visible launcher, IME and System UI) using runtime evidence (CPU time, run-queue wait, runnable state, frame misses); no app or package whitelist.
- Safe writes only: nice ramps toward the target in steps, never below -10 and never below an existing lower value; per-thread uclamp.min only rises and is capped by the thread's own uclamp.max (uclamp.max is never changed); optional affinity only narrows foreground frame threads to the fastest cluster and never touches system_server, SurfaceFlinger or Composer threads.
- CoreGovernor's bundled static root helper performs nice + uclamp + affinity and checks boot ID, PID, TID, starttime and comm before every write. If the helper cannot run, FramePacer logs once and falls back to nice-only shell renice with uclamp and affinity off.
- Saves every original per thread before writing and restores on disable, screen off, app switch, sleep saving, service stop, crash (best effort) and startup recovery while the boot ID matches. Restore skips threads changed externally and never writes over another controller's values.
- Coordinates ownership with ForegroundPriority/HWC priority, Game Thread Controller, LauncherPinner and HogPinner so they never fight over the same thread or affinity mask.
- Bounded by a max boosted-thread cap, hold + decay timers, cooldown and a duty-cycle budget. When thermal/power caps, GPU-bound or blocked I/O cause a missed frame, identifies the likely late thread and logs that priority cannot help instead of overriding limits.
- New settings are included in JSON export/import, autosave and backup allowlist. Added 44 UI strings in English plus Arabic, Spanish, Persian, French, Hindi, Indonesian, Portuguese (BR), Russian, Turkish and Vietnamese.
- Added unit tests for nice/uclamp/affinity rules, runtime-evidence classification, diagnosis, ranking, cooldowns, duty window, saved-record boot/identity safety and ownership conflicts.

## 8.4.0

- JSON export now includes settings kept outside the config: Memory tab, VM tunables, lmkd tuning, Charge sleep guard, appearance, language, sensor pin, HUD colour and touch, App Control, performance pin cores.
- Autosave now also saves VM tunables, Charge sleep guard and its own schedule (they were missing).
- Presets and exports no longer carry observed game thread history; loading or importing keeps the current history.

## 8.3.5 (versionCode 178)
- Dex optimization: with "Show system apps" on, every installed app with code can be picked, including ones with no launcher icon (System UI and so on).

## 8.3.1 (versionCode 177)
- Fixed: memory tunables showed (and could save) only the first digit of a value. Values saved by 8.2.0-8.3.0 are discarded: reboot, then set them again.

## 8.3.0 (versionCode 176)
- Memory > Usage redesigned: in use, available, free and total RAM, a coloured breakdown of what holds it, and the biggest processes.

## 8.2.0 (versionCode 175)
- New: Memory > Kernel > "More memory tunables": edit other /proc/sys/vm values (for example watermark_scale_factor). Saved values are re-applied at boot; switching one off restores the previous value. Not part of config export.

## 8.1.1 (versionCode 174)
- Fixed "Pin launcher to cores" reporting "No running process found": Android's shell (mksh) did not strip the `L|` prefix from the PID. Same fix for releasing the launcher.

## 8.1.0 (versionCode 173)
- New: **Pin launcher to cores** (Energy > controls, off by default). Pins every thread of the default launcher package (main process and `package:*` processes) to the selected CPU0-CPU7 chips of the cores this phone actually has.
- Re-applies on every return to the launcher and again about 1 second later, and after screen wake; while home it verifies affinity at most every few seconds by reading `Cpus_allowed_list` and only runs `taskset` when a thread differs. No extra root shells per tick, and screen off does no pinning work.
- Shows the resolved launcher package and the actual cores read back from `/proc` (or the failure reason) in the card. No chip selected means no pinning and the card says so.
- Never writes cpusets or onlines/offlines cores. Releases the launcher to all cores when switched off or when the governor stops, follows a changed default launcher by releasing the old one first, and cleans up saved pins on the next app start only when the PID still belongs to the same process.
- While launcher pinning is on, HogPinner never pins or releases the launcher; chip changes apply on the next control tick.
- Config export/import and autosave include `launcherPinEnabled` and `launcherPinCores`. Log tag: `LauncherPin`.
- Fixed: foreground priority's process lookup comm pre-filter now matches both the 15-character head and tail of long process names, then confirms candidates against `/proc/<pid>/cmdline`.
- Tests: LauncherPinTest (mask building, process matching, apply/release parsing, scheduler re-apply rules) and the lookup pre-filter test in ForegroundPriorityTest.

## 8.0.0 (versionCode 172)
Rolls up 7.5.1 and 7.6.0 and adds a crash fix and full translations. Every screen is now available in all ten languages, and the Dex optimization card opens without crashing.

### New: Dex optimization manager (was 7.6.0)
- **Dex optimization manager** (Memory > Kernel, right under "ART compile cores"). Asks Android to compile the apps you choose.
- Providers: about 17, and only those this phone has are listed (read from `cmd package help` and the Android version). Compile with a filter (assume-verified, extract, verify, space-profile, space, speed-profile, speed, everything-profile, everything), secondary dex only, profile-guided (dump profile then speed-profile), ten Android reasons (bg-dexopt, install, install-fast, install-bulk, first-boot, boot-after-ota, ab-ota, inactive, cmdline, shared), the background dexopt job for one app (Android 14+), force-dex-opt (Android 13 and older), reset to the installed state, delete compiled code.
- Switches: recompile even if up to date (-f), delete old compiled code first, also compile layouts. The exact command is shown before you start.
- Choose specific apps in a searchable list; the choice, provider and filter are remembered (and covered by Autosave).
- Live progress: whole-queue bar plus a bar for the app being compiled (percentage, bytes written, time, dex2oat PID). The percentage is an estimate from the size of the compiled files (Android reports none); it learns the real output size per filter and never shows 100% before the command finishes.
- Each app runs in its own root process, so the control loop's root shell is never held up. The queue keeps running when you leave the tab; Stop kills the running dex2oat.
- Log: "DexOpt" lines for start, each app's result and finish.
- Tests: DexOptLogicTest (commands per provider, package-name safety, availability, marker parsing, progress math).

### Ping (was 7.5.1)
- Ping: the game server is now picked from the ports the publisher documents when there is such a list. Only Call of Duty: Mobile has one (Activision: UDP 7500-8000), so that range now outranks any busier UDP flow (voice, telemetry). Community port lists for other mobile games are unverified and are not used.
- Ping: for UDP (no kernel RTT) the ICMP fallback now sends three quick packets and shows the median instead of trusting one packet.
- Log: a new "Ping candidates" line lists the real ports and traffic of the top flows for the game, so a verified Blood Strike range can be added later.

### Fixed
- **Dex optimization card crashed when opened.** The "Command" preview line built its text with a placeholder that the command builder rejects as an invalid package name, so it threw every time the card expanded. The preview now builds the line with a valid stand-in and still shows `<package>`. The commands that actually run were never affected.

### Translations
- The screens added in 7.4 to 7.6 are now translated in all ten languages (Indonesian, Spanish, Brazilian Portuguese, Russian, Turkish, Hindi, Arabic, French, Vietnamese, Persian): Dex optimization, Autosave, GT Boost HUD, Memory (Usage, Swap, Kernel, LMK and the writeback monitor), the Tuning hub, the prediction texts and the shared extra strings. Nothing falls back to English on these screens any more.
- Checked before release: every language has the same 1,970 translatable strings as English (none missing, none extra, no duplicate names), every file is valid XML, and the placeholders (`%1$d`, `%s` and so on) match the English text in each translated file, so no string can crash or show a wrong value.
- Arabic and Persian (right-to-left) and the languages with several plural forms (Russian, Arabic) keep their own plural forms.

### Docs and tests
- User Guide language note updated; README now lists the supported languages.
- DexOptLogicTest covers the dex opt commands, package-name safety, availability, marker parsing and progress math, and checks the command preview for every provider and with all switches on.
- Settings, presets and Autosave backups from 7.6.0 load unchanged.

## 7.5.0 (versionCode 169)
- New: **Autosave** (Tuning > Response & startup). Every 12 hours (adjustable: 1, 2, 3, 6, 12, 24 h, 2, 3 or 7 days, or off) the app saves a zip of all settings and calibrations: config and presets, power model, battery model/history/wear and battery-truth profile, app profiles, rating, Stutter Hunter baseline, App Control lists, appearance (and background image), memory/lmkd/sensor-pin setup and language. Runtime-only state (boot guard, frozen-app state, saved nice values) is not saved on purpose.
- Copies are kept inside the app and, when root works, also in /sdcard/CoreGovernor/autosave (survives uninstall and clear data). The last 10 are kept; a scheduled save is skipped when nothing changed.
- "Back up now" and "Restore" buttons. Restore saves the current state first, then applies the chosen backup at the next app start (the app closes itself, open it again).
- The alarm is re-armed on app start, boot and app update, and a missed save is caught up shortly after the app starts.

## 7.4.2 (versionCode 168)
- Fix: the GT Boost HUD Power-saving / Balanced / GT selector loaded a whole preset, which reset the game list, overlay settings and other non-performance settings to defaults (so the overlay, crosshair and quick-panel pill disappeared). It now applies only the performance settings (CPU/GPU ranges, power and temperature throttle, poll interval).

## 7.4.1 (versionCode 167)
- GT Boost HUD: FPS now reads while the HUD is open even when the stats overlay is off (the FPS sampler used to run only with the overlay on).
- GT Boost HUD: battery value is centred between the gauges; gauges scale with the panel width.
- GT Boost HUD: ping runs while the HUD is open even with the ping overlay off, shows the protocol (TCP/UDP) under "ms", and the Log screen now records which endpoint was measured and how (kernel / icmp / tcp-connect) so a wrong ping can be traced.

## 7.4 (versionCode 166)
- New in-game HUD style "GT Boost" (second flagship HUD, Realme GT Boost look): Performance / Tools tabs, frame-rate / battery / network gauges, Power-saving / Balanced / GT selector (green, red in GT), Smart / Ultra touch response (Afterburn), refresh-rate chip, status row, brightness and volume sliders and a 3-column tile grid. Pick it under the in-game HUD theme.
- Both flagship HUDs now share one QuickHudView contract.

## [7.3] - 2026-12-18

### Changed
- **Smart power priority model-error gate loosened near the limit (switch on only; off stays identical to 7.2).**
  - Enter smart mode when the recent error is ≤ 12% or the absolute watt error is ≤ 6% of the limit; once active, leave only when the error is > 15% and the absolute watt error is > 6% of the limit. The watt rule keeps its overflow-safe form (`error * measured <= limit * 6`).
  - The predictive early cut keeps its own stricter band: it is only added while the error is ≤ 8%.
  - The 30-second summary counts only ticks where smart priority can act (power cap active or draw ≥ 88% of the limit), so ticks where it is not needed no longer count as inactive.
  - The projection cache key now includes a raw-load bucket (10% steps) in addition to the smoothed-load bucket, so a raw load spike is seen immediately instead of waiting for the 2-second cache age.
- Version 7.3 (versionCode 165).

## [7.2] - 2026-12-18

### Changed
- **Smart power priority refinements (switch on only; off stays identical to 7.1).**
  - The background process scan is only requested for smart priority when a power cap is active or measured/fast draw is at least 80% of the watt limit. Orchestrator and foreground-priority scan rules are unchanged.
  - Soft fallbacks hold the saved cuts for 3 consecutive fallback ticks (clamped to current capacity, caps never above baseline), then decay them to zero over about 1 second. Hard-invalid inputs (no parts, invalid/empty model, invalid scale) still fall back immediately.
  - The model error gate enters smart mode at error ≤ 8%, and once active only leaves when error > 10%. The model is also trusted when the absolute watt error is ≤ 4% of the limit. A 30-second summary logs the active-tick percentage and most common fallback reason while the switch is on.
  - A paused background scan (all clusters below the load threshold) now counts as reliable attribution with 0 background share for every CPU cluster; a stale active scan remains unavailable.
  - Projection confidence is checked: points between the part's floor and 100% must meet the configured minimum confidence, otherwise the reason is "low model confidence for <id>". The unused `Part.floorPct` and redundant GPU load condition were removed.
  - Frequency ladders and projections are cached per cluster (rebuild only on ladder/allowed-range, scenario key, smoothed-load 5% bucket change, or every 2 s). The projection is normalised once per step (including fallbacks), `capacityTargetKhz` uses an index overload instead of `subList` allocations, `capForCut` uses 12 bisection iterations, and `powerAt` scans without allocations.
- Version 7.2 (versionCode 164).

## [7.1] - 2026-12-17

### Fixed
- **Build error in 7.0.** `GovernorEngine` called `capacityTargetKhz` / `capacityTargetPos` through `SysfsParsers`, but both live in `GovernorMath` (same file, same package). The smart-priority projections now call `GovernorMath` directly.
- Version 7.1 (versionCode 163).

## [7.0] - 2026-12-17

### Added
- **Smart power priority (Power › Smooth limit budget).** A new opt-in switch that decides *where* the existing power cut goes instead of spreading it:
  - **Background-heavy clusters are cut first**, then parts with spare headroom, and the foreground-critical game cluster / GPU last. Freed headroom is handed back to what the game needs, and release is the exact reverse order. Little cores keep a usable floor (55% of their allowed range).
  - **Cleaner learned power map.** A window where exactly one component's clock changed while load, brightness and battery state stayed stable credits its watt residual to that component with a stronger step. Charging, screen/brightness changes, load jumps and multi-frequency windows are skipped. The saved model format is unchanged.
  - **Background attribution per cluster** reuses the `/proc/<pid>/stat` lines the existing background scan already reads (each process's CPU-time delta is assigned to the CPU it last ran on). It is an estimate, not exact per-cluster accounting; with no fresh sample the smart path falls back to the normal caps.
  - **Predictive early action**, bounded to 6% of the limit and only while the recent model error is small: the projected draw includes the higher utilisation that comes with a lower frequency plus the short draw trend. The measured draw always has the final say.
  - **Rate-limited logs** show measured vs predicted watts, model error, draw trend and what was cut and why (about every 4 s while active, 15 s or on change for fallbacks).
  - With the switch off, 6.4.2 behaviour is unchanged (fast watt response, sample gate, 350 ms step interval).
- Version 7.0 (versionCode 162).

## [6.4.2] - 2026-12-17

### Fixed
- **ZRAM writeback exit 64 ("Device or resource busy").** The kernel refused to claim the reused loop device. The writeback script now detaches stale loop devices on the backing file, attaches a fresh one, and if the kernel still reports busy tries up to 6 different free loop devices, detaching the failed ones. Diagnostics from 6.4.1 are kept for the case where every attempt fails.
- Version 6.4.2 (versionCode 161).

## [6.4.1] - 2026-12-17

### Fixed
- **ZRAM writeback exit 64 diagnostics.** The failed `backing_dev` write now reports the kernel's real error (via `cat`, since the shell `echo` hides write errors) and saves a full diagnostic (loop device, backing file, SELinux mode, kernel version, zram/loop kernel messages) to `/data/local/tmp/cg_zwb_diag.txt`.
- Version 6.4.1 (versionCode 160).

## [6.4] - 2026-12-17

### Fixed
- **ZRAM writeback setup failing with exit 63/64.** After `reset` the script now waits up to 1 second for `/sys/block/zram0/backing_dev`, and if writing the loop device is refused it retries with the `/dev/block/loopN` and `/dev/loopN` paths. When every attempt fails, the failure line now includes the kernel's error and the last `dmesg` lines, and ZRAM is still rebuilt without writeback so swap stays on.

### Changed
- Version 6.4 (versionCode 159).

## [6.3] - 2026-12-17

### Added
- **ZRAM writeback (Memory › Swap).** A new ZRAM writeback card is offered only when the kernel exposes `/sys/block/zram0/backing_dev`. It keeps a backing file on `/data`, resets ZRAM and attaches the backing device before setting the disk size, and saves the setup so boot apply or a ZRAM rebuild can re-attach it. While enabled and the screen is on, writeback runs on the chosen interval once ZRAM use reaches the threshold, marks idle pages and caps each pass; setup failures use exit codes 61–64 and fall back to a plain ZRAM rebuild.
- **Live writeback monitor.** Shows ZRAM fullness, backing-file size and usage, writeback limits and rates, swap and page-fault counters, PSI memory pressure, failed/invalid I/O and notify-free counts, the last writeback pass, and the last 50 passes. A lifetime written-bytes total survives counter resets and can be reset from the card. Live counters refresh every 2 seconds while the Swap page is visible.
- **Writeback keeper.** The background service checks the saved writeback setup on its interval and keeps an enabled setup running while the screen is on, logging failures once until they change.

### Changed
- **Collapsible Memory cards.** Every Memory card now collapses to a title and one-line summary; RAM starts expanded, and the most recently applied card expands automatically after Apply or Reset.
- Version 6.3 (versionCode 158).

## [6.2] - 2026-12-16

### Changed
- **Efficiency pass from the 6.1.8 performance review.**
  - Foreground detection uses an adaptive root fallback (500 ms burst / 1.5 s steady), skips probes while the screen is off, and keeps the cached package when Usage Access is granted.
  - Quick-panel screen size is event-driven through `DisplayManager` instead of polling every 500 ms; the 6.1.8 landscape sizing math is unchanged.
  - Notification work (formatting, signature gate, cached labels) runs off the main thread with the existing 10 s numeric post throttle; locale refresh still clears caches immediately.
  - Ping monitor UDP `/proc/net` fallback runs every third poll; `ss` parsing is single-pass.
  - Cached regexes across hot parsers; shared cached UI/export date formatters.
  - Compact internal JSON config writes with pretty-printed exports retained; redundant telemetry mode emits guarded.
  - Narrower UI telemetry projections for Tuning, Afterburn, Battery and Energy screens; metrics sampling gets a lock-free 1 s fast path.
  - Root helper trims sysfs values once; log snapshots use a 400-entry ring published at most every 250 ms; logs are collected only on the Log tab.
  - Overlay display data reuses config, caches refresh rate (1 s) and sorted cluster CPUs; adaptive refresh loop slows when screen-off or idle; hardware discovery/OPP refresh moved off main.
- Version 6.2 (versionCode 157).

## [6.1.8] - 2026-12-15

### Fixed
- **Edge handle was placed off-screen in landscape games.** The handle used window/display metrics that could report portrait dimensions during landscape, so its Y position was computed for the wrong screen height and ended up below the visible area (this matches "never shows in game, sometimes appears in portrait when swiping out"). The handle now computes screen size from real display metrics + the system orientation (same method as the stats overlay), so its position is correct in both portrait and landscape.
- Version 6.1.8 (versionCode 156).

## [6.1.7] - 2026-12-15

### Fixed
- **Edge quick panel is games-only.** The handle shows during detected/forced Game mode only (not everywhere). The log names the reason (`handle hidden: no game detected and Game mode not forced`) so you can fix it by adding the game in **Apps → Games** or forcing **Game** mode. The notification **HUD** action still opens the panel as a fallback.
- Version 6.1.7 (versionCode 155).

## [6.1.6] - 2026-12-15

### Fixed
- **(superseded by 6.1.7)** Handle was temporarily ungated; 6.1.7 restores games-only while keeping the actionable log/fallback.

## [6.1.5] - 2026-12-15

### Added
- **HUD action in the CoreGovernor notification**, a workaround for the edge handle. The ongoing notification now has a **HUD** action that opens or closes the in-game quick panel directly, using the same Display over other apps permission as the stats overlay. It works in any app, not only games, so the HUD stays reachable even when the edge handle cannot be shown.
- Version 6.1.5 (versionCode 153).

## [6.1.4] - 2026-12-15

### Fixed
- **The in-game edge handle stayed at its portrait position after the game rotated to landscape**, which could put it off-screen or under the game's own controls (the stats overlay and crosshair kept working, so it looked like only the quick panel was broken). The handle is now repositioned against the current screen size after a rotation (its x/y are corrected when the screen size changes), with short follow-up bounds checks at 600 ms, 1.8 s and 4 s in case the final window metrics arrive late. Its x/y are also clamped to the current screen.
- **The handle now explains itself in the Log tab under `GameHUD`:** one line per reason change when it is hidden (`quick panel is off`, `no game in front and no forced Game mode`, `screen is off`, `Display over other apps is not allowed`) and one line with its real position/size when it is shown. If it is ever missing again, the log says whether it was a gating, permission or window problem.
- Version 6.1.4 (versionCode 152).

## [6.1.3] - 2026-12-15

### Fixed
- **In-game HUD (quick panel) could stop appearing with no trace.** The HUD paths swallowed every window error, so a failed window add left nothing on screen and nothing in the log.
  - A failed edge-handle `addView` is now retried with a growing delay (0.5 s up to 5 s) instead of being dropped until the next mode or config change, and the reason is logged under `GameHUD`.
  - If the Flagship HUD window cannot be added, it now falls back to the Classic HUD instead of doing nothing.
  - If the Flagship HUD is added but never finishes its layout-driven reveal, it is forced visible after 1.5 s, so an invisible window can no longer block the handle from reopening it.
  - The handle is never placed off-screen: if the system window metrics are unusable, the screen size falls back to the display metrics.
  - The quick-panel flow can no longer die silently on an unexpected error; it logs the error and keeps the rest of the HUD alive.
  - A missing Display over other apps permission is logged once instead of being ignored.
  - If a game hides overlay windows (`HIDE_OVERLAY_WINDOWS`), no overlay app can draw over it; the new log lines make that distinguishable from a CoreGovernor failure.
- Version 6.1.3 (versionCode 151).

### Notes
- Auto-Tune is kept. It is off by default and opt-in per game, so it costs nothing when unused; the community poll (3 "helps", 1 "no difference", 4 "what's Auto-Tune?") argues for better discoverability, not removal.

## [6.1.2] - 2026-12-15

### Added
- **Hardware Composer priority** in Energy › Efficiency controls (own switch, off by default, independent of Foreground priority). It gives the Android Composer HAL a dedicated elevated nice value so display composition is not scheduled behind ordinary work.
  - HWC processes are identified by anchored names from `/proc/<pid>/cmdline` (never a bare `composer` substring): `android.hardware.graphics.composer@2.x-service`, `android.hardware.graphics.composer3-service`, vendor services such as `vendor.qti.hardware.display.composer-service` or `vendor.mediatek.hardware.display.composer-service`, plus exact `hwc`/`hwcomposer`/`composer-service` binaries. A shell pre-filter keeps the scan cheap and the strict check runs in Kotlin.
  - Default nice `-10`, adjustable `-15..-1`, never `-20`. Every thread under `/proc/<pid>/task/*` is set with the existing batched `renice` root-shell path, and only when its nice differs.
  - Explicit precedence: protected system processes, then HWC, then launcher / foreground, then background hogs. HWC is excluded from the hog set and from the `+10` hog renice, so a background cpuset or a foreground change can never restore it.
  - Restart-safe: a vanished HWC pid triggers an immediate fresh lookup and re-apply; failed lookups back off from 2 s up to 3 min instead of polling forever. Original nice values are persisted before any change and restored on toggle off, screen off / sleep saving and service stop, with process-name validation so reused pids/tids are never reniced back.
  - Never touches SurfaceFlinger (an in-process HWC is skipped as protected), core system processes, App Control priority apps or configured games. No uclamp, affinity or cpuset changes.
- New unit tests cover HWC name detection (positive vendor samples and negative near-misses), nice clamping, tier precedence, hog exclusion, lookup parsing, restore planning and reused-pid validation.
- Version 6.1.2 (versionCode 150).

## [6.1.1] - 2026-12-15

### Changed
- **Battery wear estimate is less aggressive and more honest about short windows.** Only the battery wear estimator changed (no governor, service or UI behaviour outside its card).
  - **Two temperature curves.** Calendar aging keeps the strong Arrhenius curve (Ea ~0.5 eV, about x2 per +10 °C, clamp 0.8..4.0) while cycle aging uses a weaker one (Ea ~0.25 eV, about x1.4 per +10 °C, clamp 0.9..2.5), so warm cycling is no longer double-penalised. The cause breakdown still sums exactly to the modeled total.
  - **Milder hot-charge factor** (1.15 at >=40 °C, 1.35 at >=45 °C instead of 1.25/1.60), because it already stacks on the heat factor.
  - **One power reading is held for at most 3 minutes** of any interval; the rest of a longer interval (up to the 30-minute session gap) counts only for calendar aging, never for cycle wear.
  - **Cycles are cross-checked with battery %.** Each daily bucket also stores `socEfc` (sum of |delta %| / 200), shown in the card as "from battery %" under Cycles/day with a note when the two differ by more than 30%. Over the last 2 days (with >=12 observed hours and >=0.5 power EFC) the power-based cycles are blended toward the percentage-based ones (scale clamped 0.6..1.1) before cycle wear is computed. Old 22-field CSV lines still load, with the new field read as 0.
  - **Short windows are shrunk toward a prior**: `w * measured + (1 - w) * prior` with `w = min(1, observedHours / 120)` and the default What-if scenario as prior. The yearly figure and the months-to-80 projection are only shown at Medium or High confidence; otherwise the card shows "collecting".
- New unit tests cover both temperature factors and clamps, the hot-charge values, the 3-minute power hold, old-CSV decoding, the EFC blend gate and clamps, and the shrinkage.
- Version 6.1.1 (versionCode 149).

## [6.1.0] - 2026-12-15

### Added
- **Foreground priority** switch in Energy › Efficiency controls (off by default, works in Normal and Game mode and does not need the Efficiency governor). It uses `nice`/`renice` only, with no uclamp change.
  - When the foreground package changes, all threads under `/proc/<pid>/task/*` of its process are reniced to a moderate value (default `-6`, adjustable `-10..-1`, never `-20`). The previous app's threads are restored to their original nice value.
  - While the app stays in front the values are checked and re-applied every 6 seconds (within 5-10 s) and only if a thread differs, because Android resets priorities on process state changes. Commands are batched into one root shell exchange per pass and every original nice value is persisted before any change (SharedPreferences `foreground_priority`, like `orchestrator_pins`), so a killed app can still restore them.
  - **Background hogs** reuse `BackgroundIsolator.usage/names` and the same `HogTracker` lifecycle as the pin feature: heavy background processes are lowered to `+10` by default (adjustable `+1..+19`) and released when they calm down or leave.
  - **Default launcher** is resolved with `ACTION_MAIN` + `CATEGORY_HOME` + `MATCH_DEFAULT_ONLY`, re-resolved every 3 minutes and whenever the foreground package changes. All its threads keep the same priority as the foreground app whether or not it is in front, including after a process restart (new pid). A default launcher change restores the old launcher and applies the new one; if the launcher is also the foreground app it is handled once.
  - Never touches `surfaceflinger`, `system_server`, `audioserver`, `init`, `lmkd`, `zygote`/`zygote64`, this app, App Control priority apps or configured games. The launcher is excluded from the `+10` hog renice, `HogPinner` and background cpuset-narrowing measurements.
  - Everything is restored on toggle off, screen off/sleep saving and service stop. Logs only on change (`ForegroundPriority` tag). New unit tests cover clamps, launcher resolution, launcher-in-background priority, stat parsing, pid lookup and renice batch commands.
- Version 6.1.0 (versionCode 148).

### Notes
- Not tested on a phone at the time of writing; the nice values are applied through the root shell and show in the Log tab under `ForegroundPriority` only when something changes.

## [6.0.0] - 2026-12-15

### Added
- **Self-profiler** in the Log tab. It shows what the app itself costs: its own CPU share (of one core and of the whole device, from `/proc/self/stat`), the real control tick (average, last, peak, measured tick rate) and the average and last time of every tick phase in microseconds, measured with `System.nanoTime`. It also counts where the reads went (root helper vs the shared shell, with average times, helper failures and skipped background scans), so every later change can be measured before and after.
- **Calm stretch limit** setting (200-1500 ms, default 800 ms). Adaptive polling now sleeps twice the poll interval after the calm hold and grows towards this limit over 3 seconds, instead of stopping at about 350 ms.
- **Screen update rate** setting (100-2000 ms, default 500 ms = about 2 Hz). The governor, overlay and recording keep their own speed; only the screens read a conflated, low-rate feed.

### Changed
- **Reads go through the root helper.** The control loop's tick files are read by the existing root helper process in one compact request: a path list goes in, every value comes back in one line (tab and newline escaped), with no shell command, no forked `cat` and no delimiter echoes. It is a separate helper from the writers, so its calls never wait behind a write. Any refusal, timeout or reply that does not match the request falls back to the shared shell for that tick, and after three untrusted replies the helper stays off for the session.
- **Seldom-changing files are read rarely.** The governor and the min/max limits are read at most every 1.5 seconds, and only earlier (at least 0.5 seconds apart) shortly after one of them was written. Frequencies and every other live file are still read every tick.
- **The background process scan is gated.** It only runs while total CPU load is at least 30%; below that there is no contention to find, and the last measurement is kept so the orchestrator's hold does not flap. The scan resumes with a log line as soon as load rises.
- **A stretched sleep ends on the first spike.** While the loop sleeps longer than its poll interval it probes `/proc/stat` directly a few times, and load at or above 40% wakes it at once (touch, screen and config changes still do too).
- Version 6.0.0 (versionCode 147).

### Notes
- Not tested on a phone at the time of writing. The Log tab's self-profiler is the place to check the effect of these changes on a real device.

## [5.8.0] - 2026-12-15

### Added
- **Adaptive Resource Orchestration** (built into the existing Efficiency governor card, same switch, no new settings section). Each tick it names the bottleneck and acts only on that part, always inside your min/max and never on a part already cut by a thermal or power cap: CPU-bound (raises the floor of busy clusters, trims the GPU ceiling slightly), GPU-bound (raises the GPU floor, trims the CPU ceiling), excessive power (no boosts; the power limit does the cutting), heat climbing near the throttle start (trims ceilings early), background contention (see below), and CPU/GPU underused while frames drop (stops the learned downclocking). A diagnosis needs 3 ticks to start and 5 to end, the Balanced/Saver/Performance mode scales how hard it trims, and the card shows the current diagnosis while running.
- **Background detection** that measures the CPU used by the processes in Android's background cpuset groups, whatever app is in front, so it no longer needs a game or an FPS reading. Choose Off / Games only (default) / All apps, and a trigger level of 5-40% of total CPU (default 12%) with the live reading beside it. On contention it moves the background groups onto the little cores for at least 20 seconds, remembers the original masks (also across an app kill) and puts them back.
- **Pin heavy background processes** (off by default). A background process that stays above the heavy level (default 50% of one core, adjustable 20-100%) for about 6 seconds gets all its threads pinned with `taskset` to the chosen cores (default: the slowest cluster). The pin is re-applied about every 3 seconds because Android rewrites affinity when it moves a process between cpusets, and is lifted when the process calms down for about 30 seconds or leaves the background groups. Core system processes, this app, the ART compile cores setting and configured games are left alone.
- **Zswap writeback target** in the Memory tab: shows which swap device new writebacks land on (the highest-priority device with free space) and warns only when that device is ZRAM, since pages would then be decompressed and compressed again in RAM.

### Changed
- Auto-Tune trials are not influenced by the orchestrator: its floors and ceilings pause while a trial is running.
- The efficiency downclock is skipped for a part the orchestrator has found to be the bottleneck.
- The efficiency card is renamed Adaptive Resource Orchestration. The new texts are English in every language file.
- Version 5.8.0 (versionCode 146).

### Fixed
- Release build error: the ART compile cores check called `MemoryBoot.art` instead of `MemoryStore.art`.

### Notes
- Not tested on a phone at the time of writing. If Android undoes pins too often, kernel-level pinning is being considered.

## [5.7.2] - 2026-12-14

### Added
- **Zswap writeback switch** (only on kernels with the writeback patch), saved and re-applied at boot.

### Changed
- **Zswap statistics** come from the kernel's `stat_*` parameters when present; debugfs is mounted only when they are missing.
- Version 5.7.2 (versionCode 145).

## [5.7.1] - 2026-12-13

### Changed
- **Every lmkd knob on the LMK page.** Besides the partial/complete stall times and the free-swap floor, the card now sets swap_util_max, thrashing_limit, downgrade_pressure, kill_timeout_ms, the low and medium min-free levels, and the kill-heaviest-task switch. Each one is read back in the details, saved with the rest, and put back by "Restore phone values" from the original per-key values.
- **Much higher limits.** The stall sliders now span 10-10000 ms (was 10-1000), min-free levels up to 256 MB, kill timeout up to 60 s, thrashing and downgrade up to 1000. Tuned ROMs ship values like 5000 ms, which the old cap silently cut; a value lmkd refuses is still visible because the details show what actually took.
- **Details fall back to the phone's own properties.** When lmkd_native has no value for a key, the Memory tab shows the matching `ro.lmk.*` property lmkd would use instead, so the card reflects the phone as it is, not just what this app set.
- Version 5.7.1 (versionCode 144).

## [5.7.0] - 2026-12-13

### Changed
- **Memory tab split into four pages.** The ten-card list is now Usage (RAM overview and the boot switch), Swap (ZRAM, swap file, zswap and swap priority), Kernel (VM values, kswapd cores and ART compile cores) and LMK (the low-memory killer card). The switch stays at the top, so the tab opens on one short list and each card group is one tap away. Nothing changed in what the cards do or save.
- **The selected page is remembered** across tab switches and rotation, and every page keeps the same test tags as before (`mem_*`), with the new page switch tagged `mem_sub_*`.
- Version 5.7.0 (versionCode 143).

## [5.6.1] - 2026-12-13

### Added
- **Low-memory killer (lmkd) card in the Memory tab.** It shows the thresholds lmkd has right now (partial stall, complete stall, free-swap floor) and lets you set them: three sliders plus Stock / Relaxed / Aggressive presets. Applying writes the values into the `lmkd_native` device configuration, mirrors them to the `persist.device_config.*` properties, and asks lmkd to re-read them at once through the existing root helper. The values that were there before the first change are remembered, and "Restore phone values" puts them back.
- **One owner for lmkd tuning.** The new card and the Apps › App control "Relax the low-memory killer" switch now share the same tuner: applying values in the Memory tab turns that switch off (so two sets of values cannot fight), and turning the switch off no longer throws away values set in the Memory tab.
- Version 5.6.1 (versionCode 142).

## [5.5.4] - 2026-12-10

### Changed (CPU efficiency, no behaviour change; third batch)
- **Root-shell batch plan lookup.** The control loop's repeated path-list read now reuses the last plan (compared by content against its own copy of the list) instead of building a Pair key and hashing the list each tick; the existing map still serves alternate path sets.
- **Batch marker index parsing.** The index after each begin marker is read in place instead of substring/trim/toIntOrNull; anything unusual (signs, junk, overflow) falls back to the original chain. CRLF output still takes the line parser.
- **One PackageManager lookup per package** now feeds both system-app checks in App Control (cached for the process, as before).
- New test: `BatchIndexParseTest`.
- Version 5.5.4 (versionCode 138).

### Checked and left unchanged
- Preset list in the HUD: `PresetItem` is a data class, so the existing `!=` already compares content; nothing to cache.
- Metrics live buffer copy, the HUD/overlay string and topology caches, root-level collector moves, the per-tile HUD refresh, parser rewrites with no fixtures, and the conditional items (maintenance job coalescing, binder-guard helper, UsageStats incremental query) were not changed: each needs on-device profiling or UI testing to prove no regression.

## [5.5.3] - 2026-12-10

### Changed (CPU efficiency, no behaviour change; second batch)
- **Power-model predictions memoized per tick.** The same component/frequency/load prediction was recomputed for the power split and again for every smooth-limiter ladder step. Hits now return the stored result (no model work, no new objects). The memo is keyed by component, frequency, exact utilisation and scenario, is cleared at the start of every control tick, and is also discarded whenever the model changes (hardware spec, learning step, reset, load from file, backoff penalty), so nothing stale can be served.
- **Sorted frequency ladders cached.** CPU and GPU smooth-limiter ladders are sorted once per discovered list; the active min..max window is a binary-search view (no per-tick sort, filter or copy). Same contents, duplicates kept for CPU, GPU still de-duplicated.
- **Game-thread affinity batching.** When four or more threads need `taskset` in one scan, they run in chunks of up to 48 in one root-shell exchange, in the same order, with a per-thread success marker; only threads that report success are remembered as applied. A failing thread is non-fatal as before. Fewer than four use the old one-command-each path.
- **FpsDaemon foreground check** keeps the reflected getTasks methods and task-info accessors instead of re-resolving them every check (re-resolved if the returned object's class changes; fallback order unchanged).
- **History graph** builds its four normalized series once per history list instead of four map() passes on every draw.
- **Memory tab** reuses the filtered kswapd/kcompactd list.
- New tests: `FrequencyLadderTest`, `TasksetBatchTest`.
- Version 5.5.3 (versionCode 137).

## [5.5.2] - 2026-12-10

### Changed (CPU efficiency, no behaviour change)
- **Watt window without list copies.** The power-throttle path averaged the newest 2 and 3 samples via `toList().takeLast()` every tick. A new allocation-free `averageOfLast()` (same Double sum, same oldest-to-newest order) replaces it, and the full-window mean uses the same helper.
- **CPU id list cached.** The deduplicated list of all CPU ids is rebuilt only when hardware discovery replaces the policy list, not every control tick.
- **Process monitor sampling.** Removed the extra `ensureSession()` hop before each sample; `exec()` already checks the session under its own lock.
- **Game-thread wildcard patterns compiled once.** `*`/`?` mapping patterns are cached (bounded) instead of building a Regex per thread per mapping on every scan.
- **Process monitor meminfo parsing** reuses file-level Regex objects.
- New unit test `WindowMathTest` (matches `takeLast(n).average()` exactly, short/empty windows, Kotlin `ArrayDeque`).
- Version 5.5.2 (versionCode 136).

## [5.5.1] - 2026-12-10

### Changed
- **Process monitor moved to the Apps tab.** It is now the third sub-tab there (Apps / Control / Process monitor) instead of sitting under the device scoreboard, so the System tab is just the device rating, its score history and the leaderboard. Same rows, culprit sensitivity, notes and stop dialog, in a new `ProcessMonitorScreen.kt`.
- Version 5.5.1 (versionCode 135).

## [5.5.0] - 2026-12-10

### Added
- **Device ID in score posts.** A stable short identifier (`DevID`, 10 hex chars of a SHA-256 over ANDROID_ID plus the hardware line) is published with each score. It is never the raw value, and volatile facts (current CPU/GPU cap, temperature) are not part of it, so it does not change between runs.
- **One entry per device in the leaderboard.** Entries are grouped by DevID: re-uploading a score (after a ROM update, or with a different capped CPU line) replaces the old one instead of adding a second device. Posts without an ID are grouped by device + SoC + ROM.
- **Your upload timeline.** Every score post from this device is kept and shown under the rank (newest first), so earlier uploads stay visible even though only the newest one is listed.

### Fixed
- **Rank total double-counted your own score.** `compare()` always added one for "your device", even when your uploaded post was already among the entries: with a single uploaded device it showed "1 of 2". It now shows "1 of 1" when your score is listed, and the "•" marker and rank use the same DevID (with the device + ROM fallback for old posts).
- Version 5.5.0 (versionCode 134).

## [5.4.9] - 2026-12-10

### Changed
- **"Send in Telegram" instead of a share sheet.** Sending the device score now copies the ready `#cgscore` post to the clipboard and opens the score channel (t.me/coregovernorscores) directly, so there is no app to choose and no score left behind as copy-only text. The post is pasted and sent in the chat there.
- The leaderboard note explains the new flow, and a short toast confirms the post was copied.
- Version 5.4.9 (versionCode 133).

## [5.4.8] - 2026-12-10

### Changed
- **One device profile instead of scattered assumptions.** Cluster names now come from each policy's real top OPP and core count (fastest = Big/Prime, slowest = Efficiency), not from fixed 2100/2050 MHz thresholds, so 2+2+2+2, 6-core and boot-capped SoCs are labelled correctly. The discovery log states the profile it resolved, including clusters that expose fewer than 4 OPP steps.
- **Every frequency source is merged.** `scaling_available_frequencies`, `scaling_boost_frequencies` and the cpuinfo hardware min/max are combined into one ladder. A kernel that only publishes min/max (or starts with a boot-limited scaling_max) no longer collapses to a two-step ladder, and entries above the hardware maximum are dropped.
- **Capability model.** Discovery probes what the kernel actually exposes (kernel thermal engine, EAS/schedutil, uclamp, cgroup v2, GED, gpufreqv2, KGSL, DDR devfreq, cpuset, lmkd) in one call and keeps it in `HardwareSpec.capabilities`. DDR discovery is skipped when there is no devfreq, and a non-MediaTek GPU is read through KGSL devfreq (monitoring only, since there is no fix-opp node).
- **Battery and thermal nodes are found on more devices.** `Battery`, `bms`, `mtk-gauge`, `battery_psy`, `max170xx_battery` and `fuel_gauge` are all probed for current/voltage/status/capacity/cycles (the status node used to be hardcoded to lowercase `battery`).
- **Sensor freshness.** Each temperature node is now integrated once per real update. MTK zones refresh every 1-5 s while the loop ticks every 200-400 ms, so the old loop fed one measurement into the EMA, the peak latch and the arbiter many times: thermal cuts overshot on the way up and lingered on the way down. The gate learns each node's own cadence, keeps its scale resolved from its values (a zone that read 0 at discovery no longer locks divisor 1), and a component node that stops changing for 12 s is treated as unknown.
- **Cutoff dwell + stale-sample rules.** The hard CPU/GPU cutoff has a dwell timer (1.5 s) so one hot sample does not slam the floor, a stale *hot* sample still trips it (safety), and a stale *cool* sample can no longer release it. The cap smoothing also no longer re-integrates an unchanged sample.
- **Capacity-based frequency selection.** Load is placed in capacity (frequency) space and snapped to the nearest real OPP instead of onto the OPP's index. On a bottom-heavy ladder the old index mapping landed one or two steps too high. The same applies to GPU OPP positions.
- **Comparable component heat.** CPU and GPU heat are now normalised over one shared temperature span. Before, each was normalised over its own cutoff, so the same temperature read hotter on the part with the lower cutoff and won the heat zone (and the hardest cut) for no physical reason.
- **Cluster load when one core is pinned.** With average mode selected, the busiest core is still used when it is 25 points or more above the cluster average: every core in a policy runs at the same frequency, so a concentrated load must be served, while a balanced cluster keeps the average.
- **Battery capacity units are resolved, not assumed.** mAh, uAh and nAh gauges all resolve to a phone-sized mAh value; the old fixed `> 50 000` split misread nAh gauges.
- **Time-corrected smoothing.** A sample that spans several control ticks (a slow kernel sensor) is smoothed with `1-(1-alpha)^ticks`, so the filter keeps its wall-time constant instead of slowing down to the sensor's cadence. Applied to the system thermal curve and to each part in the arbiter.
- **Learned frequency floor.** When the kernel keeps raising `scaling_min_freq` above what was written, the floor is learned after repeated consistent refusals and requests below it are raised. It is cleared when a lower value is accepted again, and expires after 30 s without re-confirmation so a temporary clamp is retried.
- Version 5.4.8 (versionCode 132).

## [5.4.5] - 2026-12-09

### Changed
- **Monitor and Metrics are one tab.** The Monitor tab's switch is now Live / Metrics / Presets / HUD. The Metrics page is the same screen as before (live graphs, saved sessions, session detail and comparison, with Back going out of a session first). The Metrics tab is gone from the bottom bar; links that pointed to it (Auto-tune "open session") land on the Monitor tab's Metrics page.
- **Apps and Control are one tab.** The Apps tab's switch is now Apps / Control. The per-game Auto-tune page still opens full screen from Apps.
- **Tuning has a home page.** Instead of one long list behind ten small chips (and an "All" list of everything), Tuning opens on a list of nine tiles with a one-line description each and an On/Off badge where it applies: Speed ranges, Response & startup, Heat limits, Power limit, Screen-off saving, Overlay, Game boosts & extras, Game threads, Presets & hardware. A tile opens only that group, with a back arrow (the system Back button works too).
- Afterburn and Stutter hunter moved from the Power group to Game boosts & extras with Sensor pinning. No setting was removed or renamed, and all saved values are unchanged.
- Version 5.4.5 (versionCode 129).

## [5.4.3] - 2026-12-09

### Changed
- **ART compile cores is now a process monitor only.** No system properties are set any more (`dalvik.vm.*dex2oat-cpu-set`, thread counts, backup/restore of originals), and nothing is applied at boot, so there is nothing to set again after a reboot. While "Keep watching" is on, the service looks for `dex2oat` / `odrefresh` processes and moves each one (all threads, `taskset -ap`) onto the cores you selected. Checks: every 2 s while a compile runs, every 5 s with the screen on, every 15 s with the screen off. Apply also moves a compile that is running right now; Reset forgets the choice and frees running compiles.
- Removed: Max compile threads slider, property read/reset, ART part of apply-on-boot.
- The kswapd keeper now runs its script in a subshell so an `exit` in it can never close the shared root shell.
- Version 5.4.3 (versionCode 128).

## [5.4.2] - 2026-12-09

### Added
- **ART compile cores (Memory tab).** New card to limit which cores ART's compile workers (`dex2oat`, also `odrefresh`) may use, so installs, updates and the nightly background optimisation stop hogging the big cores. Same per-core chips and All / Little / Big quick choices as the kswapd card. It sets the system's own compile properties (`dalvik.vm.dex2oat-cpu-set`, `boot-`, `image-` and `background-dex2oat-cpu-set`), which the system reads each time it starts a compile, and also moves any compile that is already running (all of its threads) with `taskset -ap`.
- **Max compile threads** slider (Auto, 1-8): `dalvik.vm.dex2oat-threads` and `background-dex2oat-threads`.
- **Keep applying:** the properties reset at reboot, so the service sets them again at start (even with the screen off) and refreshes the running-compile pin once a minute while the screen is on; apply-on-boot also includes them. The card shows the current core set and any compile running right now.
- **Reset** restores the exact property values the phone had before the first change and lets running compiles use every core.

### Changed
- Boot apply now runs the ART and kswapd pins in their own subshells, so one failing never stops the other or the swap setup.
- Version 5.4.2 (versionCode 127).

## [5.4.1] - 2026-12-09

### Added
- **Throttle relief for the kswapd cluster ("leverage").** New slider in the Memory tab's kswapd card (0-80%, default 50%, steps of 5). The CPU cluster(s) that hold the pinned cores now lose less speed under every throttle source: the thermal cap, the power-limit cap and the smooth power limiter all take the relieved values for that cluster, so memory reclaim stays responsive. At 50%, a cluster the others cut to 50% speed is cut to 75% instead; at 80%, a cap of 20% becomes 84%. A cap of 100% is untouched and relief can never make a cap tighter. The emergency thermal cutoff and the safety floor are not changed.
- The relief only counts while the pin is really kept (Keep it pinned or apply-on-boot is on), and resetting to all cores switches it off. A Log line ("kswapd relief on ...") shows the caps before and after, at most once every 30 s.

### Changed
- Version 5.4.1 (versionCode 126).

## [5.4.0] - 2026-12-09

### Added
- **Choose which CPU cores kswapd runs on (Memory tab).** New "Memory daemon cores (kswapd)" card: pick any combination of cores with one chip per core (with its max GHz), or use the quick choices All / Little / Big (groups are built from each core's max frequency, so it adapts to the phone). The card shows where kswapd0 and kcompactd0 are allowed to run right now (read from `/proc/<pid>/status`). Pinning uses `taskset -p <hex mask> <pid>` on every `kswapd*` thread found by name, so it never touches the wrong process (the earlier manual `taskset -p 3f 2` hit `kthreadd` because `pidof kswapd0` printed nothing).
- **Also move kcompactd** (memory compaction) with the same choice, on by default.
- **Keep it pinned.** The kernel resets kswapd to all cores whenever a CPU comes back online, so the service re-applies the saved choice every minute while the screen is on (first run 20 s after the service starts). Failures are logged once.
- **Boot.** When the Memory tab's apply-on-boot switch is on, the saved core choice is applied with the rest of the saved memory setup, last, so a failed pin can never stop the swap setup.
- "Reset to all cores" restores the default and forgets the saved pin.

### Changed
- Version 5.4.0 (versionCode 125).

## [5.3.10] - 2026-12-06

### Fixed
- **The overlay could still fire a redraw per update even when nothing on screen changed.** After 5.3.9 the battery path was clean, but the pill's `setDisplayData()` invalidated unconditionally, and the update path kept re-applying whenever the displayed snapshot reported a change. The pill now fires `invalidate()` only when the frame really changed (window structure or values), the same "only touch what changed" behaviour Scene's text-update timer has. The redraw is one plain pass (no layer), so a real redraw costs little and redundant ones are gone.

### Changed
- Version 5.3.10 (versionCode 124).

## [5.3.9] - 2026-12-06

### Fixed
- **The once-per-update hitch was a root shell command, not the overlay drawing.** The overlay's live-watts reader read the battery current and voltage from `/sys/class/power_supply`, which Android does not let apps read at all (SELinux denies the whole directory; verified on this device). After three failed reads it fell back to a root shell, and because that fallback lived in a loop whose period is `max(120 ms, Overlay update interval)`, the app ran one `su` shell command **once per overlay update** — which is why a longer interval only made the stutter less frequent. The current now comes from `BatteryManager` (`BATTERY_PROPERTY_CURRENT_NOW`, a framework call: no root, no process, no file I/O) and the voltage from the sticky `ACTION_BATTERY_CHANGED` broadcast. Same idea as Scene, which reads battery through `BatteryManager` too. If the HAL does not report a current, the overlay simply keeps the control loop's value instead of paying for a shell.
- **The pill no longer builds an offscreen layer on every redraw.** The opacity setting was applied with `canvas.saveLayerAlpha`, and before 5.3.7 with `View.setAlpha`; both make the renderer allocate and composite an offscreen buffer each time the pill redraws. The opacity now only fades the pill's background paint, so a redraw is one plain pass — again the same thing Scene does with a translucent shape drawable. Text stays fully opaque, which also reads better at low opacity.

### Changed
- A battery read that takes 8 ms or more is logged once ("Watts: Battery read Nms", at most 20 lines), so a read that is slow enough to cost a frame is visible in the Log screen.
- Version 5.3.9 (versionCode 123).

## [5.3.8] - 2026-12-06

### Fixed
- **One hitch remained, exactly once per overlay update, after 5.3.7.** The stutter was not the drawing, it was the window changing size. The pill is a `WRAP_CONTENT` window, so any change in its measured size makes the window manager reallocate that window's surface (a real window transaction), which costs a frame. In the **Detailed** style the width was measured from the *live* rows ("DDR 0 MHz", "100% 2000M", "FPS 120.0", "43ms ±7"), so it changed whenever a value gained or lost a digit — on many updates. The measured width now comes from fixed worst-case rows only; live numbers are drawn inside those cells and never feed the size, so the pill keeps one size for the whole session.
- **The DDR row no longer forces a relayout.** `setDisplayData()` treated a DDR reading of 0 as a structure change, and that reading flickers to 0 often enough to fire `requestLayout()` + `updateViewLayout()` (a window transaction) on many updates. The DDR row has a fixed width now, so it is no longer a structure change.

### Added
- A log line **"Pill resized WxH -> WxH"** whenever the overlay window really changes size, capped at 40 lines. If the hitch remains and this line never appears, the remaining cost is the redraw itself, not the window geometry.
- Version 5.3.8 (versionCode 122).

## [5.3.7] - 2026-12-06

### Fixed
- **The overlay still cost frame rate in a 120 FPS game after 5.3.6.** Stretching the update interval reduced and delayed the hitching but did not remove it. Two costs were left: SurfaceFlinger's TimeStats recording was switched on and left on for as long as the FPS helper ran (it costs every composed frame, not just the periodic dump), and the overlay window itself was kept translucent at the window level by the opacity setting.

### Changed
- **Light FPS measurement no longer uses TimeStats at all.** It measures the game's own layer with `--latency` every 2 s instead of the whole-screen TimeStats dump, and the helper turns TimeStats off when it starts in light or callback mode (that also clears it for devices upgrading from an older build, where it stays on until SurfaceFlinger restarts). Only the full mode still enables it.
- The engine no longer falls back to a TimeStats dump while the helper warms up in light mode, and turns TimeStats off if a lighter mode is selected.
- **The task-FPS helper asks ActivityTaskManager for the top task every 1200 ms instead of every 450 ms** once a task is registered (450 ms is kept while unregistered). Repeated FPS callback lines are limited to 4 per second.
- A light-mode layer scan re-lists layers every 30 s instead of every 4 s while a working layer is found.
- **Overlay opacity is drawn inside the pill instead of with `View.setAlpha` on the window**, so the window stays at alpha 1 and is no longer flagged translucent as a whole. It looks the same.
- Version 5.3.7 (versionCode 121).

## [5.3.6] - 2026-12-06

### Fixed
- **The overlay cost about half the frame rate in a 120 FPS game (about 50 FPS with it on, 90-100 with it off).** The overlay redrew every 150 ms (a new frame handed to the display on top of the game each time) and its live-watts reader read the battery current and voltage files every 120 ms (about 8 fuel-gauge reads a second, each also waking the telemetry collectors). Both now follow one setting, **Overlay update interval** (Tuning tab, overlay section), 100 ms to 2000 ms, default 1000 ms.

### Changed
- New setting `overlayRefreshMs` (default 1000, saved in ConfigStorage, older saved configs get 1000). The live-watts reader waits at least the longer of its old 120 ms and this interval between reads.
- Version 5.3.6 (versionCode 120).

## [5.3.5] - 2026-12-06

### Fixed
- **Periodic frame hitch while throttling (about 1 s of hitching, 1 s smooth).** The service notification shows live watts, temperature, clock targets and the throttle cap percentages, and was reposted up to once every 0.9 s. Every repost makes system_server and SystemUI rebuild the notification, which can hitch a game on throttled clocks. The notification is now reposted at most once every 10 s; a change of run state, mode or the unlock button is still posted at once.
- 5.3.4's FPS measuring changes did not remove the hitch (it still happened in task-callback-only mode), so they stay as options but the SurfaceFlinger polling was not the cause.

### Changed
- Version 5.3.5 (versionCode 119).

## [5.3.4] - 2026-12-06

### Fixed
- **Periodic frame hitch (about 1 s of hitching, 1 s smooth) while the overlay was on.** The overlay turns on the FPS measuring, and its root helper ran `dumpsys SurfaceFlinger` (per-layer `--latency` and `--timestats -dump`) about twice every 450 ms plus a layer scan every 1.2-4 s. Each dump can stall SurfaceFlinger for longer than one frame, and the FPS counter averages it away. Confirmed by switching the overlay off: the hitch was gone.

### Changed
- **Light FPS measurement (new switch, on by default)**: the helper no longer scans layers or dumps per-layer latency; it reads the whole-screen composition rate once every 2 s. The task-FPS callback is unchanged.
- **FPS from task callback only (new switch, off by default)**: no SurfaceFlinger requests at all. Some games (those drawing into a SurfaceView) may then show no FPS.
- Both off = exactly the previous measuring. Changing a switch restarts the helper at once.
- Composition samples are accepted for up to 3.5 s (was 2 s) because light mode samples every 2 s.
- Version 5.3.4 (versionCode 118).

## [5.3.3] - 2026-12-05

### Changed
- **Real CPU/GPU power split (new switch "Power-aware CPU/GPU split", on by default)**: the split used to be a proxy (load x (freq/maxFreq)^2, GPU weighted x1.3). It now comes from the power model's own estimate for every CPU cluster and the GPU at the current frequency and load. Each part's share of the sum replaces the proxy share and the fixed 1.3x GPU weight, and drives the CPU/GPU cap split and the per-cluster cut factors. A part whose model confidence is below the smooth-limit minimum keeps the old proxy (converted to watts with the trusted parts); with no trusted part at all the old proxy is used for everything.
- **Estimates scaled to the measured draw**: the per-part estimates are scaled so they add up to the measured discharge watts minus a rest-of-phone allowance (screen, radios). The allowance is learned slowly (about a minute) from measured minus the model sum while the screen is on and every part is trusted, and is kept between 0.3 and 2.5 W (1.0 W before anything is learned). The scale is kept between 0.4x and 2.5x, so a model that reads high or low is corrected without one bad reading throwing the split off.
- **The watt budget is shared between the parts** in the same proportion, so together they are held to your limit (before, each part's smooth-limit budget came from its own cap percentage and nothing checked that the parts added up to the limit). The budget is the limit minus the rest allowance (never below a quarter of the limit) and goes to `SmoothPowerLimiter.planBudget` as each part's power allowance. Thermal is still a frequency ceiling, the agreement step with `ThermalArbiter.merge`, the energy bank, the trim and the instant tightening are unchanged. The watt budget needs Budget-aware smooth limit and Component-aware power limit; without the budget-aware limiter the real shares still drive the cap split.
- The SmoothLimit log line now shows the real split (`split CPU x.xxW GPU x.xxW rest x.xxW`), the PowerSplit log line shows CPU and GPU watts, and the Tuning tab's "Smooth limit budget" card shows the live split (or says the model is not confident enough yet).
- Off = exactly the previous behaviour (proxy shares, per-part cap percentages as the budget).
- Version 5.3.3 (versionCode 117).

### Added
- `PowerSplit` (pure, no Android dependencies, nothing allocated after construction) with unit tests (`PowerSplitTest`).
- `SmoothPowerLimiter.planBudget` takes an optional per-part power allowance in mW (`powerAllowMw`; default -1 = the previous power side).
- New setting `powerAwareSplit` (PowerThrottleConfig, saved in ConfigStorage, default on; older saved configs get it on).

## [5.3.2] - 2026-12-05

### Changed
- **Budget-aware smooth limit** (new switch, on by default, needs Smooth power limit): the planner now works from the thermal and power limits together. Thermal keeps its frequency meaning (a 30% thermal cut is a 30% frequency cut; before, the smooth limiter read it as a 30% power cut, which is a much smaller frequency cut), power keeps its watt budget, and both are combined with the same agreement step as the plain caps.
- **Energy bank**: while the measured draw is under the limit the unused watts are saved (up to about one second's worth). While something is saved, a part may run up to the chosen share above its budget (default +25%, setting 0-50%), in proportion to how full the bank is. Running over spends the bank, so the average stays at the limit and the overshoot is bounded.
- **Faster feedback**: when the bank is empty and the draw is still over the limit, the plan is tightened at once (up to 20%) instead of waiting for the slow once-a-second trim.
- The smooth-limit log line now also shows the bank level.
- Version 5.3.2 (versionCode 116).

## [5.3.1] - 2026-12-05

### Changed
- **Thermal and power now agree (new "Agreement" step)**: the two limits used to be joined by "lowest cap wins", so the weaker one was thrown away. The stronger cut now sets the base and the weaker one adds a share of itself (default 40%, fades out near the safety floor). Switch it off, or set the share to 0, to get the old behaviour.
- **Power listens to thermal**: while the thermal cap is the tighter limiter, the power cap no longer climbs back to 100% (the low draw was thermal's doing). It lifts at a quarter speed instead, so when thermal lets go the power limit is still in place and holds instead of overshooting. The power cap also steps down harder when the phone is already warm.
- **Thermal knows which part is hot**: CPU, GPU and system heat are judged separately. The hot part is cut hardest and the neighbour gets 40% of that cut. The Tuning tab shows "CPU / GPU / whole system is the hot part" live.

### Added
- **Adjustable CPU and GPU safety cutoff** (70-95 C, default 90 C). At or above it the part is forced to the safety floor at once, and released 5 C below. It also blocks Afterburn and works even when temperature throttling is off.
- "CPU/GPU cut starts at" setting (default 70 C): die temperature where the per-part cut begins.
- Version 5.3.1 (versionCode 115).

## [5.3.0] - 2026-12-03

### Fixed
- **Battery time left ignored the voltage curve**: the energy left was `capacity Wh x percent`. A percent near the bottom holds less energy than one near the top (the cell's voltage is lower), so the estimate was too long at low charge (about 6% at 20%, 8% at 10%). The energy left now follows the cell's voltage curve.
- **Battery time left ignored the heavier load of a game**: the capacity is learned mostly at light load, then divided by the present watts. At a heavier load more energy is lost inside the cell (current x internal resistance), so the time left was a few percent too long in games. The learned internal resistance now corrects for it (no change until the resistance is known).
- **Power in "AUTO" unit mode**: when the kernel reports voltage in microvolts, the current is now read as microamps even for a small current. A 20 mA draw was read as 20 A.

### Changed
- Includes 5.2.9 (Game Thread Controller off the control tick). Version 5.3.0 (versionCode 114).

## [5.2.9] - 2026-12-03

### Fixed
- **"Control tick stuck for 3-8 s" in games (found with the 5.2.8 step log: `Slow tick step 'thread controller' took 3-7 s`)**: the Game Thread Controller's thread scan and its per-thread `taskset` commands ran inside the control tick, so a busy game stalled every clock update, power cap and reading until they finished. They now run on their own job, one at a time, and the tick only starts it. Thread affinity is applied as before, just without holding up the loop.

### Changed
- Version 5.2.9 (versionCode 113).

## [5.2.8] - 2026-12-03

### Changed
- **Diagnostics for "Control tick stuck"**: the 5.2.7 log showed the stall is not the root read, the foreground check or the battery reads, but somewhere in the compute part of the tick. The tick is now split into named steps (power and temperature, smooth limit gate, smart profiles, cpu clocks, gpu clocks, ram pin, telemetry, thread controller). The watchdog names the step, and any step that takes 800 ms or more logs `Slow tick step '<name>' took Nms`. The watchdog also restarts the root shells when the stuck step is a cpu, gpu or ram write.
- Version 5.2.8 (versionCode 112).

## [5.2.7] - 2026-12-02

### Fixed
- **"Control tick stuck for 3-8 s" repeating every few seconds with the screen on**: the battery status reads (`BatteryManager` and the battery broadcast) are binder calls into the system. They ran inside every control tick, so a slow system server (apps frozen, calls waiting on them) stalled the whole tick, and the watchdog could not free it because no root command was involved. They now run on their own job once a second and the tick only reads the cached values. The Log tab says `Battery status read took Nms` when the system is slow to answer.

### Changed
- The watchdog now names the step the tick is stuck in (`root read`, `foreground` or `compute`) and how long it has been there. It only restarts the root shells when the tick is really waiting on a root command; in any other step it leaves them alone, so the shells are no longer killed for nothing every few seconds.
- Version 5.2.7 (versionCode 111).

## [5.2.6] - 2026-12-01

### Fixed
- **Blood Strike (any priority app) still lost from the background with a correct kill rank**: lmkd kills from its own list and ignores `/proc`, so 5.2.5 now still tells lmkd the rank while it forces `/proc` (the card still reads `forced through /proc`).
- **Memory pushed to ZRAM while a game is frozen** (Thanos suddenly shows ~30 MB for an app that is alive): the LSPosed keep-alive hook now also skips the system's memory compaction (`CachedAppOptimizer.compactApp*`) for the listed apps. Re-tick the module in LSPosed (System Framework) and reboot once; the status line shows `nocompact=N`.

### Added
- The Log tab now says why a priority app lost its process (the system's exit record: reason and description), and warns when its resident memory collapses while it is still alive, with how much sits in swap/ZRAM.

### Changed
- Version 5.2.6 (versionCode 110).

## [5.2.5] - 2026-12-01

### Changed
- **Kill ranks are always forced through /proc**: new switch **Always force kill ranks through /proc** in App Control, on by default. The root helper writes each Preferred/Favorite app's kill rank straight into `/proc/<pid>/oom_score_adj`, re-checks it every second (every 250 ms right after an app switch) and writes it again when the system takes it back. lmkd is no longer sent registration packets while it is on, so the app card reads `forced through /proc`. Turn it off to go back to registering with lmkd.
- Version 5.2.5 (versionCode 109).

## [5.2.4] - 2026-12-01

### Fixed
- **Frozen apps no longer make the system wait for them (battery % stuck until you open WhatsApp)**: freezing now works the way Android's own freezer does. Before a process is frozen, its binder side is frozen first through a tiny root helper (`cgbinder`, bundled in the app, source in `tools/cgbinder`). While an app is binder-frozen, the kernel refuses new synchronous calls into it at once, so System UI and system_server get an error back instead of hanging, and the battery % keeps moving. If a call into the app is still in flight (busy), that app is skipped and retried on the next pass. Thawing does the process first and the binder second. If the helper cannot start or the kernel has no binder freeze, apps are frozen the plain way as before and the 5.2.3 binder guard stays on as the safety net. The Log tab says `Binder freeze works`, `not supported` or `busy` so you can see which case your phone is in.

### Changed
- Version 5.2.4 (versionCode 108).

## [5.2.3] - 2026-12-01

### Fixed
- **Battery % in the status bar still froze with a frozen app (WhatsApp, WhatsApp Business) and jumped to the right value when that app was opened**: the cause was not System UI being frozen. A frozen app can still be called by the system, and those calls wait for an answer, so System UI (or system_server) hangs inside the call until the app runs again. Opening the app thawed it and the waiting call returned at once. A new **binder guard** reads the kernel's list of waiting binder calls every second while the screen is on (every 15 s while it is off). When a call is waiting on a frozen app, that app is thawed immediately and kept thawed for 20 s, then 2 min, then 15 min if it happens again. One-way calls are ignored because they block nobody. Logged as `Binder guard` in the Log tab; if the kernel log cannot be read on the device, one warning says so.

### Changed
- Version 5.2.3 (versionCode 107).

## [5.2.2] - 2026-12-01

### Fixed
- **Battery % in the status bar froze with "Also freeze while the screen is on"**: apps frozen while the screen was off stayed frozen into the wake-up, including system parts the status bar calls into. System image apps that were never updated (Settings, Clock, Camera and the like) are now never frozen with the screen on, they are thawed at once when the screen turns on, and a pass that started before the wake-up can no longer freeze them again. Updated system apps (YouTube, Chrome) and your own apps are still frozen as before.

### Changed
- Version 5.2.2 (versionCode 106).

## [5.1.4] - 2026-12-01

### Fixed
- **Flagship HUD opening glitch, third attempt**: the HUD window now opens fully transparent with the system window animation switched off, and is made visible only when the HUD has finished laying out (then the HUD fades in). This covers a glitch that comes from the system window animation or compositing instead of from the HUD's own layout.

### Changed
- Version 5.1.4 (versionCode 101).

## [5.1.3] - 2026-11-30

### Fixed
- **Flagship HUD opening glitch (oversized layered bars, empty dark panel) still showed in 5.1.1**: the HUD was revealed after a fixed 3 frames, but the layout can change again after that. It now hides again on every size change and fades in only after its size and main children have stayed the same for 4 frames in a row (with a 0.9 s safety limit).

### Changed
- Version 5.1.3 (versionCode 100).

## [5.1.2] - 2026-11-30

### Fixed
- **Wake-up stall (overlay gone, Monitor and frequency values frozen)**: a control tick that hangs on a root command is now detected after 3 s by a watchdog, which kills the stuck root shells so the loop continues. Logged as `Watchdog` in the Log tab.

### Changed
- Version 5.1.2 (versionCode 99).

## [5.1.1] - 2026-11-30

### Fixed
- **Flagship HUD first-frame glitch**: opening the HUD briefly showed oversized layered bars and an empty dark panel before everything settled into place. The HUD now stays invisible until its first real layout is finished, then fades in.
- **Screen-off stall (frozen apps would not thaw, parts of the system froze)**: thawing used to wait behind the App Control pass and the shared root shell, which have no time limit. If a frozen app held up a system service, the pass stalled, the thaw never ran, and the stall never ended. Now:
  - Apps thaw immediately on screen on, on app open, and on stop, through their own short-lived root process with a time limit (no waiting behind a stuck pass or the shared shell).
  - A watchdog runs only while something is frozen. If a pass is stuck for 12 s or the system stops answering a small check for 4 s, it thaws everything, frees the stuck root shell, pauses freezing for 10 min, and logs the names of the apps that were frozen at that moment.
  - Frozen apps are now recorded before the freeze command runs, so a thaw can always find them.

## [5.1.0] - 2026-11-30

### Added (Game-mode extras)
- **Notification suppression while gaming** (HUD page > Game-mode extras): choose **Off**, **Do Not Disturb** (uses `NotificationManager.setInterruptionFilter`, with a permission status indicator and button for Notification Policy Access), or **Block heads-up only** (root `settings put global heads_up_notifications_enabled 0`). Your exact previous filter or heads-up setting is saved persistently and restored on game exit, screen off, governor stop, crash recovery, or reboot.
- **Brightness lock** (HUD page > Game-mode extras): optionally switch to manual brightness on configured game start and hold either a slider percentage (`5–100%`) or the active brightness level (`Keep current brightness level`), preventing auto-brightness changes during play. Uses `WRITE_SETTINGS` (with status & settings button) or root `settings put system` fallback, and restores the exact original brightness and auto-brightness mode on exit, screen off, governor stop, crash recovery, or reboot.
- **One-shot RAM clean on game start** (HUD page > Game-mode extras, off by default): runs at most once per game launch using root (`am kill`, with optional `drop_caches`) to clear cached background apps while protecting the game, CoreGovernor, the foreground app, music/media players, App Control Preferred/Favorite/protected apps, and system-critical processes. Logs and toasts how many MB were freed.

### Added (Overlay extras — all off by default in Tuning > Overlay)
- **Game server ping (`Show game server ping`)**: tracks the foreground configured game's busiest active TCP/UDP remote socket using root (`ss -tine`/`ss -uine` or `/proc/net/{tcp,tcp6,udp,udp6}` + `nf_conntrack`) and reads kernel TCP `rtt` from `ss -ti` with an ICMP/TCP round-trip fallback. Runs on a single background coroutine at most every 3 seconds only while a configured game is in the foreground and an overlay/HUD consumer is visible; renders colour-coded latency (`<60 ms` green, `<120 ms` amber, `≥120 ms` red) with jitter (`±ms`), or `-- ms` when no active socket is found.
- **RAM usage (`Show RAM usage`)**: reads `/proc/meminfo` asynchronously on the overlay tick when enabled and shows used % (and used/total GB in Detailed view).
- **Battery percentage (`Show battery percentage`)**: reuses live telemetry to show battery % and a charging indicator across Compact, Expanded, and Detailed styles.
- **FPS sparkline (`Show FPS sparkline`)**: 60-sample ring buffer drawn with a single reused `Path`/`Paint` (zero per-frame allocations) and a `1%L` marker.

### Added (Flagship Game HUD)
- **Selectable HUD theme (`Flagship` on by default, `Classic` available)** in Home > HUD > In-game quick panel.
- **Flagship tactical HUD overlay**: translucent dark backdrop with two slanted chevron CPU/GPU load segment bars, italic digital GHz/MHz readouts above golden elliptical rings, gold-outlined hexagon preset and governor-mode selectors, draggable bottom brightness and media-volume wedge sliders, an adaptive 2-column (landscape) / 3-column (portrait) control tile grid (Mode, Afterburn, Refresh Rate, Alerts/DND/No Pop-up, Bright Lock, Clean RAM, Ping HUD, Stats HUD, Crosshair, Filter, Colour, Touch Fix), a collapsible left quick-tweaks drawer, top shortcuts (`Home`, `Edit HUD`, `Tuning`) + battery/remaining-time chip, and a bottom CoreGovernor status strip showing clock, battery %, live network speed, and active ping.

### Changed
- Version 5.1.0 (versionCode 97).

## [5.0.4] - 2026-11-30

### Fixed
- Overlay could vanish and come back on its own: when the system refused to add the overlay window, the failure was swallowed and nothing retried. It is now logged (Log tab, tag Overlay) and retried automatically at 0.5 s, 1 s, 2 s, 4 s, then every 5 s until it shows again.

### Changed
- Version 5.0.4 (versionCode 96).

## [5.0.3] - 2026-11-30

R8 release build. No behaviour changes.

### Changed (smaller APK, less memory, faster start)
- **The release build now runs R8** (code shrinking and optimization) **and resource shrinking.** Before, nothing was removed: the whole Material icon library (thousands of icons, about 57 used) and every unused library class went into the APK and were loaded as dex code. Now only what the app can reach is kept, and the remaining code is optimized.
- **Renaming is off on purpose (`-dontobfuscate`).** Settings, history and session files store enum names, and the app looks classes up by name, so every name stays exactly as before. Your saved settings and data are read the same way as in 5.0.2.
- **The three root helpers are kept explicitly** (fast writer, LMKD helper, FPS helper). They are started by class name from a root shell, so nothing in the app calls them and R8 would have removed them. A new unit test (`HelperEntryPointsTest`) checks the keep rules, the class names and the static `main` methods stay in step.
- **Safety switch:** add `noR8=true` to `gradle.properties` (or build with `-PnoR8=true`) to build without R8 and resource shrinking, exactly like 5.0.2.
- Version 5.0.3 (versionCode 95).

## [5.0.2] - 2026-11-30

Efficiency release. No behaviour changes; the same readings, the same decisions, less work per tick.

### Changed (less CPU and memory)
- **The control tick's file list is built once.** The list of about two dozen sysfs files (four per CPU policy, GPU, GED, temperatures, battery) was rebuilt on every tick. It is now kept and rebuilt only when the hardware, a picked sensor, the GED lock, the overlay detail switch or the 10-minute slow battery read changes.
- **`/proc/stat` is no longer read in full.** Only the per-CPU lines are used, so the root read now stops at the first line that is not a CPU line and the long interrupt lines are never read, sent or scanned.
- **Fewer app-switch checks.** The usage-stats query (a system call) ran on every control tick. It now runs at most once every 250 ms and reuses the last answer in between, so an app switch is still seen within 250 ms.
- **The live-watts sampler sleeps while the overlay is off.** It used to wake 2.5 times a second doing nothing; it now waits until the overlay is switched on (checked at least every 5 s).

### Fixed (Preferred and Favorite apps never froze)
- **A Preferred or Favorite app set to Freeze is now really frozen in the background.** The 5.0.1 Freeze option for priority apps never took effect: the App Control pass skips every "protected" package before it decides what to freeze, and the protected list included all Preferred and Favorite apps (added in 4.6.0 so the Stutter Hunter would not stop them). The freeze check now skips only what is protected by what it is (this app, the launcher, the keyboard, the default dialer) and the never-freeze-while-the-screen-is-on system list. The Stutter Hunter, Charge Guard and the memory guard still protect priority apps as before. The kill rank, Doze whitelist and background rights of priority apps are unchanged.

### Removed
- Unused 1024x1024 JPG launcher image (516 KB), its unused `ic_launcher_foreground.xml`, and a stray `kotlin-0.0.1.tar.gz` that was sitting in the source folder. The app icon is unchanged (it uses the phoenix drawables).
- Version 5.0.2 (versionCode 94).

## [5.0.1] - 2026-11-30

### Added
- **Freeze for Preferred and Favorite apps.** On the App Control tab a Preferred or Favorite app can now be set to **Freeze** (or Keep). It keeps everything priority gives it (Doze whitelist, background rights, low kill rank, never stopped or held by the memory guard) and is also frozen in the background with no CPU, with the same wake-up thaw slots as any frozen app. System-critical and protected packages are still never frozen. **Stop** is not offered for priority apps; a priority app that had Stop saved becomes Keep.
- Note: a priority app that was set to Freeze before it was promoted kept that hidden setting, and now starts freezing. Check Favorites you did not mean to freeze.

### Fixed (System UI battery % freezing)
- **Waking the screen no longer waits behind a running App Control pass.** The thaw queued at screen-on had to wait for the whole pass (process scan, alarm dump, and about six root commands per priority app every 10 minutes), which could take seconds. A frozen app that System UI, the lock screen or the launcher calls into then stalled them, and the battery % stopped updating until the thaw ran. A pass now notices the screen came on and stops at its next step, so the thaw goes first.
- **Nothing is frozen or stopped on the way into a wake.** The pass re-checks the screen just before it freezes or stops anything, so a freeze decided while the screen was off cannot land after you have woken the phone.
- **Longer never-freeze list while the screen is on:** Google app (At a Glance), Android System Intelligence, Device Health Services, Google/Android WebView, launchers, Wellbeing, file picker, package installer, carrier config and setup wizard, next to the System UI, Settings, Play services and OEM packages already on it.
- **Log lines** `Froze <app>` and `Thawed <app>` (only when the state changes), so the next time it happens the log shows what was frozen at that moment.

### Changed (less CPU)
- **Root reads reuse their command.** The control loop reads about two dozen sysfs files per tick; the command text for that read (quoting, markers, a random id) was rebuilt on every tick. It is now built once per set of files and reused.
- **Cheaper root command markers.** Each root command used a freshly generated random id; it now uses one random id per shell plus a counter.
- **Faster reading of the batched result.** The result of the per-tick root read is now split in one pass instead of building a list of lines and a second buffer for every file. A unit test checks it gives exactly the same result as the old parser.
- **The fast switcher sleeps between flips.** With the smooth power limit on, it woke every 20 ms to ask its scheduler whether to flip. The scheduler's error term grows in a straight line between calls, so the exact time of the next possible flip is known; the switcher now sleeps until then (at most 100 ms, in whole 20 ms steps), and wakes at once when the control loop publishes a new plan or a forced rewrite. If a new plan arrives after skipped calls, the old duty is first applied up to one tick ago, as the 20 ms loop would have done. The flips happen at the same moments as before (a unit test replays 200 random runs against the plain 20 ms loop) with far fewer wake-ups.
- Version 5.0.1 (versionCode 93).

## [5.0.0] - 2026-11-29

Final release of the 4.x line. Everything from 4.6.0 to 4.7.4 (App Control, presets page, Game HUD, in-game quick panel, root colour matrix) plus the fixes below. See RELEASE_NOTES_5.0.0.md for the full notes and the colour matrix safety rules.

### Fixed (race conditions found in a review of the HUD code)
- **HUD touch unblocker.** Quick on/off toggles of the HUD could start two root commands that ran out of order and leave Android's untrusted-touch check in the wrong state. All changes now go through one lock and always apply the latest wish.
- **Restore after stopping.** The restore of the phone's own touch setting and the colour matrix reset were started in the service's scope, which is cancelled while the service shuts down, so they could be dropped. They now run in their own scope and always finish.
- **Killed app.** A touch setting left changed by a killed app is now put back on the next start (the colour matrix already was).
- **Colour matrix queue.** A slider drag queued one root command per value, each after a delay, so the screen lagged behind your finger and old values could land last. Values are now conflated (the latest wins) and every command runs under one lock, so the final reset can no longer overlap a command still running.
- **Colour trial.** Leaving the game while a new method was on trial left the 20 s timer running and it could then switch the matrix off by itself later. The trial is now cancelled when the matrix stops being applied, and switching method restarts the trial instead of inheriting the old timer.
- **Quick panel.** Opening the panel started a new collector every time and never stopped the old ones; they are now tracked and cancelled when the panel closes or the service stops.

### Changed
- **Colour matrix defaults to Method 3** (no brightness offset), the layout that works on the tested phone and the safest one. It is still on a 20 s trial until you tap Keep.
- **First-use warning.** Turning the colour matrix on (or picking a preset or moving a slider) for the first time shows a warning dialog you must accept. A short red reminder stays on the colour card, and the in-game panel refuses colour changes until the warning was accepted once on the HUD page.
- Version 5.0.0 (versionCode 92).

## [4.7.4] - 2026-11-29

### Fixed
- **Colour matrix turned the screen pure white on the test phone.** The cause could not be read without logs, so the matrix is now safe to try:
  - A matrix method you have not confirmed yet is on a 20 s trial. If you do not tap **Keep** (on the HUD card, or at the top of the in-game panel), the colour matrix switches itself off and clears. A white or black screen therefore fixes itself.
  - Three **matrix methods** to try: 1 normal, 2 transposed (some firmware reads the numbers row by row), 3 no brightness offset. The chosen method is saved; once you tap Keep it is trusted and no longer on trial.
  - The HUD card now shows the phone's own reply to the command, so you can read it without logs.
- Emergency reset if the screen ever stays wrong: `su -c "service call SurfaceFlinger 1015 i32 0"`.

### Changed
- Version 4.7.4 (versionCode 91).

## [4.7.3] - 2026-11-29

### Changed
- **The in-game quick panel handle can be moved.** Press and drag it anywhere; when you let go it snaps to the nearest left or right edge and remembers the side and height. A plain tap still opens the panel. While you drag it turns brighter.
- The handle window now reaches the true screen edge (it was pushed inwards by the camera cut-out), is 12 dp wide, and no longer sits in the movement area by default if you move it away.
- Version 4.7.3 (versionCode 90).

### Added
- Unit tests for the snap and position maths.

## [4.7.2] - 2026-11-29

### Added
- **Display colour matrix (root).** A new card on the HUD page changes the colours of the whole display through SurfaceFlinger instead of an overlay window, so it never blocks touches and has no 40 % cap. It cannot add real resolution, but stronger contrast and colour make a game look crisper.
  - 18 colour presets: Off, Sharp, Crisp HD, Vivid, HDR pop, AMOLED punch, Competitive, Dark scenes, Night ops, Cinema, Warm, Sunset, Cool, Ice, Soft, Pastel, Black & white, High-contrast B&W.
  - Sliders: contrast (50-200 %), saturation (0-250 %), brightness (-50 to 50), warmth (cool to warm), and red, green and blue strength (50-150 %). Picking a preset fills the sliders; moving a slider switches to "custom".
  - **Only in games** (on by default), a status line that says if the phone accepted the matrix, and a reset button.
  - The matrix is cleared when the game leaves the front, the screen goes off or the service stops. If the app was killed with the matrix on, the next start clears it.
  - The in-game quick panel has a Colour tile, all colour presets, and contrast and saturation sliders.
- Unit tests for the matrix maths and the presets.

### Changed
- Version 4.7.2 (versionCode 89).

## [4.7.1] - 2026-11-29

### Fixed
- **Touches blocked in games with the colour filter on.** Android 12+ adds up the opacity of all of an app's see-through windows over the touched point and blocks the touch above 80 %. The filter (80 %) plus the crosshair (80 %), the stats overlay or a toast came to 90 % or more, so touches under them were dropped. The filter window is now 40 % and the crosshair window 50 % (together 70 %); colours are drawn brighter to match, so the strongest tint and dim are capped at about 40-50 % on screen. A new root switch **Keep touches working** also turns Android's check off (`block_untrusted_touches`) only while a HUD window shows and puts the phone's own value back afterwards.
- **Launch boost indicator could not be noticed.** The boost lasts about 1.4 s and the bolt was tiny. The indicator now stays for at least 2.5 s, the bolt is bigger, the rim thicker, and the whole pill gets a cyan wash. (The launch boost itself still only runs in normal mode, not in game mode, as before.)

### Added
- **In-game quick panel.** While a game is in front, a thin red handle sits on the screen edge (left or right). Tap it and a side sheet opens with quick switches (Crosshair, Filter, Stats overlay), filter looks, sliders (warmth, dim, crosshair size), live FPS / watts / temperature and your presets. Tap outside to close. Switch it off or move it on the HUD page.
- Unit tests for the new window opacity limits.

### Changed
- Version 4.7.1 (versionCode 88).

## [4.7.0] - 2026-11-29

### Added
- **Game HUD.** The home tab's switch is now **Live | Presets | HUD**. The HUD page has two cards, and every change applies live:
  - **Crosshair.** An always-on-top crosshair that ignores touches. Eight styles (cross with gap, plus, dot, circle, circle with dot, T shape, chevron, X mark), seven colours, size, thickness, centre gap, opacity, dark outline for bright scenes, and move left/right and up/down from the screen centre. A preview box on the page draws it with the same code as the real overlay. Optional **Only in games** (a game from the Apps tab in front).
  - **Screen colour filter.** A see-through layer over the whole screen: tint colour and strength, warmth (blue-light cut) and extra dimming, with quick looks (None, Warm, Night, Cool, Night vision). Also optional **Only in games**. It is a plain overlay and never touches the display hardware.
- Both HUD windows use 80 % window opacity on Android 12 and newer (colours are drawn brighter to match), so touches keep passing through to the game.
- The HUD settings are saved with the config and kept when you load a preset.
- Unit tests for the HUD maths.

### Changed
- Version 4.7.0 (versionCode 87).

## [4.6.5] - 2026-11-29

### Added
- **Launch boost indicator on every overlay.** While the launch boost (the short full-clock burst when you open an app, a load spike hits, or the screen wakes) is holding clocks up, all three overlay styles (compact, expanded, detailed) show a small cyan lightning bolt in the top-left corner and a cyan rim around the pill. It never changes the overlay's size and disappears the moment the boost ends.
- **Presets on the home page.** The Monitor tab now has a **Live | Presets** switch on top, the same style as Log | OPPs. The Presets page lists every preset (built-in and your own) with:
  - a one-line headline (top CPU and GPU clock, power limit, thermal range),
  - an expandable preview: a range bar per CPU cluster and for the GPU showing the allowed clocks inside what the hardware offers, with a Normal | Game switch,
  - the overall details: poll interval, headroom, launch boost, thermal throttle (start, full, curve, max reduction) and power limit,
  - **Load** (shows a confirmation) and **Delete** (your own presets), plus a box to save your current settings as a new preset.
- Unit tests for the preset summary.

### Removed
- **The Dimensity 8300 device preset** (and its tests). Only Balanced, Cool & Efficient, Sustained Gaming and your own presets remain.

### Changed
- Version 4.6.5 (versionCode 86).

## [4.6.1] - 2026-11-28

### Fixed
- **Priority apps are now really registered with the low-memory killer.** Before, the kill rank (`oom_score_adj` -400 / -800) was only written to `/proc`. Android's lmkd decides from its own list, which the system fills through the `lmkd` socket, and the system overwrites the rank every time an app changes state (for example the moment you leave it), so the protection could be gone exactly when it mattered, and was only put back up to 60 s later. A new root helper (`cg_lmkd`) now sends lmkd an `LMK_PROCPRIO` packet for every process of every Preferred / Favorite app, checks the real rank every second (every 250 ms for four seconds after an app switch or the screen turning on) and sends it again the moment the system takes it back. New processes of a priority app are picked up within a second.
- If lmkd does not answer, the helper still forces the value through `/proc` and the app says so. If the helper cannot start at all, the old once-per-pass write is used.

### Added
- **Real rank on every priority app.** The app's card shows the kill rank read back from the system, whether lmkd itself accepted it, and how many times the system reset it. The settings card shows the state of the link to lmkd.
- **Register priority apps with lmkd** switch (on by default). Off = the old behaviour.
- **Relax the low-memory killer** switch (off by default, global). Sets the `lmkd_native` values `psi_partial_stall_ms` 250 (stock 70), `psi_complete_stall_ms` 900 (stock 700) and `swap_free_low_percentage` 8 (stock 20 or 10) so lmkd waits for a much longer memory stall before it starts killing, and asks lmkd to re-read them. The phone's own values are remembered and put back when you switch it off or stop the governor. The status line says whether lmkd confirmed the reload.
- Unit tests for the lmkd packets, the helper's text protocol and the tuning commands.

### Changed
- Version 4.6.1 (versionCode 82).

## [4.6.0] - 2026-11-28

### Added
- **App Control tab.** A new tab to decide, per app, what happens in the background:
  - **Keep / Freeze / Stop.** *Keep* leaves the app alone. *Freeze* keeps it in memory but fully frozen (no CPU), using the cgroup freezer when the kernel has it and SIGSTOP otherwise. *Stop* does not let the app stay: it is stopped when the screen goes off and blocked from background work.
  - **Wake-ups per window.** For *Keep*, a limit on how many times the app may wake (alarm wake-ups or a fresh process start) in a 30, 60 or 120 minute window; once it is used up the app is held until the window ends or you open it. For *Freeze*, the same number is how many short thaw slots (10, 20 or 40 s) the app gets per window, so it can still sync now and then. 0 means unlimited for Keep and never (frozen until opened) for Freeze.
  - **Priority: Normal / Preferred / Favorite.** Priority apps are put on the Doze whitelist, get background rights and the active standby bucket, get a low kill rank (`oom_score_adj` -400 / -800, re-applied every pass because the system resets it), and are never stopped, frozen or held by this tab, by the memory guard, by Stutter Hunter or by the charge sleep guard.
  - **Memory guard.** Under real memory pressure (little RAM available or the kernel reports memory stalls) the biggest non-priority background apps that you set to Keep or Stop are stopped first, so a favorite is not the next thing the system has to touch. Optional *Free memory first* extends this to other user apps. System apps, the app on screen, frozen apps and priority apps are never touched.
  - **Safety.** Frozen apps are thawed when the screen turns on (unless *Also freeze while the screen is on* is on), the moment an app comes to the front, when its rule changes, when the master switch is turned off, when the governor stops, and at the next start if an earlier run ended while apps were frozen. All root work runs on the scan shell, not on the control loop's shell.
- Unit tests for the parsers, wake budget, thaw slots, memory victim choice and command builders.

### Changed
- The bottom bar now has nine tabs; labels use a smaller text size so they fit.
- Version 4.6.0 (versionCode 81).

## [4.5.0] - 2026-11-28

### Fixed
- **Battery history no longer mixes up charging and using.** A session took its type from the last point of the stretch before it, so a charge that followed a discharge was labelled "Used", and a discharge that followed a charge was labelled "Charged" (with a negative percentage). Each session now starts on its own first point.
- **Battery calibration no longer throws progress away.** Before, a gap of one minute in the readings (screen off, sleep), an unplug, or a restart cancelled the whole calibration run, and seconds-long gaps were not counted at all. Now:
  - Gaps up to 30 minutes are bridged with the current on both sides, and a short unplug is forgiven.
  - The charge run is saved at every percent step and resumes after a restart.
  - A charge to 100% completes when the charge tapers, or after a long stretch at 100% under 400 mA, or when the charger is pulled at 100% (counted a little lower, with the missing end of the taper estimated). Before, it needed a perfect full taper at 150 mA or less for a full minute, which many phones never reach.
  - The discharge curve collects its samples whenever the battery is in use, over as many unplugs as it takes (16 of 21 steps), and keeps improving afterwards. Before, it needed one unbroken discharge from 95% down to 3%.
  - A new calibration is blended into the earlier one instead of replacing it.
- **Capacity estimate: calibrate once, then follow up.** A calibrated capacity now carries at least as much weight as all segments together and joins the estimate at once (it used to wait for the next finished segment), and segments refine it. Confidence rises with a calibration.
- **Capacity estimate keeps its data.** A gap of up to 20 minutes is bridged instead of dropping the segment in progress (bridged segments count a little less). A segment cut short (unplugged, long gap, full, restart) is kept up to its last percent step when it covers 5% or more. Up to 40 segments per direction are kept (was 20), and the data file keeps a backup that is used if the file is ever damaged.

### Added
- **More detail in the battery history sessions:** energy moved (Wh), average and peak temperature, estimated wear of that session (in % of battery health) and what contributed most (heat, fast charging, heavy draw, high charge level, deep cycle...).

### Changed
- Calibration status text on the Energy tab shows progress ("charging, now at 63%", "12 of 16 steps") and says that progress is kept.
- Version 4.5.0 (versionCode 79).

## [4.4.0] - 2026-11-27

### Added
- **Live CPU and GPU temperatures on every floating overlay style.** Compact, Expanded, and Detailed overlays now display live CPU and GPU (or automatic SoC fallback labeled `SoC`) temperatures alongside load/rows, riding on the engine's existing single batched sysfs read with zero extra shell calls.
- **Overlay sensor controls.** Added *Show CPU / GPU temperatures* (on by default) and optional manual *CPU temperature sensor* and *GPU temperature sensor* pickers (defaulting to Auto) in Tuning > Overlay. Turning the toggle off restores exact 4.3.1 overlay layouts and dimensions.
- **Battery wear calculator (Energy tab).** Estimates daily and monthly lithium-ion battery wear pace (`% / month`, Grade A–E, months to 80% SoH) using a physics-based Arrhenius temperature + SoC + C-rate + charging temperature + depth-of-discharge model fed by the existing 1-minute battery hook and stored up to 90 days locally (`battery_wear.csv`).
- **Wear attribution, tips & What-if simulator.** Breaks down estimated wear across baseline, heat, high/low SoC, fast/hot/cold charging, heavy draw, and deep cycles, surfaces actionable savings tips, compares measured SoH loss against cycle count when available, handles off-service gaps conservatively, and includes an interactive *What if* habit simulator plus *Reset wear data*.

### Changed
- Version 4.4.0 (versionCode 78).

## [4.3.1] - 2026-11-27

### Changed
- **Dedicated FastWriter/helper paths for normal control-loop CPU and GPU writes.** Control-loop CPU frequency/governor writes (`ControlCpu`) and GPU target-OPP writes (`ControlGpu`) now route through separate, isolated `FastWriter` root helpers and non-blocking bounded coalescing queues, so they no longer queue behind slow polling reads on `RootShell`.
- **Coalescing and concurrency safety.** Rapid writes targeting the same CPU policy or GPU path coalesce in place to the newest value with monotonic sequence tracking, preserving atomic raise/lower ordering (`scaling_max_freq` / `scaling_min_freq`) and preventing older writes from overwriting newer submissions.
- **Unchanged tuning and safe fallback.** All governor decisions, thermal/power limits, game/non-game profiles, and `RootShell` fallback/chmod-repair paths remain intact. Helper startup, shutdown, fallback transitions, queue coalescing, and per-lane write latencies (`fast switcher`, `control CPU`, `control GPU`, `fallback/other shell`) are reported in lightweight rate-limited diagnostics.
- Version 4.3.1 (versionCode 77).

## [4.3.0] - 2026-11-27

### Added
- **Fast root writer for the smooth limiter's fast switcher.** A small helper starts once as root (`app_process` running `FastWriterMain` from the app's own APK) and keeps `scaling_max_freq`, `scaling_min_freq` and the GPU node open. Each frequency write is now one direct write over a pipe instead of a whole shell command, so a write should drop from tens of milliseconds to about one. No kernel change.
- The two CPU writes of a flip (max then min, or min then max) go out in one pipe round trip, in the same order as before.
- `FastWriteCoreTest` unit tests (keeps files open, no stale bytes, recovers when a node is recreated, protocol).

### Changed
- Only the fast switcher's shell (`RootShell(fast)`) uses the helper. The control loop and every other shell are unchanged.
- **Safe fallback.** The helper starts in the background; until it reports ready, and whenever it is unavailable, a call fails, or it hangs for 2 s, writes go through the shell exactly as in 4.2.0 (including the chmod repairs). A write the helper cannot do is retried through the shell. After 3 helper failures it stays off for the session. The log shows `Fast writer ready in N ms`, or the reason it was dropped.
- The helper is stopped when the governor stops, and exits by itself if the app dies. Nodes that cannot be rewound (some proc files) are reopened for every write.
- The `WriteLat` "fast switcher" figures now measure the helper path, so they show the gain directly.
- Version 4.3.0 (versionCode 76).

## [4.2.0] - 2026-11-27

### Changed
- **The Energy screen's battery section is rebuilt to be readable at a glance.** The old wall of numbers is replaced by plain-language cards:
  - **Hero card:** big battery ring, "On battery / Charging / Full", time left or time to full in words, and two facts with a one-word verdict (power: light/normal/heavy/very heavy, or charging: slow/normal/fast; temperature: cool/normal/warm/hot).
  - **History graphs** with a 6 hours / 24 hours / 7 days picker: battery level over time (green bands while plugged in, touch and hold to read any moment) and a power graph (bars up = charging, bars down = using).
  - **Summary and comparison:** battery lost per hour (overall, screen on, screen off), time on battery, average charging speed, warmest temperature, and a sentence comparing with the period before ("Better: you used 12% less battery per hour").
  - **Battery health card:** a plain word (Excellent / Good / Showing its age / Worn), the percentage, current vs new capacity, and a clear note when the estimate is still learning.
  - **Charge and use history:** each charge or use session with duration, % change, average power and screen-on share.
- The previous detailed battery card (capacity, calibration, charge-time-by-power, segments, design override, reset) is kept under **Show technical details**.

### Added
- **Battery history recorder** (`BatteryHistory.kt`): one point per minute (or when the level/state changes) with level, state, power, temperature, voltage and screen state, kept for 7 days in `battery_history.csv` and saved every 5 minutes and on stop. "Clear battery history" is in the technical details.
- `BatteryHistoryTest` unit tests (recording rules, pruning, windows, thinning, sessions, drain summary, file format).
- Version 4.2.0 (versionCode 75). New texts are English only for now.

## [4.1.1] - 2026-11-27

### Changed
- **The smooth limiter's fast switcher has its own root shell** (`RootShell(fast)` in the log). In the 4.1.0 log every frequency write took 155-223 ms because it waited behind the control loop's reads on the shared shell, which capped switching at about 6 per second and made slices under ~300 ms pointless. Only the fast switcher's writes use the new shell; the control loop's reads and writes stay serialized on the main shell as before.
- **Safe handover.** The control loop still never writes a cluster (or the GPU) while the fast switcher owns it, and it now also waits for the fast switcher's in-flight write to finish before writing that cluster again (at most one tick), so the two shells can never write the same file at the same time.
- **Write time is measured per shell.** The `WriteLat` line now shows `fast switcher`, `control CPU` and `control GPU/other` separately, and slow-write warnings from the fast shell say `(fast shell)`. The slice learner's write-time floor (3 x p90) now uses the fast switcher's own writes.
- Version 4.1.1 (versionCode 74).

## [4.1.0] - 2026-11-27

### Added
- **"Smooth limit: fix kernel overrides"** (off by default). While the fast switcher owns a CPU cluster, the control loop did not re-assert limits, so a kernel or vendor override stayed until the next frequency flip. With the option on, an override of the fast switcher's last write makes it write the value again. Safety rules: at most one fix per cluster every 400 ms (no write war on the root shell), never while a CPU or GPU temperature cap is active, and only when the control loop's own read is newer than the last write. The log summarises the fixes once a minute as a `CpuDrift` line (count, what the kernel had, what we wanted).
- `SmoothSlice.shouldFixDrift` (pure) with unit tests.

### Changed
- Version 4.1.0 (versionCode 73). The default behaviour is unchanged: the option is off, and overrides are still only counted (as in 4.0.9).

## [4.0.9] - 2026-11-27

### Added
- **Smooth limit slice length.** New setting "Smooth limit: slice length" (30-400 ms, default 50 ms = exactly the behaviour before 4.0.9). It is the shortest time the smooth limiter stays on one of its two frequency steps. The fast switcher runs on its own 20 ms timer, so this (not the 140-450 ms control tick) is what sets how finely the average power is sliced.
- **Automatic slice learning** (off by default): "Learn the slice length automatically". Only during long steady game sessions (2 minutes of game, power limit engaged, discharging, no launch burst), one CPU cluster at a time. It measures a 45 s baseline, then tries the next shorter slice from the ladder 400 / 300 / 200 / 150 / 100 / 70 / 50 / 40 / 30 ms for 45 s, and keeps going only while it is better (overshoot smaller or FPS steadier) and nothing is worse (overshoot, FPS steadiness, CpuDrift re-asserts, write time, switch-rate backoff). If something gets worse, or there is no clear gain, it goes back to the last good slice and keeps it. If the load changed too much to compare, the stage is measured again (up to 2 times). The slider is the starting point; the results are saved per cluster. Switching learning on again starts from scratch.
- **Hard safe range.** Never shorter than 30 ms or longer than 400 ms, and never shorter than 3 x the measured p90 write time (rounded up to the ladder). The existing switch-rate guard (phase doubling above 14 switches/s, 30 s backoff above 28/s) still applies on top.
- **Write time logging.** Every frequency write is timed (including any wait for the root shell). `WriteLat` log line every 30 s: count, average, p50, p90, max for CPU writes and for GPU/other writes. A single write over 150 ms logs a warning (at most every 10 s).
- **One `SmoothSlice` log line every time a slice changes** (trial start, kept and trying shorter, reverted, settled, interrupted), with the numbers that decided it, e.g. `cpu_3 slice 100 -> 70 ms (trial)` and `cpu_3 slice settled at 100 ms (kept 100ms: 70ms was worse: ...)`.
- `SmoothSliceLearnerTest` unit tests (ladder and floor, decision function, window statistics, latency tracker, state machine).

### Changed
- CpuDrift counting now also sees the kernel overriding the fast switcher's last write (the control loop does not re-assert while the fast switcher owns a cluster, so those overrides were invisible before). It is only counted for the learner; behaviour is unchanged and the `CpuDrift` log lines are unchanged.
- Version 4.0.9 (versionCode 72).

## [4.0.8] - 2026-11-27

### Changed
- **The Game Thread Controller has its own root shell.** Its thread scan (which can hold a shell for 4-7 s in a busy game) used to share the background shell with the FPS reads, so FPS updated only about every 8 s in games. The scan and its taskset writes now use a fourth shell (`RootShell(thread)` in the log), so FPS reads, Stutter Hunter and Auto-Tune no longer wait behind it. The control loop's shell is untouched.
- **Backup plan for slow scans.** When a thread scan takes 1.5 s or more, the app tries a one-command scan (a single `grep` over every thread's `comm` file) once. It is switched to only if it finds about the same threads (90-110% of them) and is at least twice as fast; otherwise the normal scan stays. If the one-command scan ever returns nothing, it falls back to the normal scan. The log says which was chosen.
- Version 4.0.8 (versionCode 71).

### Added
- `GameThreadFastEnumTest` unit tests for the one-command scan command, its parsing and the trust check.

## [4.0.7] - 2026-11-27

### Changed
- **Game Thread Controller scans far less often.** Each scan of the game's threads costs several seconds of root shell time, and it used to repeat every 2 s. It now scans every 2 s only for the first 30 s after a game starts (while threads are still appearing), every 4 s while a scan still finds new threads to pin, and every 12 s once things have settled. Pinning itself is unchanged and new threads (for example when a match loads) are still picked up.
- **Game-set FPS caps no longer count against the tune.** When the game holds a flat ~30 FPS for 2 s or more (lobby, menu, pause) in a session that otherwise runs well above 30, those seconds are left out of average, minimum, 1%/5% low, median, stability and FPS per watt. Auto-Tune therefore no longer rejects a trial with `safety_p5_collapse` because the game went to its lobby. A session that simply runs at 30 FPS all the time is left alone, and a single dip or a wandering 28-32 FPS run still counts as real. Temperature, power and energy still use every second.
- Saving a session logs when this happened, for example `Game held a flat ~30 FPS cap for 17s (lobby/menu/pause, set by the game, not by CoreGovernor)`.
- Version 4.0.7 (versionCode 70).

### Added
- `GameLimitedFpsTest` unit tests for the cap detection and the scan interval.

## [4.0.6] - 2026-11-27

### Added
- **Smooth limit minimum model confidence slider** (`Tuning` -> `Power throttling`, shown while Smooth power limit is on). Range 10-95%, default 40%, saved with the config as `smoothMinConfidencePct`. It is separate from the Energy tab's confidence setting, so changing one no longer affects the other.
- Unit tests for the average-confidence rule, the lower-threshold case, faster cap release and noisy-sample protection.

### Changed
- **Smooth power limit judges the model by its average confidence.** Before, one rarely-visited frequency step below the threshold switched smoothing off for the whole ladder, so in a game every cluster stayed on `plain (low model confidence)`. Now the average over the steps must reach the slider value, and the two steps actually alternated between must reach half of it.
- The log reason now shows the numbers, for example `low model confidence (avg 33% < 40%)`, so you can set the slider just below the average.
- **Power model learns faster.** Confidence builds quicker (about 60% after 8 samples instead of 14), frequency steps never visited inherit more confidence from their neighbours (0.7 instead of 0.45), and each sample corrects the model harder while a step is still young.
- Version 4.0.6 (versionCode 69).

### Fixed
- **Power cap sank too far and stayed there.** The cap was cut by up to 12% per 350 ms from the last few noisy watt samples but lifted by only 1-2% per step, so it ratcheted down to about 40% and cost FPS while power was close to the limit. Maximum cut per step is now 2.5x instead of 4x, an engaged cap judges the blend of the fast and slow readings, and release speeds up (up to 8x) the further the draw is under the limit.

## [4.0.5] - 2026-11-26 (Optimized edition)

### Changed
- **Fewer root round trips when pinning CPU clusters.** The max and min frequency writes for a cluster now go to the root shell as one ordered command instead of two. Write order (max then min when raising, min then max when lowering), per-file error handling, failure cooldowns and log lines are unchanged. Any write that does not report success is retried the old way, including the chmod fallbacks.
- The two writes can no longer be split by the 20 ms fast switcher, which also reduces waiting on the shared root shell.
- Version 4.0.5 (versionCode 68).

### Added
- `SysfsBatchWriteTest` unit tests for the batched write command and its result parsing.

## [4.0.0] - 2026-11-26

### Added
- **Game Session Comparison & Full Details (`Metrics` tab):**
  - **Settings snapshot per session:** Each recorded session now captures a compact snapshot of the active tuning state at game start (Game-mode CPU/GPU headroom & ramp speeds, CPU/GPU frequency ranges, thermal throttle curve/start/full/reduction/reaction, power throttle limit/sustain/step/smooth limit, Afterburn state & per-package strength, RAM pin, Stutter Hunter mode, Game Thread Controller, Adaptive Refresh Rate, per-game override status, and Auto-Tune trial ID) inside the `#CG1|` CSV header. Legacy sessions without snapshots continue to load with "Settings not recorded".
  - **Mid-session change tracking:** Modifying tuning settings while a session is recording keeps the start snapshot intact and increments a `MODIFIED` counter on the session.
  - **Session Full Details screen:** Displays composite score (0–100), percentile FPS (`1% low`, `Median`, `5% low`, `Avg`), frame stability (% within ±10% of average FPS), power/thermal throttle durations, configurable temperature threshold time-above counter (`42/45/48/50 °C`), downsampled charts, and the full start snapshot table.
  - **Multi-session Comparison (2–4 sessions):** Side-by-side metrics table with direction arrows + colour-coded better/worse deltas relative to baseline A, shared time-axis overlay charts (FPS, power, temperature), settings-differences-only breakdown, plain-language verdicts, fairness warnings (different games, charging included, duration mismatch, short session < 20 samples, mid-session edits, missing snapshot), and plain-text export via `SessionExport.comparisonText`.
  - **Tweak Impact Ranking & customizable weights:** Aggregates recorded sessions per game to rank the best and worst tweaks with delta score, FPS, p5, watts, temperature, sample counts, and clear Low confidence warnings when fewer than 3 sessions back either value. Composite score weights (`35% p5 FPS, 25% avg FPS, 20% FPS/W, 10% temp, 10% stability` by default) can be tuned and saved.
  - **Keep protection:** Bookmarking a session marks it as `KEPT`, protecting it from automatic 40-session pruning and accidental "Delete all" unless explicitly checked.
- **Auto-Tune Per Game (`Apps` tab -> `Auto-tune & game profile`):**
  - **Per-game override profiles:** `GovernorConfig.perGameProfiles` stores optional per-package overrides (Game-mode headroom/ramps/ranges, power limit, thermal start/full, Afterburn strength) resolved and cached on package/config change with zero per-tick allocations, clamped safely within global thermal and power limits.
  - **Conservative trial-based Auto-Tune (OFF by default):** Supports `Suggest only` and `Auto-apply` modes, captures an unplugged clean baseline first, tests one bounded parameter step per full game session (settings only change at game launch, never mid-session), discards charging/short/mid-edited/no-FPS sessions, blacklists and immediately reverts on thermal/power/p5-collapse safety triggers, keeps improvements only when beating the configured reward margin (3% default), supports per-parameter locks, `Reset to baseline`, `Revert to my settings`, `Re-tune`, and a trial journal linked directly to Session Details & Comparison.

### Changed
- Version 4.0.0 (versionCode 67).

## [3.8.3] - 2026-11-26

### Changed
- **Smooth power limit also runs when the thermal cap is the tighter one.** Before, thermal caps parked on a single step. Now the limiter alternates between the two steps either side of the thermal cap too (also while charging). Thermal runs get no watt-based trim, since the trim is tied to the power limit; the trim is applied only to components where the power cap is the tighter one.
- **Smooth power limit is no longer labelled "experimental" and is ON by default for fresh installs only.** Existing saved configs keep whatever they have saved (old configs without the field still load as off).
- Version 3.8.3 (versionCode 66).

## [3.8.2] - 2026-11-26

### Fixed
- **Live watts on the overlay slowed down in games.** In 3.8.1 the overlay's watts were only refreshed when a full control tick finished. In a game each tick takes much longer (every frequency write goes through the root shell while the game uses the CPU), so the overlay fell back to a slow update. The overlay now has its own power reader: while the overlay is showing, the screen is on and the phone is discharging, it reads the battery current and voltage every 120 ms on its own timer, directly from the system files (no root shell). If the app is not allowed to read them directly, it uses its own small root shell, never the main one that the control loop uses. The control loop no longer overwrites this value while the reader is running.
  - Unchanged: the averaged watts used by the power limit, the history graphs, the notification and the logs, and the overlay's 150 ms redraw limit.
  - Limit: the battery gauge itself usually refreshes about once a second on many phones, so very short spikes can still be flattened by the hardware. Other overlay values (CPU and GPU load and clocks, temperature) still update once per control tick.

### Changed
- Version 3.8.2 (versionCode 65).

## [3.8.1] - 2026-11-26

### Added
- **Quick Settings tile "Overlay".** Add it from the tile editor (pencil icon in the Quick Settings panel). Each tap goes to the next step: Off, Compact, Expanded, Detailed, then Off again. The tile shows the current style, works even when Click-through is on, and turns the overlay on (and starts the governor if it is not running). If the overlay permission is missing it tries to grant it with root, otherwise it opens the Android permission screen. Tapping the overlay itself still cycles Compact, Expanded, Detailed as before; the tile follows along.

### Changed
- **Faster live watts on the overlay.** Three things were slowing it down: the overlay redrew at most once per second (now every 150 ms), the value was a 10-sample average (about 1.5 s of lag; the overlay now shows a fast reading that mostly follows the newest samples), and the control loop slowed down when the phone looked calm (it now stays at your poll interval while the overlay is on). The averaged value is unchanged for the power limit, the history graphs, the notification and the logs, so limiter behaviour does not change. Limit: the battery gauge itself usually refreshes about once a second on many phones, so very short spikes can still be flattened by the hardware.
- Version 3.8.1 (versionCode 64).

## [3.8.0] - 2026-11-26

### Added
- **Smooth power limit (`Tuning > Power`, experimental, OFF by default).** Instead of parking a CPU cluster or the GPU on one frequency step, the limiter switches between the two steps either side of the target so the *average* power lands on the limit (example: 5 W at 2.5 GHz, 3.5 W at 2.4 GHz, limit 4 W = about 1/3 of the time on 2.5 and 2/3 on 2.4). It uses the power model to pick the two steps and the share of time, reads the cap as a share of the power range, and applies a slow correction from measured watts if the model is off (limited to +/-15%). Phases are at least 50 ms. If frequency writes pass 14 per second it lengthens the phases, and if they stay far above that it pauses for 30 s.
  - Switching runs on its own 20 ms timer (a "fast switcher"), so it no longer depends on how long a full control tick takes. The control loop only publishes the plan (two steps and the share of time) about once per tick; the fast switcher alternates the steps. While it owns a component, the control loop does not write that component's frequency.
  - Falls back to the normal cap when: the poll interval is above 500 ms, the control loop is slower than 700 ms per tick (the plan would go stale), the model is not confident enough (uses the existing minimum confidence setting), or the model looks flat or broken. A plan older than 1.5 s is ignored and the normal loop takes over again. Also not used during Afterburn/burst, or when the thermal cap is the tighter one.
  - Log tag `SmoothLimit`: when it starts or pauses (with the reason), and every 5 s the step pair and duty per component, measured watts, switches per second and trim.
  - Limits: while it alternates, the efficiency governor does not pick the frequency for that component (it stays between the two planned steps, never above the load-based target); some kernels fight max-frequency writes (the existing drift re-assert still applies); needs testing on a device. The thermal limit is not smoothed yet.
  - New config field `powerThrottle.smoothPowerLimit` (old configs load with it off). New pure class `SmoothPowerLimiter` with its own tests.
- **Text size per overlay style (`Tuning > Overlay`).** Compact, Expanded and Detailed each get a Text size slider (70-160%). It scales labels, values, the ring captions and the Detailed rows (including their line height); the figure in the middle of the rings keeps its size. Measuring, the Size slider limit and drawing all use the same multiplier, so the overlay never gets cut off. New config fields `overlayCompactTextScalePct`, `overlayExpandedTextScalePct`, `overlayDetailedTextScalePct` (100 by default, so nothing changes until you move a slider).

### Fixed
- Unit test `maxScalePct...` was out of date: it expected per-style caps (60%/45% width, 35% height) but the code uses one cap for all styles (85% width, 50% height). The test now matches the code; app behaviour is unchanged.

### Changed
- Smooth power limit: the "paused" log line now appears once per cause (it used to repeat every tick), says when it resumes, and the loop-speed average reacts faster and ignores idle pauses. The active log line now shows the real time per control tick.
- New English texts for the two features above; other languages fall back to English until translated.

## [3.7.2] - 2026-11-26

### Added
- **Afterburn strength per app (`Tuning > Power > Afterburn`).** Every app in the Boost apps list gets its own Default / Light / Medium / Max choice, so a heavy game can use Max and a lighter app Light. Default follows the main Boost strength. The pill and the Afterburn decision use the strength of the app being boosted (also during the 3 s grace period). Removing an app from the Boost list forgets its strength. New config field `boostStrengthByPkg` (old configs load unchanged).

### Changed
- Version 3.7.2 (versionCode 62).

## [3.7.1] - 2026-11-26

First release of the 3.7 series (3.7.0 was never published; everything is listed here).

### Added
- **Independent controls for each overlay style (`Tuning > Overlay`).** Compact, Expanded and Detailed each have their own Size, Horizontal and Vertical sliders (separately for portrait and landscape) and their own "Reset position" button. All three are always editable, not only the one currently showing, and the live one is marked "(showing now)". The Fine chip and the - / + stepping work on every slider. New helpers (`overlayScaleFor`, `withOverlayScalePctFor`, `overlayPosPmFor`, `withOverlayPosPmFor`, `withOverlayPositionResetFor`) and a `updateOverlayStyle` ViewModel action back this.
- **Afterburn status dot on the overlay.** A small dot in the top-right corner of every overlay style shows what Afterburn is doing for the app in front: green = boosting, amber = reduced, red = blocked (heat or battery). Nothing shows while Afterburn is off or idle. It sits inside the padding, so overlay sizes do not change.
- **Per-style background opacity.** Compact, Expanded and Detailed each have their own Background opacity slider. Moving the main background opacity slider still sets all three; adjust a style afterwards to fine-tune it. Old configs follow the main value (new fields `overlayCompactBgOpacityPct`, `overlayExpandedBgOpacityPct`, `overlayDetailedBgOpacityPct`, -1 = follow main).
- **Own size for the Detailed overlay.** Detailed no longer shares its size with Expanded. Until you change it, it keeps following the Expanded size (sentinel `-1`), so existing setups look exactly the same. Landscape falls back to the Detailed portrait size, then to Expanded. New config fields: `overlayDetailedScalePct` and `overlayDetailedScalePctL` (old config files load unchanged).
- **New power-cap controller (`PowerCapController`, pure and unit tested).** Replaces the old fixed-step loop that sawtoothed around the limit:
  - steps the cap down in proportion to how far the draw is over the limit (1x to 4x the step);
  - once engaged, keeps stepping every 350 ms instead of waiting for the sustain time again;
  - judges the draw on a short window while engaged, so it reacts to what the last step did;
  - skips half the sustain wait for a big spike (more than 35% over the limit);
  - only releases after the draw has stayed under 95% of the limit for 1.5 s, so it settles instead of bouncing across the limit;
  - never goes below the safety floor, and holds the stored cap while Afterburn is bypassing it.
- **Three root shells.** The control loop's power and frequency reads keep the main shell. Slow, occasional jobs (thread scan, FPS dumpsys) use a second background shell, and process scans (Stutter Hunter, System tab) use a third, so none of them can queue in front of the control loop or each other. Writes stay on the main shell.
- **Slow root command log.** When a root command runs 400 ms or more, or waits 600 ms or more for the shell, the Log tab names the command (at most one line every 5 s).
- **Afterburn "waiting" reason.** While a boost app is in front but Afterburn is not boosting, the log says why every 10 s (state, temperature against the throttle start and needed margin, battery level against the gauge, smoothed voltage sag).
- **Memory-pressure handling in Stutter Hunter and the System tab.** The process scan also reads total and available RAM and the kernel's memory-stall figure, so memory pressure can be told apart from CPU hogs. Covered by new unit tests (`MemoryHogTest`).

### Changed
- **Battery power reads no longer stall or read as 0 W.** If the root read lacks the battery current or voltage nodes, they are read directly (no shell). A failed or empty read is no longer counted as a 0 W sample: the last good reading is reused for at most 2.5 s, so a frozen value can no longer sit on screen and drive the cap.
- **Afterburn is steadier in games.**
  - A game that briefly shows another package (login page, WebView, overlay, notification shade) keeps its boost for a 3 s grace period.
  - The voltage-sag cut is judged on a roughly 2 s average, so one load spike cannot trip it.
  - The voltage-graded battery level may sit at most 10 points under the gauge, so one sag-distorted estimate cannot push a healthy phone into the low-battery rules or the 5% cutoff.
- **Faster game thread scan.** Thread names are read with the shell builtin `read` instead of one `cat` and `tr` per thread, so a game with hundreds of threads no longer holds the root shell for seconds on every scan.
- **Switching overlay style refreshes the numbers at once** (the per-core rows no longer wait up to a second).
- Version 3.7.1 (versionCode 61).

### Fixed
- **Afterburn pill for Boost-list apps.** The "Afterburn engaged" pill was shown only for apps in the Games list, while Afterburn itself only looks at the Boost apps list. An app that was only in the Boost list was boosted with no pill, which looked like Afterburn was not engaging. Any app Afterburn boosts (Games list or Boost apps list) now shows the pill.
- **Charge sleep guard.** `onScreenOff`, `onScreenOn` and `stop` are now serialized, since they are called from the screen receiver and from the engine's stop, so no kill job or `getevent` process can leak. A power-button listener cancelled while its `su` process was still starting is now destroyed instead of lingering until the next key event.
- **Stutter Hunter.** `onStop()` (main thread) and the hunting loop (background thread) now share one lock for game-session state, baselines and the detector. The throttle cause reported for an FPS dip is read under that lock, so a stop during a tick can no longer report a wrong or empty cause.

## [3.6.8] - 2026-11-25

### Added
- **Persistent per-game thread history (`Tuning > Game Threads`).** Observed live threads are merged and saved per game inside `core_governor_config.json` (`threadHistory` and `lastObservedGamePackage`), recording game package, display name, last process name, thread name (`comm`), last observed timestamp, observation count, and session `lastKnownTid`.
- **Thread History UI section.** Distinguishes **LIVE** threads (with current TIDs and latest observation time) from **HISTORICAL** threads (with last known TID, last seen time, observation count, and mapped CPU status), allows switching games, using or assigning/editing Exact or Pattern CPU mappings directly from any historical thread name, removing individual historical entries, and clearing history per game or across all games.
- **Background-game and history fallback handling.** Opening CoreGovernor while a game is running keeps the selected/last-observed game target intact, refreshes live threads if the game process still has an active PID (`BACKGROUND_LIVE`), or displays saved history with `"Game is not currently active or live threads are unavailable. Showing saved thread history."` (`SHOWING_HISTORY`).

### Changed
- **Live-TID-only `taskset` enforcement.** Custom mappings created from historical threads always key on the thread name or pattern rather than stale TIDs, and runtime `taskset` pinning continues to target only currently live TIDs while the selected game is active in the foreground.
- **Backward-compatible config persistence.** Existing configuration files without thread history fields load cleanly with empty history, and history pruning prioritizes custom-mapped and most-recently-observed threads.
- Version 3.6.8 (versionCode 58).

## [3.6.7] - 2026-11-25

### Added
- **Game Thread Controller (Tuning > Game Threads, off by default).** Inspects the foreground game's PID and live `/proc/[pid]/task/[tid]/comm` threads via `RootShell` (`TID — thread name` with manual Refresh and safe handling if processes or threads exit), and enforces per-thread CPU affinity using `taskset -p` in Game mode.
- **Core assignment, matching & presets.** Multi-select CPU core chips (`Core 0`–`Core 7`, bounded safely by detected CPU count), Linux hexadecimal affinity mask conversion, readable core-range labels (`0-2`, `3-5`, `6-7`), quick presets (`Big 6-7`, `Mid 3-5`, `Little 0-2`), both Pattern matching and Exact thread-name matching, plus Edit and Remove actions for saved mappings.
- **Auto-classify threads fallback.** Optional conservative fallback (off by default) that assigns `Main`/`Render` threads to `Big 6-7` and `Worker` threads to `Mid 3-5` only when no custom mappings exist, never overriding user mappings or guessing unknown threads.
- **Persistence & runtime safety.** Saved inside `core_governor_config.json` (`gameThreadController` with `enabled`, `autoClassify`, `selectedGamePackage`, `mappings`, and `threadMaskMap`), running in `GovernorEngine` at most once every 2 seconds strictly in Game mode for a selected foreground game, caching unchanged `(pid, thread, mask)` state, and ignoring individual `taskset` failures safely.

### Changed
- Version 3.6.7 (versionCode 57).

## [3.6.6] - 2026-11-25

### Fixed
- **Crash on launch ("Cannot create an instance of CoreGovernorViewModel").** The engine's log was created after the parts that write to it during startup, so if the saved rating data could not be read, the app crashed before opening. The log is now created first, so a bad or unreadable data file is logged as a warning and the app starts normally.

### Changed
- **Real battery level now works while charging.** The charger's voltage rise (charge current x internal resistance) is taken back off, then the level is read from the same curve as when unplugged. It is only graded between 5% and 90% (before the constant-voltage taper), after the reading has settled, and never strays more than 10 points from the gauge; confidence is capped lower than the unplugged grade. Afterburn ignores this charge-side grade and keeps using the gauge while charging, because the charger inflates the voltage.
- **Full-charge calibration feeds the capacity estimate.** The capacity read from a clean charge to 100% now joins the blend. A mostly slow charge (under 15 W) counts about three times more than a fast one, and a reading far from the design capacity is ignored.
- **Battery capacity and health now use the charging data.** Each charge segment records its average power, time spent at each power level (<5, 5-10, 10-15, 15-20, 20-25, 25+ W), highest voltage and peak current. Fast-charge segments count less toward capacity and health, because the fuel gauge runs ahead of the real charge at high power. The voltage lost inside the cell (current x resistance) also lowers a segment's weight once the resistance is learned.
- Charge segments can no longer outweigh the discharge side by more than 1.5x, and the estimate's confidence now counts trust-weighted percent steps, so many fast-charge segments no longer inflate it.
- **Time to full** now follows the learned charge-power curve per 10% of battery, so the slow taper near 100% is counted.
- Battery card shows charge time per power band (session and lifetime), peak charge voltage, charge-data trust, and average W / peak V on each recent charge segment.
- **Charge sleep guard (Tuning > Screen-off).** While the screen is off and the phone is charging, it stops background apps (through root) that wake the CPU and heat the phone, so charging stays cooler. Choose a whitelist of apps that are never stopped, an always-stop list of apps and system processes, or switch on "Stop all other user apps". Your launcher, keyboard, phone and CoreGovernor are never stopped, and nothing is stopped while music is playing. While the guard is on, the screen-off clock saving also applies while charging.
- **Fast wake boost.** While the screen is off, the power button is detected straight away and the clocks go to maximum for a moment before the screen lights, so unlocking is quicker. Works for any wake, even when the guard is off.
- Version 3.6.6 (versionCode 56).

## [3.6.5] - 2026-11-24

### Added
- **Persian (فارسی) language.** The whole app, overlay and notifications are now available in Persian, with right-to-left layout. Choose it under Appearance > Language.

## [3.6.4] - 2026-11-24

### Added
- **Pin sensors only in games.** New switch under Pin sensor refresh rate: "Only pin while in a game". The sensors are held at your chosen rate only while a game is detected and running (Game mode) and are released the rest of the time, which cuts idle power use. Works together with "Pause while the screen is off". Off by default, so existing behaviour is unchanged.

## [3.6.3] - 2026-11-24

### Changed
- **Bigger overlay size range.** The overlay size sliders now go well past 100% in portrait (it used to stop around 73%) and further in landscape. The overlay is still limited so it always fits on screen.

## [3.6.2] - 2026-11-24

### Fixed
- **Landscape overlay.** The overlay, its size limit and the position sliders now share one screen size and orientation, taken from the system configuration instead of the display rotation (which could report portrait while rotated). This fixes the tiny size cap, the wrong position and the size flicker in landscape.

## [3.6.1] - 2026-11-24

### Added
- **Stutter Hunter reports governor throttling.** When an FPS dip happens while the governor is actively limiting performance because of heat, or because of the battery/power limit (or Afterburn blocked by heat or battery), Stutter Hunter now says so in its actions list and log instead of blaming a background process. No process is investigated or stopped in that case. A low battery percentage alone is never reported as the cause.
- **Afterburn ending toast.** A pill now also appears when Afterburn drops from boosting to reduced or blocked (heat or battery) while you are still in the game.

### Changed
- **Afterburn toasts are selected-game only.** Start and ending toasts appear only for an app in your Games list that is also the foreground app. Apps that are only in the Afterburn list never show a toast, and leaving the game does not show an ending toast.
- **Landscape overlay controls and remembered positions.** Landscape sizes and positions are saved separately from portrait for every overlay style, and fall back to the portrait values for older saved configs.

### Fixed
- **Overlay drag in landscape.** The overlay can now be dragged across the whole screen in landscape (screen size is taken from the physical display and current rotation) and uses the landscape position. Placement details are written to the log under "Overlay".
- **Landscape position sliders.** The horizontal and vertical position sliders now save to the landscape slot while the phone is in landscape (they were saving to the portrait slot, so they looked stuck).
- **Liquid glass text color.** Text inside liquid-glass cards now uses the theme's text color instead of turning black.

## [3.6.0] - 2026-11-24

### Added
- **Stutter Hunter (Tuning > Power).** Learns each game's normal FPS (from the Games list) while in the foreground and watches for sudden drops. When FPS dips below your sensitivity threshold without thermal/power throttling or GPU saturation, it samples background processes and either logs the top CPU hog ("Notify only", default) or stops it with `am force-stop` ("Stop apps") using session safety brakes and a 6-second recovery check. Includes a live status line, recent actions history, and a non-system Whitelist.

## [3.5.0] - 2026-11-24

### Added
- **Protect from being killed (root).** New switch in Tuning > Control, on by default. It exempts CoreGovernor from Doze and app standby, keeps its process (and the FPS daemon) at a protected `oom_score_adj` and re-checks it about every 30 seconds, and on Android 12+ turns off the phantom process killer. Your original phantom-process settings are saved and restored when you switch it off. A tiny root watchdog restarts the service if the app is killed while the governor is meant to be running, and stops when you stop the governor on purpose. A status line shows what was applied and verified, and each step is logged.
- **Afterburn toast.** A small, non-touchable pill over the game shows "AFTERBURN ACTIVE", the app name and the boost level when Afterburn starts boosting (once per boost session, at least 20 seconds apart). Needs the overlay permission; switch it off with "Afterburn toast" in the Afterburn section.
- **Languages.** English, Bahasa Indonesia, Spanish, Portuguese (Brazil), Russian, Turkish, Hindi, Arabic, French and Vietnamese, with a Language selector in the Appearance card. It applies immediately and is remembered. Missing text falls back to English.
- **Built-in preset for Dimensity 8300 class phones** (CPU policies 0, 4 and 7). It sets the daily and game CPU/GPU maximums and a temperature throttle that starts at 60 C. It changes only those values, keeps all your other settings, and only appears on matching phones.

### Changed
- **Update checker.** Now reads the latest releases (not just the newest stable one), picks the highest version, and has an "Include pre-releases" switch (off by default). It remembers GitHub's answer so repeated checks do not use up the rate limit, retries once, and shows clear messages for offline, rate limited (with the time to try again), no release found, up to date and update available. The update card shows release notes, a Download button and Dismiss for that version.
- Version 3.5.0 (versionCode 49).

## [3.2.0] - 2026-11-24

### Changed
- **Minimalistic look.** Calmer, flatter colours with a softer accent, thinner and quieter chart lines, a flatter bottom bar (only the selected tab is highlighted, no heavy pill) and slightly tighter cards. Nothing about how the app works has changed: every screen, switch, slider and setting is still there and behaves the same.

### Added
- **Appearance (System tab).** All purely visual and remembered:
  - **Themes:** System, Dark, Light or AMOLED black, plus an accent colour.
  - **Border colour:** presets or a custom colour.
  - **Corner radius slider** (sharp to very round) and a **card transparency slider**.
  - **Liquid glass:** frosted translucent cards with a soft sheen and light edge. With a background picture it also blurs the picture (Android 12+).
  - **Background image** from the system photo picker (no storage permission), with a dimming slider and Remove.
  - A Reset button returns everything to the minimalistic defaults.
- **New app icon** (phoenix), including the themed (monochrome) icon.
- Version 3.2.0 (versionCode 48).

## [3.1.0] - 2026-11-24

### Added
- **Real battery level (Energy tab > Battery).** The app now grades the actual battery level from voltage and current behaviour. It learns the battery's internal resistance from voltage drops when the load jumps, adds the sag back, and reads the level from a voltage curve. It shows the real level, how much headroom the gauge hides, the detected chemistry, resistance and live sag.
- **High-voltage vs standard Li-ion detection.** A 4.4 V cell and a 4.2 V cell use different curves. The app tells them apart from what the cell actually does (a resting voltage above 4.26 V can only be high-voltage) and re-learns on every start.
- **Battery calibration (Energy tab).** One undisturbed charge to 100% (until the battery stops taking power) records the full-charge voltage, which settles whether the cell is 4.2 V or 4.4 V, plus the charged capacity. One undisturbed discharge from 95% to empty records the real resting-voltage curve. Plugging in, a long gap or a restart discards the run in progress. The result is saved and used for the real level.
- **Afterburn uses the real level and voltage sag.** The battery condition uses the graded level when it is trusted, so a gauge that reads low no longer holds boost back. New optional "Voltage sag awareness": boost fades from 150 mV of sag and stops at 400 mV, to protect a weak or cold cell.

### Changed
- **Overlays can be made smaller.** Minimum size for the compact, expanded and detailed overlays is now 25% (was 50%).
- **Design capacity fix.** If the kernel reports a design capacity 10 times too small (for example 516 instead of 5160 mAh), it is corrected from the kernel full capacity, so State of Health no longer reads above 100%. A value that cannot be trusted is hidden and you can set it manually.
- Version 3.1.0 (versionCode 47).

## [3.0.0] - 2026-11-24

### Added
- **Afterburn (Tuning > Power).** While an app you picked is in front, Afterburn temporarily bypasses the power-throttle cap so the phone can hold higher clocks. It has a master switch and a strength (Light / Medium / Max). Thermal throttling always stays in charge, and the stored cap is held (not pushed down) during a boost, so normal limits come back smoothly when the boost ends.
  - **Thermal condition (optional).** Boost only while the temperature is at least 3 to 8 C (adjustable) below your thermal throttle start. More headroom gives a stronger boost.
  - **Battery condition (optional).** Below the threshold (default 40%) the boost is reduced, and close to empty there is none. Charging ignores it.
  - **The two conditions decide together.** A low battery raises the required temperature margin by 2 C, and thermal headroom scales the boost. Either can be switched off and the other still works. A live status (Idle / Boosting / Reduced / Blocked) shows on the card, and changes are written to the Log tab.
- **Afterburn app list (Apps tab).** A new "Afterburn" list next to the Games list picks the apps and games Afterburn may work on.

### Changed
- Version 3.0.0 (versionCode 46). Afterburn is off by default, so nothing changes until you turn it on.

## [2.7.4] - 2026-11-24

CoreGovernor now uses less CPU and memory by itself. Governing behaviour is unchanged: thermal and power throttling, the learned power model, the efficiency governor, smart app profiles and touch boost work exactly as before.

### Added
- **Adaptive polling (Tuning > Control, on by default).** Your Poll Interval is still the fastest the loop ever runs. When the phone has been calm for about 2 seconds (screen on, no game, no launch burst, no throttling, low CPU and GPU load, no touch for 1.5 seconds), the loop waits up to about 350 ms between checks. It goes back to your Poll Interval straight away when you touch the screen, switch apps, load jumps, a game starts or throttling begins. Turn it off to always poll at the Poll Interval. The Log tab notes when it switches between calm and active (at most once every 10 seconds).

### Changed
- **Smoother app screens.** Only the Monitor tab, and the temperature and power cards in Tuning, now update several times per second. Other tabs and the top bar no longer redraw on every reading.
- **System tab sampling is lighter.** The process list refreshes every 8 seconds (was 4), pauses while the screen is off or the app is not in front, and still shows the first reading right away. Culprit detection still looks at about 30 seconds (now 4 samples instead of 6).
- **Metrics live list.** The live history is only prepared while the Metrics tab is open, and appears at once when you open it. Recording, saved sessions and the device rating are not affected.
- Version 2.7.4 (versionCode 45).

## [2.7.3] - 2026-11-24

### Added
- **Boot guard (subtle).** If the governor never stays up for 60 seconds after an automatic start on boot, 3 boots in a row, the next automatic start is skipped once and the reason is written to the Log tab. Tuning > Control shows one small note only when this happened. Starting or stopping by hand always works and clears the counter, and a stable run clears it too.
- **Share a saved session (Metrics tab).** Open a saved session, then Share summary (text with FPS, 5% low, temperature, power, FPS/W, energy, device and app version) or Save CSV (copies the session file to a place you choose).
- **Overall device rating (new System tab).** One 0-100 score built over time from performance (5% low FPS), efficiency (FPS/W), power draw, thermals, idle CPU load outside games and standby drain (screen-off analysis). Uses only device-independent measures, ignores charging, shows a confidence level and a per-part breakdown, and has Share rating and Reset. Needs about 30 minutes of unplugged use. Stored in `rating.json` (atomic, serialized saves).
- **Process monitor (System tab).** Lists apps and system processes by CPU use and memory while the tab is open. Apps that stay busy in the background for about 30 seconds are marked as culprits (sensitivity High / Medium / Low), with a small stop button that force-stops the app with root after a confirmation. Core system processes, root processes, native daemons, the launcher, the keyboard, the dialer, this app and the foreground app are protected and have no stop button.

### Changed
- The bottom bar now has 8 tabs, so only the selected tab shows its label.
- Version 2.7.3 (versionCode 44).

## [2.7.2] - 2026-11-23

### Added
- **Peak and minimum power in Performance Metrics.** The summary now has PEAK POWER, MIN POWER and ENERGY tiles, and each saved session lists its power range. They cover the part of the history you are looking at (the live window or the opened session). Charging samples are excluded, and a 0 W reading (no sensor value) is never counted as the minimum. Sessions saved before this version show a blank minimum.
- **Background keep-alive (Tuning > Control).** Shows whether Android battery optimization is off for CoreGovernor and turns it off with one button. It tries root first (no prompt, whitelists the app in the device-idle controller and allows background running), checks the real result, and falls back to Android's own "Allow background activity" prompt. There is also an Open app settings button for phone brands with their own Autostart or Background switches. Adds the `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` permission.
- **Always pause on open (OPPs tab).** A second switch under Pause live updates. When on, the OPPs screen starts paused every time you open the app. The Refresh button still takes a fresh reading. The choice is remembered.

- **Restore last state after reboot.** If the governor was running when the phone restarted, it now starts again by itself as soon as Android finishes booting, even when Start Automatically on Boot is off. "Running" is only cleared by pressing Stop (in the app or the notification), so a shutdown, crash or system kill still restores it. New switch "Restore last state after reboot" in Tuning > Control (on by default). The old Start Automatically on Boot switch still works as before. It also brings the governor back after an app update, and listens for the quick-boot broadcast some phone brands send. The Log tab records why it did or did not start.

### Changed
- The Performance Metrics footer no longer repeats energy and peak power (they have their own tiles now).
- Version 2.7.2 (versionCode 43).

## [2.7.1] - 2026-11-23

### Added
- **Screen-off power analysis (Energy tab).** Measures every screen-off period of 3 minutes or more while unplugged: battery used (% and mAh), drain per hour, average watts, and deep-sleep share (uptime vs real time). Shows 7-day and today totals against screen-on drain, a standby estimate, the worst recent period, and a short verdict. Names what keeps the phone awake: kernel wakeup sources (time active and wakeup count during the off period) and apps holding partial wakelocks (checked every ~10 min while off, only when the device is already awake). Charging periods are excluded. Stored in `screen_off_log.json` (last 40 periods, 14 days), with an on/off toggle and reset.

### Changed
- **Adaptive refresh rate is no longer labelled Experimental** (badge and warning text removed).
- Version 2.7.1 (versionCode 42).

## [2.7.0] - 2026-11-23

### Added
- **Smart app profiles (opt-in, default OFF).** Learns per app how much each CPU cluster and the GPU typically and at peak ask for (capacity-independent work units), the discharge power it costs, and how bursty it is. Apps are classified LIGHT / MODERATE / HEAVY / NOISY with a confidence that grows with use; new apps start from shared category/global priors. Light apps get a lower ceiling (learned peak plus headroom), heavy/noisy apps get a raised floor. Conservative / Balanced / Aggressive modes. Full ceiling is restored within one tick on saturation or touch, with a warm-up on every app switch. Thermal, user caps, pins, manual profiles and Game mode always take precedence. Per-app **Auto / Locked / Override (Light, Moderate, Heavy, Never touch)** plus per-app reset in the Apps tab, and an **App demand** card in the Energy tab. Stored in `app_profiles.json` (atomic, saved at most every ~5 min).
- **Adaptive refresh rate [Experimental] (opt-in, default OFF).** Drops the display to the lowest supported rate when idle and boosts on touch (touch detected from the touchscreen interrupt counter, with an input-event fallback). Auto-detects a working root method, verifies every switch, auto-disables after 3 failures, and always restores the original refresh-rate settings (toggle off, service stop, next start after a crash). Energy tab card with idle/active rate, idle delay, time share, switch count and a Test switch button.

### Changed
- Version 2.7.0 (versionCode 41).

## [2.6.2] - 2026-11-23

### Added
- **Landscape overlay size (`overlayCompactScalePctL`, `overlayExpandedScalePctL`).** Compact and expanded/detailed overlay sizes are now stored separately per orientation (existing setups keep their portrait size on landscape via a `-1` fallback sentinel). The Tuning sliders, `-`/`+` nudge buttons, and Fine toggle edit the active orientation and indicate `(Portrait)` or `(Landscape)`. `Reset position` leaves sizes intact.
- **Explicit charging vs discharging detection (`BatteryState`).** Derived once per tick from `BatteryManager` status/plugged state and current polarity (with `AUTO_ABS` sign learning, 3-second debounce hysteresis, and `FULL_PLUGGED` deadband `<= 0.15 W` / `<= 50 mA`). Overlay (all 3 styles), Monitor hero card, notification, and Power Throttle card clearly show charging (`⚡ +X.XX W` green), plugged/full (`PLUG 0.0` green), or discharge watts.
- **Charging-aware thermal throttle (opt-in).** Added a **Charging-aware thermal** toggle and **Charging start offset** (`0–5 °C`) in Tuning to lower the thermal throttle start temperature while plugged in or charging.
- **Battery capacity estimator & Energy tab Battery card.** Passively estimates real battery capacity (`mAh` / `Wh`), State of Health, remaining energy, ~2-minute EMA ETAs (`Time left` / `To full`), and session/lifetime `In`/`Out` counters across uninterrupted `>= 8%` and `>= 3 min` charge/discharge segments with weighted median + MAD outlier filtering and atomic `battery_model.json` persistence. Includes an optional design-capacity override (`0 = auto`), enable toggle, and reset dialog on the Energy tab.

### Changed
- **Discharge-only watt governors & learning.** Power throttling, watt averaging window, PowerSplit, PowerModel passive training (plus a 5-second settling gate after flipping back to discharging), Efficiency exploration probes, and Metrics average/max power, `Wh`, `FPS/W`, and `Work/W` summaries now use discharging power only.
- **Metrics chart & session badges.** Charging/plugged periods are still recorded on the power chart with dashed amber strokes and scrub labels, and mixed sessions are marked as `• incl. charging`. CSV rows remain backward compatible with earlier 7-column and 15-field files.
- Version 2.6.2 (versionCode 40).

## [2.6.1] - 2026-11-23

### Changed
- **Overlay size & position fine-tuning.** Replaced the 40%–400% (5% step) overlay scale sliders with continuous 1% sliders capped dynamically per orientation and overlay style (up to 60%×35% of screen for compact, 45%×35% for expanded/detailed, bounded within 50%–200%), and switched position sliders to 0.1% precision matching permille storage.
- **Micro-adjustment controls & Fine mode.** Added a non-persisted **Fine** toggle zooming size (±10%) and position (±10.0%) sliders around the current value, plus hold-to-repeat `-` / `+` nudge buttons under each slider.
- **Screen-bounds position clamping.** Overlay measuring and positioning now share full display metrics and re-clamp after scale, style, orientation, or detailed row-count changes so the overlay can reach all edges and never extends off-screen.
- Version 2.6.1 (versionCode 39).

## [2.6.0] - 2026-11-23

### Added
- **On-device learned power model (`PowerModel`).** Passively learns this device's power draw (mW) per CPU cluster and GPU across frequency steps and utilization bands using online regularized regression with outlier/transient filtering, lifelong exponential adaptation, cross-scenario overlays (`power_model.json`, max 24 scenarios with LRU eviction), and ~5-minute throttled atomic persistence + lifecycle flushes.
- **Opt-in Efficiency governor.** Disabled by default. When enabled and a bucket's confidence reaches the configurable minimum threshold, selects lower-energy frequencies within your allowed ranges and thermal/power caps that still meet demand (headroom and game FPS vs display refresh rate), with hysteresis, immediate regression backoff + confidence penalty, and bounded exploration.
- **Energy tab (`Energy`).** Shows sample count, overall confidence, scenarios learned, live estimated vs measured power, per-component learned power vs frequency curves (dimming low-confidence points), controls for learning, Efficiency governor, optimization mode (`Balanced`, `Aggressive saver`, `Performance-first`), minimum confidence, exploration rate, JSON clipboard export, and reset confirmation. UI updates pause when hidden.

### Changed
- Version 2.6.0 (versionCode 38).

## [2.3.2] - 2026-11-23

### Changed
- Detailed overlay now uses larger rings, larger text and balanced spacing for readability, with the column heights aligned and a screen-size safety clamp.
- Version 2.3.2 (versionCode 37).

## [2.3.1] - 2026-11-23

### Changed
- **Debounced config saves.** Changing sliders or toggles now updates in-memory state immediately and writes `core_governor_config.json` to disk after a ~400 ms pause instead of on every step, flushing pending changes when stopping the governor or leaving the app.
- **Cached usage-stats permission check.** `ForegroundDetector` now caches the `AppOpsManager` usage-access binder query for 5 seconds during background ticks instead of querying every cycle.
- **Notification reuse & deduplication.** The foreground service builds its notification action `PendingIntent`s once and skips `notify()` calls when the title, telemetry line, and actions have not changed.
- **Compiled regex reuse.** Moved per-tick and per-call `Regex` instances into compiled-once constants in `SysfsParsers`, `GovernorEngine`, `ForegroundDetector`, and `FpsDaemon`.
- **OPPs tab efficiency & Pause switch.** Scoped state reads on the GPU OPPs screen so only rows whose live/pinned/capped status changed recompose, throttled raw status card refreshes to ~1 s, and added a **Pause live updates** switch (unpersisted, off by default) that freezes the live highlight and raw card until turned off or refreshed.
- Version 2.3.1 (versionCode 36).

### Fixed
- **Atomic config writes.** Settings are now written to a temporary file first and renamed over `core_governor_config.json` to prevent partial or truncated writes.

### Removed
- Removed per-change `"Pin OPP idx=... OK"` success log entries from the GPU governor (failures are still logged).
- Removed unused tracking variables in the FPS sampler loop and an unused performance-pin policy load on governor startup.

## [2.3.0] - 2026-11-23

### Added
- **Separate overlay positions for portrait and landscape.** Each overlay style (compact, medium, detailed) now remembers one position in portrait and a different one in landscape. Dragging the overlay saves into the orientation you are in; rotating the phone moves it to that orientation's saved spot. The Tuning position sliders edit the current orientation and say which one in their title.
- Existing saved positions are copied to landscape the first time, so nothing jumps after updating.

### Changed
- The overlay can now reach the very top edge (over the status bar and notch area) and every other edge, in both orientations.
- Edge snapping is much smaller (about 1% instead of 2.5%) so the overlay stays exactly where you leave it.
- "Reset position" resets both orientations.
- Version 2.3.0 (versionCode 35).

## [2.2.0] - 2026-11-23

### Added
- **Update checker.** The app asks GitHub for the latest release of Tomushiki/MT6789-Core-Governor and compares it with the installed version. When a newer one exists, a banner appears with Download (opens the APK), Release notes and Later buttons.
- The version line under the title shows the status (up to date, checking, update available, failed) and can be tapped to check manually.
- An automatic check runs at app start, at most once every 12 hours. Nothing else is sent: one HTTPS request to api.github.com with no personal data.
- Adds the INTERNET permission. Version 2.2.0 (versionCode 34).

## [2.1.1] - 2026-11-23

### Added
- **FPS on the compact overlay.** The smallest overlay style now shows CPU, GPU, FPS, temperature and power, so you no longer have to switch to the medium or detailed style to see FPS. The FPS dot uses the same colours as the other styles (green near the screen refresh rate, orange below that). It shows `--` when there is no reading.

### Changed
- FPS is now measured whenever the overlay is on, in any style (before, only in medium and detailed). The extra cost is the same FPS helper that those styles already used. With the overlay off, FPS is still not measured.
- The compact overlay is a little wider because of the new FPS item. Its size sliders and screen-edge limits work as before.
- Note for the Metrics tab: FPS graphs need the overlay to be on, because that is when FPS is measured. Power, temperature and work-per-watt do not depend on it.
- Version 2.1.1 (versionCode 33).

## [2.1.0] - 2026-11-23

### Added
- **Performance Metrics tab ("Metrics").** A new tab with history graphs that share one time axis:
  - **Power, temperature and FPS** together on one plot (each line has its own scale, shown under the graph).
  - **FPS per watt**: measured FPS divided by measured power draw.
  - **Work per watt**: an estimate of work done (CPU cluster frequency x cores x load, plus GPU frequency x load, in busy GHz) divided by power. It works in any app, not only games, but it is an estimate and not a benchmark.
  - Drag on any graph to inspect a moment; the same moment is marked on every graph. Double-tap to clear.
  - Summary tiles: average FPS, 5% low FPS, average power, FPS/W, work/W, peak temperature, and energy used in Wh.
- **Live history** of the last 5, 15 or 30 minutes (one point per second, kept in memory only).
- **Saved game sessions.** While a game is in the foreground, the session is recorded and saved when it ends (at least 20 seconds). The newest 40 are kept. Open one to see its graphs, or delete it. A new session starts when you switch to a different game or after a pause longer than 15 seconds (for example screen-off saving).
- Ratios use a 5-second average and stay blank while power is below 0.3 W or there is no FPS reading.
- Unit tests for the efficiency maths, the session file format and the recorder.
- Version 2.1.0 (versionCode 32).

### Notes
- No extra hardware polling: the recorder reads the values the control loop already has, builds at most one point per second and writes a small file only when a game session ends.

## [2.0.1] - 2026-11-23

### Fixed
- **FPS stuck at about 60 in games running at 120 or 144 FPS (seen in Blood Strike).** At 30, 45 and 60 FPS the counter matched the game, but above 60 it stayed at 60. On this ROM the frame table holds only about 60 rows, so counting rows can never read higher. The counter now uses the spacing between frames whenever there are 20 or more frames over at least 0.3 s and the app is still drawing, which is right at any frame rate.
- The layer note in the log now also shows `span=` (how many milliseconds the frames cover), so a wrong reading can be checked.
- Version 2.0.1 (versionCode 31).

## [2.0.0] - 2026-11-23

### Added
- **Sensor pinning ("Nifty" tab).** Ported from SwiftSense's Boost Sensors: while the governor runs, CoreGovernor keeps a listener registered on the chosen sensors (default: gyroscope) at a fixed fast sampling period, so the sensor hub runs them fast for every app. Events are received on their own display-priority thread with no batching. Releasing drops the hub back to the normal rate. Rates: Max, 200, 100, 50 and about 16 Hz. It can pause while the screen is off (on by default). The measured rate per sensor is published once a second. Settings are stored separately, so existing configs are untouched. Off by default.
- New **Nifty** chip on the Tuning screen with the on/off switch, rate, sensor choice, pause-while-screen-off, and the measured Hz per sensor.
- Manifest now declares `android.permission.HIGH_SAMPLING_RATE_SENSORS` (needed for rates above 200 Hz).
- Version 2.0.0 (versionCode 30). Includes the 1.12.14 drift-log change, which was never released separately.

## [1.12.14] - 2026-11-23

### Changed
- **CPU drift warnings are now a once-a-minute summary.** The kernel or system changing the CPU limits now and then is normal. The app still fixes each one immediately (that behaviour is unchanged), but it no longer writes a warning every few seconds. It now logs one INFO line per policy per minute with the number of times it happened. This also stops the drift lines from pushing useful lines out of the 400-line log buffer.
- Version 1.12.14 (versionCode 28).

## [1.12.13] - 2026-11-23

### Fixed
- **No FPS in apps that draw into a SurfaceView (Geometry Dash and many other games).** Neither the task callback nor the per-layer frame table sees those apps on this Android version. The helper now also reads SurfaceFlinger's whole-screen composition counter and the overlay uses it for any app where the other two methods give nothing. It works for every app, not for one game.
- **A burst of frames at app launch was read as 143 FPS.** The frame-spacing rate is now used only when the frame table is nearly full (100+ frames per second).
- **Empty frame tables now and then.** All `dumpsys` calls from the helper run one at a time, and a layer is only dropped after 3 misses in a row, so the number no longer jumps to 0 for a moment.

### Changed
- `Compare:` log line now also shows `screen=` (composition rate). Source name `sf-composition` is used when it is the one shown.
- Version 1.12.13 (versionCode 27).

## [1.12.12] - 2026-11-23

### Fixed
- **FPS flickered between values, 0 and "waiting".** When a screen was static the helper re-scanned every layer on each pass (about 11 `dumpsys` calls), so its numbers went stale and the overlay dropped back to the slow backup methods. Layer scanning now runs on its own thread; the main loop only re-measures the one chosen layer, twice a second.
- **Old app's FPS leaked into the next app.** Every reading is now tagged with its task, and only readings for the app on screen are used.
- **Apps other than the one game were not followed.** The helper's own focused-app detection now drives FPS for every app (except the system UI), so it no longer lags behind app switches. Once the helper has data, the old backup methods are not used any more, which also removes the "no package match" fallback noise.

### Changed
- FPS is lightly smoothed and refreshed twice a second instead of once.
- Log: the helper's notes are shown at most every 10 s, and `Compare:` now names the task.
- Version 1.12.12 (versionCode 26).

## [1.12.11] - 2026-11-23

### Fixed
- **FPS in games still read about 62 when the game ran at about 140.** The task callback can under-report in games, and the SurfaceFlinger layer measurement only ran when the callback was silent. The layer measurement now runs for every app all the time, and the app shows the higher of the two live values. Frame spacing is used for the rate whenever 20 or more frames are in the window, so it is not limited to 128 frames per second.
- This works for every app you open, not only one game: the helper follows the foreground task and re-picks its busiest layer.

### Added
- The Log tab (`FPS`) now shows a `Compare:` line every 8 s with the callback value, the layer value, the value shown and the layer used.

### Changed
- Version 1.12.11 (versionCode 25).

## [1.12.10] - 2026-11-23

### Fixed
- **FPS looked capped on high-refresh games (62 shown while the game ran at about 140).** SurfaceFlinger only keeps the last 128 frames of a layer, so counting frames in one second can never exceed that. When the buffer is nearly full the rate is now taken from the spacing between frames, and the best of the presented and ready timestamps is used.
- **FPS for every app, not only one game.** The helper now ranks all layers of the foreground app (newest first, SurfaceView layers first, up to 8), follows the busiest one, re-scans every 5 s or when it goes quiet, and refreshes the layer list right away when an app is launched fresh instead of waiting.

### Added
- The Log tab (`FPS`) shows a `Latency detail` line every 8 s with the layer used and the row counts, so numbers can be checked against another FPS meter.

### Changed
- Version 1.12.10 (versionCode 24).

## [1.12.9] - 2026-11-23

### Fixed
- **Game FPS fallback used the wrong layer names.** On this Android version `dumpsys SurfaceFlinger --list` prints a long debug dump (`RequestedLayerState{...}`) instead of plain names, so the whole debug line was passed as the layer name and SurfaceFlinger returned no frames. The real layer names (`package/Activity#id`, `SurfaceView[...]#id`) are now pulled out of those lines, helper layers (input sink, splash, letterbox) are skipped, and the busiest of up to 5 layers is used.

### Changed
- Version 1.12.9 (versionCode 23).

## [1.12.8] - 2026-11-23

### Fixed
- **Game FPS fallback found no layers.** The root helper now runs `dumpsys` by its full path (`/system/bin/dumpsys`), because the root helper process may not have a PATH.
- If the helper still has nothing fresh, the older kernel/SurfaceFlinger methods now take over instead of showing 0.

### Added
- The Log tab (`FPS`) now includes a short sample of what `dumpsys SurfaceFlinger --list` / `--latency` returned when no layer data is found, so the cause can be seen.

### Changed
- Version 1.12.8 (versionCode 22).

## [1.12.7] - 2026-11-23

### Fixed
- **FPS stopped in games (worked only in the launcher).** The system task-FPS callback is often silent or reports 0 for games. When that happens the helper now measures FPS from SurfaceFlinger present timestamps of the app's layers (SurfaceView layers first) and reports it as source `sf-latency`.
- The Log tab (tag `FPS`) now shows the watched task, helper errors, and which source is active (`task-callback`, `sf-latency` or `idle`).

### Changed
- Version 1.12.7 (versionCode 21).

## [1.12.6] - 2026-11-23

### Added
- **FPS now uses the same method as the Metric monitor.** A small root helper (`FpsDaemon`, started with `su` + `app_process` from this APK) registers a task FPS callback with the window manager for the focused app, so the FPS value comes straight from the system instead of parsing SurfaceFlinger dumps.
- The helper follows the focused task, stops when the overlay is hidden or the engine stops, and exits on its own if the app is killed.

### Changed
- The older kernel node / SurfaceFlinger counter / timestats methods are kept as automatic backups if the helper can't start or exits. The Log tab (tag `FPS`) shows which source is used and why a fallback happened.
- Version 1.12.6 (versionCode 20).

## [1.12.5] - 2026-11-23

### Fixed
- **FPS counter stuck at 0 on Android 16.** SurfaceFlinger lists the same layer several times (one entry per refresh-rate bucket) and the counter only read the last one. The entries are now added together, so the real frame count of the app is used.

### Changed
- Removed the slower per-layer `--latency` method, which returns no data on newer Android. FPS now uses one light query per second.
- Version 1.12.5 (versionCode 19).

## [1.12.4] - 2026-11-23

### Fixed
- FPS per-app method now gets real layer names (some Android versions print a long debug dump instead of names for the layer list).
- FPS log lines no longer repeat every second, and the Log tab now shows the raw frame data when it can't be read.

### Changed
- Version 1.12.4 (versionCode 18).

## [1.12.3] - 2026-11-23

### Fixed
- **FPS counter now works like other system FPS monitors.** It first reads the display's own frame counter (the kernel fps node, or SurfaceFlinger's global frame counter), which shows the real frame rate of whatever is on screen. The per-app layer methods from 1.12.2 stay as backups.
- The Log tab shows which source the FPS comes from.

### Changed
- Version 1.12.3 (versionCode 17).

## [1.12.2] - 2026-11-23

### Fixed
- **FPS counter stuck at 0.** FPS is now measured from the real frame present timestamps of the app's display layer (the same method other FPS monitors use). The old frame-counter method is kept as a backup.
- The Log tab (tag `FPS`) shows which method and layers are being used.

### Changed
- Version 1.12.2 (versionCode 16).

## [1.12.1] - 2026-11-23

### Fixed
- **FPS counter not updating.** If no frame layer matches the foreground app's package name, the counter now falls back to the busiest non-system layer instead of staying stuck.
- The FPS sampler now writes what it is tracking (or why it can't) to the Log tab, so problems can be diagnosed.

### Changed
- Version 1.12.1 (versionCode 15).

## [1.12.0] - 2026-11-23

### Added
- **Three overlay styles.** Tap the overlay to cycle compact, medium, detailed. Each style remembers its own position.
- **Medium overlay** with CPU, GPU, TEMP, FPS and PWR rings.
- **Detailed overlay** with per-cluster CPU rows, DDR (memory) frequency, FPS and PWR.
- **Memory (DDR) frequency monitor** (auto-discovered devfreq node).
- **FPS counter** for the foreground app.
- **Keep RAM at max frequency** (Tuning > Memory (RAM)). Off by default, "Only in Game mode" on by default. Released when the screen turns off, the option is switched off or the service stops.

### Changed
- Version 1.12 (versionCode 14).

## [1.11.0] - 2026-11-23

### Added
- **Smart split by component** (Tuning > Power): when power is over the limit, the heavier consumer (CPU or GPU) is throttled more than the lighter one, using each component's load and frequency as an estimate. A light per-cluster split inside the CPU cut shifts a small share to the busiest cluster. On by default, can be turned off.

### Changed
- The overlay CPU value and the Monitor chart now use the true average utilization of all cores instead of the busiest core.
- Version 1.11 (versionCode 13).

## [1.10.0] - 2026-11-23

### Added
- **Background opacity** slider (0–100%) that only fades the dark pill of the overlay. The old "Opacity" slider is now "Overall opacity".

### Changed
- Cheaper foreground app detection.
- Cheaper root file reads (shell built-ins with automatic fallback to cat).
- Version 1.10 (versionCode 12).

## [1.9.1] - 2026-11-23

### Added
- New Tuning chips: **Screen-off** and **Overlay**. Those cards now have their own filter, and Control shows only the control loop.

## [1.9.0] - 2026-11-23

### Added
- **Overlay position memory**: the floating overlay remembers a separate position for the compact and expanded styles, stored as permille (0–1000) of the free screen space so it always stays on screen.
- **Edge snapping**, horizontal and vertical **position sliders**, and a **Reset position** button in Tuning.

### Changed
- Generic MediaTek wording across the app.
- Version 1.9 (versionCode 10).

## [1.8.0] - 2026-11-22

### Added
- **Floating overlay** showing CPU, GPU, temperature and power. Compact strip by default, tap to expand; click-through mode with an "Unlock overlay" notification button; opacity slider; optional Game-mode-only display. Off by default, and it hides when the screen is off.
- Separate size sliders for compact and expanded styles (40% to 400%, clamped to the screen width).
- **Performance governor** as the default for all CPU policies (max-only pinning), with automatic fallback to powersave.

## [1.6.0] - 2026-11-22

### Added
- **Screen-off Power Saving (off by default)**: Configurable sleep-saving mode in **Tuning** (`screenOffSavingEnabled`, `screenOffDelaySec` 0–60 s, `screenOffExemptMusic`, `screenOffExemptCharging`). Uses dynamic `ACTION_SCREEN_OFF` / `ACTION_SCREEN_ON` broadcasts and `PowerManager.isInteractive` in `GovernorService` with zero screen-state polling. After the configured delay when not exempt, pauses the control loop and pins all CPU clusters and the GPU to their minimum frequencies/OPP index, re-checking exemptions every 10 s. On screen-on, resumes immediately and triggers the Normal-mode launch burst; disabling or stopping restores normal control or original governors cleanly.
- **Remembered Performance-Mode Clusters**: Persists per-policy `maxOnly`/`performance` pinning detection across app restarts so affected clusters switch immediately on startup without waiting for 3 min-reverts. Clears the saved flag and re-detects if pinned `min=max` stops sticking.

## [1.5.0] - 2026-11-22

### Fixed
- **Min=Max Pinning Under Performance Governor (`GovernorEngine`)**: Clusters switched to `maxOnly` / `performance` governor mode now write both `scaling_max_freq` and `scaling_min_freq` (using the same raise/lower ordering) and probe `scaling_min_freq` back after ~150 ms via `minWorksInPerformance`. When `scaling_min_freq` sticks under `performance`, CoreGovernor continues pinning `min=max` so big clusters hold full target clocks; if still reverted, it falls back to `scaling_max_freq`-only writes for that policy without leaving `performance` mode on `CpuDrift`.

## [1.4.0] - 2026-11-22

### Fixed
- **Max-Only Performance Governor Fallback (`GovernorEngine`)**: Added per-policy detection of consecutive `scaling_min_freq` reverts when `scaling_max_freq` sticks. After 3 consecutive min-reverts on a cluster, CoreGovernor automatically switches that policy to the `performance` governor (when present in `scaling_available_governors`) and pins frequency via `scaling_max_freq` only, preventing big clusters from getting stuck at minimum clock under kernels that ignore `scaling_min_freq`. Falls back to `powersave` min/max pinning if `performance` is unavailable or fails, and restores each policy's original governor on stop/exit.

## [1.1.0] - 2026-11-22

### Fixed
- **Single-Core Peak Scaling (`computeClusterLoadPct`)**: Added `useBusiestCore` mode (enabled by default via `cpuLoadUsesBusiestCore`) so each CPU cluster is graded by its busiest core rather than the average across all cores in the cluster. On 2-core big clusters (e.g., policy 6 / CPUs 6–7), a single pegged thread now registers as ~100% cluster load instead of ~50%, allowing `GovernorMath.selectFrequency()` to reach top clock frequencies cleanly.

### Added
- **Tuning Toggle (`CPU Load = Busiest Core`)**: Added a switch in the **Tuning** screen (persisted in JSON config and backups) to toggle between busiest-core grading (default) and the legacy cluster-averaged calculation.

## [1.0.0] - 2026-11-22

### Added
- **Single Persistent Root Controller**: Persistent `su` shell session (`RootShell`) with batched sysfs/proc reads and change-only frequency writes across all CPU clusters and GPU.
- **CPU Policy Control**: Automatic discovery of all `/sys/devices/system/cpu/cpufreq/policy*` clusters, locking governors to `powersave` and writing pinned `scaling_min_freq = scaling_max_freq` values.
- **OPP-Index GPU Control**: Parses `/proc/gpufreqv2/gpu_working_opp_table` (with fallback to `gpu_signed_opp_table` and `stack_working_opp_table`), normalizes lowest-to-highest ordering regardless of kernel index direction, and pins frequencies exclusively via `/proc/gpufreqv2/fix_target_opp_index` (restoring `-1` on stop/exit/crash).
- **GED GPU Load Probing**: Probes `/sys/kernel/ged/hal/gpu_utilization` and `/sys/module/ged/parameters/gpu_loading`, locking onto the first node returning changing utilization values.
- **Dual Modes & App Switching**: Independent Normal and Game mode profiles with per-cluster/GPU ranges, headroom, asymmetric ramp-up/ramp-down speeds, Normal-mode launch burst, UsageStats + root `dumpsys window` foreground detection, and an installed-apps Game Mode selector.
- **Stacked Temperature & Power Throttling**: Continuous thermal curves (`Linear`, `Gentle`, `Aggressive`) with sensor selection, reaction speed, and hysteresis, stacked with gentle window-averaged wattage throttling and unit/polarity calibration.
- **Presets, JSON Backup & Telemetry UI**: Five-screen Jetpack Compose interface (**Monitor**, **Tuning**, **OPPs**, **Apps**, **Log**), live multi-series history graph, copyable raw `/proc/gpufreqv2/gpufreq_status` debug view, boot auto-start receiver, and foreground service notification controls.
