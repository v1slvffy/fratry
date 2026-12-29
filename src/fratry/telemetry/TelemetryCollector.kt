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

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import fratry.daemon.PrivApi
import fratry.fps.FpsStats
import fratry.fps.FrameTracker
import fratry.fps.LatencyParser
import fratry.fps.LayerResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.ArrayList
import kotlin.math.roundToInt

/**
 * High-performance Android FPS & hardware telemetry collector.
 *
 * - Polls SurfaceFlinger `--latency` at 250 ms via a zero-fork [PrivApi] `IBinder.dump` pipe
 *   (falling back cleanly to [TelemetryTransport.executeDirect]).
 * - Computes sub-integer FPS, avg/max frame time, 1% & 0.1% lows, and jank / big-jank counters.
 * - Samples CPU clock & load, universal GPU load (Adreno KGSL / MediaTek GED / Mali / devfreq),
 *   CPU & battery temperature, battery level, RAM usage, and active display resolution at 1000 ms.
 */
class TelemetryCollector(
    private val context: Context,
    private val transport: TelemetryTransport
) {
    companion object {
        private val RESOLUTION_REGEX = Regex("""(?:cur|app)=(\d+x\d+)""")
        private val HEX_PREFIX_REGEX = Regex("""^[0-9a-fA-F]+\s+""")
        private val FALLBACK_PACKAGE_REGEX = Regex("""[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)+""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val MALI_UTIL_REGEX = Regex("""=\s*(\d+)\s*/""")
        private val FIRST_NUMBER_REGEX = Regex("""\d+""")
    }

    private val _telemetry = MutableStateFlow(TelemetryData())
    val telemetry: StateFlow<TelemetryData> = _telemetry.asStateFlow()

    private var collectionJob: Job? = null
    private var scope: CoroutineScope? = null
    private val cpuCoreCount = Runtime.getRuntime().availableProcessors().coerceIn(1, 16)

    // CPU stat delta tracking (/proc/stat over 1.0s window)
    private var prevTotalCpuTime = 0L
    private var prevIdleCpuTime = 0L

    // Explicit target binding
    @Volatile
    private var explicitTargetPackage: String? = null
    @Volatile
    private var explicitGameTitle: String? = null

    // FPS engine instances
    private val latencyParser = LatencyParser()
    private val tsBuf = LongArray(256)
    private val frameTracker = FrameTracker(4096)
    private val fpsStats = FpsStats()

    // Layer resolution state
    @Volatile
    private var cachedTargetLayer: String? = null
    @Volatile
    private var cachedTargetPkg: String? = null
    @Volatile
    private var cachedComponent: String? = null
    @Volatile
    private var nextFocusCheckTime = 0L
    private var lastFrameTime = 0L

    // Hardware sampling state (polled every 1000 ms)
    private var lastHwSampleTime = 0L
    private var cachedCpuGhz = 0f
    private var cachedCpuUsage = 0
    private var cachedGpuUsage = 0
    private var cachedCpuTemp = 0f
    private var cachedBatteryTemp = 0f
    private var cachedBatteryPct = 0
    private var lastValidGpu = 0
    private var consecutiveZeroGpuCycles = 0

    @Volatile
    private var lastValidTitle = "Overlay"
    @Volatile
    private var lastValidPackage: String? = null

    // RAM & resolution state
    private var cachedRamUsed = 0L
    private var cachedRamTotal = 0L
    private var cachedRamAvail = 0L
    private var cachedGameResolution: String = ""

    // Probed sysfs hardware paths
    private var sourcesProbed = false
    private var cachedGpuPath: String? = null
    private var cachedCpuTempPath: String? = null

    fun setTargetPackage(pkg: String?, title: String? = null) {
        if (!pkg.isNullOrBlank() && pkg != explicitTargetPackage) {
            explicitTargetPackage = pkg
            lastValidPackage = pkg
            if (!title.isNullOrBlank()) {
                explicitGameTitle = title
                lastValidTitle = title
            }
            cachedTargetLayer = null
            cachedTargetPkg = null
            cachedComponent = null
            nextFocusCheckTime = 0L
            frameTracker.reset()
        }
    }

    fun start() {
        if (collectionJob?.isActive == true) return
        scope?.cancel()
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope

        frameTracker.reset()
        cachedTargetLayer = null
        cachedTargetPkg = null
        cachedComponent = null
        nextFocusCheckTime = 0L
        lastFrameTime = 0L
        lastHwSampleTime = 0L
        lastValidGpu = 0
        consecutiveZeroGpuCycles = 0
        sourcesProbed = false
        cachedGpuPath = null
        cachedCpuTempPath = null

        transport.ensureDaemonStarted()

        collectionJob = newScope.launch {
            while (isActive) {
                sampleCycle()
                delay(250L)
            }
        }
    }

    fun stop() {
        collectionJob?.cancel()
        collectionJob = null
        scope?.cancel()
        scope = null
        frameTracker.reset()
        cachedTargetLayer = null
        cachedTargetPkg = null
        cachedComponent = null
        nextFocusCheckTime = 0L
        lastFrameTime = 0L
        lastHwSampleTime = 0L
        sourcesProbed = false
        cachedGpuPath = null
        cachedCpuTempPath = null
    }

    private suspend fun sampleCycle() {
        val now = SystemClock.elapsedRealtime()
        val nowNs = System.nanoTime()
        val hasPriv = transport.isPrivilegeAvailable()
        val svc = if (hasPriv) transport.getPrivService() else null

        // 1. Resolve layer when missing or stalled > 3.0s
        if (hasPriv && (cachedTargetLayer == null || (now - lastFrameTime > 3000L && now >= nextFocusCheckTime))) {
            nextFocusCheckTime = now + 1500L
            checkFocusAndResolveLayer(svc)
        } else if (!hasPriv && cachedTargetLayer != null) {
            cachedTargetLayer = null
            frameTracker.reset()
        }

        // 2. Poll SurfaceFlinger --latency via direct IBinder dump (< 1 ms, zero forks)
        val currentLayer = if (hasPriv) cachedTargetLayer else null
        var detectedHz = transport.getCurrentRefreshRate().coerceIn(30, 240)
        if (currentLayer != null) {
            val latencyOutput = try {
                if (svc != null) {
                    svc.dump("SurfaceFlinger", arrayOf("--latency", currentLayer))
                } else {
                    withTimeoutOrNull(300L) {
                        transport.executeDirect(arrayOf("dumpsys", "SurfaceFlinger", "--latency", currentLayer))
                    }
                }
            } catch (_: Exception) {
                null
            }

            if (!latencyOutput.isNullOrBlank()) {
                val n = latencyParser.parse(latencyOutput, tsBuf)
                if (latencyParser.refreshPeriodNs > 0) {
                    frameTracker.vsyncPeriodNs = latencyParser.refreshPeriodNs
                    detectedHz = (1_000_000_000L / latencyParser.refreshPeriodNs).toInt().coerceIn(30, 240)
                }
                if (frameTracker.add(tsBuf, n) > 0) {
                    lastFrameTime = now
                }
            }
        }

        // 3. Compute real-time sub-integer FPS & frame-time stats
        var currentFps = 0f
        try {
            currentFps = frameTracker.currentFps(nowNs, 1_000_000_000L)
            frameTracker.computeStats(nowNs, 1_000_000_000L, fpsStats)
        } catch (_: Throwable) {
        }

        // 4. Sample slower hardware metrics every ~1000 ms
        if (now - lastHwSampleTime >= 1000L || lastHwSampleTime == 0L) {
            lastHwSampleTime = now
            sampleHardwareMetrics(svc)
            sampleRamMetrics()
            val (batteryTemp, batteryPct) = readBatteryInfo()
            cachedBatteryTemp = batteryTemp
            cachedBatteryPct = batteryPct
        }

        val activePkg = cachedTargetPkg ?: explicitTargetPackage ?: lastValidPackage
        val gameTitle = if (activePkg != null && activePkg == explicitTargetPackage && !explicitGameTitle.isNullOrBlank()) {
            explicitGameTitle!!
        } else {
            formatPackageTitle(activePkg) ?: lastValidTitle
        }
        lastValidTitle = gameTitle

        val frameTime = if (fpsStats.avgFrameTimeMs > 0f) {
            fpsStats.avgFrameTimeMs
        } else if (currentFps > 0f) {
            1000f / currentFps
        } else {
            0f
        }

        _telemetry.value = TelemetryData(
            fps = currentFps,
            refreshRate = detectedHz,
            frameTimeMs = frameTime,
            low1Fps = fpsStats.low1Fps,
            low01Fps = fpsStats.low01Fps,
            jankCount = fpsStats.jank,
            bigJankCount = fpsStats.bigJank,
            cpuClockGhz = cachedCpuGhz,
            cpuUsagePercent = cachedCpuUsage,
            gpuUsagePercent = cachedGpuUsage,
            batteryTempCelsius = cachedBatteryTemp,
            cpuTempCelsius = if (cachedCpuTemp > 0f) cachedCpuTemp else cachedBatteryTemp,
            batteryLevelPercent = cachedBatteryPct,
            activeGameTitle = gameTitle,
            activePackageName = activePkg ?: "",
            ramUsedBytes = cachedRamUsed,
            ramTotalBytes = cachedRamTotal,
            ramAvailBytes = cachedRamAvail,
            gameResolution = cachedGameResolution
        )
    }

    private fun sampleRamMetrics() {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            cachedRamTotal = info.totalMem
            cachedRamAvail = info.availMem
            cachedRamUsed = (info.totalMem - info.availMem).coerceAtLeast(0L)
        } catch (_: Exception) {
        }
    }

    private fun extractPrimaryDisplayDump(windowDump: String): String {
        val marker = "Display: mDisplayId=0"
        val start = windowDump.indexOf(marker)
        if (start < 0) return windowDump
        val nextDisplay = windowDump.indexOf("Display: mDisplayId=", start + marker.length)
        return if (nextDisplay > start) {
            windowDump.substring(start, nextDisplay)
        } else {
            windowDump.substring(start)
        }
    }

    private suspend fun checkFocusAndResolveLayer(svc: PrivApi?) {
        try {
            val rawWindowDump = if (svc != null) {
                svc.dump("window", arrayOf("displays")) ?: ""
            } else {
                withTimeoutOrNull(400L) {
                    transport.executeDirect(arrayOf("dumpsys", "window", "displays"))
                } ?: ""
            }
            val windowDump = extractPrimaryDisplayDump(rawWindowDump)

            val resMatch = RESOLUTION_REGEX.find(windowDump)?.groupValues?.getOrNull(1)
            if (!resMatch.isNullOrBlank()) {
                cachedGameResolution = resMatch
            }

            val comp = LayerResolver.focusedComponent(windowDump)
            val detectedPkg = comp?.let { LayerResolver.packageOf(it) } ?: detectFallbackPackage(windowDump)

            if (detectedPkg == context.packageName) return

            val isIgnored = transport.shouldIgnorePackage(detectedPkg)
            val targetPkg = if (isIgnored) {
                explicitTargetPackage ?: lastValidPackage
            } else {
                detectedPkg ?: explicitTargetPackage ?: lastValidPackage
            }
            if (targetPkg.isNullOrBlank()) return

            val effectiveComp = if (isIgnored) null else comp
            cachedComponent = effectiveComp
            cachedTargetPkg = targetPkg
            lastValidPackage = targetPkg
            resolveLayerCandidates(targetPkg, effectiveComp, svc)
        } catch (_: Exception) {
        }
    }

    private suspend fun resolveLayerCandidates(pkg: String, comp: String?, svc: PrivApi?) {
        try {
            val listOutput = if (svc != null) {
                svc.dump("SurfaceFlinger", arrayOf("--list")) ?: ""
            } else {
                withTimeoutOrNull(500L) {
                    transport.executeDirect(arrayOf("dumpsys", "SurfaceFlinger", "--list"))
                } ?: ""
            }

            if (listOutput.isBlank()) return

            var candidates = LayerResolver.candidates(listOutput, pkg, comp)
            if (candidates.isEmpty()) {
                candidates = LayerResolver.candidates(listOutput, "SurfaceView", comp)
            }

            if (candidates.isEmpty()) {
                cachedTargetLayer = null
                return
            }

            val testCandidates = ArrayList<String>()
            for (c in candidates.take(4)) {
                if (!testCandidates.contains(c)) testCandidates.add(c)
                val stripped = c.replaceFirst(HEX_PREFIX_REGEX, "").trim()
                if (stripped != c && stripped.isNotBlank() && !testCandidates.contains(stripped)) {
                    testCandidates.add(stripped)
                }
            }

            if (testCandidates.size == 1) {
                val singleCand = testCandidates[0]
                if (singleCand != cachedTargetLayer) {
                    cachedTargetLayer = singleCand
                    frameTracker.reset()
                }
                return
            }

            val cutoff = System.nanoTime() - 1_000_000_000L
            var bestLayer: String? = null
            var maxRecentFrames = -1

            for (cand in testCandidates.take(4)) {
                val latencyText = if (svc != null) {
                    svc.dump("SurfaceFlinger", arrayOf("--latency", cand)) ?: ""
                } else {
                    withTimeoutOrNull(250L) {
                        transport.executeDirect(arrayOf("dumpsys", "SurfaceFlinger", "--latency", cand))
                    } ?: ""
                }
                if (latencyText.isBlank()) continue
                val n = latencyParser.parse(latencyText, tsBuf)
                var recent = 0
                for (i in 0 until n) {
                    if (tsBuf[i] > cutoff) recent++
                }
                if (recent > maxRecentFrames) {
                    maxRecentFrames = recent
                    bestLayer = cand
                }
            }

            val chosen = bestLayer ?: testCandidates.firstOrNull()
            if (chosen != null && chosen != cachedTargetLayer) {
                cachedTargetLayer = chosen
                frameTracker.reset()
            }
        } catch (_: Exception) {
        }
    }

    private fun detectFallbackPackage(windowDump: String): String? {
        return FALLBACK_PACKAGE_REGEX.findAll(windowDump)
            .map { it.value }
            .firstOrNull { pkg ->
                val lower = pkg.lowercase()
                !lower.startsWith("android") &&
                    !lower.contains("launcher") &&
                    !lower.contains("systemui") &&
                    !lower.contains("shizuku") &&
                    !lower.contains("screenrecord") &&
                    !lower.contains("recorder") &&
                    !lower.contains("capture") &&
                    !lower.contains("overlay") &&
                    pkg != context.packageName &&
                    !transport.shouldIgnorePackage(pkg)
            }
    }

    private fun probeGpuPath(svc: PrivApi) {
        sourcesProbed = true
        val knownPaths = arrayOf(
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            "/sys/class/kgsl/kgsl-3d0/gpubusy",
            "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load",
            "/sys/class/devfreq/kgsl-3d0/gpu_load",
            "/sys/class/devfreq/kgsl-3d0/load",
            "/sys/kernel/ged/hal/gpu_utilization",
            "/sys/module/ged/parameters/gpu_loading",
            "/proc/mali/utilization",
            "/sys/class/devfreq/gpufreq/gpu_load"
        )

        for (p in knownPaths) {
            val text = svc.readText(p)
            if (!text.isNullOrBlank()) {
                val parsed = parseGpuLoad(p, text)
                if (parsed >= 0) {
                    cachedGpuPath = p
                    break
                }
            }
        }

        if (cachedGpuPath == null) {
            val devfreqDirs = svc.listDir("/sys/class/devfreq")
            for (d in devfreqDirs) {
                val lower = d.lowercase()
                if (lower.contains("gpu") || lower.contains("mali") || lower.contains("kgsl")) {
                    for (sub in arrayOf("gpu_load", "load", "utilization")) {
                        val p = "/sys/class/devfreq/$d/$sub"
                        val text = svc.readText(p)
                        if (!text.isNullOrBlank()) {
                            val parsed = parseGpuLoad(p, text)
                            if (parsed >= 0) {
                                cachedGpuPath = p
                                break
                            }
                        }
                    }
                    if (cachedGpuPath != null) break
                }
            }
        }

        probeCpuTempPath(svc)
    }

    private fun probeCpuTempPath(svc: PrivApi) {
        val cpuKeywords = arrayOf(
            "cpu", "soc", "tsens_tz_sensor", "ap-thermal",
            "krait", "kryo", "cluster", "x86_pkg_temp", "coretemp"
        )
        val dirs = svc.listDir("/sys/class/thermal")
        for (d in dirs) {
            if (d.startsWith("thermal_zone")) {
                val type = svc.readText("/sys/class/thermal/$d/type")?.trim()?.lowercase() ?: ""
                if (cpuKeywords.any { type.contains(it) }) {
                    val temp = parseThermalTemp(svc.readText("/sys/class/thermal/$d/temp"))
                    if (temp in 20f..115f) {
                        cachedCpuTempPath = "/sys/class/thermal/$d/temp"
                        return
                    }
                }
            }
        }

        val hwDirs = svc.listDir("/sys/class/hwmon")
        for (h in hwDirs) {
            val name = svc.readText("/sys/class/hwmon/$h/name")?.trim()?.lowercase() ?: ""
            if (cpuKeywords.any { name.contains(it) }) {
                for (i in 1..8) {
                    val p = "/sys/class/hwmon/$h/temp${i}_input"
                    val temp = parseThermalTemp(svc.readText(p))
                    if (temp in 20f..115f) {
                        cachedCpuTempPath = p
                        return
                    }
                }
            }
        }
    }

    private fun parseThermalTemp(raw: String?): Float {
        if (raw.isNullOrBlank()) return 0f
        val num = raw.trim().toLongOrNull() ?: return 0f
        return when {
            num > 10000L -> num / 1000.0f
            num > 100L -> num / 10.0f
            num > 0L -> num.toFloat()
            else -> 0f
        }
    }

    private fun parseGpuLoad(path: String, text: String): Int {
        val t = text.trim()
        if (t.isEmpty()) return -1

        if (path.endsWith("gpubusy")) {
            val parts = t.split(WHITESPACE_REGEX)
            if (parts.size >= 2) {
                val busy = parts[0].toLongOrNull() ?: 0L
                val total = parts[1].toLongOrNull() ?: 0L
                if (total > 0L) {
                    return ((busy * 100.0) / total).roundToInt().coerceIn(0, 100)
                }
            }
            return -1
        }

        if (path.endsWith("/proc/mali/utilization")) {
            val m = MALI_UTIL_REGEX.find(t)
            return m?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100) ?: -1
        }

        val firstNum = FIRST_NUMBER_REGEX.find(t)?.value?.toIntOrNull()
        return if (firstNum != null && firstNum in 0..100) firstNum else -1
    }

    private fun sampleHardwareMetrics(svc: PrivApi?) {
        try {
            if (svc != null) {
                if (!sourcesProbed) {
                    probeGpuPath(svc)
                }

                val stat = svc.readText("/proc/stat")
                if (!stat.isNullOrBlank()) {
                    val line = stat.lineSequence().firstOrNull { it.startsWith("cpu ") }
                    if (line != null) cachedCpuUsage = parseCpuStatLine(line)
                }

                var maxFreq = 0L
                for (i in 0 until cpuCoreCount) {
                    val f = svc.readText("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq")
                    val num = f?.trim()?.toLongOrNull() ?: continue
                    if (num > maxFreq) maxFreq = num
                }
                if (maxFreq > 0) cachedCpuGhz = (maxFreq / 1000000.0f * 100).roundToInt() / 100.0f

                var parsedGpu = -1
                if (cachedGpuPath != null) {
                    val gpuRaw = svc.readText(cachedGpuPath!!)
                    if (!gpuRaw.isNullOrBlank()) {
                        parsedGpu = parseGpuLoad(cachedGpuPath!!, gpuRaw)
                    }
                } else {
                    parsedGpu = readDirectGpuFallback()
                }

                if (parsedGpu >= 0) {
                    lastValidGpu = parsedGpu
                    consecutiveZeroGpuCycles = 0
                    cachedGpuUsage = parsedGpu
                } else {
                    consecutiveZeroGpuCycles++
                    cachedGpuUsage = if (consecutiveZeroGpuCycles < 2 && lastValidGpu > 0) {
                        lastValidGpu
                    } else {
                        0
                    }
                }

                if (cachedCpuTempPath != null) {
                    val parsedTemp = parseThermalTemp(svc.readText(cachedCpuTempPath!!))
                    if (parsedTemp in 20f..115f) {
                        cachedCpuTemp = parsedTemp
                    }
                } else {
                    cachedCpuTemp = readDirectCpuTempFallback()
                }
            } else {
                cachedCpuGhz = readDirectCpuGhzFallback()
                cachedCpuUsage = readDirectCpuUsageFallback()
                cachedGpuUsage = readDirectGpuFallback()
                cachedCpuTemp = readDirectCpuTempFallback()
            }
        } catch (_: Exception) {
            cachedCpuGhz = readDirectCpuGhzFallback()
            cachedCpuUsage = readDirectCpuUsageFallback()
            cachedGpuUsage = readDirectGpuFallback()
            cachedCpuTemp = readDirectCpuTempFallback()
        }
    }

    private fun readBatteryInfo(): Pair<Float, Int> {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempRaw = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val pct = if (scale > 0) (level * 100) / scale else level
            Pair(tempRaw / 10.0f, pct)
        } catch (_: Exception) {
            Pair(0f, 0)
        }
    }

    private fun readDirectCpuGhzFallback(): Float {
        var maxFreqKHz = 0L
        for (i in 0 until cpuCoreCount) {
            val freqFile = File("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq")
            if (freqFile.exists() && freqFile.canRead()) {
                val freq = freqFile.readText().trim().toLongOrNull() ?: 0L
                if (freq > maxFreqKHz) maxFreqKHz = freq
            }
        }
        return if (maxFreqKHz > 0) {
            (maxFreqKHz / 1000000.0f * 100).roundToInt() / 100.0f
        } else {
            0f
        }
    }

    private fun readDirectCpuUsageFallback(): Int {
        return try {
            val statFile = File("/proc/stat")
            if (statFile.exists() && statFile.canRead()) {
                val line = statFile.bufferedReader().use { it.readLine() } ?: return 0
                parseCpuStatLine(line)
            } else {
                0
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun readDirectGpuFallback(): Int {
        val paths = arrayOf(
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            "/sys/class/kgsl/kgsl-3d0/gpubusy",
            "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load",
            "/sys/class/devfreq/kgsl-3d0/gpu_load",
            "/sys/class/devfreq/kgsl-3d0/load",
            "/sys/kernel/ged/hal/gpu_utilization",
            "/sys/module/ged/parameters/gpu_loading",
            "/proc/mali/utilization"
        )
        for (p in paths) {
            try {
                val f = File(p)
                if (f.exists() && f.canRead()) {
                    val load = parseGpuLoad(p, f.readText().trim())
                    if (load >= 0) return load
                }
            } catch (_: Exception) {
            }
        }
        return 0
    }

    private fun parseCpuStatLine(line: String): Int {
        val parts = line.trim().split(WHITESPACE_REGEX)
        if (parts.size >= 5 && parts[0] == "cpu") {
            val user = parts[1].toLongOrNull() ?: 0L
            val nice = parts[2].toLongOrNull() ?: 0L
            val system = parts[3].toLongOrNull() ?: 0L
            val idle = parts[4].toLongOrNull() ?: 0L
            val iowait = if (parts.size > 5) parts[5].toLongOrNull() ?: 0L else 0L
            val irq = if (parts.size > 6) parts[6].toLongOrNull() ?: 0L else 0L
            val softirq = if (parts.size > 7) parts[7].toLongOrNull() ?: 0L else 0L
            val steal = if (parts.size > 8) parts[8].toLongOrNull() ?: 0L else 0L

            val total = user + nice + system + idle + iowait + irq + softirq + steal
            val totalIdle = idle + iowait

            if (prevTotalCpuTime > 0L) {
                val deltaTotal = total - prevTotalCpuTime
                val deltaIdle = totalIdle - prevIdleCpuTime
                prevTotalCpuTime = total
                prevIdleCpuTime = totalIdle
                if (deltaTotal > 0) {
                    val usage = ((deltaTotal - deltaIdle) * 100.0f / deltaTotal).roundToInt()
                    return usage.coerceIn(0, 100)
                }
            } else {
                prevTotalCpuTime = total
                prevIdleCpuTime = totalIdle
            }
        }
        return 0
    }

    private fun readDirectCpuTempFallback(): Float {
        val cpuKeywords = arrayOf(
            "cpu", "soc", "tsens_tz_sensor", "ap-thermal",
            "krait", "kryo", "cluster", "x86_pkg_temp", "coretemp"
        )
        try {
            val thermalDir = File("/sys/class/thermal")
            if (thermalDir.exists() && thermalDir.canRead()) {
                val zones = thermalDir.listFiles { _, name -> name.startsWith("thermal_zone") }
                if (zones != null) {
                    for (z in zones) {
                        val typeFile = File(z, "type")
                        val tempFile = File(z, "temp")
                        if (typeFile.exists() && tempFile.exists()) {
                            val type = typeFile.readText().trim().lowercase()
                            if (cpuKeywords.any { type.contains(it) }) {
                                val t = parseThermalTemp(tempFile.readText())
                                if (t in 20f..115f) return t
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        try {
            val hwmonDir = File("/sys/class/hwmon")
            if (hwmonDir.exists() && hwmonDir.canRead()) {
                val hwmons = hwmonDir.listFiles { _, name -> name.startsWith("hwmon") }
                if (hwmons != null) {
                    for (h in hwmons) {
                        val nameFile = File(h, "name")
                        val name = if (nameFile.exists()) nameFile.readText().trim().lowercase() else ""
                        if (cpuKeywords.any { name.contains(it) }) {
                            for (i in 1..8) {
                                val tempFile = File(h, "temp${i}_input")
                                if (tempFile.exists()) {
                                    val t = parseThermalTemp(tempFile.readText())
                                    if (t in 20f..115f) return t
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        return 0f
    }

    private fun formatPackageTitle(pkg: String?): String? {
        if (pkg.isNullOrBlank()) return null
        return pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
    }
}
