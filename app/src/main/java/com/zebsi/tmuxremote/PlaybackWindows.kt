package com.zebsi.tmuxremote

/** Monotonic microphone and speaker timestamps. Endpoints are exclusive. */
internal class PlaybackWindows {
    private data class Window(val id: String, val start: Long, var end: Long?, var tail: Long = 0)
    private val windows = mutableListOf<Window>()

    @Synchronized
    fun start(id: String, time: Long) {
        // AudioRecord holds a fraction of a second. Keep extra history for delayed reads.
        windows.removeAll { it.end != null && it.end!! + it.tail < time - 60_000_000_000L }
        windows.add(Window(id, time, null))
    }

    @Synchronized
    fun end(id: String, time: Long, tail: Long): Boolean {
        val window = windows.lastOrNull { it.id == id && it.end == null } ?: return false
        window.end = maxOf(window.start, time)
        window.tail = tail
        return true
    }

    @Synchronized
    fun active(time: Long, includeTail: Boolean) = windows.any {
        time >= it.start && (it.end == null || time < it.end!! + if (includeTail) it.tail else 0)
    }

    /** Ranges of a 16 kHz microphone read in which the speaker or its tail was audible. */
    @Synchronized
    fun mutedSamples(first: Long, count: Int): List<IntRange> {
        fun index(time: Long): Int {
            val delta = (time - first).coerceIn(0, count * 62_500L)
            return ((delta + 62_499) / 62_500).toInt()
        }
        val muted = mutableListOf<IntRange>()
        for (window in windows) {
            val from = index(window.start)
            val until = window.end?.let { index(it + window.tail) } ?: count
            if (from < until) muted.add(from until until)
        }
        return muted
    }
}

/** Deliver clean PCM on either side of playback, ending a recogniser segment at each gap. */
internal class CallAudioGate {
    private var muted = false

    fun read(
        count: Int, ranges: List<IntRange>, onMute: () -> Unit, onOpen: () -> Unit,
        discarded: (Int, Int) -> Unit = { _, _ -> }, accept: (Int, Int) -> Unit
    ) {
        fun clean(offset: Int, size: Int) {
            if (muted) onOpen()
            muted = false
            accept(offset, size)
        }
        var offset = 0
        for (range in ranges) {
            if (offset < range.first) clean(offset, range.first - offset)
            if (!muted) onMute()
            muted = true
            val start = maxOf(offset, range.first)
            if (start <= range.last) discarded(start, range.last + 1 - start)
            offset = maxOf(offset, range.last + 1)
        }
        if (offset < count) clean(offset, count - offset)
    }
}
