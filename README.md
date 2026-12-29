# fratry

Standalone, zero-allocation Android FPS & hardware telemetry engine extracted from **Monolyst**.

Designed as pure, drop-in Kotlin source code with no Android project or Gradle wrapper bloat. Copy `src/fratry/` into any JVM/Android codebase and wire your preferred privileged transport (Root `su`, Shizuku, Wireless ADB, or the bundled zero-fork `app_process` helper daemon).

---

## Architecture

```
src/fratry/
├── fps/
│   ├── LatencyParser.kt      # Zero-allocation `SurfaceFlinger --latency` parser (Android 10-16)
│   ├── LayerResolver.kt      # BLAST / SurfaceView layer scoring, focus parser & LayerChooser
│   ├── FrameTracker.kt       # Ring-buffer present-timestamp tracker (FPS, 1% / 0.1% lows, jank)
│   ├── FpsStats.kt           # Reusable mutable stats container
│   └── FpsRecordSession.kt   # Session recording data model
├── telemetry/
│   ├── TelemetryData.kt      # Immutable telemetry snapshot
│   ├── TelemetryTransport.kt # Pluggable transport interface (Root / Shizuku / ADB / PrivApi)
│   └── TelemetryCollector.kt # 250ms FPS loop + 1000ms CPU/GPU/Thermal/Battery/RAM collector
└── daemon/
    ├── PrivApi.kt            # Length-prefixed binary wire protocol (`FPS1`) & IPC interface
    ├── PrivImpl.kt           # Direct `ServiceManager` + `IBinder.dump` pipe & LRU sysfs cache
    ├── PrivMain.kt           # Persistent privileged `app_process` entrypoint
    └── PrivClient.kt         # Binary stdin/stdout client with handshake timeout & stderr drain
```

---

## Key Capabilities

- **True Presented Frame Tracking (`SurfaceFlinger --latency`)**
  - Parses column 2 (`actualPresentTime`) from Android's 127-frame compositor ring buffer without per-line string allocations.
  - Handles `RequestedLayerState{...}` wrappers, BLAST `SurfaceView` layers, hex prefixes, and multi-display dumps across AOSP, OriginOS, HyperOS, OneUI, and ColorOS (Android 10-16).
- **Sub-Integer FPS, Frame-Time & Jank Analysis**
  - Computes real-time sub-integer FPS, average/max frame time (ms), `1% low`, `0.1% low`, `jank`, and `bigJank` metrics with stall grace handling and pause filtering (`>= 1000 ms`).
- **Zero-Fork Privileged Helper Daemon (`fratry.daemon`)**
  - Spawns once via `app_process` (`CLASSPATH='<apk>' exec app_process /system/bin --nice-name=fratry:priv fratry.daemon.PrivMain`).
  - Queries `SurfaceFlinger` and `window` services directly through `IBinder.dump()` pipes in `< 1 ms` without spawning `dumpsys` subprocesses per tick.
  - Maintains a bounded 64-entry LRU cache of `RandomAccessFile` descriptors for fast `/proc` & `/sys` polling.
- **Universal Hardware Telemetry**
  - **CPU:** Per-core max frequency (`scaling_cur_freq`), delta load (`/proc/stat`), and thermal zone / `hwmon` temperature probing.
  - **GPU:** Auto-detects Qualcomm Adreno (`gpu_busy_percentage`, `gpubusy`, devfreq), MediaTek GED (`gpu_utilization`, `gpu_loading`), ARM Mali (`/proc/mali/utilization`), and generic `/sys/class/devfreq/*gpu*` nodes.
  - **System:** Battery temperature/percentage, `ActivityManager.MemoryInfo` RAM stats, and active display resolution.

---

## Drop-In Integration

### 1. Pure FPS Engine (no Android Context required)

```kotlin
import fratry.fps.FpsStats
import fratry.fps.FrameTracker
import fratry.fps.LatencyParser
import fratry.fps.LayerResolver

val parser = LatencyParser()
val tracker = FrameTracker(capacity = 4096)
val timestamps = LongArray(256)
val stats = FpsStats()

// 1) Resolve focused layer from `dumpsys window displays` & `dumpsys SurfaceFlinger --list`
val focused = LayerResolver.focusedComponent(windowDisplaysOutput)
val pkg = focused?.let { LayerResolver.packageOf(it) } ?: "com.example.game"
val layer = LayerResolver.candidates(sfListOutput, pkg, focused).firstOrNull()

// 2) Feed `dumpsys SurfaceFlinger --latency "<layer>"` every 250ms
val count = parser.parse(latencyOutput, timestamps)
if (parser.refreshPeriodNs > 0L) {
    tracker.vsyncPeriodNs = parser.refreshPeriodNs
}
tracker.add(timestamps, count)

val nowNs = System.nanoTime()
val fps = tracker.currentFps(nowNs, windowNs = 1_000_000_000L)
tracker.computeStats(nowNs, windowNs = 1_000_000_000L, out = stats)
```

### 2. Full Hardware + FPS Collector

Implement `TelemetryTransport` for your privilege backend (Root `su`, Shizuku, Wireless ADB, or `PrivClient`):

```kotlin
import fratry.daemon.PrivApi
import fratry.telemetry.TelemetryCollector
import fratry.telemetry.TelemetryTransport

val transport = object : TelemetryTransport {
    override fun isPrivilegeAvailable(): Boolean = true

    override fun getPrivService(): PrivApi? = myPrivClient // or null to use executeDirect()

    override suspend fun executeDirect(cmd: Array<String>): String? {
        val proc = ProcessBuilder("su", "-c", cmd.joinToString(" ") { "'$it'" })
            .redirectErrorStream(true)
            .start()
        return proc.inputStream.bufferedReader().use { it.readText() }
    }
}

val collector = TelemetryCollector(context, transport)
collector.start()

// Collect `collector.telemetry` (StateFlow<TelemetryData>)
```

### 3. Optional: Spawning the Zero-Fork `:priv` Daemon

```sh
CLASSPATH='/path/to/app.apk' exec app_process /system/bin --nice-name=fratry:priv fratry.daemon.PrivMain
```

Connect from your app using `PrivClient(process)` and call `client.handshake()` before passing it to `TelemetryTransport.getPrivService()`.

---

## Requirements

- **Kotlin** (coroutines `kotlinx-coroutines-core` required only for `TelemetryCollector`; `fratry.fps` and `fratry.daemon` use only the Kotlin/Java stdlib + Android framework APIs).
- **Android 10-16 (API 29-36+)** with privileged access (**Root**, **Shizuku**, or **Wireless ADB**) for `SurfaceFlinger` and `window` dumps.

---

## License

Licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE) for details.
