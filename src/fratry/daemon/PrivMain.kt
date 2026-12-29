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

import android.os.Looper
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.PrintStream
import kotlin.system.exitProcess

/**
 * Entry point for the persistent privileged helper launched via `app_process`:
 * `CLASSPATH='<apk_or_dex>' exec app_process /system/bin --nice-name=fratry:priv fratry.daemon.PrivMain`
 */
object PrivMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val rawOut = FileOutputStream(FileDescriptor.out)
        System.setOut(PrintStream(FileOutputStream(FileDescriptor.err), true))
        val out = DataOutputStream(BufferedOutputStream(rawOut, 64 * 1024))
        val inp = DataInputStream(BufferedInputStream(FileInputStream(FileDescriptor.`in`), 8 * 1024))

        val looperReady = runCatching {
            if (Looper.getMainLooper() == null) {
                @Suppress("DEPRECATION")
                Looper.prepareMainLooper()
            }
            val atClass = Class.forName("android.app.ActivityThread")
            if (atClass.getMethod("currentActivityThread").invoke(null) == null) {
                atClass.getMethod("systemMain").invoke(null)
            }
            Looper.myLooper() != null
        }.getOrDefault(false)

        val impl = PrivImpl()

        val wireWorker = Thread({
            try {
                out.writeInt(Wire.MAGIC)
                out.writeInt(android.os.Process.myUid())
                out.flush()
                loop(inp, out, impl)
            } catch (_: Throwable) {
            } finally {
                runCatching { impl.exit() }
                exitProcess(0)
            }
        }, "fratry-wire")
        wireWorker.start()

        if (looperReady) {
            try {
                Looper.loop()
            } catch (_: Throwable) {
            } finally {
                runCatching { impl.exit() }
                exitProcess(0)
            }
        } else {
            try {
                wireWorker.join()
            } catch (_: Throwable) {
            } finally {
                runCatching { impl.exit() }
                exitProcess(0)
            }
        }
    }

    private fun loop(inp: DataInputStream, out: DataOutputStream, impl: PrivImpl) {
        while (true) {
            val op = try { inp.readInt() } catch (_: IOException) { return }
            if (op == Wire.OP_EXIT) return
            var result: ((DataOutputStream) -> Unit)? = null
            var error: String? = null
            try {
                when (op) {
                    Wire.OP_DUMP -> {
                        val service = Wire.readStr(inp) ?: ""
                        val a = Wire.readStrArr(inp).map { it ?: "" }.toTypedArray()
                        val r = runCatching { impl.dump(service, a) }
                        result = { o -> Wire.writeStr(o, r.getOrNull()) }
                    }
                    Wire.OP_READ -> {
                        val p = Wire.readStr(inp) ?: ""
                        val r = impl.readText(p)
                        result = { o -> Wire.writeStr(o, r) }
                    }
                    Wire.OP_READ_MANY -> {
                        val ps = Wire.readStrArr(inp).map { it ?: "" }.toTypedArray()
                        val r = impl.readTexts(ps)
                        result = { o -> Wire.writeStrArr(o, r) }
                    }
                    Wire.OP_LIST -> {
                        val p = Wire.readStr(inp) ?: ""
                        val r = impl.listDir(p)
                        result = { o -> Wire.writeStrArr(o, r) }
                    }
                    Wire.OP_EXEC -> {
                        val c = Wire.readStr(inp) ?: ""
                        val r = impl.exec(c)
                        result = { o -> Wire.writeStr(o, r) }
                    }
                    Wire.OP_EXEC_RESULT -> {
                        val c = Wire.readStr(inp) ?: ""
                        val r = impl.execWithExitCode(c)
                        result = { o ->
                            if (r == null) {
                                o.writeInt(0)
                            } else {
                                o.writeInt(1)
                                o.writeInt(r.first)
                                Wire.writeStr(o, r.second)
                            }
                        }
                    }
                    Wire.OP_UID -> {
                        val r = impl.uid()
                        result = { o -> o.writeInt(r) }
                    }
                    else -> error = "unknown op $op"
                }
            } catch (_: IOException) {
                return
            } catch (t: Throwable) {
                error = t.message ?: "exception"
            }
            if (error != null) {
                out.writeByte(Wire.ERR)
                Wire.writeStr(out, error)
            } else {
                out.writeByte(Wire.OK)
                result?.invoke(out)
            }
            out.flush()
        }
    }
}
