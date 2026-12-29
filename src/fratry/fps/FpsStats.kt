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

class FpsStats {
    var frames = 0
    var avgFps = 0f
    var avgFrameTimeMs = 0f
    var maxFrameTimeMs = 0f
    var low1Fps = 0f
    var low01Fps = 0f
    var jank = 0
    var bigJank = 0

    fun clear() {
        frames = 0
        avgFps = 0f
        avgFrameTimeMs = 0f
        maxFrameTimeMs = 0f
        low1Fps = 0f
        low01Fps = 0f
        jank = 0
        bigJank = 0
    }
}
