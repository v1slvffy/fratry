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

/**
 * Parses `dumpsys SurfaceFlinger --latency "<layer>"` without allocating per line.
 *
 * Output format (Android 10-16):
 * ```
 * <refresh period ns>
 * <desiredPresentTime> <actualPresentTime> <frameReadyTime>   (x127, oldest first)
 * ```
 * Column 2 (actualPresentTime) is when the frame actually reached the display.
 * Pending frames report INT64_MAX, empty slots report 0.
 */
class LatencyParser {
    /** Refresh period from the header line, in ns (0 if absent). */
    var refreshPeriodNs: Long = 0L
        private set

    /**
     * Parses [text] and writes valid actual-present timestamps (ascending) into [out].
     * @return number of timestamps written.
     */
    fun parse(text: CharSequence, out: LongArray): Int {
        refreshPeriodNs = 0L
        val n = text.length
        var i = 0
        var headerDone = false
        var count = 0
        while (i < n) {
            var nums = 0
            var a = 0L
            var b = 0L
            var junk = false
            while (i < n && text[i] != '\n') {
                val ch = text[i]
                if (ch in '0'..'9') {
                    var v = 0L
                    var overflow = false
                    while (i < n && text[i] in '0'..'9') {
                        val d = text[i] - '0'
                        if (v > (Long.MAX_VALUE - d) / 10) overflow = true else v = v * 10 + d
                        i++
                    }
                    if (overflow) v = Long.MAX_VALUE
                    when (nums) {
                        0 -> a = v
                        1 -> b = v
                    }
                    nums++
                } else {
                    if (ch != ' ' && ch != '\t' && ch != '\r') junk = true
                    i++
                }
            }
            i++ // skip '\n'
            if (nums == 0 || junk) continue
            if (!headerDone) {
                headerDone = true
                if (nums == 1) {
                    refreshPeriodNs = a
                    continue
                }
            }
            if (nums >= 3 && b != 0L && b != Long.MAX_VALUE && count < out.size) {
                out[count++] = b
            }
        }
        for (k in 1 until count) {
            val v = out[k]
            var j = k - 1
            while (j >= 0 && out[j] > v) {
                out[j + 1] = out[j]
                j--
            }
            out[j + 1] = v
        }
        return count
    }
}
