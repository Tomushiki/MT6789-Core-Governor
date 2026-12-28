# CoreGovernor

**A root-powered CPU, GPU, thermal, power, overlay, memory, and diagnostics governor for MediaTek Android devices.**

CoreGovernor is designed for rooted MediaTek Helio G99 (`MT6789`) phones and compatible kernels that expose standard Linux `cpufreq` policies plus MediaTek `gpufreqv2` interfaces. It is a userspace controller: one foreground service samples the device, computes a safe target, and writes the target through a persistent root shell.

> **Current release:** 12.3.0 · version code 201  
> **Latest source and signed APK:** [GitHub Releases](../../releases)  
> **New users:** start with the [User Guide](USER_GUIDE.md).

---

## What CoreGovernor does

CoreGovernor owns the CPU/GPU frequency decisions while it is running. It discovers the device's actual CPU policies, frequency tables, GPU OPP table, thermal sensors, battery telemetry, and available governors instead of assuming a fixed vendor layout. It then combines workload demand with the selected profile, thermal state, power budget, calibration data, and Phoenix Boost policy.

The control loop is intentionally centralized. A persistent `su` shell is used for root I/O, avoiding a collection of competing daemons that repeatedly open and close privileged shells. CPU targets are written to the appropriate `cpufreq` policy nodes; GPU targets are mapped back to the kernel's real OPP indexes and written through MediaTek's `gpufreqv2` fix-target interface.

CoreGovernor does not replace the kernel's thermal protection. It adds a configurable userspace policy above the kernel and restores the governors, frequency limits, and GPU unpin state it changed when the service stops or recovers.

## Highlights in 12.3.0

- **Charging-speed telemetry:** while plugged in, the Minimal overlay power bar reports battery charging watts instead of `CHG`, with named and colour-coded speed bands: Slow, Moderate, Fast, Quick, Super, Ultra, and Extreme. A full battery is shown as `FULL`.
- **Phoenix Boost replaces Afterburn:** the game-panel Afterburn tile is now a Phoenix Boost switch. Afterburn's card, app list, per-game strength, alert pill, overlay dot, and session setting have been removed; Phoenix Boost is the supported adaptive boost path.
- **No artificial Safety Floor:** the old Safety Floor system has been removed. Throttling can now descend to 5% of the configured clock range unless Phoenix Boost is holding a calibrated base clock.
- **Faster startup:** opening the app reuses the hardware scan just completed and re-reads only the GPU table when possible.
- **Scan diagnostics:** the Logs tab reports the duration of each hardware-scan step, making slow or problematic vendor nodes easier to identify.
- **12.0/12.1 foundation:** Phoenix Boost uses calibration and a sustained watt budget to choose CPU/GPU ceilings, while the 12.0 release added app-usage history, extended calibration, and a more efficient energy sampler.

---

## Core control model

### CPU scaling

CoreGovernor scans every `/sys/devices/system/cpu/cpufreq/policy*` policy, reads `related_cpus`, discovers the available frequency ladder, and calculates utilization from `/proc/stat`. Each policy receives a target derived from its own load and the active Normal/Game profile. Writes are de-duplicated: a `scaling_min_freq`/`scaling_max_freq` pair is changed only when the target changes.

The control model supports:

- Independent CPU cluster ranges for Normal and Game modes.
- Configurable minimum and maximum percentages, headroom, ramp-up speed, and ramp-down smoothing.
- Launch Burst for short foreground transitions and sudden demand spikes.
- A selectable CPU base governor per policy, or Auto. Auto prefers `performance` when offered and falls back to `powersave`; an explicit governor is reasserted when the kernel changes it.
- A warning path for governors that ignore `scaling_min_freq`; in that case CoreGovernor writes the maximum safely and reports the limitation instead of pretending the minimum was applied.

### GPU scaling and real OPP indexes

Vendor GPU tables are not assumed to be ordered in either direction. CoreGovernor checks the available sources in this order:

1. `/proc/gpufreqv2/gpu_working_opp_table`
2. `/proc/gpufreqv2/gpu_signed_opp_table`
3. `/proc/gpufreqv2/stack_working_opp_table`

It parses each entry's real OPP index, frequency, and voltage, normalizes the table into a lowest-to-highest frequency array, and performs range selection and smoothing in position space. Only at write time is the selected position translated back to the kernel's real `oppIndex` and sent to `/proc/gpufreqv2/fix_target_opp_index`.

The GPU path also discovers available devfreq governors and can verify whether a selected governor actually follows requested clocks. Auto can test candidate governors on kernels where repeated overrides are unreliable. When CoreGovernor stops, it writes `-1` to release the GPU pin and return control to normal kernel DVFS.

### Demand, thermal, and power limits

The controller combines workload demand with several independent limits:

- CPU utilization per policy and GPU utilization from GED nodes.
- Thermal readings from vendor thermal zones and battery temperature.
- Battery current, voltage, and calculated power draw.
- Normal/Game frequency ranges and headroom.
- Thermal throttling curves with configurable start/full-strength temperatures, response speed, recovery hysteresis, and separate CPU/GPU reductions.
- Rolling-average power throttling with sustain time, calibrated unit scale, polarity handling, step-down cuts, and slower recovery.
- Phoenix Boost's calibrated base clocks and sustained watt budget.

The most restrictive applicable cap wins. In 12.3.0 there is no separate Safety Floor override: ordinary throttling may reach 5% of the configured range, while Phoenix Boost can preserve its calibrated base clock when active.

### Phoenix Boost

Phoenix Boost is the current adaptive boost system and is off by default. It uses calibration data and a sustained power budget to establish a base clock for the CPU and GPU, then raises ceilings as workload requires. Under a power limit, it selects ceilings from the calibrated device model and current load; smooth power limiting and its normal slice behavior stand down while Phoenix Boost owns that decision.

Ceilings fall immediately when the device exceeds the budget and recover one step at a time to prevent oscillation. Phoenix Boost is intended to replace the older Afterburn workflow and is the system to configure for game-focused sustained performance.

---

## Modes, apps, and startup

CoreGovernor has separate Normal and Game profiles. Game mode can be selected manually, chosen automatically from the configured game list, or detected through `UsageStatsManager` with a root `dumpsys window` fallback. The foreground transition path supports Launch Burst so a new game or heavy app can receive a short controlled ramp without permanently raising the steady-state budget.

The app can start the governor on boot. On app open, the current release reuses the hardware scan that was just completed and performs only the GPU-table refresh when possible, reducing startup latency and redundant privileged reads.

---

## Overlay and monitoring stack

The overlay system is modular and can be enabled from Quick Settings or **Tuning → Overlay**:

- **Minimal overlay:** per-core CPU bars and a GPU bar, with height representing clock position and colour representing load.
- **Power bar:** a wattage bar with charging-speed labels and colour bands while plugged in; it can show session peak scaling.
- **Temperature bars:** CPU/GPU and battery temperature readings with independent visibility controls.
- **Mini FPS pill:** a draggable, optional FPS indicator with separate portrait/landscape positions, edge snap, dimming, touch-through, and game-only behavior.
- **Flagship/game HUD:** a larger tactical panel with CPU/GPU metrics, mode controls, brightness and volume controls, quick toggles, FPS/network/status information, and shortcuts into Home, HUD editing, and Tuning.

Overlay settings are independent of the control loop. Touch-through, visibility, size, position, and landscape configuration can be adjusted without changing frequency policy.

The Monitor, Metrics, OPPs, and Logs screens provide the supporting diagnostics:

- Live CPU/GPU load, clocks, temperatures, power, and current mode.
- Saved game sessions with power, temperature, FPS, FPS-per-watt, and estimated work-per-watt graphs.
- A parsed GPU OPP table and copyable raw `gpufreq_status` output.
- Timestamped, filterable, copyable logs, including per-step hardware-scan timing.

---

## Energy, memory, and system tuning

### Energy controls

The Energy area includes optional Hardware Composer priority and experimental background-app demotion. Background demotion restores eligible apps when they return to the foreground and tracks threads created while an app is demoted. FramePacer, Game Thread Controller, launcher pinning, and related game controls remain separate from the deprecated foreground-priority system.

### Memory controls

The Memory area is divided into Usage, Swap, Kernel, and LMK pages:

- RAM, cache, swap, and saved-setup-on-boot status.
- ZRAM size and algorithm, ZRAM writeback monitoring, swap files, zswap, compressors, pool settings, and priority order.
- `vm.swappiness`, VFS cache pressure, `min_free_kbytes`, dirty ratios, kswapd/kcompactd pinning, throttle relief, ART compile-core limits, and DEX optimization management.
- lmkd pressure-stall thresholds, free-swap and swap-use limits, thrashing/downgrade controls, kill timeout, heaviest-task behavior, min-free levels, and Stock/Relaxed/Aggressive presets.

### Calibration, presets, and backup

Calibration accounts for device-specific CPU/GPU power behavior and vendor telemetry units. Presets can be named and exported/imported as JSON through Android's Storage Access Framework. Autosave keeps recent configuration snapshots and can restore saved memory or governor settings after boot. Legacy configuration keys from older versions are tolerated and ignored where the associated feature has been removed.

---

## Requirements and compatibility

- A rooted Android device with a working `su` implementation, such as Magisk, KernelSU, or APatch.
- Android 12/API 31 or later.
- MediaTek Helio G99 (`MT6789`) is the primary tested target.
- Compatible devices must expose `cpufreq` policy directories under `/sys/devices/system/cpu/cpufreq/` and MediaTek `gpufreqv2` nodes under `/proc/gpufreqv2/`.
- A kernel with readable frequency tables, GPU OPP data, thermal zones, and battery current/voltage telemetry.

Vendor kernels differ in node names, units, sign conventions, OPP ordering, and governor behavior. Use **Tuning → Power** calibration and **OPPs → Raw `gpufreq_status`** when readings appear inverted or scaled by 1,000×.

CoreGovernor assumes it is the only active frequency writer. Disable other CPU/GPU tuners, thermal modules, or kernel-manager profiles that write the same `cpufreq`, `devfreq`, or `gpufreqv2` nodes while CoreGovernor is active.

---

## Installation

### Install the signed APK

1. Download the APK from [Releases](../../releases).
2. Install it through a file manager or with ADB:

   ```bash
   adb install app-release.apk
   ```

3. Open CoreGovernor and permanently grant root access when the root manager prompts.
4. On Android 13+, allow notifications so the foreground service can remain visible and active.
5. Grant Usage Access from the Apps screen if you want immediate foreground-app detection; otherwise the root window-manager fallback is used.
6. Start conservatively: confirm Monitor telemetry and calibration before enabling Game mode, Phoenix Boost, aggressive thermal curves, or memory changes.

### Build from source

The project uses Gradle Kotlin DSL and the Gradle wrapper. The release configuration targets Android SDK 36, compiles with SDK 37.1, uses Java 11 source compatibility, and the release workflow runs on JDK 17.

```bash
git clone https://github.com/Tomushiki/MT6789-Core-Governor.git
cd MT6789-Core-Governor

# Run the unit-test suite
./gradlew :app:testDebugUnitTest

# Build a debug APK
./gradlew :app:assembleDebug
# app/build/outputs/apk/debug/app-debug.apk
```

For a signed release build, provide the signing environment expected by `app/build.gradle.kts`:

```bash
export KEYSTORE_PATH=/path/to/release-keystore.jks
export STORE_PASSWORD='your-store-password'
export KEY_ALIAS='upload'
export KEY_PASSWORD='your-key-password'
./gradlew :app:assembleRelease
# app/build/outputs/apk/release/app-release.apk
```

Do not commit keystores, passwords, or `.env` secrets. The release signing configuration is intentionally kept in the project because it is required by the Android build and release workflow.

---

## Safety and recovery

> **USE AT YOUR OWN RISK — NO WARRANTY.**

CoreGovernor writes privileged CPU and GPU controls. Incorrect ranges, unsupported OPPs, kernel bugs, simultaneous tuning daemons, or disabled thermal/power protection can cause instability, thermal shutdowns, battery drain, data loss, or crashes. Do not use it to bypass physical device limits, and do not enable aggressive settings until telemetry and calibration are confirmed.

The service records the original governors and limits it changes, restores CPU policy values on stop, and unpins the GPU with `-1` during normal recovery. A crash or forced reboot can still leave vendor-specific state behind, so reboot and check the kernel manager if a device behaves unexpectedly. Keep a recovery path available before experimenting with kernel nodes or memory settings.

---

## Contributing

Issues and device-compatibility reports are most useful when they include:

- Device model, Android version, kernel version, and root implementation.
- CoreGovernor version and active profile/settings.
- The OPPs raw status output and relevant Logs entries.
- Whether another tuner, thermal module, or kernel manager was active.
- Reproducible steps and whether the problem survives a reboot with CoreGovernor disabled.

Run the unit tests before opening a pull request. New source files should retain the project license header and avoid assuming a fixed cluster count, OPP order, thermal-zone name, or vendor unit convention.

## License

CoreGovernor is licensed under the **GNU General Public License v3.0**. See [LICENSE](LICENSE). Forks, modified versions, and redistributed APKs must provide the corresponding source under the GPL-3.0 terms.
