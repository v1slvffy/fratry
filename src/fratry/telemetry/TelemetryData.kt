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

data class TelemetryData(
    val fps: Float = 0f,
    val refreshRate: Int = 60,
    val frameTimeMs: Float = 0f,
    val low1Fps: Float = 0f,
    val low01Fps: Float = 0f,
    val jankCount: Int = 0,
    val bigJankCount: Int = 0,
    val cpuClockGhz: Float = 0f,
    val cpuUsagePercent: Int = 0,
    val gpuUsagePercent: Int = 0,
    val batteryTempCelsius: Float = 0f,
    val cpuTempCelsius: Float = 0f,
    val batteryLevelPercent: Int = 0,
    val activeGameTitle: String = "Overlay",
    val activePackageName: String = "",
    val ramUsedBytes: Long = 0L,
    val ramTotalBytes: Long = 0L,
    val ramAvailBytes: Long = 0L,
    val gameResolution: String = ""
)
