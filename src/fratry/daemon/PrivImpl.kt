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

import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.RandomAccessFile
import java.util.LinkedHashMap
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * In-daemon implementation of [PrivApi] running inside a privileged `app_process`.
 * Uses direct `ServiceManager.getService` + `IBinder.dump` pipes (< 1 ms, zero forks)
 * and a bounded LRU cache of open `RandomAccessFile` descriptors for sysfs/procfs reads.
 */
class PrivImpl : PrivApi {
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "fratry-io").apply { isDaemon = true } }
    private val binders = ConcurrentHashMap<String, IBinder>()

    override fun uid(): Int = android.os.Process.myUid()

    override fun exit() {
        synchronized(files) {
            for (raf in files.values) {
                try { raf.close() } catch (_: Throwable) {}
            }
            files.clear()
        }
        try { pool.shutdownNow() } catch (_: Throwable) {}
    }

    private fun binder(name: String): IBinder? {
        binders[name]?.let { if (it.isBinderAlive) return it }
        val b = try {
            Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, name) as IBinder?
        } catch (_: Throwable) {
            null
        }
        if (b != null) binders[name] = b else binders.remove(name)
        return b
    }

    override fun dump(service: String, args: Array<String>): String? {
        val b = binder(service) ?: return runDumpsys(service, args)
        val pipe = try { ParcelFileDescriptor.createPipe() } catch (_: Throwable) { return runDumpsys(service, args) }
        val reader = pool.submit(Callable {
            ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { String(it.readBytes()) }
        })
        try {
            b.dump(pipe[1].fileDescriptor, args)
        } catch (_: Throwable) {
            binders.remove(service)
        } finally {
            try { pipe[1].close() } catch (_: Throwable) {}
        }
        return try {
            reader.get(3, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            reader.cancel(true)
            try { pipe[0].close() } catch (_: Throwable) {}
            null
        }
    }

    private fun runDumpsys(service: String, args: Array<String>): String? {
        var p: Process? = null
        var out: Future<String>? = null
        return try {
            val cmd = ArrayList<String>(args.size + 2).apply {
                add("dumpsys")
                add(service)
                addAll(args)
            }
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            p = proc
            proc.outputStream.close()
            out = pool.submit(Callable { proc.inputStream.use { String(it.readBytes()) } })
            if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                out.cancel(true)
                return null
            }
            out.get(2, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            out?.cancel(true)
            p?.destroyForcibly()
            null
        }
    }

    private val files = object : LinkedHashMap<String, RandomAccessFile>(MAX_CACHED_FILES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RandomAccessFile>): Boolean {
            if (size > MAX_CACHED_FILES) {
                try { eldest.value.close() } catch (_: Throwable) {}
                return true
            }
            return false
        }
    }
    private val fileBuf = ByteArray(128 * 1024)

    override fun readText(path: String): String? = synchronized(files) { readLocked(path) }

    override fun readTexts(paths: Array<String>): Array<String?> = synchronized(files) {
        Array(paths.size) { readLocked(paths[it]) }
    }

    private fun readLocked(path: String): String? {
        repeat(2) {
            val raf = files[path] ?: try {
                RandomAccessFile(path, "r").also { files[path] = it }
            } catch (_: Throwable) {
                return null
            }
            try {
                raf.seek(0)
                var total = 0
                while (total < fileBuf.size) {
                    val r = raf.read(fileBuf, total, fileBuf.size - total)
                    if (r <= 0) break
                    total += r
                }
                return String(fileBuf, 0, total)
            } catch (_: Throwable) {
                try { raf.close() } catch (_: Throwable) {}
                files.remove(path)
            }
        }
        return null
    }

    override fun listDir(path: String): Array<String> = File(path).list()?.sortedArray() ?: emptyArray()

    override fun exec(cmd: String): String? = execWithExitCode(cmd)?.second

    override fun execWithExitCode(cmd: String): Pair<Int, String>? {
        var p: Process? = null
        var out: Future<String>? = null
        return try {
            val proc = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
            p = proc
            proc.outputStream.close()
            out = pool.submit(Callable { proc.inputStream.use { String(it.readBytes()) } })
            if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                out.cancel(true)
                return Pair(-1, "Command timed out")
            }
            val output = try {
                out.get(2, TimeUnit.SECONDS)
            } catch (_: Throwable) {
                out.cancel(true)
                ""
            }
            Pair(proc.exitValue(), output.trimEnd('\r', '\n'))
        } catch (t: Throwable) {
            out?.cancel(true)
            p?.destroyForcibly()
            Pair(-1, t.message ?: "Command execution failed")
        }
    }

    private companion object {
        const val MAX_CACHED_FILES = 64
    }
}
