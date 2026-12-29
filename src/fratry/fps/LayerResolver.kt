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

import java.util.ArrayList

/**
 * Finds the foreground app and the SurfaceFlinger layer that carries its frames.
 * Supports Android 10 through 16 across AOSP, OriginOS, HyperOS, OneUI, ColorOS, etc.
 */
object LayerResolver {
    private const val WRAPPER = "RequestedLayerState{"
    private val NAME_WITH_ID = Regex("""^(.*#\d+)(?:\s|$)""")
    private val HEX_TOKEN_PREFIX = Regex("""^[0-9a-fA-F]{4,}\s+""")

    fun extractName(line: String): String? {
        var s = line.trim()
        if (s.isEmpty()) return null
        if (s.startsWith(WRAPPER) && s.endsWith("}")) {
            s = s.substring(WRAPPER.length, s.length - 1).trim()
        }
        val m = NAME_WITH_ID.find(s) ?: return s
        return m.groupValues[1]
    }

    /** Higher is better; negative means "never use". */
    fun score(name: String, pkg: String, component: String?): Int {
        if (!name.contains(pkg)) return -1
        if (name.startsWith("Background for") ||
            name.startsWith("Bounds for") ||
            name.startsWith("Surface(name=") ||
            name.startsWith("ActivityRecord{") ||
            name.startsWith("AppWindowToken{") ||
            name.startsWith("Token{") ||
            name.startsWith("Task=") ||
            name.contains("ActivityRecordInputSink") ||
            name.contains("rotation-leash") ||
            name.contains("Leash") ||
            name.startsWith("Splash Screen")
        ) return -1

        var s = when {
            name.contains("SurfaceView") && name.contains("(BLAST)") -> 50
            name.contains("SurfaceView") -> 40
            !HEX_TOKEN_PREFIX.containsMatchIn(name) -> 30
            else -> 10
        }
        if (component != null && name.contains(component)) s += 5
        return s
    }

    /** Candidate layer names for [pkg], best first. */
    fun candidates(listOutput: CharSequence, pkg: String, component: String?): List<String> {
        val result = ArrayList<Pair<String, Int>>()
        for (line in listOutput.lineSequence()) {
            if (!line.contains(pkg)) continue
            val name = extractName(line) ?: continue
            val sc = score(name, pkg, component)
            if (sc >= 0) result.add(name to sc)
        }
        result.sortByDescending { it.second }
        return result.map { it.first }
    }

    /**
     * Parses window dumps to find the focused app component "pkg/Activity".
     * Checks mFocusedApp, mCurrentFocus, mFocusedWindow, topResumedActivity, etc.
     */
    fun focusedComponent(windowDump: CharSequence): String? {
        var fromCurrentFocus: String? = null
        for (line in windowDump.lineSequence()) {
            val t = line.trim()
            if (t.startsWith("mFocusedApp=") || t.startsWith("topResumedActivity=")) {
                findComponentInLine(t)?.let { return it }
            } else if (fromCurrentFocus == null && (t.startsWith("mCurrentFocus=") || t.startsWith("mFocusedWindow="))) {
                fromCurrentFocus = findComponentInLine(t)
            }
        }
        return fromCurrentFocus ?: findComponentInLine(windowDump.toString())
    }

    private fun findComponentInLine(line: String): String? {
        val u = line.indexOf(" u0 ").let { if (it >= 0) it else Regex(""" u\d+ """).find(line)?.range?.first ?: -1 }
        if (u >= 0) {
            val start = line.indexOf(' ', u + 1) + 1
            var end = start
            while (end < line.length && line[end] != ' ' && line[end] != '}') end++
            val token = line.substring(start, end)
            if (token.contains('/')) return normalize(token)
        }
        val m = Regex("""([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)/([a-zA-Z0-9_.]+)""").find(line)
        if (m != null) {
            val pkg = m.groupValues[1]
            val cls = m.groupValues[2]
            return normalize("$pkg/$cls")
        }
        return null
    }

    fun normalize(component: String): String {
        val slash = component.indexOf('/')
        if (slash < 0 || slash + 1 >= component.length || component[slash + 1] != '.') return component
        val pkg = component.substring(0, slash)
        return pkg + "/" + pkg + component.substring(slash + 1)
    }

    fun packageOf(component: String): String = component.substringBefore('/')
}

object LayerChooser {
    fun choose(current: String?, currentFrames: Int, currentListed: Boolean, candidates: List<Pair<String, Int>>): String? {
        var best: String? = null
        var bestFrames = -1
        for ((name, frames) in candidates) {
            if (frames > bestFrames) {
                best = name
                bestFrames = frames
            }
        }
        if (current != null && currentListed && currentFrames > maxOf(bestFrames, 0)) return current
        return best ?: if (current != null && currentListed) current else null
    }
}
