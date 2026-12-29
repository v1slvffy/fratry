/*
 * Copyright (C) 2026 v1slvffy (Monolyst / fratry)
 *
 * This file is part of fratry.
 *
 * fratry is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * fratry is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with fratry.  If not, see <https://www.gnu.org/licenses/>.
 */

package fratry.telemetry

import fratry.daemon.PrivApi

/**
 * Pluggable privileged transport backend for [TelemetryCollector].
 *
 * Implement this interface to bridge fratry with Root (`su`), Shizuku (`UID 2000`),
 * Wireless ADB, or a persistent [PrivApi] `app_process` helper daemon.
 */
interface TelemetryTransport {
    /** Returns true when a privileged backend (Root, Shizuku, ADB, or daemon) is active. */
    fun isPrivilegeAvailable(): Boolean

    /** Optional hook invoked when [TelemetryCollector.start] begins (e.g. to warm up a `:priv` daemon). */
    fun ensureDaemonStarted() {}

    /**
     * Returns an active zero-fork [PrivApi] daemon client if available, or `null` to fall back
     * to [executeDirect] subprocess execution and direct sysfs/procfs reads.
     */
    fun getPrivService(): PrivApi? = null

    /** Executes an argv command (e.g. `arrayOf("dumpsys", "SurfaceFlinger", "--latency", layer)`) and returns stdout. */
    suspend fun executeDirect(cmd: Array<String>): String?

    /** Returns the active display refresh rate in Hz when `--latency` has not reported a period yet. */
    fun getCurrentRefreshRate(): Int = 60

    /** Optional filter to ignore overlay / floating-window helper packages during focus resolution. */
    fun shouldIgnorePackage(packageName: String?): Boolean = false
}
