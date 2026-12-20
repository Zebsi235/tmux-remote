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
    private var build = ""
    private var sealedAt = 0L // link thread

    fun init(ctx: Context) {
        if ((ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
        val d = File(ctx.filesDir, "crash").apply { mkdirs() }
        dir = d
        build = runCatching {
            val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            "${p.versionName} (${if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else 0})"
        }.getOrDefault("?")
        // Notes of the old layout (one shared folder) are not bound to a host: they go nowhere.
        d.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
        val any = File(d, ANY).apply { mkdirs() }
        // A crash in the app's own code: keep the stack, then let Android handle it as usual.
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { File(any, "java-${System.currentTimeMillis()}.txt").writeText("build $build\nthread ${t.name}\n" + Log.getStackTraceString(e)) }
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
                File(any, "exit-${x.timestamp}.txt").writeText("$x\n")
                x.traceInputStream?.use { i ->
                    val trace = i.readBytes()
                    File(any, "exit-${x.timestamp}.trace").writeBytes(trace.copyOf(minOf(trace.size, 400_000)))
                }
            }
            Store.exitSeen = newest
        }
        note("app process started, build $build")
    }

    private const val ANY = "any"
    private fun hostDir(d: File, hostId: String?) = File(d, if (hostId == null) ANY else "h-" + hostId.filter { it.isLetterOrDigit() || it == '-' })

    /**
     * One line for the diary of what the app did (try-out builds only). It is bound to the host
     * connected at that moment and is only ever sent to that host.
     */
    @Synchronized
    fun note(what: String, hostId: String? = TmuxLink.hostId) {
        val d = dir ?: return
        runCatching {
            val hd = hostDir(d, hostId).apply { mkdirs() }
            val f = File(hd, "events.txt")
            if (f.length() > 200_000) f.delete()
            if (!f.exists()) f.writeText("${stamp()} diary of build $build\n")
            f.appendText("${stamp()} $what\n")
        }
    }

    private fun stamp() = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())

    /** The active diary becomes a sealed file with a name of its own; only sealed files are sent. */
    @Synchronized
    private fun seal(hd: File) {
        val f = File(hd, "events.txt")
        if (f.length() > 0) f.renameTo(File(hd, "events-${System.currentTimeMillis()}.txt"))
    }

    /**
     * Link thread, after the reply poll: send one sealed note to [hostId]. Notes of that host go
     * there; notes bound to no host (crashes, app start) only to the station, the host of the
     * last call ([Store.diagHostId]). Each file is written to a part file first and then moved
     * or appended once, marked done, so a retry after a broken link never doubles it. The diary
     * is sealed at most once a minute.
     */
    fun upload(hostId: String, run: (String) -> Boolean) {
        val d = dir ?: return
        val dirs = mutableListOf(hostDir(d, hostId))
        if (hostId == Store.diagHostId) dirs.add(File(d, ANY))
        val now = System.currentTimeMillis()
        val sealNow = now - sealedAt > 60_000
        if (sealNow) sealedAt = now
        var budget = 1
        for (hd in dirs) {
            if (!hd.isDirectory) continue
            if (sealNow) seal(hd)
            val files = hd.listFiles()?.filter { it.isFile && it.name != "events.txt" }?.sortedBy { it.name } ?: continue
            for (f in files) {
                if (budget-- <= 0) return
                val diary = f.name.startsWith("events-")
                val remote = "\"\$HOME/.cache/tmuxremote/crash"
                val part = "$remote/.part-${hd.name}-${f.name}\""
                if (!run("mkdir -p $remote\" && : > $part")) return
                val bytes = f.readBytes()
                var at = 0
                while (at < bytes.size) {
                    val n = minOf(45_000, bytes.size - at)
                    if (!run("printf %s ${Base64.encodeToString(bytes, at, n, Base64.NO_WRAP)} | base64 -d >> $part")) return
                    at += n
                }
                val done = "$remote/.done-${hd.name}-${f.name}\""
                val finish = if (diary) "[ -e $done ] || { cat $part >> $remote/events.txt\" && : > $done; }; rm -f $part"
                else "mv -f $part $remote/${f.name}\""
                if (!run(finish)) return
                f.delete()
            }
        }
    }
}
