# CoreGovernor User Guide

A plain-English guide to what each part of CoreGovernor does and how to start. Exact steps and values vary by device, so treat the suggested setups as starting points and adjust them while watching the Monitor screen and the overlay.

## 1. First start

1. Install the app and open it. Allow root (superuser) access when your root manager asks.
2. On Android 13 and later, allow Notifications so the service is not killed.
3. Go to the Monitor screen and start the governor. The overlay and the controls only work while the service is running.
4. Optional: in the Apps tab, grant Usage Access so the app can notice game launches instantly.

## 2. The screens

- Monitor: live CPU and GPU frequencies, load, temperature and power. Start and stop the service here and switch between Auto, Normal and Game.
- Metrics: history graphs for power, temperature, FPS, FPS per watt and work per watt, plus saved game sessions (see section 7c).
- Energy: on-device learned power curves, live estimated vs measured power, and the opt-in Efficiency governor (see section 7d).
- Tuning: all the settings explained below.
- Memory: RAM and swap status, ZRAM, swap file, zswap, kernel memory tuning and the low-memory killer on four pages (see sections 7q to 7r3).
- OPPs: the list of GPU speed steps your device reports. Useful for troubleshooting. Turn on Always pause on open if you want this screen to start paused every time.
- System: your overall device rating and the process monitor (see sections 7f and 7g).
- Apps: choose which apps count as games.
- Resources: a Task Manager style Performance page (CPU tile plus a per-core grid grouped by core size with active frequencies, memory with swap pills, disk, network and a GPU block with utilization and scaled clock graphs plus live/average history) and a Processes page with per-app CPU, memory, disk and network columns (see section 7g). The long CPU/GPU/temperature/power history graph lives at the bottom of Performance.
- Control: per-app background rules, wake-up limits, freezing and app priority (see section 7p).
- Log: what the governor has been doing, with timestamps. Check it to see whether things are working.

## 3. Normal mode and Game mode

CoreGovernor keeps two separate profiles.

- Normal mode is for everyday use. It stays efficient and ramps up when you need it.
- Game mode is for the apps you select. It usually allows higher minimum speeds and less throttling.

In Auto, the app switches to Game mode when a selected app is in the foreground. You can also force Normal or Game from the Monitor screen. In Tuning, the mode you are editing is shown in the setting names, so check which one you are changing.

## 4. Frequency settings

- Minimum and Maximum Frequency (CPU clusters and GPU): the allowed range. The governor never goes outside it. A higher minimum feels smoother but uses more battery. A lower maximum runs cooler.
- CPU/GPU Load Headroom: how much spare capacity to keep. Higher headroom raises clocks earlier, so it is smoother and uses more power.
- Ramp-Up Speed: how fast speeds climb when load rises. Faster feels more responsive.
- Ramp-Down Speed: how fast speeds fall when load drops. Slower keeps performance steady but wastes some power.
- CPU Load = Busiest Core: grades each cluster by its busiest core. Leave it on if one heavy thread should make the cluster speed up.
- Poll Interval: how often the governor checks the hardware. Keep the default unless you have a reason.
- Adaptive polling (on by default): when the phone is idle and calm for a couple of seconds, the governor checks the hardware a little less often to use less battery and CPU. It starts at twice your Poll Interval and grows towards the Calm stretch limit in the Tuning tab (200-1500 ms, about 800 ms by default). It returns to your Poll Interval instantly when you touch the screen, open or switch apps, start a game, load rises, a real CPU/GPU spike appears, or throttling starts, so performance is not affected. Turn it off if you want the governor to always check at the Poll Interval. Touch detection is enabled automatically while Adaptive polling is on (as well as by Smart app profiles or Adaptive refresh rate), and touch also makes the foreground app check react faster right away for a short moment.
- CPU base governor / GPU base governor (9.3.1, Tuning > Control): Auto keeps the standard behavior (CPU `performance` if offered, otherwise `powersave`; GPU `performance` if offered, verified against requested GPU speeds). Or choose a governor your phone actually offers and CoreGovernor will apply and keep that choice, with frequency limits still applied on top. If the kernel ignores `scaling_min_freq` under your chosen CPU governor, CoreGovernor writes only max and shows a warning; `powersave` keeps the CPU slow. A failed write is shown in Tuning and retried after 750 ms. Changing either setting while running applies at once. For GPU, Auto also checks available governors after repeated speed overrides and may test `performance`, `dummy` and `simple_ondemand` for 30 active seconds each, saving the best choice for the current kernel.
- Normal Mode Launch Burst: a short boost when you open an app or when load suddenly spikes, so apps open quickly. A sudden GPU spike can also start a short GPU-only boost (still subject to thermal, power, battery and temperature limits).
  - Launch burst gates (v5.5.5): two independent switches right under the burst settings. "No burst on low battery" skips bursts at or below a battery % you choose (only while on battery). "No burst when hot" skips bursts at or above a temperature you choose (resumes about 2 C lower). Both are off by default.

## 5. Protecting your phone

Two throttling systems work together. Whichever asks for the lower limit wins.

Temperature throttling
- Throttle Start Temperature: where it begins to hold the phone back.
- Full-Strength Temperature: where the reduction reaches its maximum.
- CPU Max Reduction and GPU Max Reduction: how much it can cut at full strength.
- Thermal Reaction Speed and Recovery Hysteresis: how quickly it reacts, and how far the phone must cool before it lets go.
- Charging-aware thermal (off by default): optionally lowers Throttle Start Temperature by `0–5 °C` while plugged in or charging to compensate for charger heat.

Power throttling (controls battery discharge draw only, released while charging)
- Power Budget Limit: the average watts the phone may draw.
- Sustain Time Above Limit: how long the draw must stay over the limit before it reacts.
- Throttle Step Size: how much it cuts each step.
- Slow Release Step: how gently it recovers once draw is back under budget.
- Wattage Averaging Window: how many samples are averaged, so short spikes are ignored.

Safety Floor Cap: throttling never pushes speeds below this percentage of your range.

If wattage readings look inverted or 1000 times too large or small, use the calibration options in the power section.

## 6. Extras

- Screen-off power saving (off by default): after a delay with the screen off, the app drops the CPU and GPU to their lowest speeds. If the GPU base governor in use blocks the lowest clock (for example `performance`), it temporarily switches to the saved original governor for sleep and returns to your choice on wake. It can stay normal while music plays or while charging.
- GPU tuning info (9.3.1, Tuning > Control): shows the discovered GPU devfreq node, current governor and available governors. If the phone has no GPU devfreq governor node, GPU control still works through the real OPP fix node.
- Start Automatically on Boot: starts the governor after the phone restarts.
- Restore last state after reboot (on by default): if the governor was running when the phone restarted, it starts again by itself once Android finishes booting, even with Start Automatically off. It only stays off after you press Stop. It starts after Android's boot is complete, which is before you open any app, but not before the phone is unlocked the first time if you use a PIN or pattern.
- Background keep-alive (Tuning > Control): turns off Android battery optimization for CoreGovernor so the system does not stop it in the background. Tap Allow background activity. With root it works without a prompt; otherwise Android asks you to confirm. The pill shows UNRESTRICTED when it is done.
- Presets: Balanced, Cool & Efficient and Sustained Gaming are built in. You can save your own and export or import everything as a JSON backup.

## 7. Floating overlay

A small always-visible strip showing CPU, GPU, temperature and power. It is off by default and only shows while the service is running.

- Enable overlay: turns it on.
- The compact strip shows CPU, GPU, FPS, temperature and power. Tap it to cycle to the medium and detailed styles.
- Quick Settings tile: add the Overlay tile from the tile editor in the Quick Settings panel. Each tap goes Off, Compact, Expanded, Detailed, Off. It works even with Click-through on.
- The power reading on the overlay is a fast live value (it follows the newest samples). The averaged value is still what the power limit uses.
- Click-through: touches pass through the overlay. Use the Unlock overlay button in the notification to move it again.
- Show only in Game mode: hides it in Normal mode.
- Opacity, Compact size and Expanded size: change how it looks. Portrait and landscape each keep their own overlay sizes (as well as positions), and the sliders automatically edit the orientation you are currently holding. The overlay always stays on screen.
- Horizontal and Vertical position: each style remembers its own position per orientation. It snaps to the screen edges when you drag it. Press Reset position to bring it back without changing your sizes.
- Show CPU / GPU temperatures (on by default): adds live CPU and GPU temperatures to Compact, Expanded and Detailed overlays (using `SoC` if a phone has no separate GPU thermal zone). You can pick specific thermal zones in Tuning > Overlay or leave both on Auto. Turning it off brings back the 4.3.1 layout, and it never changes the main sensor used for thermal throttling.
- Overlay extras (5.1.0, all off by default in Tuning > Overlay):
  - **Show game server ping**: shown only while a configured game from the Apps tab is in the foreground. Measures RTT and jitter (`±ms`) to the game's busiest active socket (green under 60 ms, amber under 120 ms, red above, or `-- ms` if idle).
  - **Show RAM usage**: displays used RAM % (and used/total in Detailed view) from `/proc/meminfo`.
  - **Show battery percentage**: adds battery charge % and a charging indicator across all overlay styles.
  - **Show FPS sparkline**: renders a lightweight 60-sample FPS trend curve with a 1% low readout.


## 7b. Nifty features: sensor pinning

Some phones read the gyroscope slowly until an app asks for faster data. This option keeps the chosen sensors (gyroscope by default) running at a fast, fixed rate for every app, so aiming and tilt controls respond quicker. It needs no root.

- Pin sensor refresh rate: turns it on. It runs while the governor service is running.
- Only pin while in a game: holds the sensors at the chosen rate only while a game (Game mode) is running, and releases them otherwise to save idle power.
- Rate: Max asks for the sensor's fastest rate. Lower rates use less battery.
- Sensors: pick which motion sensors to pin. At least one stays selected.
- Pause while the screen is off: releases the sensors when the screen turns off. On by default.
- The card shows the measured Hz per sensor, so you can see whether it worked. The hardware limit shown next to it is what the sensor reports as its maximum.

## 7c. Metrics tab: performance and efficiency graphs

The Metrics tab shows how the phone behaves over time, so you can see what a tuning change did.

- Power, temperature and FPS are drawn together. Each line has its own scale, written under the graph. Charging or plugged periods draw as a dashed amber line on the power graph and are excluded from average watts, peak watts, total Wh, FPS/W, and Work/W.
- FPS per watt is how many frames you get for each watt drawn. Higher is better.
- Work per watt is an estimate of how much the CPU and GPU did per watt. It is not a benchmark, so only compare it on this phone, and use it to compare settings against each other.
- Drag on a graph to read the values at that moment. The same moment is marked on all graphs. Double-tap to clear.
- Live 5m, 15m and 30m choose how far back the live graphs go. History is kept only while the app is running.
- Game sessions are saved automatically when a game from the Apps tab is in the foreground for at least 20 seconds. Tap a saved session to open it, and use the bin icon to delete it. The newest 40 are kept.
- FPS is only measured while the overlay is turned on (any style), so turn the overlay on if the FPS graphs are empty.
- Peak power, minimum power and energy used are shown as tiles. Charging time is left out of them, and a 0 W reading is ignored for the minimum.
- Ratios stay blank when there is no FPS reading or the power reading is near zero. If power numbers look wrong, use the calibration options in the power section.

A good way to use it: play the same game for a few minutes with one setting, change one thing in Tuning, play again, and compare the two saved sessions (FPS/W, 5% low, peak temperature).

## 7d. Energy tab: Battery health estimator, learned power model, and efficiency governor

CoreGovernor estimates your battery's real usable capacity and passively learns how much power each CPU cluster and the GPU draw on your specific phone.

- **Battery card & Capacity estimation:** integrates charge and discharge flow across uninterrupted segments of at least **8% change** and **3 minutes** (resetting if interrupted or plugged/unplugged), rejecting outliers and combining charge + discharge segments over time. Shows estimated mAh/Wh, State of Health (with optional manual design capacity override), remaining Wh, smoothed time remaining / to full, OS charge-counter second opinion, and session/lifetime In & Out totals.
- **Learn power model (on by default):** records ~1 Hz samples while the screen is on and the phone is discharging (skipping charging/plugged periods and a 5-second settling window after unplugging). High confidence across most frequencies and apps takes several hours of everyday use and gaming.
- **Efficiency governor (off by default):** once enabled, it uses the learned power/performance model to pick lower-energy frequencies inside your allowed min/max bounds and thermal/power caps whenever confidence is above your chosen threshold. Exploration probes only run while discharging. If it sees an FPS drop or overload, it backs off immediately and falls back to standard scaling.
- **Modes:** *Balanced* targets best work per watt, *Aggressive saver* leans toward lower power draw, and *Performance-first* guards responsiveness and frame rate.
- **Export / Reset:** copy `power_model.json` to the clipboard or reset either the learned power model or battery capacity estimate at any time.

## 7e. Smart app profiles and Adaptive refresh rate (Energy tab)

**Smart app profiles** (off by default). Turn it on in the Energy tab and use your phone normally. It needs hours of use to learn: light apps (reading, chat) slowly get a lower clock ceiling, heavy apps keep or get higher clocks. Pick Conservative, Balanced or Aggressive. In the Apps tab each app has "Smart profile": Auto, Locked (freeze what was learned), Override (Light / Moderate / Heavy) or Never touch, plus a reset. Thermal limits, your caps, pins, manual profiles and Game mode always win, and any sign of high load or a touch restores full speed at once. Learning only runs while the feature is on.

**Adaptive refresh rate (off by default).** Lowers the refresh rate when you are not touching the screen and returns to the highest on touch. It needs root and may behave differently on some ROMs: use Test switch first. If switching cannot be verified three times it turns itself off. Your original refresh-rate settings are restored when you turn it off or stop the service. Videos and games stay at the active rate.

**Screen-off power analysis (on by default).** The Energy tab shows how much battery the phone uses with the screen off (periods of 3 minutes or more, not charging): drain per hour, deep-sleep share, a standby estimate and a verdict. If drain is high or deep sleep is low, the wake-source lists show the kernel sources and apps that kept the phone awake. Data needs the service running; give it a night to be meaningful.

## 7f. Device rating and sharing sessions

- The System tab shows one score from 0 to 100, made from performance, efficiency, power draw, thermals, idle load and standby drain. It needs about 30 minutes of unplugged use before it appears, and charging time is never counted.
- Use it to compare settings on the same phone (play the same way, change one thing, check whether the score goes up). To compare different phones, only do so when the usage is similar. The confidence label tells you how much data is behind the number.
- Share rating sends a short text you can paste into a group. Reset clears the collected data.
- In the Metrics tab, open a saved session and use Share summary (text) or Save CSV (the raw data file).

## 7g. Resources: Performance and the process monitor

- The Resources tab has two pages. **Performance** shows CPU, memory, disk and network tiles; tap a tile to enlarge its graph. At the top, a **Hardware card** identifies the chipset (matched against a built-in list of MediaTek, Snapdragon, Exynos, Kirin, Tensor and Unisoc SoCs), its process node, the GPU model, the CPU core layout with core count, and the RAM type with installed capacity. The big CPU card lists every logical core, grouped by its size block (Efficiency / Performance / Prime), each with its own utilization and the cluster's active frequency. The **GPU block** shows the GPU model (e.g. ARM Mali-G57 MC2), current load, the average and peak over the visible window, the active clock, a fixed 0–100% utilization graph and a separate clock-speed graph scaled from 0 to the GPU's maximum clock (or the highest clock in view), so the clock line scales with the real MHz steps. The longer CPU/GPU/temperature/power telemetry history graph is at the bottom of the page (it used to be on the Monitor/Home page). The **Memory** summary tile is split into two halves: RAM (memory %) with its own sparkline on top and Swap with its own amber sparkline below, so both show their recent trend instead of just text. When the Memory tile is enlarged, a `Swap used / total GB` line appears under the memory graph, and the RAM card below also shows **Swap used** and **Swap total** pills; the old duplicate Biggest processes list was removed because the Processes page lists them.
- **History selector (top of Performance):** choose **Live 90 s**, **5 min** or **10 min**. The 5/10-minute options keep a ring buffer that evicts the oldest samples as the limit is reached, survives switching tabs and sub-pages, and is saved to disk and restored on the next app launch, so the graphs are already populated (including the GPU clock history). Live mode keeps only the short scrolling window and does not save history.
- **Processes** lists apps and system processes by CPU use (percent of one core) and memory, plus per-app **Disk** and **Network** throughput. Tap the CPU, Mem, Disk or Net header to sort. It only samples while the page is open, the app is in front and the screen is on, and refreshes about every 2 seconds. Disk comes from `/proc/<pid>/io` and network from per-UID counters (xt_qtaguid, with a uid_stat fallback); both need the root shell the rest of the monitor uses.
- An app is marked as a culprit when it stays busy in the background for about 30 seconds. Pick the sensitivity with the High, Medium and Low chips.
- Tapping a row stops an app with root (after you confirm). It may start again by itself. Core system processes, root processes, daemons, your launcher, keyboard and dialer, this app and the app on screen are protected and cannot be stopped.

## 7h. Boot guard

If the governor does not stay running for a minute after an automatic start at boot, 3 times in a row, the next automatic start is skipped once, and Tuning > Control shows a short note. Start it by hand from the Monitor screen. A stable run clears the note.

## 7i. Staying alive, Afterburn toast, languages and updates (3.5.0)

- **Protect from being killed (root).** Tuning > Control. On by default. Keeps CoreGovernor and its root helper from being killed by the system and restarts the service if it dies while the governor is meant to be running. The status line shows what is applied (for example oom_score_adj, whitelisted, standby, phantom killer, watchdog). Switching it off restores the system settings it changed. If your phone still kills the app, also allow background activity in the app's system settings.
- **Afterburn toast.** A short pill at the top of the screen when Afterburn starts boosting a selected app. It never takes touches. Needs the overlay permission. Switch: Tuning > Afterburn > Afterburn toast.
- **Language.** System tab > Appearance > Language. Available: English, Bahasa Indonesia, Español, Português (Brasil), Русский, Türkçe, हिन्दी, العربية, Français, Tiếng Việt and فارسی (Arabic and Persian are right-to-left). Changes apply at once. Every screen is translated, including Dex optimization, Autosave, the GT Boost HUD and the Memory tab (8.0.0).
- **Updates.** Turn on "Include pre-releases" if you want test versions. If GitHub says you are rate limited, the message tells you when to try again.

## 7j. Stutter Hunter (Tuning > Power)

- **What it does:** While a game from your Games list is in the foreground with the screen on and the governor service running, Stutter Hunter learns that game's normal FPS (ignoring the first 20 seconds and zero readings). Once at least 120 healthy seconds have been learned, a sustained dip below your sensitivity triggers a quick background CPU check.
- **Notify only vs Stop apps:** Defaults to **Notify only**, which logs and lists the culprit without stopping anything. **Stop apps** runs `am force-stop` with root, enforces cooldowns and session caps, and checks 6 seconds later whether FPS recovered (if stopping an app did not help, it is skipped for the rest of the game session).
- **Safety:** Thermal throttling, power throttling, or 90%+ GPU load skips hunting. Own app, foreground game, launcher, keyboard, dialer, system apps, protected processes, and apps in your **Whitelist** are never blamed or stopped.

## 7k. Session Comparison, Full Details & Tweak Impact Ranking (Metrics tab, 4.0.0)

- **Settings snapshot:** Every new game session saves a compact snapshot of all active tuning settings at launch. If you tweak settings while playing, the session is marked `MODIFIED` while keeping the original start snapshot.
- **Keep sessions:** Tap the bookmark icon on any saved session (or in Full Details) to mark it `KEPT` so automatic 40-session cleanup and default Delete All will not delete it.
- **Full details:** Open any saved session and tap **Full details** (or **Details** in the session list) to inspect `1% low`, `Median`, `5% low`, frame stability (±10%), time throttled by heat/power, time above a chosen temperature threshold (`42/45/48/50 °C`), and the full settings snapshot.
- **Compare 2–4 sessions:** Tap **Compare** above the session list, pick 2 to 4 runs, and view side-by-side deltas against baseline A, shared-timeline overlay graphs for FPS, watts and temperature, only the settings that changed, a plain-language verdict, and fairness warnings (for charging, mismatched duration, or different games). Use **Export** to share a text summary.
- **Tweak impact ranking:** Once a game has sessions with varying settings, the Metrics tab ranks the best and worst setting changes with session counts and a **Low** confidence label whenever fewer than 3 sessions back a value. Tap **Weights** to adjust the composite score formula.

## 7l. Auto-Tune Per Game & Per-Game Profiles (Apps tab, 4.0.0)

- **Per-game overrides:** In the **Apps** tab, tap **Auto-tune & game profile** under any selected game to set custom Game-mode power limits, thermal throttle start temperatures, or Afterburn strength for that game alone (capped safely by your global limits).
- **Trial-based Auto-Tune (off by default):** Enable it per game and choose **Suggest only** (shows the next candidate change for you to tap Apply) or **Auto-apply**.
  1. Play an unplugged session of at least your configured minimum minutes (default 8 min) so Auto-Tune records a clean baseline.
  2. Candidate tweaks are applied only when a game starts—never mid-session. Short, charging, or mid-session-edited runs are ignored automatically.
  3. Safety checks revert and block any candidate that hits thermal limits, excessive power throttling, or a >15% drop in 5% low FPS.
  4. Lock individual tweaks you want untouched, inspect every trial in the **Trial Journal**, or use **Reset to baseline**, **Revert to my settings**, or **Re-tune** at any time.

## 7m. Battery wear calculator (Energy tab, 4.4.0, refined 6.1.1)

CoreGovernor estimates how fast your battery is wearing out from the temperature, charge level, power draw and depth-of-discharge readings the service already logs every minute (nothing is uploaded and no extra timers run). Numbers are **estimates** built to help compare charging and gaming habits rather than exact lab measurements.

- **Your wear (24h / 7d / 30d):** once at least 6 hours are logged in a window, shows an estimated monthly and yearly wear pace, an A–E habit grade, rough months until 80% health, a breakdown of what drove that wear (heat, staying near 100%, fast or hot charging, heavy drain, deep cycles), and up to three top tips with estimated monthly savings.
- **Two temperature curves (6.1.1):** calendar aging keeps the strong Arrhenius curve (about twice the wear per +10 °C), while cycle aging uses a weaker one (about 1.4x per +10 °C), so a warm gaming session is not counted twice. Hot charging adds only a mild extra factor because it already stacks on the heat factor.
- **Cross-check from battery % (6.1.1):** under **Cycles / day** a small "from battery %" figure shows the cycles implied by how much the charge percentage moved. When the two differ by more than 30%, a note points it out, and over the last two days the power-based cycles are gently blended toward the percentage-based ones.
- **Stale power readings (6.1.1):** a single power reading is held for at most 3 minutes of an interval; the rest of a longer interval only counts for calendar aging, never for cycle wear.
- **Short windows are shrunk toward a typical day (6.1.1):** with little data the estimate is pulled toward a default 1 cycle/day, 32 °C, 85% charge limit scenario, fully trusting your own measurements at 120 observed hours. The yearly figure and months-to-80 projection are shown only when Confidence is Medium or High; otherwise they read "collecting".
- **Off-service gaps:** time while the service was stopped is shown as unobserved gaps and is never counted as wear; if coverage is low, Confidence stays at Low.
- **What if simulator:** adjust charge limit, charger watts, typical temperature, daily cycles and overnight charging to see how habit changes alter your estimated monthly wear and compare against your recorded baseline.
- **Reset wear data:** clears the 90-day wear log without touching your battery capacity estimate or governor settings.

## 7n. Battery calibration and history (4.5.0)

- **Calibrate once, it is kept.** Charge from under 50% up to 100% one time. You do not need to keep the screen on or the phone untouched: gaps are bridged, a short unplug is forgiven, progress survives a restart, and you can unplug at 100% (the result then counts a little lower). A later charge refines the first result instead of replacing it. The discharge curve builds up by itself while you use the phone on battery, across as many unplugs as it takes.
- **Capacity and health:** the calibrated capacity is the reference for the estimated capacity and SoH; discharge and charge segments then refine it. Segments cut short are kept when they cover at least 5%.
- **History sessions** now show Wh moved, temperature, estimated wear and its main cause, and "Charged" and "Used" are no longer swapped.

## 7o. Live battery current and voltage (4.5.1)

- The Battery card at the top of the Energy tab now shows **Battery current** and **Battery voltage** live, next to charging speed / usage and temperature.
- Current is signed: **+ while charging** (into the battery) and **- while discharging** (out of the battery). The sign follows the detected charge state, so it is the same on every phone whatever the kernel reports. Plugged in and full shows the small trickle without a sign.

## 7p. App Control tab (4.6.0, lmkd protection 4.6.1)

Turn on **Control background apps**, then tap an app to set its rules. Everything is off until you switch it on, and turning it off puts everything back.

- **Priority.** *Favorite* and *Preferred* apps stay out of Doze, keep background rights, get a low kill rank and are never stopped, frozen or held by this tab, the memory guard, Stutter Hunter or the charge sleep guard. Favorite is the strongest. Use it for the one or two apps that must still be alive when you wake the phone.
- **In the background.** *Keep* leaves the app alone. *Freeze* keeps it in memory with zero CPU. *Stop* stops it when the screen goes off and blocks background work.
- **Wake-ups per window.** For Keep: how many times the app may wake in the window before it is held until the window ends. For Freeze: how many short thaw slots it gets per window (0 = frozen until you open it). Pick the window (30, 60 or 120 minutes) and the thaw time (10, 20 or 40 s) in *Rules for all apps*.
- **Also freeze while the screen is on.** Off by default: apps freeze only while the screen is off (20 seconds after it goes dark). Turn it on to freeze apps as soon as you leave them; an app you open can take a moment to wake. Since 5.2.3 a binder guard watches for the system waiting on a frozen app (the cause of a frozen status-bar battery %) and thaws that app at once, then keeps it thawed for 20 s, 2 min and 15 min if it keeps happening. Check the Log tab for `Binder guard` lines to see which app did it. Since 5.2.4 apps are also binder-frozen like Android's own freezer does, so the system gets an instant error instead of waiting on a frozen app; the Log tab shows `Binder freeze works` when your kernel supports it.
- **Free memory first.** Under real memory pressure, stop the biggest other background apps before a favorite is at risk.
- A **Frozen** app cannot ring, notify or sync until a wake slot or until you open it. Do not freeze alarms, calls or messengers you rely on. If anything looks stuck, switch the master switch off: every frozen app is thawed at once.
- **Register priority apps with lmkd (4.6.1, on by default).** Android's low-memory killer (lmkd) keeps its own list of apps and ranks and ignores a rank that is only written to `/proc`. A small root helper tells lmkd the rank of every Preferred / Favorite app and tells it again within a second whenever the system takes it back (right after you leave an app, for instance). Open a priority app's card to see the real rank, whether lmkd accepted it and how many times the system reset it. "Link to lmkd: working" means it listens; if it says failed, the helper falls back to forcing the value through `/proc`, which lmkd may ignore.
- **Relax the low-memory killer (4.6.1, off by default).** Makes lmkd wait for a longer memory stall before it starts killing apps. It is global (every app) and may cost a bit of smoothness under extreme memory pressure instead of closing apps. Your original values are put back when you switch it off or stop the governor. If the status says lmkd did not confirm the reload, the values apply at the next reboot.
- Favorites cannot be killed by lmkd, so keep the list short. A Favorite that grows without limit leaves less for everything else, and the system then closes the other apps.
- Some phone makers add their own app cleaner that force-stops apps regardless of priority. If a favorite still gets killed, look for the maker's battery or "phone manager" settings and exempt the app there too.

## 7q. kswapd core picker (Memory › Kernel, 5.4.0)

The Memory tab has a "Memory daemon cores (kswapd)" card. kswapd is the kernel thread that frees RAM by pushing
pages into ZRAM/swap. Tap the cores you want it to run on (or use All / Little / Big), then Apply. "Also move
kcompactd" does the same for memory compaction. "Keep it pinned" re-applies your choice every minute while the screen
is on, because the kernel puts kswapd back on every core when a CPU core comes back online. Reset to all cores
undoes it. Pinning to little cores saves big-core time for games but reclaims memory more slowly under heavy
pressure; direct reclaim inside an app's own thread cannot be pinned.

Throttle relief (5.4.1): the slider under the switches removes part of the throttle cut from the cluster that holds
the pinned cores, whatever causes the throttle (temperature, power limit). At 50%, a cluster the other
clusters hold at 50% speed is held at 75%, so memory reclaim stays responsive. It only counts while the pin is kept, and
the emergency thermal cutoff is never relieved.

## 7r. ART compile cores (Memory › Kernel, 5.4.3)

ART's compiler (dex2oat) runs after installs and updates and in the nightly background optimisation, and it can spread
over the big cores. The "ART compile cores" card limits it to the cores you tick (All / Little / Big or any combination).
It is a process monitor only: while "Keep watching" is on, the app notices a compile process and moves it onto your
cores while it runs. No system settings are changed and nothing is applied at boot. Compiles on little cores take
longer. JIT compilation inside a running app cannot be moved. Reset forgets the choice and frees running compiles.

## 7r1. Dex optimization (Memory › Kernel, 7.6.0)

Sits right under "ART compile cores" because both are about ART's compiler. It asks Android to compile apps you pick,
so they start and run faster. Needs root.

1. **Provider**: how the compile is requested. About 17 are offered, and only the ones this phone really has are shown
   (the app reads `cmd package help` and your Android version). Groups: *Filters* (compile with a filter you choose,
   secondary dex only, profile-guided), *Android reasons* (bg-dexopt, install, install-fast, install-bulk, first-boot,
   boot-after-ota, ab-ota, inactive, cmdline, shared: Android picks the filter for each), *Jobs* (the background
   optimisation job for one app on Android 14+, force-dex-opt on Android 13 and older) and *Maintenance* (reset to the
   installed state, delete compiled code).
2. **How much to compile** (filters): assume-verified, extract, verify, space-profile, space, speed-profile, speed,
   everything-profile, everything. Speed-profile is Android's usual choice; speed and everything take longest and make
   the biggest files.
3. **Switches**: recompile even if up to date (-f), delete old compiled code first, also compile layouts. The exact
   command is shown under the switches.
4. **Apps**: "Choose apps" opens a searchable list (system apps hidden until you ask). Your choice is remembered and is
   part of Autosave.
5. **Start / Stop**: apps run one after another. The card shows the whole queue and, for the app being compiled right
   now, a bar with the percentage, the bytes written, the time and the dex2oat process. Android gives no percentage
   while compiling, so this is an estimate from the size of the compiled files (it gets better after a few runs
   because the app learns the real output size per filter). It never shows 100% before Android says it is finished.
   It keeps running if you leave the screen. Stop kills the running dex2oat, so that app is reported as failed.

## 7r2. Zswap (Memory › Swap, 5.6.0)

Zswap is a compressed cache in front of your swap: pages the kernel wants to swap out are kept compressed in RAM first,
and only the oldest ones are written to the swap device when the pool is full. It needs a kernel built with zswap
(the card says so if yours has none) and an active swap device, normally your swap file.

- **Status.** Shows whether zswap is on, the compressor and pool allocator, how much RAM the pool uses against its
  maximum, how much RAM it saves, the compression ratio, same-filled pages, pages written back to swap, how often the
  pool was full and how many pages were refused. The counters come from debugfs; the app mounts it if the kernel has it
  but nothing mounted it. "Live counters" refreshes them every 2 seconds while the card is on screen (off by default).
- **Settings.** Enable switch, compressor and pool allocator (only the ones this kernel has are listed), maximum pool
  size (share of RAM), accept threshold, and the same-filled / compress-everything switches when the kernel has them.
  Quick choices fill the fields: Fast (lz4, small pool), Balanced (lzo-rle, default-sized pool), Dense (zstd and the best
  allocator available, bigger pool). Nothing is written until you tap Apply. The switch is written last, so zswap never
  runs half configured. If the kernel refuses a value, the others are still written and the log names the refused one.
- **zbud limit.** zbud keeps at most 2 compressed pages in one page, so compression is capped at 2:1 and a heavy
  compressor like zstd gains little. z3fold or zsmalloc need to be built into the kernel to go beyond that.
- **ZRAM and zswap together.** If both are active, pages zswap writes back to ZRAM are compressed twice. The card warns
  and, when a swap file is active, offers "Turn ZRAM off (zswap + swap file)". Swapped pages are moved back to RAM
  first, so do it when memory is not tight.
- **Boot.** Applied settings are saved. With "Apply saved setup on boot" on they are written again about 15 seconds
  after startup, before the swap setup. "Forget saved setup" removes them; the kernel keeps whatever is set now.

## 7r2b. ZRAM writeback (Memory › Swap, 6.3)

ZRAM writeback keeps a copy of idle ZRAM pages in a backing file on disk, so compressed swap can grow beyond RAM.
The **ZRAM writeback** card is shown only when the kernel exposes `/sys/block/zram0/backing_dev`; otherwise it says
the kernel's zram module does not support it. Writeback uses flash, so enable it only when you need the extra swap.

- **Setup.** Choose the backing file size (stored under `/data` and reused once created), the ZRAM fullness threshold,
  the check interval (1, 5 or 10 minutes) and the maximum megabytes per pass. Apply rebuilds ZRAM in the safe order:
  reset, attach the backing device, set the disk size, then swap on. The setup is saved and re-attached at boot and
  after any ZRAM rebuild when writeback is enabled.
- **Background passes.** While enabled and the screen is on, the keeper checks ZRAM use on the chosen interval. At or
  above the threshold it marks idle pages and writes them back up to the pass limit; below it, it only re-marks pages
  idle. Setup failures use exit codes 61–64 and fall back to a plain ZRAM rebuild so swap stays available.
- **Live writeback monitor.** Expand **Live writeback monitor** to see backing-file usage, ZRAM fullness, the active
  interval and threshold, live write/read-back rates, swap and page-fault counters, PSI memory pressure, huge pages,
  failed/invalid I/O, notify-free count, the last pass and the last 50 passes. Live counters refresh every 2 seconds
  only while the Swap page is visible. Lifetime written bytes survive zram counter resets and can be reset from the
  card. **Write back now** runs one pass immediately; **Forget saved setup** removes the saved setup without detaching
  the device in the kernel.

## 7r3. Low-memory killer (Memory › LMK, 5.6.1, extended 5.7.1)

lmkd is the system process that decides which app to close when RAM runs short. The "Low-memory killer (lmkd)" card
shows the thresholds it has right now and lets you set them:

- **Partial stall / complete stall.** How long memory pressure must last, inside lmkd's one-second window, before it
  reacts (some tasks stalled / all tasks stalled). Stock is 70 ms and 700 ms. Higher waits longer and closes fewer
  apps, but the phone can freeze longer under real pressure. The complete stall is never set below the partial one.
  The sliders go up to 10000 ms, since tuned ROMs ship values of several seconds.
- **Free swap floor / swap use ceiling.** lmkd may kill because of low swap only below the floor (stock 20%), and
  stops blaming apps for swap pressure above the ceiling (stock 98%).
- **Thrashing limit / downgrade pressure.** How much file re-faulting lmkd tolerates before it kills (stock 200),
  and the pressure below which it steps a kill decision down instead of escalating (stock 250).
- **Kill the heaviest task / kill timeout.** Whether to kill the biggest process instead of the worst-scored one, and
  how long one kill may take before lmkd gives up on it (stock 30000 ms).
- **Min-free levels (low / medium).** Free-memory levels in KB for lmkd builds that still use min-free levels; the
  sliders show MB.
- **Quick choices.** Stock, Relaxed (the values the App Control switch uses) and Aggressive fill every field; nothing
  is written until you tap Apply. Apply writes the `lmkd_native` device configuration, mirrors the
  `persist.device_config.*` properties and asks lmkd to re-read them at once through the same root helper the App
  Control tab uses. "Restore phone values" puts back what was there before the first change. A value lmkd refuses is
  ignored; the details above always show what actually took, and fall back to the phone's `ro.lmk.*` property when the
  device configuration has none.
- **One owner.** Applying here turns off "Relax the low-memory killer" under Apps › App control; turning that switch
  off later no longer discards values set here. If this ROM does not expose lmkd tuning, the card says so.

## 7s. Tab layout (5.4.5, Memory pages 5.7.0)

- **Monitor**: Live, Metrics, Presets and HUD pages behind one switch on top (Metrics used to be its own tab).
- **Apps**: Apps and Control pages behind one switch (Control used to be its own tab).
- **Memory**: Usage, Swap, Kernel and LMK pages behind one switch on top. Usage holds the RAM overview and the boot switch, Swap holds ZRAM, ZRAM writeback and its live monitor, the swap file, zswap and swap priority, Kernel holds the VM values, kswapd, ART compile cores and the dex optimization manager, and LMK holds the low-memory killer card. The app remembers the last page you were on. Every Memory card collapses to a title and one-line summary; RAM starts expanded and the most recently applied card expands automatically.
- **Tuning**: opens on a list of groups (Speed ranges, Response & startup, Heat limits, Power limit, Screen-off saving, Overlay, Game boosts & extras, Game threads, Presets & hardware). Tap one to open it; use the back arrow to return. Groups with an On/Off badge show whether the feature is active.

## 7s2. Foreground priority (removed in 9.2.0)

Foreground priority (the foreground app / default launcher / background hog nice tiers) was deprecated and **removed in 9.2.0**. Its switch and both nice sliders are gone from Energy › Efficiency controls, its config/export keys are ignored, and its strings were removed from every language. The remaining priority features are **Demote background user apps** (§7s2a) and **Hardware Composer priority** (§7s3), plus FramePacer, Game Thread Controller, HogPinner and LauncherPinner.

- If you upgraded from 9.1.0 or 9.0.0 without rebooting, saved nice records from Foreground priority are restored once when the service starts, even with every remaining priority feature off.
- Restoring a demoted app now also restores threads created while it was demoted (see §7s2a), so a reopened app no longer stays slow.
- The default launcher is still excluded from background contention, HogPinner and background demotion decisions.

## 7s2a. Demote background user apps (Energy tab, 9.1.0, experimental)

Energy › Efficiency controls has a new **Demote background user apps** switch (off by default). It lowers the CPU priority of ordinary user-installed apps that are sitting in the background, and restores them when they come forward or stop being eligible.

- **Nice range:** `+1` to `+19`, default `+10`. Only threads with current nice `>= 0` and below the target are changed; negative-nice threads and real-time threads are never touched.
- **Eligibility — all of these must hold:**
  - The UID's app number is in `10000..19999`; shared/system ranges and isolated/sandbox UIDs are never used.
  - No package sharing that UID is a system app (`FLAG_SYSTEM` or `FLAG_UPDATED_SYSTEM_APP`).
  - `/proc/<pid>/oom_score_adj` is greater than `200` (values of 200 or lower are ignored).
  - The app is not the foreground app, the default launcher, the current keyboard, an enabled accessibility service, CoreGovernor itself, a configured game, or an App Control Preferred/Favorite app.
- **Rescanning:** at most once every 6 seconds, and immediately when the foreground app changes. Each full scan reads everything in one shell exchange using shell builtins. `AppControlStore.priorityPackages()` is cached and only reread when its JSON file changes.
- **Restore first on app switch:** when you open an app that was demoted, its processes are restored before any other priority work runs. Apps that stop being eligible are also restored.
- **Inherited threads (9.2.0):** when a process is first demoted, CoreGovernor saves a per-process watermark (main-thread starttime, highest thread starttime seen, applied demote nice and original main-thread nice). If the app creates new threads while demoted, they inherit the demote nice; on restore every thread is scanned and any unrecorded thread created after the watermark that still has the applied demote nice is restored to the original main-thread nice. Threads at or below the watermark, pre-existing `+10` threads, real-time threads, FramePacer-owned threads and reused PIDs are left alone. The watermark is kept until the restore check succeeds, and is discarded together with saved records if the boot ID changes.
- **Safe package lookup (9.2.0):** if Android returns no package for a UID, or `getApplicationInfo` fails for any of its packages, the UID is not eligible. Failed lookups are not cached and are retried on a later scan.
- **Safe restore and cancellation:** restore only if the thread's current nice still equals what was applied and its starttime matches; discard records on a boot ID change. Switching the option off, screen off, sleep saving or stopping the service cancels an in-flight run and restores everything. Log lines are one summary per change.

## 7s3. Hardware Composer priority (Energy tab, 6.1.2)

Energy › Efficiency controls also has a **Hardware Composer priority** switch. It is independent of Demote background user apps and off by default; it only changes Linux nice values (no uclamp, no affinity, no cpuset changes).

- **What it does:** Android Hardware Composer (the display composition HAL) is found by its real process names, not by assuming a process called "composer": `android.hardware.graphics.composer...`, `android.hardware.graphics.composer3-service`, vendor services such as `vendor.qti.hardware.display.composer-service` or `vendor.mediatek.hardware.display.composer-service`, and similar vendor composer services. All threads of the process get the chosen nice value (default `-10`, adjustable `-15..-1`; `-20` is never used).
- **Always independent of the foreground app:** HWC keeps its priority whichever app is in front, and it is never demoted as a background app. Hardware Composer outranks background demotion if the same process is ever selected for both.
- **Restart-safe:** if HWC restarts with a new pid, it is looked up and re-prioritized. Values are only re-written when a thread actually differs, and every lookup backs off (2 s doubling up to 3 min) while HWC is not running, so there is no busy polling.
- **Never touched:** SurfaceFlinger (if HWC shares its process, that process is left alone), `system_server`, `audioserver`, `init`, `lmkd`, `zygote`/`zygote64`, CoreGovernor itself, App Control priority apps and configured games.
- **Safe restore:** original values are persisted before any change. Turning the switch off, turning the screen off (or sleep saving), stopping the service, or HWC disappearing restores them, and a reused pid is never reniced back because its process name is checked first.

## 8. Suggested starting points

Daily use: start from the Balanced preset. Leave temperature and power throttling on. Keep Normal mode maximums below the top step if the phone gets warm.

Battery saving: start from Cool & Efficient. Lower the Normal mode maximums, use slower ramp-up, turn on screen-off saving, and use a lower power budget.

Gaming: start from Sustained Gaming. Select your games in the Apps tab. In Game mode, raise the minimums a little and keep throttling on, so performance stays steady instead of collapsing from heat.

Change one setting at a time and check the Monitor screen and Log. Most of the time, steadier is better than a higher maximum.

## 9. Troubleshooting

- Nothing happens: check that root access was granted and the service is running.
- Clocks do not stay pinned: another tuner or thermal module may be writing to the same files. Disable it.
- Odd power numbers: use the calibration options in the power section.
- Overlay not visible: it needs the service running, may be set to Game mode only, or may be at a screen edge. Try Reset position.
- Still stuck: share a screenshot of the Monitor screen and Log in the Telegram group.

Use at your own risk. See the warning in the README.

## Home: Live and Presets (4.6.5)
- The home tab has a switch on top: **Live** (the usual monitor) and **Presets**.
- Presets lists every preset with a one-line summary. Tap the arrow on a card to preview it: a bar per CPU cluster and for the GPU shows the allowed clock range, with a Normal / Game switch, followed by poll interval, headroom, launch boost, thermal throttle and power limit. Tap **Load** to apply it.
- To keep your own tuning, type a name at the top and tap the save icon. The trash icon deletes your own presets.

## Launch boost indicator (4.6.5)
- When the launch boost is active (app open, load spike, or screen wake), every overlay style shows a cyan lightning bolt in the top-left corner and a cyan rim. It goes away when the boost ends.

## Game HUD (4.7.0, Flagship HUD & Game-mode extras 5.1.0)
- Home tab, **HUD** page. Crosshair, filter and quick panel need the Display over other apps permission.
- **In-game quick panel & HUD theme**: pick **Flagship** (default) or **Classic** in the In-game quick panel card:
  - **Flagship** opens a translucent tactical overlay from the edge handle with slanted CPU/GPU load segment meters, live GHz/MHz readouts, hexagon preset and governor-mode pills, draggable brightness and media-volume sliders, an adaptive control tile grid (Mode, Afterburn, Refresh Rate, Alerts/DND/No Pop-up, Bright Lock, Clean RAM, Ping HUD, Stats HUD, Crosshair, Filter, Colour, Touch Fix), a collapsible quick-tweaks drawer, deep-link shortcuts (`Home`, `Edit HUD`, `Tuning`), and a bottom CoreGovernor status strip with clock, battery, live network speed, and active ping.
  - **Classic** keeps the original edge slide-out drawer with live switches and sliders.
- **Game-mode extras** (all off by default, act automatically while a game from the **Apps** tab is in the foreground, and restore everything on exit, screen off, governor stop, crash or reboot):
  - **Notification suppression:** pick **Off**, **Do Not Disturb** (requires Notification Policy Access; tap the button if not granted) or **Block heads-up only** (root; hides pop-up banners while keeping notifications in the shade).
  - **Brightness lock:** saves your current brightness and auto-brightness mode at game start, switches to manual mode at your slider % (or keeps the current level), blocks auto-brightness drift during play, and restores everything afterwards. Uses Modify system settings permission or root fallback.
  - **One-shot RAM clean on game start:** runs at most once per game launch using root to clear cached background apps (and optionally drop kernel caches) while never touching the game, CoreGovernor, the foreground app, music players, Preferred/Favorite/protected apps or system processes, showing a toast and log line with the MB freed.
- **Crosshair:** switch it on, pick a style and colour, then size, thickness, gap, opacity and position. The preview box shows it live. Turn on **Only in games** to show it just while a game from the Apps tab is in front (leave it off to try it out anywhere).
- **Screen filter:** switch it on, tap a quick look or set tint, warmth and dimming yourself. It is an overlay, so it is instant and safe; to remove it switch it off.
- **HUD from the notification (6.1.5):** the CoreGovernor notification has a **HUD** action that opens or closes the quick panel without the edge handle. It uses the same Display over other apps permission and works in any app (useful fallback).
- **If the edge handle or the HUD does not appear (6.1.3, 6.1.4, 6.1.7, 6.1.8):** the edge handle is games-only (detected/forced Game mode). Failures are retried automatically and written to the Log tab under `GameHUD` (for example `handle addView failed: ...`). The log says why the handle is hidden (`quick panel is off`, `no game detected and Game mode not forced`, `screen is off`, `Display over other apps...`) and where it was shown. If it says “no game detected…”, add the game in **Apps → Games** or force **Game** mode. The handle is repositioned against the current screen size after rotation. If the log shows no failure but nothing is visible, the game may be hiding overlay windows (`HIDE_OVERLAY_WINDOWS`).
- Presets never change your HUD settings.


## 7t. Autosave (Tuning > Response & startup, 7.5.0)
- Saves a zip of all your settings and learned calibrations (config, presets, power model, battery model/history/wear, app profiles, rating, appearance, memory setup, language) every 12 hours. The interval is adjustable (1, 2, 3, 6, 12, 24 h, 2, 3, 7 days) and the switch turns it off.
- Copies live inside the app and, when root works, in /sdcard/CoreGovernor/autosave, which survives uninstalling. The last 10 are kept; a save is skipped when nothing changed.
- **Back up now** makes a copy immediately. **Restore** lists the copies; picking one saves your current state first, then the app closes and applies it when you open it again.
