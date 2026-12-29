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

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Binary wire client talking to a spawned [PrivMain] `app_process` over stdin/stdout.
 */
class PrivClient(private val proc: Process) : PrivApi {
    private val out = DataOutputStream(BufferedOutputStream(proc.outputStream, 8 * 1024))
    private val inp = DataInputStream(BufferedInputStream(proc.inputStream, 64 * 1024))
    private val lock = Any()

    @Volatile
    var dead = false
        private set

    var helperUid = -1
        private set

    init {
        Thread({
            try {
                proc.errorStream.use { es ->
                    val buf = ByteArray(4096)
                    while (es.read(buf) >= 0) {
                        // Drain stderr continuously to prevent pipe deadlocks
                    }
                }
            } catch (_: Throwable) {
            }
        }, "fratry-stderr-drain").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Scans stdout for [Wire.MAGIC] (skipping up to 64 KB of startup noise) and reads the
     * helper UID. Enforces [HANDSHAKE_TIMEOUT_MS] by forcibly destroying a stalled process.
     */
    fun handshake(): Boolean {
        val completed = AtomicBoolean(false)
        val watcher = Thread({
            try {
                Thread.sleep(HANDSHAKE_TIMEOUT_MS)
                if (!completed.get()) {
                    dead = true
                    try { proc.destroyForcibly() } catch (_: Throwable) {}
                }
            } catch (_: InterruptedException) {
            }
        }, "fratry-handshake-timeout").apply {
            isDaemon = true
            start()
        }
        return try {
            var window = 0
            var skipped = 0
            while (skipped < 64 * 1024) {
                val b = inp.read()
                if (b < 0) return false
                window = (window shl 8) or b
                if (window == Wire.MAGIC) {
                    helperUid = inp.readInt()
                    return true
                }
                skipped++
            }
            false
        } catch (_: Throwable) {
            false
        } finally {
            completed.set(true)
            watcher.interrupt()
        }
    }

    private inline fun <T> call(op: Int, writeArgs: (DataOutputStream) -> Unit, read: (DataInputStream) -> T): T =
        synchronized(lock) {
            if (dead) throw IOException("helper process is gone")
            try {
                out.writeInt(op)
                writeArgs(out)
                out.flush()
                val status = inp.readUnsignedByte()
                if (status != Wire.OK) throw IOException(Wire.readStr(inp) ?: "helper error")
                read(inp)
            } catch (t: Throwable) {
                dead = true
                throw t
            }
        }

    override fun dump(service: String, args: Array<String>): String? =
        call(Wire.OP_DUMP, { Wire.writeStr(it, service); Wire.writeStrArr(it, args) }) { Wire.readStr(it) }

    override fun readText(path: String): String? =
        call(Wire.OP_READ, { Wire.writeStr(it, path) }) { Wire.readStr(it) }

    override fun readTexts(paths: Array<String>): Array<String?> =
        call(Wire.OP_READ_MANY, { Wire.writeStrArr(it, paths) }) { Wire.readStrArr(it) }

    override fun listDir(path: String): Array<String> =
        call(Wire.OP_LIST, { Wire.writeStr(it, path) }) { i -> Wire.readStrArr(i).map { it ?: "" }.toTypedArray() }

    override fun exec(cmd: String): String? =
        call(Wire.OP_EXEC, { Wire.writeStr(it, cmd) }) { Wire.readStr(it) }

    override fun execWithExitCode(cmd: String): Pair<Int, String>? = try {
        call(Wire.OP_EXEC_RESULT, { Wire.writeStr(it, cmd) }) { i ->
            val present = i.readInt()
            if (present == 0) {
                null
            } else {
                val exitCode = i.readInt()
                val output = Wire.readStr(i) ?: ""
                Pair(exitCode, output)
            }
        }
    } catch (_: Throwable) {
        null
    }

    override fun uid(): Int = call(Wire.OP_UID, {}) { it.readInt() }

    override fun exit() {
        dead = true
        try { proc.destroyForcibly() } catch (_: Throwable) {}
        try { out.close() } catch (_: Throwable) {}
        try { inp.close() } catch (_: Throwable) {}
    }

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 6_000L
    }
}
