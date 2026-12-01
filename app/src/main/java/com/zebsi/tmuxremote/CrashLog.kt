package com.zebsi.tmuxremote

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Base64
import android.util.Log
import java.io.File

/**
 * Try-out (debuggable) builds only: notes why the app died and hands the note to the host,
 * into ~/.cache/tmuxremote/crash/, so a crash on a phone without a cable can be looked into.
 * Released builds do nothing here.
 */
object CrashLog {
    private var dir: File? = null

    fun init(ctx: Context) {
        if ((ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
        val d = File(ctx.filesDir, "crash").apply { mkdirs() }
        dir = d
        // A crash in the app's own code: keep the stack, then let Android handle it as usual.
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { File(d, "java-${System.currentTimeMillis()}.txt").writeText("thread ${t.name}\n" + Log.getStackTraceString(e)) }
            before?.uncaughtException(t, e)
        }
        // Everything else (a crash in a native library, out of memory, not responding):
        // Android remembers how the process ended and tells us at the next start.
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            val am = ctx.getSystemService(ActivityManager::class.java)
            val seen = Store.exitSeen
            var newest = seen
            for (x in am.getHistoricalProcessExitReasons(ctx.packageName, 0, 8)) {
                if (x.timestamp <= seen) continue
                newest = maxOf(newest, x.timestamp)
                File(d, "exit-${x.timestamp}.txt").writeText("$x\n")
                x.traceInputStream?.use { i ->
                    val trace = i.readBytes()
                    File(d, "exit-${x.timestamp}.trace").writeBytes(trace.copyOf(minOf(trace.size, 400_000)))
                }
            }
            Store.exitSeen = newest
        }
    }

    /** Link thread: send the notes in pieces. [run] runs a command on the host and tells whether it worked. */
    fun upload(run: (String) -> Boolean) {
        val files = dir?.listFiles()?.sortedBy { it.name } ?: return
        for (f in files) {
            val to = "\"\$HOME/.cache/tmuxremote/crash/${f.name}\""
            if (!run("mkdir -p \"\$HOME/.cache/tmuxremote/crash\" && : > $to")) return
            val bytes = f.readBytes()
            var at = 0
            while (at < bytes.size) {
                val n = minOf(45_000, bytes.size - at)
                if (!run("printf %s ${Base64.encodeToString(bytes, at, n, Base64.NO_WRAP)} | base64 -d >> $to")) return
                at += n
            }
            f.delete()
        }
    }
}
