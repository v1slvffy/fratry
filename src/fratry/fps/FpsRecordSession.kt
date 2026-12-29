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

package fratry.fps

import java.util.UUID

data class FpsRecordSession(
    val id: String = UUID.randomUUID().toString(),
    val packageName: String,
    val appName: String,
    val resolution: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val durationSeconds: Long,
    val avgFps: Float,
    val minFps: Float,
    val maxFps: Float,
    val fpsSamples: List<Float>,
    val cpuSamples: List<Int> = emptyList(),
    val gpuSamples: List<Int> = emptyList(),
    val tempCpuSamples: List<Float> = emptyList(),
    val tempGpuSamples: List<Float> = emptyList(),
    val tempBatterySamples: List<Float> = emptyList(),
    val avgCpuUsage: Int = 0,
    val avgGpuUsage: Int = 0,
    val avgCpuTemp: Float = 0f,
    val avgGpuTemp: Float = 0f,
    val avgBatteryTemp: Float = 0f,
    val peakCpuClockGhz: Float = 0f,
    val maxCpuClockGhz: Float = 0f,
    val peakGpuUsage: Int = 0,
    val cpuName: String = "",
    val gpuName: String = "",
    val cpuClock: String = "",
    val gpuClock: String = ""
)
