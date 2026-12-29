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

import java.util.Arrays

/**
 * Accumulates actual-present timestamps from successive `--latency` dumps and
 * derives FPS statistics with sub-integer precision, 1% / 0.1% lows, and jank metrics.
 */
class FrameTracker(capacity: Int = 4096) {
    private val ts = LongArray(capacity)
    private var head = 0
    private var size = 0
    private val sortBuf = FloatArray(capacity)

    var lastTimestamp: Long = 0L
        private set

    var gapCount: Int = 0
        private set

    var sessionFrames: Long = 0L
        private set
    var sessionJank: Int = 0
        private set
    var sessionBigJank: Int = 0
        private set

    var vsyncPeriodNs: Long = 16_666_667L
    private var statsFromNs = 0L

    private var prev1 = 0f
    private var prev2 = 0f
    private var prev3 = 0f

    @Synchronized
    fun reset() {
        head = 0
        size = 0
        lastTimestamp = 0L
        gapCount = 0
        sessionFrames = 0
        sessionJank = 0
        sessionBigJank = 0
        statsFromNs = 0L
        prev1 = 0f
        prev2 = 0f
        prev3 = 0f
    }

    @Synchronized
    fun resetSession() {
        sessionFrames = 0
        sessionJank = 0
        sessionBigJank = 0
        gapCount = 0
        statsFromNs = lastTimestamp
        prev1 = 0f
        prev2 = 0f
        prev3 = 0f
    }

    val frameCount: Int @Synchronized get() = size

    @Synchronized
    fun add(present: LongArray, count: Int): Int {
        if (count == 0) return 0
        if (lastTimestamp != 0L && present[0] > lastTimestamp && count >= FULL_BUFFER_THRESHOLD) {
            gapCount++
        }
        var added = 0
        for (k in 0 until count) {
            val t = present[k]
            if (t <= lastTimestamp) continue
            if (lastTimestamp != 0L) {
                val ftMs = (t - lastTimestamp) / 1_000_000f
                if (ftMs < PAUSE_MS) {
                    trackJank(ftMs)
                }
            }
            ts[head] = t
            head = (head + 1) % ts.size
            if (size < ts.size) size++
            lastTimestamp = t
            added++
        }
        sessionFrames += added
        return added
    }

    private fun trackJank(ftMs: Float) {
        if (prev3 > 0f) {
            val avg3 = (prev1 + prev2 + prev3) / 3f
            val vsyncMs = vsyncPeriodNs / 1_000_000f
            if (ftMs > 2f * avg3 && ftMs > 2f * vsyncMs) {
                sessionJank++
                if (ftMs > 3f * avg3 && ftMs > BIG_JANK_MS) sessionBigJank++
            }
        }
        prev3 = prev2
        prev2 = prev1
        prev1 = ftMs
    }

    private fun at(iFromOldest: Int): Long {
        val curSize = size
        if (iFromOldest < 0 || iFromOldest >= curSize || curSize == 0) return 0L
        val start = ((head - curSize) % ts.size + ts.size) % ts.size
        val idx = ((start + iFromOldest) % ts.size + ts.size) % ts.size
        return ts[idx]
    }

    @Synchronized
    fun currentFps(nowNs: Long, windowNs: Long): Float {
        val curSize = size
        if (curSize == 0) return 0f
        val from = nowNs - windowNs
        var n = 0
        var oldest = 0L
        var i = curSize - 1
        while (i >= 0) {
            val t = at(i)
            if (t <= from) break
            oldest = t
            n++
            i--
        }
        if (n == 0) return 0f
        val newest = at(curSize - 1)
        if (newest == 0L || oldest == 0L) return 0f
        if (n >= 3) {
            val span = newest - oldest
            if (span > 0) {
                val avgInterval = span / (n - 1)
                val sinceLast = nowNs - newest
                if (sinceLast <= maxOf(3 * avgInterval, STALL_GRACE_NS)) {
                    return (n - 1) * 1e9f / span
                }
            }
        }
        return n * 1e9f / windowNs
    }

    @Synchronized
    fun computeStats(nowNs: Long, windowNs: Long, out: FpsStats) {
        out.clear()
        val curSize = size
        if (curSize < 2) return
        val from = maxOf(nowNs - windowNs, statsFromNs)
        var n = 0
        var sumMs = 0.0
        var maxMs = 0f
        for (k in 1 until curSize) {
            val t0 = at(k - 1)
            if (t0 <= from || t0 == 0L) continue
            val tk = at(k)
            if (tk == 0L) continue
            val ftMs = (tk - t0) / 1_000_000f
            if (ftMs >= PAUSE_MS) continue
            sortBuf[n++] = ftMs
            sumMs += ftMs
            if (ftMs > maxMs) maxMs = ftMs
        }
        if (n == 0) return
        val avgMs = (sumMs / n).toFloat()
        Arrays.sort(sortBuf, 0, n)
        out.frames = n
        out.avgFps = 1000f / avgMs
        out.avgFrameTimeMs = avgMs
        out.maxFrameTimeMs = maxMs
        out.low1Fps = 1000f / worstMean(n, 0.01f)
        out.low01Fps = 1000f / worstMean(n, 0.001f)
        out.jank = sessionJank
        out.bigJank = sessionBigJank
    }

    private fun worstMean(n: Int, fraction: Float): Float {
        val k = maxOf(1, kotlin.math.ceil(n * fraction.toDouble()).toInt())
        var sum = 0.0
        for (i in n - k until n) sum += sortBuf[i]
        return (sum / k).toFloat()
    }

    @Synchronized
    fun recentFrameTimes(out: FloatArray): Int {
        val curSize = size
        val want = minOf(out.size, curSize - 1)
        if (want <= 0) return 0
        val startK = curSize - want
        for (j in 0 until want) {
            val k = startK + j
            out[j] = (at(k) - at(k - 1)) / 1_000_000f
        }
        return want
    }

    companion object {
        const val PAUSE_MS = 1000f
        const val BIG_JANK_MS = 125f
        const val FULL_BUFFER_THRESHOLD = 120
        const val STALL_GRACE_NS = 50_000_000L
    }
}
