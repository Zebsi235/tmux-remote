package com.zebsi.tmuxremote

import org.junit.Assert.*
import org.junit.Test

class CallAudioGateTest {
    private val windows = PlaybackWindows()
    private val gate = CallAudioGate()
    private val events = mutableListOf<String>()
    private fun ms(value: Int) = value * 1_000_000L

    private fun capture(timeMs: Int, count: Int = 1600) {
        val muted = windows.mutedSamples(ms(timeMs), count)
        gate.read(count, muted, { events.add("finish") }, { events.add("listen") }) { offset, size ->
            events.add("audio $offset $size")
        }
    }

    @Test fun fiveWordAnswerAfterLongReplySurvivesDelayedProcessing() {
        // Seconds within the reported minute: playback 24..42, answer 47..51.
        // Another line is waiting. The phone processes these reads during its playback.
        windows.start("long line", ms(24000))
        windows.end("long line", ms(42000), ms(900))
        windows.start("next line", ms(52000))
        capture(24000)
        capture(41950)
        capture(42850) // contains both the Bluetooth tail and the first clean samples
        for (t in 47000 until 51000 step 100) capture(t)
        assertEquals(listOf("finish", "listen", "audio 800 800") + List(40) { "audio 0 1600" }, events)
        assertTrue(windows.active(ms(52000), includeTail = false))
        assertFalse(windows.active(ms(47000), includeTail = true))
    }

    @Test fun flushesCleanPrefixAndKeepsSuffixEvenWithinOneRead() {
        windows.start("short sound", ms(1025))
        windows.end("short sound", ms(1050), ms(25))
        capture(1000)
        assertEquals(listOf("audio 0 400", "finish", "listen", "audio 1200 400"), events)
    }

    @Test fun discardedRecognizerReceivesOnlyOverlappingFramesOnce() {
        val audio = mutableListOf<String>()
        val overlap = listOf(20..59, 40..79)
        gate.read(100, overlap, { audio.add("close") }, { audio.add("open") },
            { offset, size -> audio.add("discard $offset $size") },
            { offset, size -> audio.add("keep $offset $size") })
        assertEquals(listOf("keep 0 20", "close", "discard 20 40", "discard 60 20", "open", "keep 80 20"), audio)
    }

    @Test fun overlappingTailsReopenOnceAndStaleEndCannotExtendThem() {
        windows.start("first", ms(1000))
        windows.end("first", ms(2000), ms(500))
        windows.start("second", ms(2200))
        windows.end("second", ms(3000), ms(500))
        assertFalse(windows.end("first", ms(4000), ms(500)))
        capture(2100)
        capture(2400)
        capture(3450)
        assertEquals(listOf("finish", "listen", "audio 800 800"), events)
    }
}
