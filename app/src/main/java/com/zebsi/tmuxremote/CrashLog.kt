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
        note("app process started")
    }

    /** One line for the diary of what the app did (try-out builds only), sent to the host with the crash notes. */
    @Synchronized
    fun note(what: String) {
        val d = dir ?: return
        runCatching {
            val f = File(d, "events.txt")
            if (f.length() > 200_000) f.delete()
            f.appendText("${java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())} $what\n")
        }
    }

    @Synchronized
    private fun sealDiary() {
        val d = dir ?: return
        val f = File(d, "events.txt")
        if (f.length() > 0) f.renameTo(File(d, "events-${System.currentTimeMillis()}.txt"))
    }

    /** Link thread: send the notes in pieces. [run] runs a command on the host and tells whether it worked. */
    fun upload(run: (String) -> Boolean) {
        sealDiary()
        val files = dir?.listFiles()?.sortedBy { it.name } ?: return
        for (f in files) {
            // The diary is kept as one growing file on the host; every other note is a file of its own.
            val diary = f.name.startsWith("events-")
            val to = "\"\$HOME/.cache/tmuxremote/crash/${if (diary) "events.txt" else f.name}\""
            if (!run("mkdir -p \"\$HOME/.cache/tmuxremote/crash\"" + if (diary) "" else " && : > $to")) return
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
