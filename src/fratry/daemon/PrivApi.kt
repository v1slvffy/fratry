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

package fratry.daemon

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * Privileged helper IPC contract for zero-fork `IBinder.dump`, cached sysfs/procfs
 * reads, and shell command execution via an `app_process` helper daemon.
 */
interface PrivApi {
    fun dump(service: String, args: Array<String>): String?
    fun readText(path: String): String?
    fun readTexts(paths: Array<String>): Array<String?>
    fun listDir(path: String): Array<String>
    fun exec(cmd: String): String?
    fun execWithExitCode(cmd: String): Pair<Int, String>?
    fun uid(): Int
    fun exit()
}

internal object Wire {
    const val MAGIC = 0x46505331 // "FPS1"
    const val OP_EXIT = 0
    const val OP_DUMP = 1
    const val OP_READ = 2
    const val OP_READ_MANY = 3
    const val OP_EXEC = 4
    const val OP_UID = 5
    const val OP_LIST = 6
    const val OP_EXEC_RESULT = 8

    const val OK = 0
    const val ERR = 1

    private const val MAX_STR_BYTES = 16 * 1024 * 1024 // 16 MiB
    private const val MAX_ARR_LEN = 65_536

    fun writeStr(o: DataOutputStream, s: String?) {
        if (s == null) {
            o.writeInt(-1)
        } else {
            val b = s.toByteArray()
            o.writeInt(b.size)
            o.write(b)
        }
    }

    fun readStr(i: DataInputStream): String? {
        val n = i.readInt()
        if (n == -1) return null
        if (n < 0 || n > MAX_STR_BYTES) {
            throw IOException("Invalid wire string length: $n")
        }
        val b = ByteArray(n)
        i.readFully(b)
        return String(b)
    }

    fun writeStrArr(o: DataOutputStream, a: Array<out String?>) {
        o.writeInt(a.size)
        for (s in a) writeStr(o, s)
    }

    fun readStrArr(i: DataInputStream): Array<String?> {
        val n = i.readInt()
        if (n < 0 || n > MAX_ARR_LEN) {
            throw IOException("Invalid wire array length: $n")
        }
        return Array(n) { readStr(i) }
    }
}
