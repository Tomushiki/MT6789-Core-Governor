/*
 * CoreGovernor - custom CPU/GPU throttling governor
 * Copyright (C) 2026 Azrael
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */

package com.example.service

/** Pure decision rules for starting the governor after a reboot or an app update. */
object BootPolicy {
    /**
     * After a reboot: start when the old "Start Automatically on Boot" switch is on, or when
     * "Restore last state" is on and the governor was running before the reboot.
     */
    fun shouldStartAfterBoot(startOnBoot: Boolean, restoreEnabled: Boolean, lastRunning: Boolean): Boolean =
        startOnBoot || (restoreEnabled && lastRunning)

    /** After an app update the system stops the service, so bring it back if it was running. */
    fun shouldStartAfterUpdate(restoreEnabled: Boolean, lastRunning: Boolean): Boolean =
        restoreEnabled && lastRunning

    /**
     * When the app is opened: bring the governor back at once if an update stopped it and Android has not
     * delivered the "package replaced" broadcast yet. Only for a new install, so a governor that keeps
     * crashing is not restarted by every app open.
     */
    fun shouldStartOnOpen(
        restoreEnabled: Boolean,
        lastRunning: Boolean,
        serviceRunning: Boolean,
        installTime: Long,
        startedInstallTime: Long
    ): Boolean =
        !serviceRunning && installTime != startedInstallTime && shouldStartAfterUpdate(restoreEnabled, lastRunning)
}
