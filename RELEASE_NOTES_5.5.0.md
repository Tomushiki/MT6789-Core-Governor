# CoreGovernor 5.5

Rooted CPU / GPU / power / thermal governor. This release bundles everything since 5.4.7: it is released as one version (5.5.0, versionCode 134) instead of separate 5.4.8 / 5.4.9 builds.

## Device profile instead of one phone's assumptions

- **Cluster names from real data.** The fastest policy is Big (Prime only when it has one core), the slowest is Efficiency, and anything between is Mid. Fixed 2100 / 2050 MHz thresholds are gone, so 2+2+2+2, 6-core and boot-capped SoCs are labelled correctly.
- **Every frequency source is merged.** `scaling_available_frequencies`, `scaling_boost_frequencies` and the hardware min/max become one OPP ladder. Kernels that only publish min/max no longer collapse to two steps.
- **Capability model.** Discovery records what the kernel actually exposes (kernel thermal engine, EAS, uclamp, cgroup v2, GED, gpufreqv2, KGSL, DDR devfreq, cpuset, lmkd). DDR discovery is skipped without devfreq, and a non-MediaTek GPU is read through KGSL devfreq.
- More battery gauges are found (`Battery`, `bms`, `mtk-gauge`, `battery_psy`, `max170xx_battery`, `fuel_gauge`), including the status node.

## Sensors you can trust

- **One measurement, counted once.** Thermal nodes update every 1-5 s while the loop ticks every 200-400 ms. A repeated value is no longer fed into the filters again: no more overshoot on the way up, no cut lingering after the temperature fell.
- **The scale is resolved per node.** A zone that reads Celsius, tenths or millidegrees is read correctly, and a zone that read 0 at discovery no longer locks the wrong divisor for the whole session.
- **Cutoff safety.** The hard CPU/GPU cutoff waits 1.5 s of sustained heat before slamming the floor, a stale hot reading still trips it, and a stale cool reading can no longer release it.
- **Comparable heat.** CPU and GPU heat share one temperature span, so the same temperature no longer looks hotter on the part with the lower cutoff.
- **Time-corrected smoothing.** A sample that spans several ticks is smoothed as if it were several ticks, keeping the filter's time constant in real time.

## Smarter frequency choice

- **Capacity-based selection** for CPU and GPU: load is placed in frequency space and snapped to a real OPP, instead of being mapped onto the OPP's index (which drifted on uneven ladders).
- **Cluster load** still uses the busiest core when one core is pinned far above the average, even in average mode.
- **Learned kernel floor:** when the kernel keeps raising `scaling_min_freq`, requests below it are raised after repeated refusals, and the floor is forgotten when a lower value is accepted again (or after 30 s).
- **Battery capacity units** (mAh / uAh / nAh) are resolved from the value instead of a fixed split.

## Scores in Telegram

- **"Send in Telegram"** copies your ready `#cgscore` post and opens the score channel directly - no share sheet, no choosing an app.
- **A device ID in every post** (`DevID`, a short hash; the raw value is never published) lets the app recognise its own score and keep one entry per device.
- **Correct rank total.** Your listed score is no longer counted twice: with one uploaded device it is "#1 of 1", not "1 of 2".
- **Upload timeline.** Your earlier posts are kept and shown under the rank, newest first, even though only the newest one is listed.
- Old posts without a DevID are grouped by device + SoC + ROM, so the existing test score is still recognised.

## Upgrading

- Same signing key needed to install over an older build.
- After installing 5.5, send your score once: from then on it carries your DevID and future uploads update the same entry.
- The score channel is read from its public preview; nothing extra has to be configured.
